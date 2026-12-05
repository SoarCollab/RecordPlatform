package cn.flying.service.sse;

import java.util.Set;

/**
 * Cross-instance SSE cluster broadcast payload delivered over Redis Pub/Sub.
 */
public record SseClusterMessage(
        String originInstanceId,
        Long tenantId,
        Scope scope,
        Long targetUserId,
        Set<Long> targetUserIds,
        String eventType,
        String serializedPayload
) {

    /**
     * Target delivery scope on peer backend instances.
     */
    public enum Scope {
        USER,
        USERS,
        TENANT,
        CLOSE_USER,
        CLOSE_TENANT
    }
}
