package cn.flying.service.sse;

import cn.flying.common.constant.ResultEnum;
import cn.flying.common.constant.UserRole;
import cn.flying.common.exception.GeneralException;
import cn.flying.common.util.JsonConverter;
import cn.flying.dao.dto.Account;
import cn.flying.dao.mapper.AccountMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;

@Slf4j
@Component
public class SseEmitterManager {

    private static final long SSE_TIMEOUT = 30 * 60 * 1000L;
    private static final int MAX_CONNECTIONS_PER_USER = 5;

    /**
     * Holds a user's connection map together with its lock.
     * Replaces Collections.synchronizedMap to avoid virtual-thread pinning.
     */
    private record UserConnections(Map<String, SseEmitter> map, ReentrantLock lock) {
        UserConnections() {
            this(new LinkedHashMap<>(), new ReentrantLock());
        }
    }

    @Resource
    private AccountMapper accountMapper;

    private StringRedisTemplate stringRedisTemplate;

    @Value("${record-platform.sse.cluster.enabled:true}")
    private boolean clusterEnabled = true;

    @Value("${record-platform.sse.cluster.channel-prefix:sse:tenant:}")
    private String channelPrefix = "sse:tenant:";

    @Value("${record-platform.sse.cluster.presence-key-prefix:sse:online:tenant:}")
    private String presenceKeyPrefix = "sse:online:tenant:";

    @Value("${record-platform.sse.cluster.presence-ttl-seconds:90}")
    private long presenceTtlSeconds = 90L;

    private final String instanceId = UUID.randomUUID().toString();

    // tenantId -> userId -> UserConnections(connectionId -> emitter, lock)
    private final Map<Long, Map<Long, UserConnections>> emittersByTenant = new ConcurrentHashMap<>();
    private final Map<Long, Set<Long>> onlineUsersByTenant = new ConcurrentHashMap<>();

    public SseEmitterManager() {
    }

    /**
     * Creates an instance wired for cluster Redis fan-out and presence tracking (used in tests).
     */
    public SseEmitterManager(StringRedisTemplate stringRedisTemplate, boolean clusterEnabled) {
        this.stringRedisTemplate = stringRedisTemplate;
        this.clusterEnabled = clusterEnabled;
    }

    /**
     * Optionally injects StringRedisTemplate so local-only tests without Redis remain valid.
     */
    @Autowired(required = false)
    public void setStringRedisTemplate(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * Enables or disables Redis cluster fan-out and presence synchronization at runtime.
     */
    public void setClusterEnabled(boolean clusterEnabled) {
        this.clusterEnabled = clusterEnabled;
    }

    /**
     * Returns this node's unique instance identifier used for Redis fan-out deduplication.
     */
    public String getInstanceId() {
        return instanceId;
    }

    /**
     * 创建SSE连接，支持同一用户多个连接（多设备/多标签页）
     *
     * @param tenantId 租户ID
     * @param userId 用户ID
     * @param connectionId 连接ID（唯一标识每个连接）
     * @return SseEmitter
     */
    public SseEmitter createConnection(Long tenantId, Long userId, String connectionId) {
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT);

        // 使用锁确保 size 检查和添加是原子操作
        UserConnections uc = getOrCreateUserConnections(tenantId, userId);
        List<SseEmitter> emittersToComplete = new ArrayList<>();
        uc.lock().lock();
        try {
            SseEmitter replacedEmitter = uc.map().remove(connectionId);
            if (replacedEmitter != null) {
                emittersToComplete.add(replacedEmitter);
            }

            // 限制每个用户的最大连接数，防止滥用
            while (uc.map().size() >= MAX_CONNECTIONS_PER_USER) {
                SseEmitter oldEmitter = removeOldestConnectionLocked(tenantId, userId, uc.map());
                if (oldEmitter != null) {
                    emittersToComplete.add(oldEmitter);
                }
            }
            uc.map().put(connectionId, emitter);
        } finally {
            uc.lock().unlock();
        }

        // 在锁外完成旧的 emitter，避免死锁（complete() 会触发 onCompletion 回调）
        for (SseEmitter oldEmitter : emittersToComplete) {
            try {
                oldEmitter.complete();
            } catch (Exception e) {
                log.debug("Failed to complete old SSE emitter during connection limit cleanup: {}", e.getMessage());
            }
        }

        emitter.onCompletion(() -> {
            log.info("SSE 连接完成: tenantId={}, userId={}, connectionId={}", tenantId, userId, connectionId);
            removeConnection(tenantId, userId, connectionId, emitter, false);
        });

        emitter.onTimeout(() -> {
            log.info("SSE 连接超时: tenantId={}, userId={}, connectionId={}", tenantId, userId, connectionId);
            removeConnection(tenantId, userId, connectionId, emitter, false);
        });

        emitter.onError(e -> {
            log.warn("SSE 连接错误: tenantId={}, userId={}, connectionId={}, error={}",
                    tenantId, userId, connectionId, e.getMessage());
            removeConnection(tenantId, userId, connectionId, emitter, false);
        });

        getTenantOnlineUsers(tenantId).add(userId);
        syncOnlinePresence(tenantId, userId);

        log.info("SSE 连接建立: tenantId={}, userId={}, connectionId={}, 用户连接数={}, 租户在线用户数={}",
                tenantId, userId, connectionId, uc.map().size(), getOnlineCount(tenantId));

        sendToConnection(emitter, SseEvent.connected());

        return emitter;
    }

    /**
     * 获取或创建用户的连接容器
     * 使用 ReentrantLock 保护 LinkedHashMap，避免 synchronized 导致虚拟线程 pinning
     */
    private UserConnections getOrCreateUserConnections(Long tenantId, Long userId) {
        return emittersByTenant
                .computeIfAbsent(tenantId, id -> new ConcurrentHashMap<>())
                .computeIfAbsent(userId, id -> new UserConnections());
    }

    /**
     * 移除最老的连接（必须在持有 userConnections 锁的情况下调用）
     * @return 被移除的 emitter，由调用者在锁外调用 complete()
     */
    private SseEmitter removeOldestConnectionLocked(Long tenantId, Long userId, Map<String, SseEmitter> connections) {
        var iterator = connections.entrySet().iterator();
        if (iterator.hasNext()) {
            var entry = iterator.next();
            String oldestConnId = entry.getKey();
            SseEmitter oldEmitter = entry.getValue();
            iterator.remove(); // 直接从迭代器移除，避免 ConcurrentModification

            log.info("SSE 移除最老连接（达到上限）: tenantId={}, userId={}, connectionId={}",
                    tenantId, userId, oldestConnId);

            return oldEmitter;
        }
        return null;
    }

    private Map<Long, UserConnections> getTenantEmitters(Long tenantId) {
        return emittersByTenant.computeIfAbsent(tenantId, id -> new ConcurrentHashMap<>());
    }

    private Set<Long> getTenantOnlineUsers(Long tenantId) {
        return onlineUsersByTenant.computeIfAbsent(tenantId, id -> new CopyOnWriteArraySet<>());
    }

    /**
     * 移除指定连接
     */
    public void removeConnection(Long tenantId, Long userId, String connectionId) {
        removeConnection(tenantId, userId, connectionId, null, true);
    }

    /**
     * 移除指定连接，可限制只移除指定 emitter，避免旧连接回调误删同 ID 新连接。
     */
    private void removeConnection(
            Long tenantId,
            Long userId,
            String connectionId,
            SseEmitter expectedEmitter,
            boolean completeRemoved) {
        Map<Long, UserConnections> tenantEmitters = emittersByTenant.get(tenantId);
        if (tenantEmitters == null) return;

        UserConnections uc = tenantEmitters.get(userId);
        if (uc == null) return;

        SseEmitter emitter;
        boolean isEmpty;
        uc.lock().lock();
        try {
            emitter = uc.map().get(connectionId);
            if (expectedEmitter != null && emitter != expectedEmitter) {
                return;
            }
            emitter = uc.map().remove(connectionId);
            isEmpty = uc.map().isEmpty();
        } finally {
            uc.lock().unlock();
        }

        if (completeRemoved && emitter != null) {
            try {
                emitter.complete();
            } catch (Exception e) {
                log.debug("Failed to complete SSE emitter during connection removal: {}", e.getMessage());
            }
        }

        // 清理空的 map（在锁外执行，减少锁持有时间）
        if (isEmpty) {
            tenantEmitters.remove(userId);
            getTenantOnlineUsers(tenantId).remove(userId);
            removeOnlinePresence(tenantId, userId);
            if (tenantEmitters.isEmpty()) {
                emittersByTenant.remove(tenantId);
            }
        }
    }

    /**
     * 静默移除连接，不调用 emitter.complete()
     * 用于在发送心跳失败等场景下安全清理连接状态，
     * 避免在连接已处于错误状态时触发 AsyncRequestNotUsableException
     */
    private void removeConnectionSilently(Long tenantId, Long userId, String connectionId) {
        Map<Long, UserConnections> tenantEmitters = emittersByTenant.get(tenantId);
        if (tenantEmitters == null) return;

        UserConnections uc = tenantEmitters.get(userId);
        if (uc == null) return;

        boolean isEmpty;
        uc.lock().lock();
        try {
            uc.map().remove(connectionId);
            isEmpty = uc.map().isEmpty();
        } finally {
            uc.lock().unlock();
        }

        // 清理空的 map
        if (isEmpty) {
            tenantEmitters.remove(userId);
            getTenantOnlineUsers(tenantId).remove(userId);
            removeOnlinePresence(tenantId, userId);
            if (tenantEmitters.isEmpty()) {
                emittersByTenant.remove(tenantId);
            }
        }
    }

    /**
     * 发送事件到单个连接
     */
    private void sendToConnection(SseEmitter emitter, SseEvent event) {
        try {
            emitter.send(SseEmitter.event()
                    .name(event.getType())
                    .data(serializeEventPayload(event.getPayload())));
        } catch (IOException e) {
            log.warn("SSE 发送到连接失败: error={}", e.getMessage());
        }
    }

    /**
     * Encodes explicit null payloads as JSON data and rejects serialization failures before sending.
     * Spring MVC requires a non-null data object even for events whose JSON payload is null.
     */
    private String serializeEventPayload(Object payload) {
        if (payload == null) {
            return "null";
        }
        String eventData = JsonConverter.toJson(payload);
        if (eventData == null) {
            throw new GeneralException(ResultEnum.JSON_PARSE_ERROR, "SSE event payload serialization failed");
        }
        return eventData;
    }

    /**
     * 发送事件到用户的所有连接（本节点投递并向集群其他节点扇出）
     */
    public void sendToUser(Long tenantId, Long userId, SseEvent event) {
        boolean clusterActive = isClusterActive();
        if (!clusterActive && !hasLocalUserConnections(tenantId, userId)) {
            return;
        }
        String eventData = serializeEventPayload(event.getPayload());
        deliverLocalToUser(tenantId, userId, event.getType(), eventData);
        if (clusterActive) {
            publishClusterMessage(new SseClusterMessage(
                    instanceId, tenantId, SseClusterMessage.Scope.USER,
                    userId, null, event.getType(), eventData));
        }
    }

    /**
     * 发送事件到多个用户（本节点投递并向集群其他节点扇出）
     */
    public void sendToUsers(Long tenantId, Set<Long> userIds, SseEvent event) {
        if (userIds == null || userIds.isEmpty()) {
            return;
        }
        boolean clusterActive = isClusterActive();
        if (!clusterActive && !hasAnyLocalUserConnections(tenantId, userIds)) {
            return;
        }
        String eventData = serializeEventPayload(event.getPayload());
        deliverLocalToUsers(tenantId, userIds, event.getType(), eventData);
        if (clusterActive) {
            publishClusterMessage(new SseClusterMessage(
                    instanceId, tenantId, SseClusterMessage.Scope.USERS,
                    null, userIds, event.getType(), eventData));
        }
    }

    /**
     * 向租户内所有在线连接广播事件（本节点投递并向集群其他节点扇出）
     */
    public void broadcastToTenant(Long tenantId, SseEvent event) {
        boolean clusterActive = isClusterActive();
        if (!clusterActive && !hasLocalTenantConnections(tenantId)) {
            return;
        }
        String eventData = serializeEventPayload(event.getPayload());
        deliverLocalBroadcast(tenantId, event.getType(), eventData);
        if (clusterActive) {
            publishClusterMessage(new SseClusterMessage(
                    instanceId, tenantId, SseClusterMessage.Scope.TENANT,
                    null, null, event.getType(), eventData));
        }
    }

    /**
     * Handles an incoming Redis Pub/Sub cluster message from a peer instance without re-publishing.
     */
    public void handleClusterMessage(String rawMessage) {
        if (!clusterEnabled) {
            return;
        }
        if (rawMessage == null || rawMessage.isBlank()) {
            return;
        }
        SseClusterMessage message;
        try {
            message = JsonConverter.parse(rawMessage, SseClusterMessage.class);
        } catch (Exception e) {
            log.warn("Failed to parse SSE cluster message: {}", e.getMessage());
            return;
        }
        if (message == null || message.tenantId() == null || message.scope() == null) {
            return;
        }
        if (instanceId.equals(message.originInstanceId())) {
            return;
        }

        switch (message.scope()) {
            case USER -> {
                if (message.targetUserId() != null && message.eventType() != null) {
                    deliverLocalToUser(message.tenantId(), message.targetUserId(),
                            message.eventType(), message.serializedPayload());
                }
            }
            case USERS -> {
                if (message.targetUserIds() != null && message.eventType() != null) {
                    deliverLocalToUsers(message.tenantId(), message.targetUserIds(),
                            message.eventType(), message.serializedPayload());
                }
            }
            case TENANT -> {
                if (message.eventType() != null) {
                    deliverLocalBroadcast(message.tenantId(),
                            message.eventType(), message.serializedPayload());
                }
            }
            case CLOSE_USER -> {
                if (message.targetUserId() != null) {
                    closeLocalUserConnections(message.tenantId(), message.targetUserId());
                }
            }
            case CLOSE_TENANT -> closeLocalTenantConnections(message.tenantId());
        }
    }

    private void deliverLocalToUser(Long tenantId, Long userId, String eventType, String eventData) {
        Map<Long, UserConnections> tenantEmitters = emittersByTenant.get(tenantId);
        if (tenantEmitters == null) return;

        UserConnections uc = tenantEmitters.get(userId);
        if (uc == null) return;

        // 在锁中创建快照
        List<Map.Entry<String, SseEmitter>> snapshot;
        uc.lock().lock();
        try {
            if (uc.map().isEmpty()) return;
            snapshot = new ArrayList<>(uc.map().entrySet());
        } finally {
            uc.lock().unlock();
        }

        String safeData = eventData != null ? eventData : "null";
        List<String> failedConnections = new ArrayList<>();

        // 发送到用户的所有连接（使用快照）
        for (var entry : snapshot) {
            String connectionId = entry.getKey();
            SseEmitter emitter = entry.getValue();
            try {
                emitter.send(SseEmitter.event()
                        .name(eventType)
                        .data(safeData));
            } catch (IOException e) {
                log.warn("SSE 发送失败: tenantId={}, userId={}, connectionId={}, error={}",
                        tenantId, userId, connectionId, e.getMessage());
                failedConnections.add(connectionId);
            }
        }

        // 批量移除失败的连接
        failedConnections.forEach(connId -> removeConnectionSilently(tenantId, userId, connId));
    }

    private void deliverLocalToUsers(Long tenantId, Set<Long> userIds, String eventType, String eventData) {
        for (Long userId : userIds) {
            deliverLocalToUser(tenantId, userId, eventType, eventData);
        }
    }

    private void deliverLocalBroadcast(Long tenantId, String eventType, String eventData) {
        Map<Long, UserConnections> tenantEmitters = emittersByTenant.get(tenantId);
        if (tenantEmitters == null || tenantEmitters.isEmpty()) return;

        String safeData = eventData != null ? eventData : "null";
        List<String[]> failedConnections = new ArrayList<>();

        // 遍历所有用户
        for (var userEntry : new ArrayList<>(tenantEmitters.entrySet())) {
            Long userId = userEntry.getKey();
            UserConnections uc = userEntry.getValue();

            // 在锁中创建用户连接的快照
            List<Map.Entry<String, SseEmitter>> snapshot;
            uc.lock().lock();
            try {
                if (uc.map().isEmpty()) continue;
                snapshot = new ArrayList<>(uc.map().entrySet());
            } finally {
                uc.lock().unlock();
            }

            for (var connEntry : snapshot) {
                String connectionId = connEntry.getKey();
                SseEmitter emitter = connEntry.getValue();
                try {
                    emitter.send(SseEmitter.event()
                            .name(eventType)
                            .data(safeData));
                } catch (IOException e) {
                    log.warn("SSE 广播失败: tenantId={}, userId={}, connectionId={}, error={}",
                            tenantId, userId, connectionId, e.getMessage());
                    failedConnections.add(new String[]{String.valueOf(userId), connectionId});
                }
            }
        }

        // 批量移除失败的连接
        failedConnections.forEach(pair ->
                removeConnectionSilently(tenantId, Long.parseLong(pair[0]), pair[1]));
    }

    public boolean isOnline(Long tenantId, Long userId) {
        return getOnlineUsers(tenantId).contains(userId);
    }

    public int getOnlineCount(Long tenantId) {
        return getOnlineUsers(tenantId).size();
    }

    public Set<Long> getOnlineUsers(Long tenantId) {
        Set<Long> localUsers = onlineUsersByTenant.get(tenantId);
        Set<Long> merged = localUsers != null ? new HashSet<>(localUsers) : new HashSet<>();
        if (isClusterActive()) {
            try {
                long now = System.currentTimeMillis();
                Set<String> members = stringRedisTemplate.opsForZSet()
                        .rangeByScore(presenceKey(tenantId), (double) (now + 1L), Double.MAX_VALUE);
                if (members != null) {
                    for (String member : members) {
                        Long parsedUserId = parsePresenceUserId(member);
                        if (parsedUserId != null) {
                            merged.add(parsedUserId);
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("Failed to query distributed SSE online users for tenant {}: {}", tenantId, e.getMessage());
            }
        }
        return Set.copyOf(merged);
    }

    /**
     * 获取用户的连接数
     */
    public int getUserConnectionCount(Long tenantId, Long userId) {
        Map<Long, UserConnections> tenantEmitters = emittersByTenant.get(tenantId);
        if (tenantEmitters == null) return 0;
        UserConnections uc = tenantEmitters.get(userId);
        if (uc == null) return 0;
        uc.lock().lock();
        try {
            return uc.map().size();
        } finally {
            uc.lock().unlock();
        }
    }

    /**
     * Completes and removes every connection for one account across all instances after session revocation.
     *
     * @param tenantId account tenant
     * @param userId account identifier
     */
    public void closeUserConnections(Long tenantId, Long userId) {
        closeLocalUserConnections(tenantId, userId);
        publishClusterMessage(new SseClusterMessage(
                instanceId, tenantId, SseClusterMessage.Scope.CLOSE_USER,
                userId, null, null, null));
    }

    private void closeLocalUserConnections(Long tenantId, Long userId) {
        Map<Long, UserConnections> tenantEmitters = emittersByTenant.get(tenantId);
        if (tenantEmitters == null) {
            return;
        }
        UserConnections connections = tenantEmitters.get(userId);
        if (connections == null) {
            return;
        }
        List<Map.Entry<String, SseEmitter>> snapshot;
        connections.lock().lock();
        try {
            snapshot = new ArrayList<>(connections.map().entrySet());
        } finally {
            connections.lock().unlock();
        }
        snapshot.forEach(entry -> removeConnection(tenantId, userId, entry.getKey(), entry.getValue(), true));
    }

    /**
     * Completes all connections owned by a disabled tenant across all instances.
     *
     * @param tenantId tenant identifier
     */
    public void closeTenantConnections(Long tenantId) {
        closeLocalTenantConnections(tenantId);
        publishClusterMessage(new SseClusterMessage(
                instanceId, tenantId, SseClusterMessage.Scope.CLOSE_TENANT,
                null, null, null, null));
    }

    private void closeLocalTenantConnections(Long tenantId) {
        Map<Long, UserConnections> tenantEmitters = emittersByTenant.get(tenantId);
        if (tenantEmitters == null) {
            return;
        }
        new ArrayList<>(tenantEmitters.keySet()).forEach(userId -> closeLocalUserConnections(tenantId, userId));
    }

    /** Sends complete named heartbeat frames to every registered connection. */
    @Scheduled(fixedRate = 30000)
    public void sendHeartbeat() {
        if (emittersByTenant.isEmpty()) return;

        SseEvent heartbeat = SseEvent.heartbeat();
        String eventData = serializeEventPayload(heartbeat.getPayload());
        List<Object[]> failedConnections = new ArrayList<>();

        // 遍历所有租户和用户
        for (var tenantEntry : new ArrayList<>(emittersByTenant.entrySet())) {
            Long tenantId = tenantEntry.getKey();
            Map<Long, UserConnections> tenantEmitters = tenantEntry.getValue();

            for (var userEntry : new ArrayList<>(tenantEmitters.entrySet())) {
                Long userId = userEntry.getKey();
                UserConnections uc = userEntry.getValue();

                // 在锁中创建用户连接的快照
                List<Map.Entry<String, SseEmitter>> snapshot;
                uc.lock().lock();
                try {
                    if (uc.map().isEmpty()) continue;
                    snapshot = new ArrayList<>(uc.map().entrySet());
                } finally {
                    uc.lock().unlock();
                }

                for (var connEntry : snapshot) {
                    String connectionId = connEntry.getKey();
                    SseEmitter emitter = connEntry.getValue();
                    try {
                        emitter.send(SseEmitter.event()
                                .name(heartbeat.getType())
                                .data(eventData));
                    } catch (IOException | IllegalStateException e) {
                        // IOException: 网络错误
                        // IllegalStateException: 连接已关闭/完成
                        log.debug("SSE 心跳失败，移除连接: tenantId={}, userId={}, connectionId={}, reason={}",
                                tenantId, userId, connectionId, e.getClass().getSimpleName());
                        failedConnections.add(new Object[]{tenantId, userId, connectionId});
                    } catch (Exception e) {
                        // 捕获其他运行时异常，避免中断心跳任务
                        log.warn("SSE 心跳发送异常: tenantId={}, userId={}, connectionId={}, error={}",
                                tenantId, userId, connectionId, e.getMessage());
                        failedConnections.add(new Object[]{tenantId, userId, connectionId});
                    }
                }
            }
        }

        // 批量移除失败的连接
        failedConnections.forEach(arr ->
                removeConnectionSilently((Long) arr[0], (Long) arr[1], (String) arr[2]));

        refreshLocalPresence();

        log.debug("SSE 心跳发送完成，租户数={}, 在线用户总数={}, 总连接数={}",
                emittersByTenant.size(), getTotalOnlineCount(), getTotalConnectionCount());
    }

    private boolean hasLocalUserConnections(Long tenantId, Long userId) {
        if (tenantId == null || userId == null) {
            return false;
        }
        Map<Long, UserConnections> tenantEmitters = emittersByTenant.get(tenantId);
        return tenantEmitters != null && tenantEmitters.containsKey(userId);
    }

    private boolean hasAnyLocalUserConnections(Long tenantId, Set<Long> userIds) {
        if (tenantId == null || userIds == null || userIds.isEmpty()) {
            return false;
        }
        Map<Long, UserConnections> tenantEmitters = emittersByTenant.get(tenantId);
        if (tenantEmitters == null || tenantEmitters.isEmpty()) {
            return false;
        }
        for (Long userId : userIds) {
            if (tenantEmitters.containsKey(userId)) {
                return true;
            }
        }
        return false;
    }

    private boolean hasLocalTenantConnections(Long tenantId) {
        if (tenantId == null) {
            return false;
        }
        Map<Long, UserConnections> tenantEmitters = emittersByTenant.get(tenantId);
        return tenantEmitters != null && !tenantEmitters.isEmpty();
    }

    private boolean isClusterActive() {
        return clusterEnabled && stringRedisTemplate != null;
    }

    private String channelName(Long tenantId) {
        return channelPrefix + tenantId;
    }

    private String presenceKey(Long tenantId) {
        return presenceKeyPrefix + tenantId;
    }

    private String presenceMember(Long userId) {
        return userId + ":" + instanceId;
    }

    private Long parsePresenceUserId(String member) {
        if (member == null || member.isBlank()) {
            return null;
        }
        int sep = member.indexOf(':');
        String userPart = sep > 0 ? member.substring(0, sep) : member;
        try {
            return Long.parseLong(userPart);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private void syncOnlinePresence(Long tenantId, Long userId) {
        if (!isClusterActive() || tenantId == null || userId == null) {
            return;
        }
        try {
            // Keep presence TTL strictly above the 30s heartbeat interval to prevent flapping
            long ttlSeconds = Math.max(60L, presenceTtlSeconds);
            long expiresAt = System.currentTimeMillis() + ttlSeconds * 1000L;
            String key = presenceKey(tenantId);
            stringRedisTemplate.opsForZSet().add(key, presenceMember(userId), expiresAt);
            stringRedisTemplate.expire(key, Duration.ofSeconds(ttlSeconds * 2L));
        } catch (Exception e) {
            log.warn("Failed to sync SSE online presence to Redis: tenantId={}, userId={}, error={}",
                    tenantId, userId, e.getMessage());
        }
    }

    private void removeOnlinePresence(Long tenantId, Long userId) {
        if (!isClusterActive() || tenantId == null || userId == null) {
            return;
        }
        try {
            stringRedisTemplate.opsForZSet().remove(presenceKey(tenantId), presenceMember(userId));
        } catch (Exception e) {
            log.warn("Failed to remove SSE online presence from Redis: tenantId={}, userId={}, error={}",
                    tenantId, userId, e.getMessage());
        }
    }

    private void refreshLocalPresence() {
        if (!isClusterActive() || onlineUsersByTenant.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        long ttlSeconds = Math.max(60L, presenceTtlSeconds);
        long expiresAt = now + ttlSeconds * 1000L;
        for (var entry : onlineUsersByTenant.entrySet()) {
            Long tenantId = entry.getKey();
            Set<Long> users = entry.getValue();
            if (users == null || users.isEmpty()) {
                continue;
            }
            try {
                String key = presenceKey(tenantId);
                Set<ZSetOperations.TypedTuple<String>> tuples = HashSet.newHashSet(users.size());
                for (Long userId : users) {
                    tuples.add(ZSetOperations.TypedTuple.of(presenceMember(userId), (double) expiresAt));
                }
                stringRedisTemplate.opsForZSet().add(key, tuples);
                stringRedisTemplate.opsForZSet().removeRangeByScore(key, 0D, (double) now);
                stringRedisTemplate.expire(key, Duration.ofSeconds(ttlSeconds * 2L));
            } catch (Exception e) {
                log.warn("Failed to refresh SSE online presence in Redis for tenant {}: {}",
                        tenantId, e.getMessage());
            }
        }
    }

    private void publishClusterMessage(SseClusterMessage message) {
        if (!isClusterActive() || message == null || message.tenantId() == null) {
            return;
        }
        try {
            String json = JsonConverter.toJson(message);
            if (json != null) {
                stringRedisTemplate.convertAndSend(channelName(message.tenantId()), json);
            }
        } catch (Exception e) {
            log.warn("Failed to publish SSE cluster message for tenant {}: {}",
                    message.tenantId(), e.getMessage());
        }
    }

    private int getTotalOnlineCount() {
        return onlineUsersByTenant.values().stream()
                .mapToInt(Set::size)
                .sum();
    }

    private int getTotalConnectionCount() {
        return emittersByTenant.values().stream()
                .flatMap(tenantEmitters -> tenantEmitters.values().stream())
                .mapToInt(uc -> uc.map().size())
                .sum();
    }

    /**
     * 向租户内所有在线管理员和监控员广播消息
     *
     * @param tenantId 租户ID
     * @param event SSE事件
     */
    public void broadcastToAdmins(Long tenantId, SseEvent event) {
        Set<Long> onlineUsers = getOnlineUsers(tenantId);
        if (onlineUsers.isEmpty()) {
            log.debug("租户 {} 没有在线用户，跳过管理员广播", tenantId);
            return;
        }

        // 查询当前租户的所有管理员和监控员
        LambdaQueryWrapper<Account> queryWrapper = new LambdaQueryWrapper<>();
        queryWrapper.eq(Account::getTenantId, tenantId)
                    .in(Account::getRole, UserRole.ROLE_ADMINISTER.getRole(), UserRole.ROLE_MONITOR.getRole())
                    .in(Account::getId, onlineUsers);

        List<Account> admins = accountMapper.selectList(queryWrapper);
        if (admins.isEmpty()) {
            log.debug("租户 {} 没有在线管理员/监控员，跳过广播", tenantId);
            return;
        }

        Set<Long> adminIds = admins.stream()
                .map(Account::getId)
                .collect(Collectors.toSet());

        sendToUsers(tenantId, adminIds, event);
        log.info("向租户 {} 的 {} 个在线管理员/监控员广播审计告警", tenantId, adminIds.size());
    }

}
