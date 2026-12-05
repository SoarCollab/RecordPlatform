package cn.flying.dao.mapper;

import cn.flying.dao.entity.OutboxEvent;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.Date;
import java.util.List;

@Mapper
public interface OutboxEventMapper extends BaseMapper<OutboxEvent> {

    /**
     * Fetches due pending events for a tenant inside an active transaction using SKIP LOCKED.
     */
    @Select("SELECT id, tenant_id, trace_id, aggregate_type, aggregate_id, event_type, payload, status, " +
            "claim_token, claimed_at, lease_until, next_attempt_at, retry_count, create_time, sent_time " +
            "FROM outbox_event " +
            "WHERE status = 'PENDING' AND tenant_id = #{tenantId} AND next_attempt_at <= #{now} " +
            "ORDER BY create_time LIMIT #{limit} FOR UPDATE SKIP LOCKED")
    List<OutboxEvent> fetchPendingEvents(@Param("tenantId") Long tenantId,
                                         @Param("now") Date now,
                                         @Param("limit") int limit);

    /**
     * Atomically claims a batch of pending events under an instance-scoped lease token.
     */
    @Update("<script>" +
            "UPDATE outbox_event " +
            "SET status = 'CLAIMED', claim_token = #{claimToken}, claimed_at = #{claimedAt}, lease_until = #{leaseUntil} " +
            "WHERE status = 'PENDING' AND id IN " +
            "<foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach>" +
            "</script>")
    int claimEventsByIds(@Param("ids") List<String> ids,
                         @Param("claimToken") String claimToken,
                         @Param("claimedAt") Date claimedAt,
                         @Param("leaseUntil") Date leaseUntil);

    /**
     * Reclaims claimed events whose lease has expired, increments retry_count, and transitions
     * exhausted events to FAILED to prevent crash loops on poison messages.
     */
    @Update("UPDATE outbox_event " +
            "SET status = CASE WHEN retry_count + 1 >= #{maxRetries} THEN 'FAILED' ELSE 'PENDING' END, " +
            "retry_count = retry_count + 1, next_attempt_at = #{now}, " +
            "claim_token = NULL, claimed_at = NULL, lease_until = NULL " +
            "WHERE status = 'CLAIMED' AND tenant_id = #{tenantId} AND lease_until <= #{now}")
    int reclaimExpiredLeases(@Param("tenantId") Long tenantId,
                             @Param("now") Date now,
                             @Param("maxRetries") int maxRetries);

    /**
     * 标记事件为已发送（id 唯一，无需租户参数）
     */
    @Update("UPDATE outbox_event SET status = 'SENT', sent_time = NOW(), " +
            "claim_token = NULL, claimed_at = NULL, lease_until = NULL WHERE id = #{id}")
    int markSent(@Param("id") String id);

    /**
     * Marks a claimed event as sent only if the caller still owns the active claim token.
     */
    @Update("UPDATE outbox_event SET status = 'SENT', sent_time = NOW(), " +
            "claim_token = NULL, claimed_at = NULL, lease_until = NULL " +
            "WHERE id = #{id} AND status = 'CLAIMED' AND claim_token = #{claimToken}")
    int markSentIfClaimed(@Param("id") String id, @Param("claimToken") String claimToken);

    /**
     * 标记事件为发送失败（id 唯一，无需租户参数）
     */
    @Update("UPDATE outbox_event SET status = 'FAILED', retry_count = retry_count + 1, " +
            "next_attempt_at = #{nextAttempt}, claim_token = NULL, claimed_at = NULL, lease_until = NULL WHERE id = #{id}")
    int markFailed(@Param("id") String id, @Param("nextAttempt") Date nextAttempt);

    /**
     * Marks a claimed event as failed only if the caller still owns the active claim token.
     */
    @Update("UPDATE outbox_event SET status = 'FAILED', retry_count = retry_count + 1, " +
            "next_attempt_at = #{nextAttempt}, claim_token = NULL, claimed_at = NULL, lease_until = NULL " +
            "WHERE id = #{id} AND status = 'CLAIMED' AND claim_token = #{claimToken}")
    int markFailedIfClaimed(@Param("id") String id,
                           @Param("claimToken") String claimToken,
                           @Param("nextAttempt") Date nextAttempt);

    /**
     * 统计指定状态的事件数量（跨租户监控）
     * 调用方应使用 @TenantScope(ignoreIsolation=true)
     */
    @Select("SELECT COUNT(*) FROM outbox_event WHERE status = #{status}")
    long countByStatus(@Param("status") String status);

    /**
     * 统计失败且超过最大重试次数的事件数量（跨租户监控）
     * 调用方应使用 @TenantScope(ignoreIsolation=true)
     */
    @Select("SELECT COUNT(*) FROM outbox_event WHERE status = 'FAILED' AND retry_count >= #{maxRetries}")
    long countExhaustedRetries(@Param("maxRetries") int maxRetries);

    /**
     * 删除已发送且超过保留期的事件（定时任务按租户调用）
     */
    @Delete("DELETE FROM outbox_event WHERE status = 'SENT' AND tenant_id = #{tenantId} AND sent_time < #{cutoffDate}")
    int cleanupSentEvents(@Param("tenantId") Long tenantId, @Param("cutoffDate") Date cutoffDate);

    /**
     * 删除永久失败的事件（定时任务按租户调用）
     */
    @Delete("DELETE FROM outbox_event WHERE status = 'FAILED' AND tenant_id = #{tenantId} " +
            "AND retry_count >= #{maxRetries} AND create_time < #{cutoffDate}")
    int cleanupFailedEvents(@Param("tenantId") Long tenantId,
                            @Param("maxRetries") int maxRetries,
                            @Param("cutoffDate") Date cutoffDate);
}
