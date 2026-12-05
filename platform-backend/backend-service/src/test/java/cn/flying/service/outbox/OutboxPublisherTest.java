package cn.flying.service.outbox;

import cn.flying.common.tenant.TenantContext;
import cn.flying.dao.entity.OutboxEvent;
import cn.flying.dao.mapper.OutboxEventMapper;
import cn.flying.dao.mapper.TenantMapper;
import cn.flying.service.monitor.SagaMetrics;
import io.micrometer.core.instrument.Timer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Date;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DisplayName("OutboxPublisher Tests")
@ExtendWith(MockitoExtension.class)
class OutboxPublisherTest {

    @Mock
    private OutboxEventMapper outboxMapper;

    @Mock
    private TenantMapper tenantMapper;

    @Mock
    private RabbitTemplate rabbitTemplate;

    @Mock
    private SagaMetrics sagaMetrics;

    @Mock
    private Timer.Sample timerSample;

    @InjectMocks
    private OutboxPublisher outboxPublisher;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(outboxPublisher, "self", outboxPublisher);
        ReflectionTestUtils.setField(outboxPublisher, "claimEnabled", true);
        ReflectionTestUtils.setField(outboxPublisher, "leaseSeconds", 60L);
        lenient().when(sagaMetrics.startOutboxTimer()).thenReturn(timerSample);
    }

    @Test
    @DisplayName("should reclaim expired leases and atomically claim due events")
    void claimPendingEventsForTenant_reclaimsAndClaimsWithLease() {
        OutboxEvent event = new OutboxEvent()
                .setId("evt-1")
                .setTenantId(1L)
                .setEventType("file.stored")
                .setPayload("{\"id\":1}")
                .setStatus(OutboxEvent.STATUS_PENDING)
                .setRetryCount(0);

        when(outboxMapper.reclaimExpiredLeases(eq(1L), any(Date.class), eq(5))).thenReturn(1);
        when(outboxMapper.fetchPendingEvents(eq(1L), any(Date.class), eq(100))).thenReturn(List.of(event));
        when(outboxMapper.claimEventsByIds(eq(List.of("evt-1")), anyString(), any(Date.class), any(Date.class)))
                .thenReturn(1);

        List<OutboxEvent> claimed = outboxPublisher.claimPendingEventsForTenant(1L);

        assertThat(claimed).hasSize(1);
        assertThat(claimed.get(0).getStatus()).isEqualTo(OutboxEvent.STATUS_CLAIMED);
        assertThat(claimed.get(0).getClaimToken()).isNotBlank();
        assertThat(claimed.get(0).getClaimedAt()).isNotNull();
        assertThat(claimed.get(0).getClaimedAt().getTime() % 1000L).isZero();
        assertThat(claimed.get(0).getLeaseUntil()).isAfter(claimed.get(0).getClaimedAt());
        assertThat(claimed.get(0).getLeaseUntil().getTime() % 1000L).isZero();

        verify(outboxMapper).reclaimExpiredLeases(eq(1L), any(Date.class), eq(5));
        verify(outboxMapper).claimEventsByIds(eq(List.of("evt-1")), eq(claimed.get(0).getClaimToken()), any(Date.class), any(Date.class));
    }

    @Test
    @DisplayName("should use claimToken-guarded markSentIfClaimed when publishing claimed event")
    void publishPendingEvents_withClaimEnabled_usesClaimTokenGuardedUpdate() {
        OutboxEvent event = new OutboxEvent()
                .setId("evt-2")
                .setTenantId(7L)
                .setTraceId("trace-7")
                .setEventType("file.stored")
                .setPayload("{\"ok\":true}")
                .setStatus(OutboxEvent.STATUS_PENDING)
                .setRetryCount(0);

        when(tenantMapper.selectActiveTenantIds()).thenReturn(List.of(7L));
        when(outboxMapper.reclaimExpiredLeases(eq(7L), any(Date.class), eq(5))).thenReturn(0);
        when(outboxMapper.fetchPendingEvents(eq(7L), any(Date.class), eq(100))).thenReturn(List.of(event));
        when(outboxMapper.claimEventsByIds(eq(List.of("evt-2")), anyString(), any(Date.class), any(Date.class)))
                .thenReturn(1);
        when(outboxMapper.markSentIfClaimed(eq("evt-2"), anyString())).thenReturn(1);

        outboxPublisher.publishPendingEvents();

        verify(rabbitTemplate).send(eq("file.exchange"), eq("file.stored"), any(Message.class));
        ArgumentCaptor<String> tokenCaptor = ArgumentCaptor.forClass(String.class);
        verify(outboxMapper).markSentIfClaimed(eq("evt-2"), tokenCaptor.capture());
        assertThat(tokenCaptor.getValue()).isNotBlank();
        verify(outboxMapper, never()).markSent(anyString());
        verify(sagaMetrics).recordOutboxPublished();
        assertThat(TenantContext.getTenantId()).isNull();
    }

    @Test
    @DisplayName("should skip saga published metric if claim lease was lost before markSent")
    void publishSingleEvent_whenClaimLeaseLost_doesNotRecordPublished() {
        OutboxEvent event = new OutboxEvent()
                .setId("evt-lost")
                .setTenantId(1L)
                .setEventType("file.stored")
                .setPayload("{}")
                .setClaimToken("nodeA:token")
                .setRetryCount(0);

        when(outboxMapper.markSentIfClaimed("evt-lost", "nodeA:token")).thenReturn(0);

        outboxPublisher.publishSingleEvent(event);

        verify(sagaMetrics, never()).recordOutboxPublished();
        verify(sagaMetrics).stopOutboxTimer(timerSample);
    }

    @Test
    @DisplayName("should markFailedIfClaimed on RabbitMQ exception for claimed event")
    void publishSingleEvent_whenRabbitFails_callsMarkFailedIfClaimed() {
        OutboxEvent event = new OutboxEvent()
                .setId("evt-fail")
                .setTenantId(1L)
                .setEventType("file.stored")
                .setPayload("{}")
                .setClaimToken("nodeA:token")
                .setRetryCount(1);

        doThrow(new AmqpException("broker down")).when(rabbitTemplate).send(anyString(), anyString(), any(Message.class));
        when(outboxMapper.markFailedIfClaimed(eq("evt-fail"), eq("nodeA:token"), any(Date.class))).thenReturn(1);

        outboxPublisher.publishSingleEvent(event);

        verify(outboxMapper).markFailedIfClaimed(eq("evt-fail"), eq("nodeA:token"), any(Date.class));
        verify(outboxMapper, never()).markFailed(anyString(), any(Date.class));
        verify(sagaMetrics).recordOutboxFailed();
    }

    @Test
    @DisplayName("should fall back to legacy fetch and markSent when claimEnabled is false")
    void publishPendingEvents_whenClaimDisabled_usesLegacyPath() {
        ReflectionTestUtils.setField(outboxPublisher, "claimEnabled", false);
        OutboxEvent event = new OutboxEvent()
                .setId("evt-legacy")
                .setTenantId(3L)
                .setEventType("file.deleted")
                .setPayload("{}")
                .setStatus(OutboxEvent.STATUS_PENDING)
                .setRetryCount(0);

        when(tenantMapper.selectActiveTenantIds()).thenReturn(List.of(3L));
        when(outboxMapper.fetchPendingEvents(eq(3L), any(Date.class), eq(100))).thenReturn(List.of(event));

        outboxPublisher.publishPendingEvents();

        verify(outboxMapper, never()).reclaimExpiredLeases(anyLong(), any(Date.class), anyInt());
        verify(outboxMapper, never()).claimEventsByIds(anyList(), anyString(), any(Date.class), any(Date.class));
        verify(outboxMapper).markSent("evt-legacy");
        verify(outboxMapper, never()).markSentIfClaimed(anyString(), anyString());
    }

    @Test
    @DisplayName("should skip RabbitMQ publish when batch claim lease expired before send and tolerate partial claim count")
    void publishSingleEvent_whenLeaseAlreadyExpired_skipsSend() {
        OutboxEvent expired = new OutboxEvent()
                .setId("evt-expired")
                .setTenantId(1L)
                .setEventType("file.stored")
                .setPayload("{}")
                .setClaimToken("nodeA:expired")
                .setLeaseUntil(new Date(System.currentTimeMillis() - 1_000L))
                .setRetryCount(0);

        outboxPublisher.publishSingleEvent(expired);

        verifyNoInteractions(rabbitTemplate);
        verify(outboxMapper, never()).markSentIfClaimed(anyString(), anyString());

        // Partial claim rows mismatch logs warning without failing
        when(outboxMapper.reclaimExpiredLeases(eq(9L), any(Date.class), eq(5))).thenReturn(0);
        when(outboxMapper.fetchPendingEvents(eq(9L), any(Date.class), eq(100)))
                .thenReturn(List.of(expired.setId("evt-partial").setTenantId(9L)));
        when(outboxMapper.claimEventsByIds(anyList(), anyString(), any(Date.class), any(Date.class))).thenReturn(0);

        assertThat(outboxPublisher.claimPendingEventsForTenant(9L)).hasSize(1);
    }
}
