package cn.flying.service.upload;

import cn.flying.common.constant.FileUploadStatus;
import cn.flying.common.constant.ResultEnum;
import cn.flying.common.exception.GeneralException;
import cn.flying.common.exception.RetryableException;
import cn.flying.common.tenant.TenantContext;
import cn.flying.common.util.CommonUtils;
import cn.flying.dao.vo.file.DirectUploadCompletePartRequest;
import cn.flying.dao.vo.file.DirectUploadCompleteRequest;
import cn.flying.dao.vo.file.FileUploadState;
import cn.flying.service.FileService;
import cn.flying.service.assistant.FileUploadRedisStateManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Handles scheduled expiration scanning, session cleanup under finalization locks,
 * and durable database/checkpoint recovery for stalled upload sessions.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class UploadCleanupRecoveryService {

    private final FileUploadRedisStateManager redisStateManager;
    private final FileService fileService;
    private final UploadSessionSupport support;
    private final DirectUploadFinalizationService directUploadFinalizationService;

    private record ScheduledCleanupCandidate(String clientId, long cutoffMillis, boolean paused) {
    }

    /**
     * Scans active upload sessions and cleans up or recovers expired entries.
     */
    public void cleanupExpiredUploadSessions() {
        long now = System.currentTimeMillis();
        long timeoutMillis = 12 * 60 * 60 * 1000L;
        long pausedTimeoutMillis = 24 * 60 * 60 * 1000L;

        log.info("-------------开始执行定时清理任务，查找超过 {} 小时未活动的上传会话----------------",
                TimeUnit.MILLISECONDS.toHours(timeoutMillis));

        Set<String> activeSessionIds = redisStateManager.getAllActiveSessionIds();
        List<ScheduledCleanupCandidate> expiredSessions = new ArrayList<>();
        List<ScheduledCleanupCandidate> pausedExpiredSessions = new ArrayList<>();

        for (String clientId : activeSessionIds) {
            FileUploadState state = redisStateManager.getState(clientId);
            if (state != null) {
                boolean isPaused = redisStateManager.isSessionPaused(clientId);
                long effectiveLastActivityTime = isPaused
                        ? redisStateManager.getPauseAwareLastActivityTime(state)
                        : state.getLastActivityTime();
                long inactiveDuration = now - effectiveLastActivityTime;
                long currentTimeoutMillis = isPaused ? pausedTimeoutMillis : timeoutMillis;

                if (inactiveDuration >= currentTimeoutMillis) {
                    if (isPaused) {
                        pausedExpiredSessions.add(new ScheduledCleanupCandidate(
                                clientId, now - pausedTimeoutMillis, true));
                        log.warn("发现过期暂停会话: 客户端ID={}, 文件名={}, 上次活动时间={}, 暂停时长={}小时",
                                clientId, state.getFileName(),
                                Instant.ofEpochMilli(effectiveLastActivityTime),
                                TimeUnit.MILLISECONDS.toHours(inactiveDuration));
                    } else {
                        expiredSessions.add(new ScheduledCleanupCandidate(
                                clientId, now - timeoutMillis, false));
                        log.warn("发现过期活跃会话: 客户端ID={}, 文件名={}, 上次活动时间={}, 未活动时长={}小时",
                                clientId, state.getFileName(),
                                Instant.ofEpochMilli(effectiveLastActivityTime),
                                TimeUnit.MILLISECONDS.toHours(inactiveDuration));
                    }
                }
            } else {
                expiredSessions.add(new ScheduledCleanupCandidate(
                        clientId, now - timeoutMillis, false));
                log.warn("发现状态丢失的会话ID: {}", clientId);
            }
        }

        int cleanedCount = 0;
        for (ScheduledCleanupCandidate candidate : expiredSessions) {
            try {
                if (cleanupUploadSessionInternal("", candidate.clientId(), candidate)) {
                    cleanedCount++;
                }
            } catch (RuntimeException e) {
                log.error("清理过期活跃上传会话异常，跳过并继续后续会话: clientId={}", candidate.clientId(), e);
            }
        }
        for (ScheduledCleanupCandidate candidate : pausedExpiredSessions) {
            try {
                if (cleanupUploadSessionInternal("", candidate.clientId(), candidate)) {
                    cleanedCount++;
                }
            } catch (RuntimeException e) {
                log.error("清理过期暂停上传会话异常，跳过并继续后续会话: clientId={}", candidate.clientId(), e);
            }
        }

        if (cleanedCount > 0) {
            log.info("定时清理完成，共清理 {} 个过期上传会话（活跃: {}, 暂停: {}）。",
                    cleanedCount, expiredSessions.size(), pausedExpiredSessions.size());
        } else {
            log.info("定时清理完成，未发现需要清理的过期上传会话。");
        }
    }

    /**
     * Cleans up an explicit upload session under its finalizer lock.
     */
    public boolean cleanupUploadSessionInternal(String suid, String clientId) {
        return cleanupUploadSessionInternal(suid, clientId, null);
    }

    private boolean cleanupUploadSessionInternal(
            String suid,
            String clientId,
            ScheduledCleanupCandidate scheduledCandidate
    ) {
        FileUploadState expectedState = redisStateManager.getState(clientId);
        if (expectedState == null) {
            redisStateManager.clearSessionIndexes(clientId);
            log.warn("清理会话 {} 时主状态已不存在，仅收敛孤儿调度索引并保留辅助证据自然过期。", clientId);
            return false;
        }

        RLock finalizationLock;
        try {
            finalizationLock = support.acquireUploadFinalizationLock(clientId);
        } catch (RetryableException e) {
            log.info("上传会话 {} 正在最终化，跳过本轮清理。", clientId);
            return false;
        }
        try {
            return redisStateManager.executeWithSessionStateLock(clientId, latestState -> {
                if (!support.hasSameUploadPlan(expectedState, latestState, clientId)) {
                    log.warn("上传会话 {} 清理时上传计划发生变化，保留最新状态。", clientId);
                    return false;
                }
                if (!support.hasCurrentRecoverySchema(latestState)) {
                    support.retainFinalizationForManualReconciliation(
                            latestState,
                            "上传会话恢复协议版本缺失或不受支持");
                    return false;
                }
                if (!isScheduledCleanupStillEligible(latestState, scheduledCandidate)) {
                    log.info("上传会话 {} 在获得清理锁前已恢复活动或暂停分类变化，跳过清理。", clientId);
                    return false;
                }
                if (support.isUploadSessionCompleted(latestState)) {
                    support.convergeCompletedSessionState(latestState);
                    return false;
                }
                if (support.isManualReconciliationState(latestState)) {
                    redisStateManager.clearSessionIndexes(clientId);
                    return false;
                }

                log.info("--------------------开始清理会话 {} 的相关文件-----------------", clientId);
                int retryCount = latestState.getCleanupRetryCount() == null
                        ? 0
                        : latestState.getCleanupRetryCount();
                if (latestState.isDirectUpload()) {
                    return cleanupDirectUploadSessionWithFinalizationLock(
                            clientId, latestState, retryCount);
                }
                return cleanupLegacyUploadSessionWithFinalizationLock(
                        suid, clientId, latestState, retryCount);
            });
        } catch (IllegalStateException missingOrInvalidState) {
            support.clearCleanupIndexesOnlyWhenMainStateMissing(clientId);
            log.warn("上传会话 {} 清理时状态已消失或不再可安全清理。", clientId, missingOrInvalidState);
            return false;
        } finally {
            support.releaseUploadFinalizationLock(finalizationLock, clientId);
        }
    }

    /**
     * Reconciles any durable PREPARE/SUCCESS database target prior to destroying upload session state.
     */
    public UploadSessionSupport.CleanupDatabaseDecision reconcileStableTargetBeforeCleanup(FileUploadState state) {
        if (!support.hasCurrentRecoverySchema(state)) {
            support.retainFinalizationForManualReconciliation(
                    state,
                    "上传会话恢复协议版本缺失或不受支持");
            return UploadSessionSupport.CleanupDatabaseDecision.RETAIN;
        }
        if (state.isPrepareStored()
                && (state.getPreparedFileId() == null || state.getPreparedFileId() <= 0)) {
            support.retainFinalizationForManualReconciliation(
                    state,
                    "旧上传会话已记录 PREPARE 但缺少稳定 preparedFileId");
            return UploadSessionSupport.CleanupDatabaseDecision.RETAIN;
        }

        Long stableTargetId = state.getPreparedFileId() != null
                ? state.getPreparedFileId()
                : state.getTargetFileId();
        if (stableTargetId == null) {
            return UploadSessionSupport.CleanupDatabaseDecision.ALLOW_DELETE;
        }
        Long userId = state.getUserId();
        Long tenantId = state.getTenantId();
        if (stableTargetId <= 0 || userId == null || userId <= 0 || tenantId == null || tenantId < 0) {
            support.retainFinalizationForManualReconciliation(state, "稳定 DB 目标身份无效");
            return UploadSessionSupport.CleanupDatabaseDecision.RETAIN;
        }

        return TenantContext.callWithTenantIsolation(
                tenantId,
                () -> reconcileStableTargetBeforeCleanup(state, userId, stableTargetId));
    }

    private boolean isScheduledCleanupStillEligible(
            FileUploadState state,
            ScheduledCleanupCandidate candidate
    ) {
        if (candidate == null) {
            return true;
        }
        boolean paused = redisStateManager.isSessionPaused(state.getClientId());
        long effectiveLastActivityTime = paused
                ? redisStateManager.getPauseAwareLastActivityTime(state)
                : state.getLastActivityTime();
        return paused == candidate.paused()
                && effectiveLastActivityTime <= candidate.cutoffMillis();
    }

    private boolean cleanupLegacyUploadSessionWithFinalizationLock(
            String suid,
            String clientId,
            FileUploadState state,
            int retryCount
    ) {
        if (retryCount >= UploadSessionSupport.MAX_CLEANUP_RETRIES) {
            support.retainCleanupForManualReconciliation(state, "普通上传清理已达到重试上限");
            return false;
        }

        UploadSessionSupport.CleanupDatabaseDecision databaseDecision =
                reconcileStableTargetBeforeCleanup(state);
        if (databaseDecision == UploadSessionSupport.CleanupDatabaseDecision.RECOVERED
                || databaseDecision == UploadSessionSupport.CleanupDatabaseDecision.RETAIN) {
            return false;
        }

        String persistedSuid = state.getSuid();
        String actualSuid = CommonUtils.isNotEmpty(persistedSuid) ? persistedSuid : suid;
        try {
            if (state.getUploadTempPath() != null && state.getProcessedTempPath() != null) {
                Path uploadDir = support.requireContainedUploadDirectory(state.getUploadTempPath());
                Path processedDir = support.requireContainedProcessedDirectory(state.getProcessedTempPath());
                support.cleanupDirectory(uploadDir);
                support.cleanupDirectory(processedDir);
            } else {
                if (CommonUtils.isEmpty(actualSuid)) {
                    throw new IOException("会话缺少可验证的临时目录路径和 SUID");
                }
                support.cleanupDirectory(support.getUploadSessionDir(actualSuid, clientId));
                support.cleanupDirectory(support.getProcessedSessionDir(actualSuid, clientId));
            }
        } catch (IOException | RuntimeException cleanupError) {
            support.recordCleanupFailure(state, retryCount, cleanupError);
            return false;
        }

        redisStateManager.removeSession(clientId, actualSuid == null ? "" : actualSuid);
        log.info("普通上传会话 {} 文件与 Redis 状态清理完成。", clientId);
        return true;
    }

    private boolean cleanupDirectUploadSessionWithFinalizationLock(
            String clientId,
            FileUploadState state,
            int retryCount
    ) {
        if (state.isPrepareStored()
                && (state.getPreparedFileId() == null || state.getPreparedFileId() <= 0)) {
            support.retainFinalizationForManualReconciliation(
                    state,
                    "旧直传会话已记录 PREPARE 但缺少稳定 preparedFileId");
            return false;
        }
        if (support.hasDirectFinalizationCheckpoint(state)) {
            return resumeExpiredDirectFinalization(clientId, state);
        }

        UploadSessionSupport.CleanupDatabaseDecision databaseDecision =
                reconcileStableTargetBeforeCleanup(state);
        if (databaseDecision == UploadSessionSupport.CleanupDatabaseDecision.RECOVERED
                || databaseDecision == UploadSessionSupport.CleanupDatabaseDecision.RETAIN) {
            return false;
        }

        try {
            support.abortDirectUploadStorage(clientId, state);
            redisStateManager.removeSession(clientId, state.getSuid());
            log.info("直传会话 {} staging 清理完成。", clientId);
            return true;
        } catch (Exception cleanupError) {
            support.recordCleanupFailure(state, retryCount, cleanupError);
            return false;
        }
    }

    private UploadSessionSupport.CleanupDatabaseDecision reconcileStableTargetBeforeCleanup(
            FileUploadState state,
            Long userId,
            Long stableTargetId
    ) {
        cn.flying.dao.dto.File persistedFile = fileService.getById(stableTargetId);
        if (persistedFile == null || !Objects.equals(persistedFile.getUid(), userId)) {
            support.retainFinalizationForManualReconciliation(state, "稳定 DB 目标不存在或不属于当前用户");
            return UploadSessionSupport.CleanupDatabaseDecision.RETAIN;
        }
        if (Objects.equals(persistedFile.getStatus(), FileUploadStatus.SUCCESS.getCode())) {
            if (!state.isDirectUpload()
                    && state.isPrepareStored()
                    && Objects.equals(state.getPreparedFileId(), stableTargetId)
                    && support.recoverLegacySuccessFinalization(userId, state.getSuid(), state)) {
                return UploadSessionSupport.CleanupDatabaseDecision.RECOVERED;
            }
            support.retainFinalizationForManualReconciliation(state, "DB SUCCESS 缺少可严格绑定的自动恢复证据");
            return UploadSessionSupport.CleanupDatabaseDecision.RETAIN;
        }
        if (!Objects.equals(persistedFile.getStatus(), FileUploadStatus.PREPARE.getCode())
                && !Objects.equals(persistedFile.getStatus(), FileUploadStatus.FAIL.getCode())) {
            support.retainFinalizationForManualReconciliation(state, "稳定 DB 目标状态不可自动清理");
            return UploadSessionSupport.CleanupDatabaseDecision.RETAIN;
        }
        if (Objects.equals(persistedFile.getStatus(), FileUploadStatus.PREPARE.getCode())) {
            FileService.FinalizationRecoveryPhase phase =
                    fileService.getFinalizationRecoveryPhase(userId, stableTargetId);
            if (phase == FileService.FinalizationRecoveryPhase.CHAIN_ATTESTING) {
                support.retainFinalizationForManualReconciliation(
                        state,
                        "DB 最终化 claim 的链结果仍不确定");
                return UploadSessionSupport.CleanupDatabaseDecision.RETAIN;
            }
            if (phase == FileService.FinalizationRecoveryPhase.CHAIN_ATTESTED) {
                if (!state.isDirectUpload()
                        && recoverLegacyAttestedFinalization(userId, state)) {
                    return UploadSessionSupport.CleanupDatabaseDecision.RECOVERED;
                }
                state.setStatus(UploadSessionSupport.UPLOAD_SESSION_STATUS_FINALIZATION_RECOVERY_PENDING);
                redisStateManager.updateState(state);
                return UploadSessionSupport.CleanupDatabaseDecision.RETAIN;
            }
        }
        if (fileService.markFileUploadFailed(userId, stableTargetId)) {
            return UploadSessionSupport.CleanupDatabaseDecision.ALLOW_DELETE;
        }

        cn.flying.dao.dto.File latestFile = fileService.getById(stableTargetId);
        if (!state.isDirectUpload()
                && latestFile != null
                && Objects.equals(latestFile.getStatus(), FileUploadStatus.SUCCESS.getCode())
                && state.isPrepareStored()
                && Objects.equals(state.getPreparedFileId(), stableTargetId)
                && support.recoverLegacySuccessFinalization(userId, state.getSuid(), state)) {
            return UploadSessionSupport.CleanupDatabaseDecision.RECOVERED;
        }
        support.retainFinalizationForManualReconciliation(state, "DB 目标未能安全进入 FAIL");
        return UploadSessionSupport.CleanupDatabaseDecision.RETAIN;
    }

    private boolean recoverLegacyAttestedFinalization(
            Long userId,
            FileUploadState state
    ) {
        if (state == null
                || !state.isPrepareStored()
                || state.getPreparedFileId() == null) {
            return false;
        }
        List<File> processedFiles = support.collectProcessedFiles(
                state.getSuid(), state.getClientId());
        List<String> cipherHashes = support.collectCipherFileHashes(state, processedFiles);
        if (processedFiles == null || cipherHashes == null) {
            state.setStatus(UploadSessionSupport.UPLOAD_SESSION_STATUS_FINALIZATION_RECOVERY_PENDING);
            redisStateManager.updateState(state);
            return false;
        }
        try {
            cn.flying.dao.dto.File recovered = fileService.storeFile(
                    userId,
                    state.getPreparedFileId(),
                    state.getFileName(),
                    processedFiles,
                    cipherHashes,
                    support.generateFileParam(state),
                    state.getClientId());
            if (recovered == null
                    || !Objects.equals(
                    recovered.getStatus(), FileUploadStatus.SUCCESS.getCode())) {
                return false;
            }
            return support.recoverLegacySuccessFinalization(userId, state.getSuid(), state);
        } catch (RuntimeException recoveryError) {
            state.setStatus(UploadSessionSupport.UPLOAD_SESSION_STATUS_FINALIZATION_RECOVERY_PENDING);
            redisStateManager.updateState(state);
            log.error("消费 legacy ATTESTED claim 到 SUCCESS 失败，将保留 active/state 重试: clientId={}",
                    state.getClientId(), recoveryError);
            return false;
        }
    }

    private boolean resumeExpiredDirectFinalization(String clientId, FileUploadState state) {
        try {
            Long userId = state.getUserId();
            Long tenantId = state.getTenantId();
            if (userId == null || userId <= 0 || tenantId == null || tenantId < 0) {
                throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "直传恢复身份无效");
            }
            DirectUploadCompleteRequest recoveryRequest = buildDirectFinalizationRecoveryRequest(state);
            TenantContext.callWithTenantIsolation(
                    tenantId,
                    () -> directUploadFinalizationService.completeDirectUploadWithFinalizationLock(
                            userId,
                            clientId,
                            recoveryRequest,
                            state));
            log.info("过期直传会话已从可信检查点恢复完成: clientId={}, stage={}",
                    clientId, state.getDirectFinalizationStage());
            return true;
        } catch (RuntimeException recoveryError) {
            FileUploadState latestFailureState = redisStateManager.getState(clientId);
            if (latestFailureState == null) {
                redisStateManager.clearSessionIndexes(clientId);
                log.error("直传恢复失败后主状态已不存在，仅退出调度索引并保留辅助证据: clientId={}",
                        clientId, recoveryError);
                return false;
            }
            if (!support.hasSameUploadPlan(state, latestFailureState, clientId)) {
                log.error("直传恢复失败后上传计划已变化，禁止用旧快照覆盖最新状态: clientId={}",
                        clientId, recoveryError);
                return false;
            }
            recordDirectFinalizationRecoveryFailure(latestFailureState, recoveryError);
            return false;
        }
    }

    private DirectUploadCompleteRequest buildDirectFinalizationRecoveryRequest(FileUploadState state) {
        List<FileUploadState.DirectUploadCompletedPartState> completedParts = state.getDirectCompletedParts();
        if (completedParts == null
                || completedParts.isEmpty()
                || completedParts.size() != state.getTotalChunks()
                || completedParts.size() > UploadSessionSupport.MAX_TOTAL_CHUNKS) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "直传恢复检查点缺少完整分片证据");
        }

        boolean[] seen = new boolean[state.getTotalChunks()];
        List<DirectUploadCompletePartRequest> recoveryParts = new ArrayList<>(completedParts.size());
        for (FileUploadState.DirectUploadCompletedPartState completedPart : completedParts) {
            if (completedPart == null
                    || completedPart.getIndex() < 0
                    || completedPart.getIndex() >= state.getTotalChunks()
                    || seen[completedPart.getIndex()]
                    || !support.isSafeDirectUploadEtag(completedPart.getETag())) {
                throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "直传恢复分片证据无效");
            }
            seen[completedPart.getIndex()] = true;
            DirectUploadCompletePartRequest recoveryPart = new DirectUploadCompletePartRequest();
            recoveryPart.setIndex(completedPart.getIndex());
            recoveryPart.setETag(completedPart.getETag());
            recoveryParts.add(recoveryPart);
        }
        recoveryParts.sort(Comparator.comparingInt(DirectUploadCompletePartRequest::getIndex));

        DirectUploadCompleteRequest recoveryRequest = new DirectUploadCompleteRequest();
        recoveryRequest.setParts(recoveryParts);
        return recoveryRequest;
    }

    private void recordDirectFinalizationRecoveryFailure(
            FileUploadState state,
            RuntimeException recoveryError
    ) {
        if (support.isUploadSessionCompleted(state)) {
            support.convergeCompletedSessionState(state);
            log.warn("直传恢复已写入完成态但收尾返回异常，保持完成态: clientId={}",
                    state.getClientId(), recoveryError);
            return;
        }
        if (support.isManualReconciliationState(state)) {
            redisStateManager.clearSessionIndexes(state.getClientId());
            log.warn("直传恢复已进入人工对账终态，禁止失败记录回写为可重试状态: clientId={}",
                    state.getClientId(), recoveryError);
            return;
        }
        if (UploadSessionSupport.DIRECT_STAGE_CHAIN_ATTESTING.equals(state.getDirectFinalizationStage())) {
            FileService.FinalizationRecoveryPhase durablePhase =
                    fileService.getFinalizationRecoveryPhase(
                            state.getUserId(), state.getPreparedFileId());
            if (durablePhase == FileService.FinalizationRecoveryPhase.NONE
                    || durablePhase == FileService.FinalizationRecoveryPhase.CLAIMED) {
                state.setDirectFinalizationStage(UploadSessionSupport.DIRECT_STAGE_PREPARE_STORED);
                state.setStatus(UploadSessionSupport.UPLOAD_SESSION_STATUS_FINALIZATION_RECOVERY_PENDING);
                redisStateManager.updateState(state);
                log.warn("直传 durable claim 尚未进入链调用，保留同会话安全重试: clientId={}, preparedFileId={}, phase={}",
                        state.getClientId(), state.getPreparedFileId(), durablePhase);
                return;
            }
            if (durablePhase == FileService.FinalizationRecoveryPhase.CHAIN_ATTESTED
                    || durablePhase == FileService.FinalizationRecoveryPhase.SUCCESS) {
                state.setStatus(UploadSessionSupport.UPLOAD_SESSION_STATUS_FINALIZATION_RECOVERY_PENDING);
                redisStateManager.updateState(state);
                return;
            }
            support.retainFinalizationForManualReconciliation(state,
                    durablePhase == FileService.FinalizationRecoveryPhase.CHAIN_ATTESTING
                            ? "链存证调用结果不确定，禁止自动重放"
                            : "直传 durable claim 无法安全分类");
            return;
        }

        int currentRetryCount = state.getCleanupRetryCount() == null
                ? 0
                : Math.max(0, state.getCleanupRetryCount());
        int nextRetryCount = Math.min(UploadSessionSupport.MAX_CLEANUP_RETRIES, currentRetryCount + 1);
        state.setCleanupRetryCount(nextRetryCount);
        if (nextRetryCount >= UploadSessionSupport.MAX_CLEANUP_RETRIES) {
            support.retainFinalizationForManualReconciliation(state, recoveryError.getMessage());
            return;
        }

        state.setStatus(UploadSessionSupport.UPLOAD_SESSION_STATUS_FINALIZATION_RECOVERY_PENDING);
        redisStateManager.updateState(state);
        log.error("直传最终化检查点恢复失败，将在后续清理周期重试: clientId={}, attempt={}/{}",
                state.getClientId(), nextRetryCount, UploadSessionSupport.MAX_CLEANUP_RETRIES, recoveryError);
    }
}
