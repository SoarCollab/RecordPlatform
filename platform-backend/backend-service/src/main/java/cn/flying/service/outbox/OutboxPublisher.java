package cn.flying.service.outbox;

import cn.flying.common.tenant.TenantContext;
import cn.flying.dao.entity.OutboxEvent;
import cn.flying.dao.mapper.OutboxEventMapper;
import cn.flying.dao.mapper.TenantMapper;
import cn.flying.service.monitor.SagaMetrics;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.UUID;

/**
 * Outbox 事件定时发布器
 * 轮询 outbox 表并将事件发布到 RabbitMQ。
 * 采用“短事务 SKIP LOCKED 认领 + 独立发送标记 + 过期租约回收”保证多实例零重复拉取。
 * 集成 Prometheus 监控指标。
 * 多租户隔离：按租户分别发布事件。
 */
@Slf4j
@Component
public class OutboxPublisher {

    @Resource
    private OutboxEventMapper outboxMapper;

    @Resource
    private TenantMapper tenantMapper;

    @Resource
    private RabbitTemplate rabbitTemplate;

    @Resource
    private SagaMetrics sagaMetrics;

    // 自注入，用于在同类中调用事务方法（解决 Spring AOP 代理问题）
    @Lazy
    @Resource
    private OutboxPublisher self;

    @Value("${record-platform.outbox.claim-enabled:true}")
    private boolean claimEnabled = true;

    @Value("${record-platform.outbox.lease-seconds:60}")
    private long leaseSeconds = 60L;

    private final String instanceId = UUID.randomUUID().toString().substring(0, 8);

    private static final String FILE_EXCHANGE = "file.exchange";
    private static final int BATCH_SIZE = 100;
    private static final int MAX_RETRIES = 5;
    private static final int[] BACKOFF_SECONDS = {5, 30, 120, 600, 3600};
    public static final String HEADER_TRACE_ID = "X-Trace-ID";
    public static final String HEADER_TENANT_ID = "X-Tenant-ID";

    /**
     * 定时发布待处理事件
     * 按租户分别处理，确保多租户隔离。
     */
    @Scheduled(fixedDelay = 2000)
    public void publishPendingEvents() {
        // 获取所有活跃租户
        List<Long> activeTenantIds = tenantMapper.selectActiveTenantIds();
        if (activeTenantIds == null || activeTenantIds.isEmpty()) {
            return;
        }

        for (Long tenantId : activeTenantIds) {
            try {
                TenantContext.runWithTenant(tenantId, () -> publishPendingEventsForTenant(tenantId));
            } catch (Exception e) {
                log.error("租户 {} Outbox 事件发布失败: {}", tenantId, e.getMessage(), e);
            }
        }
    }

    /**
     * 发布指定租户的待处理事件
     */
    private void publishPendingEventsForTenant(Long tenantId) {
        List<OutboxEvent> events = claimEnabled
                ? self.claimPendingEventsForTenant(tenantId)
                : outboxMapper.fetchPendingEvents(tenantId, new Date(), BATCH_SIZE);

        if (events == null || events.isEmpty()) {
            return;
        }

        log.debug("租户 {} 开始发布 {} 条 outbox 事件", tenantId, events.size());

        for (OutboxEvent event : events) {
            try {
                // 通过 self 调用以触发 Spring 事务代理
                self.publishSingleEvent(event);
            } catch (Exception ex) {
                // 单条记录失败不影响其他记录的处理
                log.error("租户 {} 发布事件失败: id={}, type={}", tenantId, event.getId(), event.getEventType(), ex);
            }
        }
    }

    /**
     * Atomically reclaims expired leases and claims a batch of due pending events for one tenant
     * inside a short REQUIRES_NEW transaction so SKIP LOCKED row locks hold until claim rows update.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public List<OutboxEvent> claimPendingEventsForTenant(Long tenantId) {
        // Truncate to whole seconds so MySQL DATETIME(0) never rounds next_attempt_at above now
        Date now = new Date((System.currentTimeMillis() / 1000L) * 1000L);
        int reclaimed = outboxMapper.reclaimExpiredLeases(tenantId, now, MAX_RETRIES);
        if (reclaimed > 0) {
            log.warn("Reclaimed {} expired outbox leases for tenant {}", reclaimed, tenantId);
        }

        List<OutboxEvent> events = outboxMapper.fetchPendingEvents(tenantId, now, BATCH_SIZE);
        if (events == null || events.isEmpty()) {
            return List.of();
        }

        String claimToken = instanceId + ":" + UUID.randomUUID();
        Date leaseUntil = new Date(now.getTime() + Math.max(1L, leaseSeconds) * 1000L);
        List<String> ids = events.stream().map(OutboxEvent::getId).toList();
        int claimedRows = outboxMapper.claimEventsByIds(ids, claimToken, now, leaseUntil);
        if (claimedRows != events.size()) {
            log.warn("Outbox 认领行数与拉取行数不一致: tenant={}, fetched={}, claimed={}",
                    tenantId, events.size(), claimedRows);
        }

        for (OutboxEvent event : events) {
            event.setStatus(OutboxEvent.STATUS_CLAIMED);
            event.setClaimToken(claimToken);
            event.setClaimedAt(now);
            event.setLeaseUntil(leaseUntil);
        }
        return events;
    }

    /**
     * 发布单条事件（独立事务）
     * 使用 REQUIRES_NEW 确保每条记录独立提交，避免长时间锁定
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void publishSingleEvent(OutboxEvent event) {
        String claimToken = event.getClaimToken();
        if (claimToken != null && event.getLeaseUntil() != null && !event.getLeaseUntil().after(new Date())) {
            log.warn("Skipped publishing outbox event because batch lease expired before send: id={}, claimToken={}",
                    event.getId(), claimToken);
            return;
        }
        Timer.Sample timerSample = sagaMetrics.startOutboxTimer();
        try {
            publishToRabbitMQ(event);
            int updated = claimToken != null
                    ? outboxMapper.markSentIfClaimed(event.getId(), claimToken)
                    : outboxMapper.markSent(event.getId());
            if (updated == 0 && claimToken != null) {
                log.warn("Skipped markSent because outbox claim lease was lost: id={}, claimToken={}",
                        event.getId(), claimToken);
                return;
            }
            sagaMetrics.recordOutboxPublished();
            log.debug("事件发布成功: type={}, id={}", event.getEventType(), event.getId());
        } catch (Exception ex) {
            log.error("发布事件到 RabbitMQ 失败: id={}", event.getId(), ex);
            sagaMetrics.recordOutboxFailed();
            Date nextAttempt = calculateBackoff(event.getRetryCount());
            int updated = claimToken != null
                    ? outboxMapper.markFailedIfClaimed(event.getId(), claimToken, nextAttempt)
                    : outboxMapper.markFailed(event.getId(), nextAttempt);
            if (updated == 0 && claimToken != null) {
                log.warn("Skipped markFailed because outbox claim lease was lost: id={}, claimToken={}",
                        event.getId(), claimToken);
            }

            if (event.getRetryCount() >= MAX_RETRIES) {
                log.error("事件超过最大重试次数，标记为 FAILED: id={}", event.getId());
            }
            // 注意：这里不抛出异常，因为 markFailed 本身就是预期的失败处理
        } finally {
            sagaMetrics.stopOutboxTimer(timerSample);
        }
    }

    private void publishToRabbitMQ(OutboxEvent event) {
        MessageProperties props = new MessageProperties();
        props.setMessageId(event.getId());
        props.setContentType(MessageProperties.CONTENT_TYPE_JSON);

        // 传播 traceId 到消息 header，支持分布式追踪
        if (event.getTraceId() != null) {
            props.setHeader(HEADER_TRACE_ID, event.getTraceId());
        }

        // 传播 tenantId 到消息 header，支持多租户隔离
        if (event.getTenantId() != null) {
            props.setHeader(HEADER_TENANT_ID, event.getTenantId());
        }

        Message message = new Message(event.getPayload().getBytes(), props);
        rabbitTemplate.send(FILE_EXCHANGE, event.getEventType(), message);
    }

    private Date calculateBackoff(int retryCount) {
        int index = Math.min(retryCount, BACKOFF_SECONDS.length - 1);
        int seconds = BACKOFF_SECONDS[index];

        Calendar cal = Calendar.getInstance();
        cal.add(Calendar.SECOND, seconds);
        return cal.getTime();
    }
}
