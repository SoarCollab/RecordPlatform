package cn.flying.service.impl;

import cn.flying.common.constant.ResultEnum;
import cn.flying.common.exception.GeneralException;
import cn.flying.common.lock.DistributedLock;
import cn.flying.common.tenant.TenantContext;
import cn.flying.common.util.IdUtils;
import cn.flying.dao.entity.QuotaPolicy;
import cn.flying.dao.entity.QuotaUsageSnapshot;
import cn.flying.dao.mapper.FileMapper;
import cn.flying.dao.mapper.QuotaPolicyMapper;
import cn.flying.dao.mapper.QuotaUsageSnapshotMapper;
import cn.flying.dao.mapper.TenantMapper;
import cn.flying.dao.vo.file.QuotaStatusVO;
import cn.flying.dao.vo.file.QuotaUserUsageVO;
import cn.flying.service.QuotaService;
import cn.flying.service.monitor.QuotaMetrics;
import cn.flying.service.quota.QuotaDecision;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 配额服务实现。
 * 默认以 SHADOW 模式运行，避免在基线不稳定时误阻断上传。
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class QuotaServiceImpl implements QuotaService {

    private static final String MODE_SHADOW = "SHADOW";
    private static final String MODE_ENFORCE = "ENFORCE";
    private static final String SCOPE_USER = "USER";
    private static final String SCOPE_TENANT = "TENANT";
    private static final String ROLLOUT_STRATEGY_TENANT_WHITELIST = "TENANT_WHITELIST";
    private static final String ROLLOUT_STRATEGY_ALL = "ALL";
    private static final String DRIFT_SCOPE_TENANT = "TENANT";
    private static final String DRIFT_SCOPE_USER = "USER";
    private static final String DRIFT_REASON_STORAGE = "storage_drift";
    private static final String DRIFT_REASON_FILE_COUNT = "file_count_drift";
    private static final String ACTION_ALLOW = "ALLOW";
    private static final String ACTION_BLOCK = "BLOCK";
    private static final String ACTION_SHADOW_ALLOW = "SHADOW_ALLOW";
    private static final String ROLLOUT_REASON_OK = "ok";
    private static final String ROLLOUT_REASON_USER_STORAGE = "user_storage_exceeded";
    private static final String ROLLOUT_REASON_USER_FILE_COUNT = "user_file_count_exceeded";
    private static final String ROLLOUT_REASON_TENANT_STORAGE = "tenant_storage_exceeded";
    private static final String ROLLOUT_REASON_TENANT_FILE_COUNT = "tenant_file_count_exceeded";
    private static final String ROLLOUT_REASON_UNKNOWN = "unknown_exceeded";

    private final FileMapper fileMapper;
    private final QuotaPolicyMapper quotaPolicyMapper;
    private final QuotaUsageSnapshotMapper quotaUsageSnapshotMapper;
    private final TenantMapper tenantMapper;
    private final QuotaMetrics quotaMetrics;

    @Value("${quota.enforcement-mode:SHADOW}")
    private String enforcementMode;

    @Value("${quota.rollout.strategy:TENANT_WHITELIST}")
    private String rolloutStrategy;

    @Value("${quota.rollout.enforce-tenant-whitelist:}")
    private String enforceTenantWhitelist;

    @Value("${quota.rollout.force-shadow:false}")
    private boolean forceShadow;

    @Value("${quota.rollout.batch-id:default}")
    private String rolloutBatchId;

    @Value("${quota.alert.enabled:true}")
    private boolean alertEnabled;

    @Value("${quota.alert.storage-drift-ratio-threshold:0.01}")
    private double storageDriftRatioThreshold;

    @Value("${quota.alert.file-count-drift-threshold:1}")
    private long fileCountDriftThreshold;

    @Value("${quota.default.user.max-storage-bytes:5368709120}")
    private long defaultUserMaxStorageBytes;

    @Value("${quota.default.user.max-file-count:10000}")
    private long defaultUserMaxFileCount;

    @Value("${quota.default.tenant.max-storage-bytes:107374182400}")
    private long defaultTenantMaxStorageBytes;

    @Value("${quota.default.tenant.max-file-count:500000}")
    private long defaultTenantMaxFileCount;

    /**
     * 评估上传请求配额并刷新实时快照。
     *
     * @param tenantId 租户ID
     * @param userId 用户ID
     * @param incomingFileSizeBytes 待上传文件大小
     * @return 配额判定
     */
    @Override
    public QuotaDecision evaluateUploadQuota(Long tenantId, Long userId, long incomingFileSizeBytes) {
        return evaluateUploadQuota(tenantId, userId, incomingFileSizeBytes, true);
    }

    /**
     * 评估上传请求配额，并按需刷新实时快照。
     *
     * @param tenantId 租户ID
     * @param userId 用户ID
     * @param incomingFileSizeBytes 待上传文件大小
     * @param refreshSnapshot 是否写入实时快照
     * @return 配额判定
     */
    private QuotaDecision evaluateUploadQuota(Long tenantId, Long userId, long incomingFileSizeBytes, boolean refreshSnapshot) {
        long resolvedIncomingSize = Math.max(0L, incomingFileSizeBytes);
        long userUsedStorage = nvl(fileMapper.sumQuotaStorageByUserId(userId, tenantId));
        long userUsedFileCount = nvl(fileMapper.countQuotaByUserId(userId, tenantId));
        long tenantUsedStorage = nvl(fileMapper.sumQuotaStorageByTenantId(tenantId));
        long tenantUsedFileCount = nvl(fileMapper.countQuotaByTenantId(tenantId));

        QuotaPolicy userPolicy = resolvePolicy(tenantId, SCOPE_USER, userId);
        QuotaPolicy tenantPolicy = resolvePolicy(tenantId, SCOPE_TENANT, tenantId);

        long userMaxStorage = userPolicy != null ? userPolicy.getMaxStorageBytes() : defaultUserMaxStorageBytes;
        long userMaxFileCount = userPolicy != null ? userPolicy.getMaxFileCount() : defaultUserMaxFileCount;
        long tenantMaxStorage = tenantPolicy != null ? tenantPolicy.getMaxStorageBytes() : defaultTenantMaxStorageBytes;
        long tenantMaxFileCount = tenantPolicy != null ? tenantPolicy.getMaxFileCount() : defaultTenantMaxFileCount;

        boolean userStorageExceeded = userUsedStorage + resolvedIncomingSize > userMaxStorage;
        boolean userFileCountExceeded = userUsedFileCount + 1 > userMaxFileCount;
        boolean tenantStorageExceeded = tenantUsedStorage + resolvedIncomingSize > tenantMaxStorage;
        boolean tenantFileCountExceeded = tenantUsedFileCount + 1 > tenantMaxFileCount;
        boolean exceeded = userStorageExceeded || userFileCountExceeded || tenantStorageExceeded || tenantFileCountExceeded;

        if (refreshSnapshot) {
            upsertSnapshot(tenantId, userId, userUsedStorage, userUsedFileCount, "REALTIME");
            upsertSnapshot(tenantId, 0L, tenantUsedStorage, tenantUsedFileCount, "REALTIME");
        }

        return new QuotaDecision(
                exceeded,
                userStorageExceeded,
                userFileCountExceeded,
                tenantStorageExceeded,
                tenantFileCountExceeded,
                tenantId,
                userId,
                userUsedStorage,
                userMaxStorage,
                userUsedFileCount,
                userMaxFileCount,
                tenantUsedStorage,
                tenantMaxStorage,
                tenantUsedFileCount,
                tenantMaxFileCount,
                resolvedIncomingSize
        );
    }

    /**
     * 在上传链路中执行配额检查。
     *
     * @param tenantId 租户ID
     * @param userId 用户ID
     * @param incomingFileSizeBytes 待上传文件大小
     */
    @Override
    public void checkUploadQuota(Long tenantId, Long userId, long incomingFileSizeBytes) {
        QuotaDecision decision = evaluateUploadQuota(tenantId, userId, incomingFileSizeBytes);
        String mode = getEffectiveEnforcementMode(tenantId);
        String batchId = resolveRolloutBatchId();
        String rolloutReason = resolveRolloutReason(decision);
        quotaMetrics.recordQuotaDecision(mode, decision.exceeded());

        if (!decision.exceeded()) {
            quotaMetrics.recordRolloutDecision(batchId, mode, ACTION_ALLOW, ROLLOUT_REASON_OK);
            return;
        }

        if (MODE_ENFORCE.equals(mode)) {
            quotaMetrics.recordRolloutDecision(batchId, mode, ACTION_BLOCK, rolloutReason);
            log.warn("[quota-rollout] batchId={}, tenantId={}, userId={}, mode={}, action={}, reason={}, incomingSize={}",
                    batchId, tenantId, userId, mode, ACTION_BLOCK, rolloutReason, incomingFileSizeBytes);
            throw new GeneralException(ResultEnum.QUOTA_EXCEEDED, decision.reason());
        }

        quotaMetrics.recordRolloutDecision(batchId, mode, ACTION_SHADOW_ALLOW, rolloutReason);
        log.warn("[quota-rollout] batchId={}, tenantId={}, userId={}, mode={}, action={}, reason={}, incomingSize={}",
                batchId, tenantId, userId, mode, ACTION_SHADOW_ALLOW, rolloutReason, incomingFileSizeBytes);
        log.warn("[quota-shadow] tenantId={}, userId={}, reason={}, incomingSize={}",
                tenantId, userId, decision.reason(), incomingFileSizeBytes);
    }

    /**
     * 获取当前用户配额状态。
     *
     * @param tenantId 租户ID
     * @param userId 用户ID
     * @return 配额状态
     */
    @Override
    public QuotaStatusVO getCurrentQuotaStatus(Long tenantId, Long userId) {
        QuotaDecision decision = evaluateUploadQuota(tenantId, userId, 0L, false);
        return new QuotaStatusVO(
                tenantId,
                userId,
                getEffectiveEnforcementMode(tenantId),
                decision.userUsedStorageBytes(),
                decision.userMaxStorageBytes(),
                decision.userUsedFileCount(),
                decision.userMaxFileCount(),
                decision.tenantUsedStorageBytes(),
                decision.tenantMaxStorageBytes(),
                decision.tenantUsedFileCount(),
                decision.tenantMaxFileCount()
        );
    }

    /**
     * 按租户重算使用量快照并记录偏差日志。
     * 对账流程需要跨租户访问，必须绕过租户行级拦截。
     */
    @Override
    public void reconcileUsageSnapshots() {
        TenantContext.runWithoutIsolation(this::reconcileUsageSnapshotsInternal);
    }

    /**
     * 对账核心实现：遍历活跃租户并刷新租户/用户快照。
     */
    private void reconcileUsageSnapshotsInternal() {
        List<Long> tenantIds = tenantMapper.selectActiveTenantIds();
        if (tenantIds == null || tenantIds.isEmpty()) {
            return;
        }

        for (Long tenantId : tenantIds) {
            long tenantUsedStorage = nvl(fileMapper.sumQuotaStorageByTenantId(tenantId));
            long tenantUsedFileCount = nvl(fileMapper.countQuotaByTenantId(tenantId));
            logSnapshotDrift(tenantId, 0L, tenantUsedStorage, tenantUsedFileCount);
            upsertSnapshot(tenantId, 0L, tenantUsedStorage, tenantUsedFileCount, "RECON");

            List<QuotaUserUsageVO> usageList = fileMapper.aggregateQuotaUserUsageByTenant(tenantId);
            if (usageList == null) {
                usageList = List.of();
            }
            resetMissingUserSnapshots(tenantId, usageList, "RECON");
            for (QuotaUserUsageVO usage : usageList) {
                Long userId = usage.userId();
                long usedStorage = nvl(usage.usedStorageBytes());
                long usedCount = nvl(usage.usedFileCount());
                logSnapshotDrift(tenantId, userId, usedStorage, usedCount);
                upsertSnapshot(tenantId, userId, usedStorage, usedCount, "RECON");
            }
        }
    }

    /**
     * 清零本轮未命中的用户快照，防止用户文件清空后保留历史占用值。
     *
     * @param tenantId 租户ID
     * @param usageList 本轮对账聚合结果
     * @param source 快照来源
     */
    private void resetMissingUserSnapshots(Long tenantId, List<QuotaUserUsageVO> usageList, String source) {
        List<Long> activeUserIds = usageList.stream()
                .map(QuotaUserUsageVO::userId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        quotaUsageSnapshotMapper.resetMissingUserSnapshots(tenantId, activeUserIds, source);
    }

    /**
     * 定时触发配额对账任务。
     */
    @Scheduled(cron = "${quota.reconcile.cron:0 0/30 * * * ?}")
    @DistributedLock(key = "quota:reconcile", leaseTime = 1800)
    public void scheduleQuotaReconcile() {
        reconcileUsageSnapshots();
    }

    /**
     * 获取当前执行模式（自动归一化为 SHADOW/ENFORCE）。
     *
     * @return 归一化模式字符串
     */
    @Override
    public String getEnforcementMode() {
        String mode = enforcementMode == null ? MODE_SHADOW : enforcementMode.trim().toUpperCase();
        return MODE_ENFORCE.equals(mode) ? MODE_ENFORCE : MODE_SHADOW;
    }

    /**
     * 按租户解析当前生效的配额执行模式。
     * 优先级：force-shadow > 全局 enforcement-mode > rollout strategy。
     *
     * @param tenantId 租户ID
     * @return 生效模式（SHADOW/ENFORCE）
     */
    private String getEffectiveEnforcementMode(Long tenantId) {
        if (forceShadow) {
            return MODE_SHADOW;
        }

        if (!MODE_ENFORCE.equals(getEnforcementMode())) {
            return MODE_SHADOW;
        }

        String strategy = normalizeRolloutStrategy();
        if (ROLLOUT_STRATEGY_ALL.equals(strategy)) {
            return MODE_ENFORCE;
        }

        if (isTenantEnforceEnabled(tenantId)) {
            return MODE_ENFORCE;
        }

        return MODE_SHADOW;
    }

    /**
     * 归一化灰度策略配置，不识别的值自动降级为租户白名单模式。
     *
     * @return 归一化策略值
     */
    private String normalizeRolloutStrategy() {
        if (!StringUtils.hasText(rolloutStrategy)) {
            return ROLLOUT_STRATEGY_TENANT_WHITELIST;
        }
        String normalized = rolloutStrategy.trim().toUpperCase();
        return ROLLOUT_STRATEGY_ALL.equals(normalized) ? ROLLOUT_STRATEGY_ALL : ROLLOUT_STRATEGY_TENANT_WHITELIST;
    }

    /**
     * 判定租户是否命中 ENFORCE 灰度白名单。
     *
     * @param tenantId 租户ID
     * @return true 表示命中灰度范围
     */
    private boolean isTenantEnforceEnabled(Long tenantId) {
        Set<Long> tenantWhitelist = parseTenantWhitelist();
        if (tenantWhitelist.isEmpty()) {
            return true;
        }
        if (tenantId == null) {
            return false;
        }
        return tenantWhitelist.contains(tenantId);
    }

    /**
     * 解析租户白名单配置。
     *
     * @return 白名单租户ID集合
     */
    private Set<Long> parseTenantWhitelist() {
        if (!StringUtils.hasText(enforceTenantWhitelist)) {
            return Set.of();
        }

        Set<Long> tenantIds = new HashSet<>();
        for (String raw : StringUtils.commaDelimitedListToSet(enforceTenantWhitelist)) {
            try {
                tenantIds.add(Long.parseLong(raw.trim()));
            } catch (NumberFormatException ex) {
                log.warn("[quota-rollout] invalid tenant id in whitelist: {}", raw);
            }
        }
        return tenantIds;
    }

    /**
     * 查询策略，优先匹配精确 scopeId，其次匹配 scopeId=0 的租户默认策略。
     *
     * @param tenantId 租户ID
     * @param scopeType 作用域类型
     * @param scopeId 作用域ID
     * @return 命中策略，不存在返回 null
     */
    private QuotaPolicy resolvePolicy(Long tenantId, String scopeType, Long scopeId) {
        QuotaPolicy policy = quotaPolicyMapper.selectActivePolicy(tenantId, scopeType, scopeId);
        if (policy != null) {
            return policy;
        }
        return quotaPolicyMapper.selectActivePolicy(tenantId, scopeType, 0L);
    }

    /**
     * Upsert 快照记录。
     *
     * @param tenantId 租户ID
     * @param userId 用户ID（0 表示租户级）
     * @param usedStorageBytes 已使用存储
     * @param usedFileCount 已使用文件数
     * @param source 快照来源
     */
    private void upsertSnapshot(Long tenantId, Long userId, long usedStorageBytes, long usedFileCount, String source) {
        quotaUsageSnapshotMapper.upsertSnapshot(IdUtils.nextEntityId(), tenantId, userId, usedStorageBytes, usedFileCount, source);
    }

    /**
     * 输出快照偏差日志，便于观察对账质量。
     *
     * @param tenantId 租户ID
     * @param userId 用户ID（0 表示租户级）
     * @param actualStorage 实际存储
     * @param actualCount 实际文件数
     */
    private void logSnapshotDrift(Long tenantId, Long userId, long actualStorage, long actualCount) {
        QuotaUsageSnapshot snapshot = quotaUsageSnapshotMapper.selectByScope(tenantId, userId);
        if (snapshot == null) {
            return;
        }
        long snapshotStorage = nvl(snapshot.getUsedStorageBytes());
        long snapshotCount = nvl(snapshot.getUsedFileCount());
        long storageDiff = Math.abs(snapshotStorage - actualStorage);
        long countDiff = Math.abs(snapshotCount - actualCount);
        if (storageDiff > 0 || countDiff > 0) {
            log.info("[quota-reconcile] drift detected: tenantId={}, userId={}, storageDiff={}, countDiff={}",
                    tenantId, userId, storageDiff, countDiff);
        }

        if (!isDriftAlertTriggered(storageDiff, actualStorage, countDiff)) {
            return;
        }

        String scope = userId != null && userId == 0L ? DRIFT_SCOPE_TENANT : DRIFT_SCOPE_USER;
        double storageDriftRatio = calculateStorageDriftRatio(storageDiff, actualStorage);
        if (storageDriftRatio >= storageDriftRatioThreshold) {
            quotaMetrics.recordDriftAlert(scope, DRIFT_REASON_STORAGE);
        }
        if (countDiff >= fileCountDriftThreshold) {
            quotaMetrics.recordDriftAlert(scope, DRIFT_REASON_FILE_COUNT);
        }

        log.warn("[quota-drift-alert] tenantId={}, userId={}, snapshotStorage={}, actualStorage={}, storageDiff={}, "
                        + "storageDriftRatio={}, snapshotCount={}, actualCount={}, countDiff={}, ratioThreshold={}, "
                        + "countThreshold={}",
                tenantId,
                userId,
                snapshotStorage,
                actualStorage,
                storageDiff,
                storageDriftRatio,
                snapshotCount,
                actualCount,
                countDiff,
                storageDriftRatioThreshold,
                fileCountDriftThreshold
        );
    }

    /**
     * 判断当前偏差是否触发告警条件。
     *
     * @param storageDiff 存储偏差值
     * @param actualStorage 实际存储值
     * @param countDiff 文件数偏差值
     * @return true 表示达到告警阈值
     */
    private boolean isDriftAlertTriggered(long storageDiff, long actualStorage, long countDiff) {
        if (!alertEnabled) {
            return false;
        }
        double storageDriftRatio = calculateStorageDriftRatio(storageDiff, actualStorage);
        return storageDriftRatio >= storageDriftRatioThreshold || countDiff >= fileCountDriftThreshold;
    }

    /**
     * 计算存储偏差比例。
     *
     * @param storageDiff 存储偏差值
     * @param actualStorage 实际存储值
     * @return 偏差比例
     */
    private double calculateStorageDriftRatio(long storageDiff, long actualStorage) {
        double denominator = Math.max(1D, actualStorage);
        return storageDiff / denominator;
    }

    /**
     * 获取当前灰度批次ID，空白值自动回退为 default。
     *
     * @return 灰度批次ID
     */
    private String resolveRolloutBatchId() {
        if (!StringUtils.hasText(rolloutBatchId)) {
            return "default";
        }
        return rolloutBatchId.trim();
    }

    /**
     * 归一化配额超限原因，控制指标标签基数。
     *
     * @param decision 配额判定结果
     * @return 归一化原因标签
     */
    private String resolveRolloutReason(QuotaDecision decision) {
        if (!decision.exceeded()) {
            return ROLLOUT_REASON_OK;
        }
        if (decision.userStorageExceeded()) {
            return ROLLOUT_REASON_USER_STORAGE;
        }
        if (decision.userFileCountExceeded()) {
            return ROLLOUT_REASON_USER_FILE_COUNT;
        }
        if (decision.tenantStorageExceeded()) {
            return ROLLOUT_REASON_TENANT_STORAGE;
        }
        if (decision.tenantFileCountExceeded()) {
            return ROLLOUT_REASON_TENANT_FILE_COUNT;
        }
        return ROLLOUT_REASON_UNKNOWN;
    }

    /**
     * 空值转 0，统一数值计算。
     *
     * @param value 输入值
     * @return 非空 long
     */
    private long nvl(Long value) {
        return value == null ? 0L : value;
    }
}
