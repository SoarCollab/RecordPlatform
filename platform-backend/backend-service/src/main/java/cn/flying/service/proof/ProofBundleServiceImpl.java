package cn.flying.service.proof;

import cn.flying.common.constant.ResultEnum;
import cn.flying.common.exception.GeneralException;
import cn.flying.common.tenant.TenantContext;
import cn.flying.common.util.IdUtils;
import cn.flying.common.util.JsonConverter;
import cn.flying.common.util.SecurityUtils;
import cn.flying.dao.dto.File;
import cn.flying.dao.entity.AttestationBatch;
import cn.flying.dao.entity.AttestationLeaf;
import cn.flying.dao.mapper.AttestationBatchMapper;
import cn.flying.dao.mapper.AttestationLeafMapper;
import cn.flying.dao.mapper.FileMapper;
import cn.flying.dao.vo.file.ProofBundleVO;
import cn.flying.dao.vo.file.ManifestErrorDetail;
import cn.flying.platformapi.constant.Result;
import cn.flying.platformapi.response.StorageObjectHeadVO;
import cn.flying.platformapi.response.ContractRegistryEntryResponse;
import cn.flying.service.attestation.AttestationBatchPersistenceService;
import cn.flying.service.key.CryptoSuiteMetadata;
import cn.flying.service.key.CryptoSuitePolicyService;
import cn.flying.service.manifest.ChunkManifestChunk;
import cn.flying.service.manifest.ChunkManifestService;
import cn.flying.service.manifest.ChunkManifestView;
import cn.flying.service.manifest.backfill.ManifestGovernanceStatusService;
import cn.flying.service.remote.FileRemoteClient;
import cn.flying.service.sunset.LegacyPathTelemetry;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.Resource;
import tools.jackson.core.type.TypeReference;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Builds unsigned JSON proof bundle contracts from file, storage, chain, batch, and leaf metadata.
 *
 * @deprecated Scheduled for sunset in favor of signed Ed25519 JWS ZIP proof bundles; controlled via
 *             {@code proof.legacy-bundle-v1-1.enabled}.
 */
@Deprecated(since = "Wave-E3", forRemoval = false)
@Service
@Slf4j
@RequiredArgsConstructor
public class ProofBundleServiceImpl implements ProofBundleService {

    private static final String BUNDLE_TYPE = "RECORD_PLATFORM_MERKLE_FILE_PROOF";
    private static final String BUNDLE_VERSION = "1.0";
    private static final String PLATFORM = "RecordPlatform";
    private static final String ISSUER_CONTRACT = "P1.2-proof-bundle";
    private static final String COMPLETED_STATUS = "COMPLETED";
    private static final String LEGACY_CHAIN_RECORD_EVIDENCE = "LEGACY_CHAIN_RECORD_ID";

    private final FileMapper fileMapper;
    private final AttestationLeafMapper leafMapper;
    private final AttestationBatchMapper batchMapper;
    private final FileRemoteClient fileRemoteClient;
    private final ChunkManifestService chunkManifestService;
    private final ManifestGovernanceStatusService manifestGovernanceStatusService;
    private final CryptoSuitePolicyService suitePolicy;
    private final AttestationBatchPersistenceService attestationBatchPersistenceService;

    @Value("${proof.legacy-bundle-v1-1.enabled:true}")
    private volatile boolean legacyBundleV11Enabled = true;

    private volatile Boolean legacyBundleV11Override;

    @Resource
    private ObjectProvider<Environment> environmentProvider;

    @Resource
    private ObjectProvider<MeterRegistry> meterRegistryProvider;

    private volatile MeterRegistry directMeterRegistry;

    /**
     * Enables or disables legacy unsigned proof-bundle v1.1 generation via runtime/test hooks (primarily for tests).
     */
    public void setLegacyBundleV11Enabled(boolean legacyBundleV11Enabled) {
        this.legacyBundleV11Override = legacyBundleV11Enabled;
    }

    /**
     * Clears the runtime override so the switch falls back to live {@link Environment}/{@code @Value} resolution.
     */
    public void clearLegacyBundleV11Override() {
        this.legacyBundleV11Override = null;
    }

    /**
     * Returns whether legacy unsigned proof-bundle v1.1 generation is enabled,
     * resolving live Nacos/Spring {@link Environment} updates dynamically when present.
     */
    public boolean isLegacyBundleV11Enabled() {
        Boolean override = this.legacyBundleV11Override;
        if (override != null) {
            return override;
        }
        Environment env = environmentProvider != null ? environmentProvider.getIfAvailable() : null;
        if (env != null) {
            try {
                Boolean resolved = env.getProperty("proof.legacy-bundle-v1-1.enabled", Boolean.class);
                return resolved != null ? resolved : legacyBundleV11Enabled;
            } catch (RuntimeException ex) {
                log.warn("Invalid proof.legacy-bundle-v1-1.enabled property value; falling back to {}",
                        legacyBundleV11Enabled, ex);
            }
        }
        return legacyBundleV11Enabled;
    }

    /**
     * Injects a MeterRegistry directly for unit tests without a Spring container.
     */
    public void setMeterRegistry(MeterRegistry meterRegistry) {
        this.directMeterRegistry = meterRegistry;
    }

    /**
     * Export a proof bundle for a file version selected by internal file ID.
     */
    @Override
    public ProofBundleVO exportByFileId(Long userId, Long fileId) {
        ensureLegacyBundleEnabled("exportByFileId");
        File file = loadAuthorizedFile(userId, fileId);
        AttestationLeaf leaf = findLatestLeafForFile(file);
        AttestationBatch batch = loadCompletedBatch(file.getTenantId(), leaf.getBatchId());
        return buildBundle(file, leaf, batch);
    }

    /**
     * Export a proof bundle for an attestation leaf selected by internal leaf ID.
     */
    @Override
    public ProofBundleVO exportByLeafId(Long userId, Long leafId) {
        ensureLegacyBundleEnabled("exportByLeafId");
        Long tenantId = TenantContext.requireTenantId();
        if (leafId == null) {
            throw new GeneralException(ResultEnum.PARAM_IS_INVALID, "leafId 不能为空");
        }
        AttestationLeaf leaf = leafMapper.selectOne(new LambdaQueryWrapper<AttestationLeaf>()
                .eq(AttestationLeaf::getTenantId, tenantId)
                .eq(AttestationLeaf::getId, leafId)
                .last("LIMIT 1"));
        if (leaf == null) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "证明叶子不存在");
        }
        File file = loadAuthorizedFile(userId, leaf.getFileId());
        AttestationBatch batch = loadCompletedBatch(file.getTenantId(), leaf.getBatchId());
        return buildBundle(file, leaf, batch);
    }

    /**
     * Load a file and enforce tenant, ownership, and deletion constraints.
     */
    private File loadAuthorizedFile(Long userId, Long fileId) {
        Long tenantId = TenantContext.requireTenantId();
        if (fileId == null) {
            throw new GeneralException(ResultEnum.PARAM_IS_INVALID, "fileId 不能为空");
        }

        File file = fileMapper.selectById(fileId);
        if (file == null || Integer.valueOf(1).equals(file.getDeleted())) {
            throw new GeneralException(ResultEnum.FILE_NOT_EXIST);
        }
        if (!Objects.equals(tenantId, file.getTenantId())) {
            throw new GeneralException(ResultEnum.PERMISSION_UNAUTHORIZED, "文件不属于当前租户");
        }
        if (!SecurityUtils.isAdmin() && userId != null && !Objects.equals(userId, file.getUid())) {
            throw new GeneralException(ResultEnum.PERMISSION_UNAUTHORIZED, "无权导出此文件证明包");
        }
        if (!StringUtils.hasText(file.getFileHash())) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "文件缺少哈希，无法导出证明包");
        }
        return file;
    }

    /**
     * Find the newest attestation leaf associated with the file.
     */
    private AttestationLeaf findLatestLeafForFile(File file) {
        AttestationLeaf leaf = leafMapper.selectOne(new LambdaQueryWrapper<AttestationLeaf>()
                .eq(AttestationLeaf::getTenantId, file.getTenantId())
                .eq(AttestationLeaf::getFileId, file.getId())
                .orderByDesc(AttestationLeaf::getCreateTime)
                .orderByDesc(AttestationLeaf::getId)
                .last("LIMIT 1"));
        if (leaf == null) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "文件缺少批量存证证明");
        }
        return leaf;
    }

    /**
     * Load the completed batch referenced by a leaf.
     */
    private AttestationBatch loadCompletedBatch(Long tenantId, Long batchId) {
        AttestationBatch batch = batchMapper.selectById(batchId);
        if (batch == null || Integer.valueOf(1).equals(batch.getDeleted())) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "批量存证记录不存在");
        }
        if (!Objects.equals(tenantId, batch.getTenantId())) {
            throw new GeneralException(ResultEnum.PERMISSION_UNAUTHORIZED, "批量存证记录不属于当前租户");
        }
        if (!COMPLETED_STATUS.equals(batch.getStatus())) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "批量存证尚未完成");
        }
        ContractRegistryEntryResponse registry;
        try {
            registry = attestationBatchPersistenceService.requireContractRegistry(batch);
        } catch (RuntimeException e) {
            log.warn("批量存证合约注册表快照校验失败: tenantId={}, batchId={}",
                    tenantId, batch.getId(), e);
            throw new GeneralException(
                    ResultEnum.FILE_RECORD_ERROR,
                    "批量存证缺少一致的合约注册表快照，无法导出证明包");
        }
        if (registry == null) {
            throw new GeneralException(
                    ResultEnum.FILE_RECORD_ERROR,
                    "批量存证缺少一致的合约注册表快照，无法导出证明包");
        }
        if ("REVOKED".equals(registry.status())) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "批量存证合约版本已撤销");
        }
        return batch;
    }

    /**
     * Build the immutable proof bundle from validated entities.
     */
    private ProofBundleVO buildBundle(File file, AttestationLeaf leaf, AttestationBatch batch) {
        ensureProofContractSupportsLeaf(leaf);
        String externalFileId = IdUtils.toExternalId(file.getId());
        String externalLeafId = IdUtils.toExternalId(leaf.getId());
        ManifestErrorDetail manifestStatus = manifestGovernanceStatusService.activeManifest();
        ProofBundleVO.Manifest manifest = new ProofBundleVO.Manifest(
                BUNDLE_TYPE,
                BUNDLE_VERSION,
                externalFileId,
                externalLeafId,
                batch.getBatchNo(),
                manifestStatus.manifestStatus(),
                manifestStatus.manifestClassification(),
                manifestStatus.manifestErrorCode(),
                manifestStatus.legacyDownloadAllowed()
        );

        return new ProofBundleVO(
                ProofBundleVO.CONTRACT_VERSION,
                manifest,
                buildFileEvidence(file, externalFileId),
                buildStorageEvidence(file),
                buildMerkleEvidence(leaf, batch),
                buildChainEvidence(file, batch),
                buildIssuerEvidence(batch),
                buildVerificationPolicy(),
                verificationGuide()
        );
    }

    /**
     * P1-2 完成证据字段拆分前，只允许旧链记录证据，未知类型同样失败关闭。
     */
    private void ensureProofContractSupportsLeaf(AttestationLeaf leaf) {
        if (!LEGACY_CHAIN_RECORD_EVIDENCE.equals(leaf.getEvidenceType())) {
            throw new GeneralException(
                    ResultEnum.FILE_RECORD_ERROR,
                    "当前 proof-bundle.v1 不支持该叶子证据类型，请等待签名证明包合同");
        }
    }

    /**
     * Build the public file evidence section without exposing encryption secrets.
     */
    private ProofBundleVO.FileEvidence buildFileEvidence(File file, String externalFileId) {
        return new ProofBundleVO.FileEvidence(
                externalFileId,
                file.getFileName(),
                file.getFileHash(),
                file.getTransactionHash(),
                file.getFileSize(),
                file.getContentType(),
                readChunkCount(file.getFileParam()),
                file.getVersion(),
                file.getIsLatest(),
                cloneDate(file.getCreateTime())
        );
    }

    /**
     * Build the storage metadata section from the active chunk manifest.
     */
    private ProofBundleVO.StorageEvidence buildStorageEvidence(File file) {
        ChunkManifestView manifest = chunkManifestService.findActiveManifest(null, file.getId())
                .orElseThrow(() -> new GeneralException(
                        ResultEnum.FILE_RECORD_ERROR,
                        manifestGovernanceStatusService.missingManifest(file)));
        if (manifest.chunks() == null || manifest.chunks().isEmpty()) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "文件分片 manifest 为空");
        }
        List<ProofBundleVO.StorageObjectEvidence> objects = manifest.chunks().stream()
                .map(chunk -> buildStorageObjectEvidence(file, chunk))
                .toList();
        return new ProofBundleVO.StorageEvidence(objects);
    }

    /**
     * Resolve storage object HEAD metadata for one manifest chunk.
     */
    private ProofBundleVO.StorageObjectEvidence buildStorageObjectEvidence(File file, ChunkManifestChunk chunk) {
        Result<StorageObjectHeadVO> result = fileRemoteClient.headObject(chunk.storagePath(), chunk.cipherHash());
        if (result == null || !result.isSuccess()) {
            throw new GeneralException(ResultEnum.FILE_SERVICE_ERROR, "存储元数据查询失败");
        }
        StorageObjectHeadVO head = result.getData();
        if (head == null) {
            head = StorageObjectHeadVO.missing(chunk.storagePath(), chunk.cipherHash(), file.getTenantId());
        }
        return toStorageObjectEvidence(file, chunk, head);
    }

    /**
     * Convert a storage HEAD response into public proof evidence.
     */
    private ProofBundleVO.StorageObjectEvidence toStorageObjectEvidence(
            File file,
            ChunkManifestChunk chunk,
            StorageObjectHeadVO head) {
        Boolean pathTenantMatches = Objects.equals(file.getTenantId(), head.tenantId());
        Boolean metadataTenantMatches = Objects.equals(file.getTenantId(), head.metadataTenantId());
        Boolean tenantMatches = pathTenantMatches && metadataTenantMatches;
        Boolean metadataHashMatches = StringUtils.hasText(head.metadataHash())
                && chunk.cipherHash().equalsIgnoreCase(head.metadataHash());
        return new ProofBundleVO.StorageObjectEvidence(
                chunk.index(),
                chunk.storagePath(),
                chunk.plainHash(),
                chunk.cipherHash(),
                chunk.size(),
                chunk.plainSize() == null ? chunk.size() : chunk.plainSize(),
                chunk.checksumAlgorithm(),
                head.exists(),
                head.nodeName(),
                head.contentLength(),
                head.eTag(),
                head.metadataHash(),
                metadataHashMatches,
                tenantMatches
        );
    }

    /**
     * Build the Merkle proof section from persisted P1-1 leaf metadata.
     */
    private ProofBundleVO.MerkleEvidence buildMerkleEvidence(AttestationLeaf leaf, AttestationBatch batch) {
        return new ProofBundleVO.MerkleEvidence(
                leaf.getProofAlgorithm(),
                batch.getMerkleRoot(),
                leaf.getLeafHash(),
                leaf.getLeafIndex(),
                parseProofPath(leaf.getProofPathJson())
        );
    }

    /**
     * Build chain receipt evidence from persisted file and batch receipts.
     */
    private ProofBundleVO.ChainEvidence buildChainEvidence(File file, AttestationBatch batch) {
        return new ProofBundleVO.ChainEvidence(
                batch.getChainTransactionHash(),
                batch.getChainFileHash(),
                file.getTransactionHash(),
                batch.getConfirmationSource(),
                buildContractRegistryEvidence(batch)
        );
    }

    /**
     * 把持久化注册表快照映射为无需平台会话即可检查的证明字段。
     */
    private ProofBundleVO.ContractRegistryEvidence buildContractRegistryEvidence(
            AttestationBatch batch
    ) {
        ContractRegistryEntryResponse registry =
                attestationBatchPersistenceService.requireContractRegistry(batch);
        return new ProofBundleVO.ContractRegistryEvidence(
                registry.schemaVersion(),
                registry.registryFingerprint(),
                registry.contractName(),
                registry.semanticVersion(),
                registry.chainType(),
                registry.chainId(),
                registry.groupId(),
                registry.contractAddress(),
                registry.abiFingerprintAlgorithm(),
                registry.abiSha256(),
                registry.artifactBytecodeSha256(),
                registry.onChainCodeSha256(),
                registry.deploymentTransactionHash(),
                registry.deploymentBlockNumber(),
                registry.status(),
                registry.effectiveAt(),
                registry.upgradeStrategy());
    }

    /**
     * Build issuer metadata for the unsigned v1 bundle.
     */
    private ProofBundleVO.IssuerEvidence buildIssuerEvidence(AttestationBatch batch) {
        return new ProofBundleVO.IssuerEvidence(
                PLATFORM,
                ISSUER_CONTRACT,
                batch.getStatus(),
                null,
                null
        );
    }

    /**
     * Build deterministic verifier policy text matching MerkleTreeService.
     */
    private ProofBundleVO.VerificationPolicy buildVerificationPolicy() {
        CryptoSuiteMetadata suiteMetadata = suitePolicy.currentMetadata(null);
        return new ProofBundleVO.VerificationPolicy(
                suiteMetadata.algorithmSuite(),
                suiteMetadata.signatureSuite(),
                suiteMetadata.kemSuite(),
                suiteMetadata.proofSuite(),
                suiteMetadata.keyVersion(),
                suiteMetadata.deprecatedAfterDate(),
                "SHA-256",
                "hex(sha256('leaf\\n' + fileHash.trim()))",
                "hex(sha256('node\\n' + leftHash.trim() + '\\n' + rightHash.trim()))",
                "fileHash ASC, internal fileId ASC at issuance time",
                "duplicate the last leaf hash when a tree level has an odd leaf count",
                "apply each proofPath node from leaf to root; LEFT prepends sibling, RIGHT appends sibling"
        );
    }

    /**
     * Build a stable human-readable verification guide.
     */
    private List<String> verificationGuide() {
        return List.of(
                "Split the original file by storage.objects order and plainSize, then compare every chunk SHA-256 with storage.objects[].plainHash; size remains the stored object length.",
                "Treat file.fileHash as the chain record hash and recompute merkle.leafHash from it using verificationPolicy.leafHashRule.",
                "Apply merkle.proofPath with verificationPolicy.parentHashRule until the computed value equals merkle.merkleRoot.",
                "Compare merkle.merkleRoot with the batch root recorded by chain.batchTransactionHash or chain.batchChainFileHash.",
                "Inspect storage.objects metadata for object existence and hash or tenant mismatches."
        );
    }

    /**
     * Parse persisted proof path JSON into the bundle node contract.
     */
    private List<ProofBundleVO.ProofNode> parseProofPath(String proofPathJson) {
        if (!StringUtils.hasText(proofPathJson)) {
            return List.of();
        }
        List<ProofBundleVO.ProofNode> nodes = JsonConverter.parse(
                proofPathJson,
                new TypeReference<List<ProofBundleVO.ProofNode>>() {
                }
        );
        return nodes == null ? List.of() : List.copyOf(nodes);
    }

    /**
     * Read safe chunk count metadata while omitting fileParam secrets from the bundle.
     */
    private Integer readChunkCount(String fileParam) {
        if (!StringUtils.hasText(fileParam)) {
            return null;
        }
        Map<String, Object> params;
        try {
            params = JsonConverter.parse(fileParam, new TypeReference<Map<String, Object>>() {
            });
        } catch (GeneralException ex) {
            return null;
        }
        Object chunkCount = params == null ? null : params.get("chunkCount");
        return chunkCount instanceof Number number ? number.intValue() : null;
    }

    /**
     * Enforces the legacy proof-bundle v1.1 runtime sunset switch and records metric outcomes.
     */
    private void ensureLegacyBundleEnabled(String operation) {
        if (!isLegacyBundleV11Enabled()) {
            recordLegacyBundleInvocation(operation, LegacyPathTelemetry.OUTCOME_DISABLED);
            throw new GeneralException(
                    ResultEnum.FILE_ACCEPT_NOT_SUPPORT,
                    "未签名证明包 v1.1 已停用，请使用签名版 ZIP 证明包 (.zip)");
        }
        recordLegacyBundleInvocation(operation, LegacyPathTelemetry.OUTCOME_ALLOWED);
    }

    /**
     * Records invocation metrics for legacy proof-bundle v1.1 exports when a MeterRegistry is available.
     */
    private void recordLegacyBundleInvocation(String operation, String outcome) {
        LegacyPathTelemetry.record(
                directMeterRegistry,
                meterRegistryProvider,
                LegacyPathTelemetry.PATH_LEGACY_PROOF_BUNDLE_V1_1,
                operation,
                outcome);
    }

    /**
     * Clone a Date so callers cannot mutate entity state through the bundle.
     */
    private Date cloneDate(Date date) {
        return date == null ? null : new Date(date.getTime());
    }
}
