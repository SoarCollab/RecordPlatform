package cn.flying.service.file;

import cn.flying.common.constant.FileUploadStatus;
import cn.flying.common.constant.ResultEnum;
import cn.flying.common.exception.GeneralException;
import cn.flying.common.exception.RetryableException;
import cn.flying.common.util.CommonUtils;
import cn.flying.common.util.JsonConverter;
import cn.flying.dao.dto.File;
import cn.flying.platformapi.request.StoreFileResponse;
import cn.flying.platformapi.response.DirectMultipartCompletedPartVO;
import cn.flying.service.FileService;
import cn.flying.service.key.FileKeyEnvelopeService;
import cn.flying.service.key.FileParamEnvelopeResult;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * Manages durable PREPARE-row finalization claims, binary {@code file_param} CAS transitions,
 * input fingerprinting, and atomic transition to SUCCESS.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FileFinalizationClaimSupport {

    public static final Pattern CONTENT_HASH_PATTERN = Pattern.compile("^sha256:[0-9a-f]{64}$");
    public static final String FINALIZATION_CLAIM_KEY = "_finalizationClaim";
    public static final int FINALIZATION_CLAIM_VERSION = 1;
    public static final String FINALIZATION_MODE_DIRECT = "DIRECT";
    public static final String FINALIZATION_MODE_LEGACY = "LEGACY";
    public static final String FINALIZATION_PHASE_CLAIMED = "CLAIMED";
    public static final String FINALIZATION_PHASE_CHAIN_ATTESTING = "CHAIN_ATTESTING";
    public static final String FINALIZATION_PHASE_CHAIN_ATTESTED = "CHAIN_ATTESTED";

    private final TransactionTemplate transactionTemplate;
    private final FileKeyEnvelopeService fileKeyEnvelopeService;
    private final FileVersionChainService fileVersionChainService;

    /**
     * Durable finalization claim stored inside {@code file_param}.
     */
    public record FinalizationClaim(
            int v,
            String ownerToken,
            String mode,
            String fingerprint,
            String phase,
            String txHash,
            String fileHash
    ) {
        /**
         * Reconstructs the chain response from an attested claim.
         */
        public StoreFileResponse toChainResult() {
            if (txHash == null || txHash.isBlank() || fileHash == null || fileHash.isBlank()) {
                throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "最终化 claim 缺少链结果");
            }
            return new StoreFileResponse(txHash, fileHash);
        }
    }

    /**
     * Snapshot pairing a serialized {@code file_param} value with its parsed claim.
     */
    public record FinalizationClaimSnapshot(
            String fileParamSnapshot,
            FinalizationClaim claim
    ) {
    }

    /**
     * Resolves the current finalization recovery phase for a prepared file ID without side effects.
     */
    public FileService.FinalizationRecoveryPhase getFinalizationRecoveryPhase(
            Long userId,
            Long preparedFileId,
            FileRepositoryGateway repo
    ) {
        if (preparedFileId == null) {
            return FileService.FinalizationRecoveryPhase.NONE;
        }
        File file = repo.getById(preparedFileId);
        if (file == null || !Objects.equals(file.getUid(), userId)) {
            return FileService.FinalizationRecoveryPhase.NONE;
        }
        if (Objects.equals(file.getStatus(), FileUploadStatus.SUCCESS.getCode())) {
            return FileService.FinalizationRecoveryPhase.SUCCESS;
        }
        if (!Objects.equals(file.getStatus(), FileUploadStatus.PREPARE.getCode())) {
            return FileService.FinalizationRecoveryPhase.NONE;
        }
        FinalizationClaim claim;
        try {
            claim = readFinalizationClaim(file.getFileParam());
        } catch (RuntimeException malformedClaim) {
            return FileService.FinalizationRecoveryPhase.UNKNOWN;
        }
        if (claim == null) {
            return FileService.FinalizationRecoveryPhase.NONE;
        }
        if (!isValidFinalizationClaim(claim)) {
            return FileService.FinalizationRecoveryPhase.UNKNOWN;
        }
        return switch (claim.phase()) {
            case FINALIZATION_PHASE_CLAIMED -> FileService.FinalizationRecoveryPhase.CLAIMED;
            case FINALIZATION_PHASE_CHAIN_ATTESTING ->
                    FileService.FinalizationRecoveryPhase.CHAIN_ATTESTING;
            case FINALIZATION_PHASE_CHAIN_ATTESTED ->
                    FileService.FinalizationRecoveryPhase.CHAIN_ATTESTED;
            default -> FileService.FinalizationRecoveryPhase.UNKNOWN;
        };
    }

    /**
     * Creates or idempotently reuses the file-level finalization claim via binary {@code file_param} CAS.
     */
    public FinalizationClaimSnapshot claimFinalization(
            File file,
            Long userId,
            String ownerToken,
            String mode,
            String fingerprint,
            String sanitizedFileParam,
            FileRepositoryGateway repo
    ) {
        FinalizationClaim currentClaim = readFinalizationClaim(file.getFileParam());
        if (currentClaim != null) {
            validateOwnedClaim(file.getId(), currentClaim, ownerToken, mode, fingerprint);
            validateClaimCleanFileParam(file.getFileParam(), sanitizedFileParam);
            return new FinalizationClaimSnapshot(file.getFileParam(), currentClaim);
        }

        FinalizationClaim claimed = new FinalizationClaim(
                FINALIZATION_CLAIM_VERSION,
                ownerToken,
                mode,
                fingerprint,
                FINALIZATION_PHASE_CLAIMED,
                "",
                "");
        String oldFileParam = file.getFileParam();
        String claimedFileParam = writeFinalizationClaim(sanitizedFileParam, claimed);
        try {
            if (!casPreparedFileParam(file, userId, oldFileParam, claimedFileParam, repo)
                    && !hasExactPreparedFileParam(
                    file.getId(), userId, claimedFileParam, repo)) {
                throw finalizationCasConflict(file.getId());
            }
        } catch (RuntimeException claimWriteError) {
            if (!hasExactPreparedFileParam(file.getId(), userId, claimedFileParam, repo)) {
                throw claimWriteError;
            }
            log.warn("CLAIMED 检查点写响应异常但精确回读确认已提交: fileId={}",
                    file.getId(), claimWriteError);
        }
        file.setFileParam(claimedFileParam);
        return new FinalizationClaimSnapshot(claimedFileParam, claimed);
    }

    /**
     * Advances an existing finalization claim phase using exact snapshot CAS.
     */
    public FinalizationClaimSnapshot transitionFinalizationClaim(
            File file,
            Long userId,
            FinalizationClaimSnapshot expected,
            String nextPhase,
            String transactionHash,
            String fileHash,
            FileRepositoryGateway repo
    ) {
        if (!isValidFinalizationClaim(expected.claim())) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "最终化 claim 状态不变量无效");
        }
        validateFinalizationTransition(expected.claim().phase(), nextPhase);
        FinalizationClaim nextClaim = new FinalizationClaim(
                expected.claim().v(),
                expected.claim().ownerToken(),
                expected.claim().mode(),
                expected.claim().fingerprint(),
                nextPhase,
                Objects.requireNonNullElse(transactionHash, ""),
                Objects.requireNonNullElse(fileHash, ""));
        String nextFileParam = writeFinalizationClaim(expected.fileParamSnapshot(), nextClaim);
        try {
            if (!casPreparedFileParam(
                    file, userId, expected.fileParamSnapshot(), nextFileParam, repo)
                    && !hasExactPreparedFileParam(file.getId(), userId, nextFileParam, repo)) {
                throw finalizationCasConflict(file.getId());
            }
        } catch (RuntimeException transitionError) {
            if (!hasExactPreparedFileParam(file.getId(), userId, nextFileParam, repo)) {
                throw transitionError;
            }
            log.warn("最终化阶段写响应异常但精确回读确认已提交: fileId={}, phase={}",
                    file.getId(), nextPhase, transitionError);
        }
        file.setFileParam(nextFileParam);
        return new FinalizationClaimSnapshot(nextFileParam, nextClaim);
    }

    /**
     * Verifies that the persisted claim belongs to {@code ownerToken} and carries the expected attested chain IDs.
     */
    public FinalizationClaimSnapshot requireOwnedAttestedClaim(
            File file,
            String ownerToken,
            String mode,
            StoreFileResponse chainResult
    ) {
        FinalizationClaim claim = readFinalizationClaim(file.getFileParam());
        if (claim == null) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "最终化 claim 不存在");
        }
        validateOwnedClaim(file.getId(), claim, ownerToken, mode, claim.fingerprint());
        if (FINALIZATION_PHASE_CHAIN_ATTESTING.equals(claim.phase())) {
            throw unresolvedFinalizationException(file.getId());
        }
        if (!FINALIZATION_PHASE_CHAIN_ATTESTED.equals(claim.phase())
                || !Objects.equals(claim.txHash(), chainResult.transactionHash())
                || !Objects.equals(claim.fileHash(), chainResult.fileHash())) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "链检查点与最终化 claim 不一致");
        }
        return new FinalizationClaimSnapshot(file.getFileParam(), claim);
    }

    /**
     * Atomically updates a claimed PREPARE row to SUCCESS, saves owner key envelope, and supersedes old proof issuances.
     */
    public File persistFinalizationSuccess(
            File existingFile,
            Long userId,
            Long fileSize,
            String sanitizedFileParam,
            String contentHash,
            StoreFileResponse chainResult,
            FileParamEnvelopeResult envelopeResult,
            FinalizationClaimSnapshot claimSnapshot,
            FileRepositoryGateway repo
    ) {
        FinalizationClaim claim = claimSnapshot.claim();
        if (!isValidFinalizationClaim(claim)
                || !FINALIZATION_PHASE_CHAIN_ATTESTED.equals(claim.phase())
                || !Objects.equals(claim.txHash(), chainResult.transactionHash())
                || !Objects.equals(claim.fileHash(), chainResult.fileHash())) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "最终化 claim 尚未完成链确认");
        }
        Map<String, Object> claimedCleanParams = parseFileParamMap(claimSnapshot.fileParamSnapshot());
        claimedCleanParams.remove(FINALIZATION_CLAIM_KEY);
        Map<String, Object> suppliedCleanParams = parseFileParamMap(sanitizedFileParam);
        if (!Objects.equals(claimedCleanParams, suppliedCleanParams)) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "文件参数与最终化 claim 不一致");
        }
        String cleanFileParam = JsonConverter.toJson(claimedCleanParams);
        if (CommonUtils.isEmpty(cleanFileParam)) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "无法清理最终化 claim");
        }

        LambdaUpdateWrapper<File> wrapper = preparedFileParamCasWrapper(
                existingFile.getId(), userId, claimSnapshot.fileParamSnapshot());
        File update = new File()
                .setUid(userId)
                .setFileName(existingFile.getFileName())
                .setFileHash(chainResult.fileHash())
                .setContentHash(contentHash)
                .setTransactionHash(chainResult.transactionHash())
                .setFileParam(cleanFileParam)
                .setStatus(FileUploadStatus.SUCCESS.getCode());

        transactionTemplate.executeWithoutResult(status -> {
            fileVersionChainService.lockProofLifecycleVersionGroupBeforeFileMutation(existingFile, repo);
            if (!repo.update(update, wrapper)) {
                throw finalizationCasConflict(existingFile.getId());
            }
            existingFile.setFileParam(cleanFileParam);
            fileKeyEnvelopeService.saveOwnerEnvelope(
                    existingFile, chainResult.fileHash(), userId, envelopeResult);
            fileVersionChainService.markOlderProofIssuancesSuperseded(existingFile, repo);
        });

        if (fileSize != null) {
            existingFile.setFileSize(fileSize);
        }
        return existingFile
                .setFileHash(chainResult.fileHash())
                .setContentHash(contentHash)
                .setTransactionHash(chainResult.transactionHash())
                .setFileParam(cleanFileParam)
                .setStatus(FileUploadStatus.SUCCESS.getCode());
    }

    /**
     * Performs binary-exact {@code file_param} CAS on a prepared file ID while holding the version-group anchor lock.
     */
    public boolean casPreparedFileParam(
            Long fileId,
            Long userId,
            String oldFileParam,
            String nextFileParam,
            FileRepositoryGateway repo
    ) {
        return casPreparedFileParam(
                repo.getById(fileId), userId, oldFileParam, nextFileParam, repo);
    }

    /**
     * Performs binary-exact {@code file_param} CAS on a loaded prepared file snapshot.
     */
    public boolean casPreparedFileParam(
            File targetFile,
            Long userId,
            String oldFileParam,
            String nextFileParam,
            FileRepositoryGateway repo
    ) {
        if (targetFile == null || !Objects.equals(targetFile.getUid(), userId)) {
            return false;
        }
        AtomicBoolean updated = new AtomicBoolean(false);
        transactionTemplate.executeWithoutResult(status -> {
            fileVersionChainService.lockProofLifecycleVersionGroupBeforeFileMutation(targetFile, repo);
            updated.set(repo.update(
                    new File().setFileParam(nextFileParam),
                    preparedFileParamCasWrapper(
                            targetFile.getId(), userId, oldFileParam)));
        });
        return updated.get();
    }

    /**
     * Builds the MyBatis update wrapper matching primary key, user, PREPARE state, and exact hex {@code file_param}.
     */
    public LambdaUpdateWrapper<File> preparedFileParamCasWrapper(
            Long fileId,
            Long userId,
            String oldFileParam
    ) {
        LambdaUpdateWrapper<File> wrapper = new LambdaUpdateWrapper<File>()
                .eq(File::getId, fileId)
                .eq(File::getUid, userId)
                .eq(File::getStatus, FileUploadStatus.PREPARE.getCode());
        if (oldFileParam == null) {
            wrapper.isNull(File::getFileParam);
        } else {
            wrapper.apply("HEX(file_param) = HEX({0})", oldFileParam);
        }
        return wrapper;
    }

    /**
     * Parses and validates a persisted finalization claim from {@code file_param}.
     */
    public FinalizationClaim readFinalizationClaim(String fileParam) {
        Map<String, Object> params = parseFileParamMap(fileParam);
        Object rawClaim = params.get(FINALIZATION_CLAIM_KEY);
        if (rawClaim == null) {
            return null;
        }
        if (!(rawClaim instanceof Map<?, ?> claimMap)) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "最终化 claim 格式无效");
        }
        Object version = claimMap.get("v");
        if (!(version instanceof Number number)) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "最终化 claim 版本无效");
        }
        int parsedVersion = number.intValue();
        if (Double.compare(number.doubleValue(), parsedVersion) != 0) {
            parsedVersion = Integer.MIN_VALUE;
        }
        return new FinalizationClaim(
                parsedVersion,
                requireClaimText(claimMap, "ownerToken"),
                requireClaimText(claimMap, "mode"),
                requireClaimText(claimMap, "fingerprint"),
                requireClaimText(claimMap, "phase"),
                requireClaimText(claimMap, "txHash"),
                requireClaimText(claimMap, "fileHash"));
    }

    /**
     * Validates structural invariants for a persisted finalization claim.
     */
    public boolean isValidFinalizationClaim(FinalizationClaim claim) {
        if (claim == null
                || claim.v() != FINALIZATION_CLAIM_VERSION
                || claim.ownerToken() == null || claim.ownerToken().isBlank()
                || claim.fingerprint() == null || claim.fingerprint().isBlank()
                || !Set.of(FINALIZATION_MODE_LEGACY, FINALIZATION_MODE_DIRECT)
                .contains(claim.mode())) {
            return false;
        }
        boolean hasTransactionHash = claim.txHash() != null && !claim.txHash().isBlank();
        boolean hasFileHash = claim.fileHash() != null && !claim.fileHash().isBlank();
        if (FINALIZATION_PHASE_CLAIMED.equals(claim.phase())
                || FINALIZATION_PHASE_CHAIN_ATTESTING.equals(claim.phase())) {
            return !hasTransactionHash && !hasFileHash;
        }
        if (FINALIZATION_PHASE_CHAIN_ATTESTED.equals(claim.phase())) {
            return hasTransactionHash && hasFileHash;
        }
        return false;
    }

    /**
     * Envelopes initial encryption keys before persisting {@code file_param}.
     */
    public FileParamEnvelopeResult prepareFileParamEnvelope(String fileParam) {
        return fileKeyEnvelopeService.prepareFileParam(fileParam);
    }

    /**
     * Extracts and validates canonical {@code sha256:<hex>} contentHash from {@code fileParam} JSON.
     */
    public String requireContentHash(String fileParam) {
        Map<?, ?> params;
        try {
            params = JsonConverter.parse(fileParam, Map.class);
        } catch (RuntimeException e) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "文件参数缺少可信内容哈希");
        }
        Object value = params == null ? null : params.get("contentHash");
        String normalized = value instanceof String text
                ? text.trim().toLowerCase(Locale.ROOT)
                : "";
        if (!CONTENT_HASH_PATTERN.matcher(normalized).matches()) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "文件参数缺少可信内容哈希");
        }
        return normalized;
    }

    /**
     * Resolves the PREPARE record targeted for upload finalization.
     */
    public File resolvePrepareFileForStore(
            Long userId,
            Long targetFileId,
            String originFileName,
            FileRepositoryGateway repo
    ) {
        LambdaQueryWrapper<File> fileQuery = new LambdaQueryWrapper<File>()
                .eq(File::getUid, userId)
                .eq(File::getStatus, FileUploadStatus.PREPARE.getCode());

        if (targetFileId != null) {
            fileQuery.eq(File::getId, targetFileId);
            if (CommonUtils.isNotEmpty(originFileName)) {
                fileQuery.eq(File::getFileName, originFileName);
            }
        } else {
            fileQuery.eq(File::getFileName, originFileName)
                    .orderByDesc(File::getCreateTime)
                    .orderByDesc(File::getId)
                    .last("LIMIT 1");
        }

        File existingFile = repo.getOne(fileQuery);
        if (existingFile == null) {
            throw new GeneralException(ResultEnum.FAIL, "File metadata not initialized for upload");
        }
        return existingFile;
    }

    /**
     * Normalizes owner token, generating a deterministic legacy fallback when callers omit it.
     */
    public String normalizeFinalizationOwnerToken(String ownerToken, String mode, Long fileId) {
        if (ownerToken != null && !ownerToken.isBlank()) {
            return ownerToken;
        }
        return mode.toLowerCase(Locale.ROOT) + "-compat:" + fileId;
    }

    /**
     * Computes deterministic SHA-256 fingerprint for legacy upload parts and parameters.
     */
    public String calculateLegacyFinalizationFingerprint(
            String sanitizedFileParam,
            List<java.io.File> fileList,
            List<String> fileHashList
    ) {
        if (fileList == null || fileHashList == null || fileList.size() != fileHashList.size()) {
            throw new GeneralException(ResultEnum.FILE_UPLOAD_ERROR, "文件分片与哈希数量不一致");
        }
        List<String> components = new ArrayList<>();
        components.add(FINALIZATION_MODE_LEGACY);
        components.add(sanitizedFileParam);
        for (int index = 0; index < fileList.size(); index++) {
            java.io.File part = fileList.get(index);
            if (part == null) {
                throw new GeneralException(ResultEnum.FILE_UPLOAD_ERROR, "文件分片不能为空");
            }
            components.add(String.valueOf(index));
            components.add(part.getName());
            components.add(String.valueOf(part.length()));
            components.add(Objects.requireNonNullElse(fileHashList.get(index), ""));
        }
        return sha256Fingerprint(components);
    }

    /**
     * Computes deterministic SHA-256 fingerprint for direct-upload storage parts and parameters.
     */
    public String calculateDirectFinalizationFingerprint(
            String sanitizedFileParam,
            List<DirectMultipartCompletedPartVO> completedParts
    ) {
        List<String> components = new ArrayList<>();
        components.add(FINALIZATION_MODE_DIRECT);
        components.add(sanitizedFileParam);
        for (DirectMultipartCompletedPartVO part : completedParts) {
            if (part == null) {
                throw new GeneralException(ResultEnum.PARAM_ERROR, "Stored part cannot be null");
            }
            components.add(String.valueOf(part.partIndex()));
            components.add(part.storagePath());
            components.add(String.valueOf(part.size()));
            components.add(part.eTag());
            components.add(part.plainHash());
            components.add(part.cipherHash());
            components.add(part.checksumAlgorithm());
        }
        return sha256Fingerprint(components);
    }

    /**
     * Returns true when a StoreFileResponse carries non-empty fileHash and transactionHash.
     */
    public boolean isValidDirectChainResult(StoreFileResponse chainResult) {
        return chainResult != null
                && CommonUtils.isNotEmpty(chainResult.fileHash())
                && CommonUtils.isNotEmpty(chainResult.transactionHash());
    }

    /**
     * Constructs the non-retryable blockchain reconciliation error when chain outcome cannot be proven.
     */
    public GeneralException unresolvedFinalizationException(Long fileId) {
        return new GeneralException(
                ResultEnum.BLOCKCHAIN_ERROR,
                "文件最终化链结果不可自动重放，请先完成链上对账: fileId=" + fileId);
    }

    private boolean hasExactPreparedFileParam(
            Long fileId,
            Long userId,
            String expectedFileParam,
            FileRepositoryGateway repo
    ) {
        File persisted = repo.getById(fileId);
        return persisted != null
                && Objects.equals(persisted.getUid(), userId)
                && Objects.equals(
                persisted.getStatus(), FileUploadStatus.PREPARE.getCode())
                && Objects.equals(persisted.getFileParam(), expectedFileParam);
    }

    private void validateClaimCleanFileParam(String claimedFileParam, String sanitizedFileParam) {
        Map<String, Object> claimedCleanParams = parseFileParamMap(claimedFileParam);
        claimedCleanParams.remove(FINALIZATION_CLAIM_KEY);
        if (!Objects.equals(claimedCleanParams, parseFileParamMap(sanitizedFileParam))) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "文件参数与最终化 claim 不一致");
        }
    }

    private void validateFinalizationTransition(String currentPhase, String nextPhase) {
        boolean valid = FINALIZATION_PHASE_CLAIMED.equals(currentPhase)
                && FINALIZATION_PHASE_CHAIN_ATTESTING.equals(nextPhase)
                || FINALIZATION_PHASE_CHAIN_ATTESTING.equals(currentPhase)
                && FINALIZATION_PHASE_CHAIN_ATTESTED.equals(nextPhase);
        if (!valid) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "最终化 claim 阶段转换非法");
        }
    }

    private void validateOwnedClaim(
            Long fileId,
            FinalizationClaim claim,
            String ownerToken,
            String mode,
            String fingerprint
    ) {
        if (!isValidFinalizationClaim(claim)) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "最终化 claim 状态不变量无效");
        }
        if (!Objects.equals(claim.ownerToken(), ownerToken)
                || !Objects.equals(claim.mode(), mode)
                || !Objects.equals(claim.fingerprint(), fingerprint)) {
            if (FINALIZATION_PHASE_CLAIMED.equals(claim.phase())) {
                throw new RetryableException(
                        ResultEnum.SERVICE_UNAVAILABLE,
                        Map.of("reason", "prepared file finalization is owned by another upload"));
            }
            throw unresolvedFinalizationException(fileId);
        }
    }

    private String writeFinalizationClaim(String fileParam, FinalizationClaim claim) {
        Map<String, Object> params = parseFileParamMap(fileParam);
        Map<String, Object> claimMap = new LinkedHashMap<>();
        claimMap.put("v", claim.v());
        claimMap.put("ownerToken", claim.ownerToken());
        claimMap.put("mode", claim.mode());
        claimMap.put("fingerprint", claim.fingerprint());
        claimMap.put("phase", claim.phase());
        claimMap.put("txHash", claim.txHash());
        claimMap.put("fileHash", claim.fileHash());
        params.put(FINALIZATION_CLAIM_KEY, claimMap);
        String serialized = JsonConverter.toJson(params);
        if (CommonUtils.isEmpty(serialized)) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "最终化 claim 序列化失败");
        }
        return serialized;
    }

    private Map<String, Object> parseFileParamMap(String fileParam) {
        if (fileParam == null || fileParam.isBlank()) {
            return new LinkedHashMap<>();
        }
        Map<?, ?> parsed = JsonConverter.parse(fileParam, Map.class);
        if (parsed == null) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "文件参数格式无效");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : parsed.entrySet()) {
            if (!(entry.getKey() instanceof String key)) {
                throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "文件参数字段无效");
            }
            result.put(key, entry.getValue());
        }
        return result;
    }

    private String requireClaimText(Map<?, ?> claimMap, String field) {
        Object value = claimMap.get(field);
        if (!(value instanceof String text)) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "最终化 claim 字段无效: " + field);
        }
        return text;
    }

    private String sha256Fingerprint(List<String> components) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String component : components) {
                byte[] value = Objects.requireNonNullElse(component, "")
                        .getBytes(StandardCharsets.UTF_8);
                digest.update(Integer.toString(value.length).getBytes(StandardCharsets.US_ASCII));
                digest.update((byte) ':');
                digest.update(value);
                digest.update((byte) ';');
            }
            return "sha256:" + java.util.HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private RetryableException finalizationCasConflict(Long fileId) {
        return new RetryableException(
                ResultEnum.SERVICE_UNAVAILABLE,
                Map.of("reason", "prepared file finalization CAS conflict", "fileId", fileId));
    }
}
