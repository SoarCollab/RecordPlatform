package cn.flying.service.file;

import cn.flying.common.constant.FileUploadStatus;
import cn.flying.common.constant.ResultEnum;
import cn.flying.common.constant.ShareType;
import cn.flying.common.exception.GeneralException;
import cn.flying.common.tenant.TenantContext;
import cn.flying.common.util.SecurityUtils;
import cn.flying.dao.dto.File;
import cn.flying.dao.dto.FileShare;
import cn.flying.dao.dto.FileSource;
import cn.flying.dao.mapper.FileMapper;
import cn.flying.dao.mapper.FileShareMapper;
import cn.flying.dao.mapper.FileSourceMapper;
import cn.flying.dao.mapper.ProofBundleIssuanceMapper;
import cn.flying.dao.vo.file.DownloadKeyGrantVO;
import cn.flying.dao.vo.file.FileDecryptInfoVO;
import cn.flying.dao.vo.file.FileShareVO;
import cn.flying.dao.vo.file.ShareFileVO;
import cn.flying.dao.vo.file.ShareInfoVO;
import cn.flying.dao.vo.file.UpdateShareVO;
import cn.flying.platformapi.constant.Result;
import cn.flying.platformapi.request.CancelShareRequest;
import cn.flying.platformapi.request.ShareFilesRequest;
import cn.flying.platformapi.request.StoreFileRequest;
import cn.flying.platformapi.request.StoreFileResponse;
import cn.flying.platformapi.response.DirectMultipartCompletedPartVO;
import cn.flying.platformapi.response.FileDetailVO;
import cn.flying.service.ShareAuditService;
import cn.flying.service.key.FileKeyEnvelopeService;
import cn.flying.service.key.FileParamEnvelopeResult;
import cn.flying.service.saga.FileUploadCommand;
import cn.flying.service.saga.FileUploadResult;
import cn.flying.service.key.FileKeyGrantAccessKind;
import cn.flying.service.key.FileKeyGrantEnvelopeBinding;
import cn.flying.service.key.FileKeyGrantService;
import cn.flying.service.manifest.ChunkManifestService;
import cn.flying.service.manifest.backfill.ManifestGovernanceStatusService;
import cn.flying.service.remote.FileRemoteClient;
import cn.flying.service.saga.FileSagaOrchestrator;
import cn.flying.common.util.Const;
import cn.flying.common.util.IdUtils;
import org.slf4j.MDC;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.transaction.TransactionStatus;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import org.redisson.api.RedissonClient;
import org.springframework.transaction.support.TransactionTemplate;
import cn.flying.service.QuotaService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Targeted unit tests for extracted file collaborators ({@link ShareDownloadMetadataService},
 * {@link FileCommandService}, and {@link FileVersionChainService}).
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("File Collaborators Coverage Tests")
class FileCollaboratorsCoverageTest {

    @Mock
    private FileRemoteClient fileRemoteClient;
    @Mock
    private FileShareMapper fileShareMapper;
    @Mock
    private FileKeyEnvelopeService fileKeyEnvelopeService;
    @Mock
    private FileKeyGrantService fileKeyGrantService;
    @Mock
    private ChunkManifestService chunkManifestService;
    @Mock
    private ManifestGovernanceStatusService manifestGovernanceStatusService;
    @Mock
    private ShareValidationSupport shareValidation;
    @Mock
    private FileSagaOrchestrator sagaOrchestrator;
    @Mock
    private CacheManager cacheManager;
    @Mock
    private FileMapper fileMapper;
    @Mock
    private FileSourceMapper fileSourceMapper;
    @Mock
    private ShareAuditService shareAuditService;
    @Mock
    private ProofBundleIssuanceMapper proofBundleIssuanceMapper;
    @Mock
    private RedissonClient redissonClient;
    @Mock
    private QuotaService quotaService;
    @Mock
    private TransactionTemplate transactionTemplate;
    @Mock
    private FileRepositoryGateway repo;

    private FileFinalizationClaimSupport claimSupport;
    private FileVersionChainService versionChainService;
    private FileCommandService fileCommandService;
    private ShareDownloadMetadataService shareDownloadService;
    private ShareCommandService shareCommandService;

    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, File.class);
        TableInfoHelper.initTableInfo(assistant, FileShare.class);
        TableInfoHelper.initTableInfo(assistant, FileSource.class);
    }

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        versionChainService = new FileVersionChainService(
                redissonClient, quotaService, transactionTemplate, proofBundleIssuanceMapper);
        claimSupport = new FileFinalizationClaimSupport(
                transactionTemplate, fileKeyEnvelopeService, versionChainService);
        fileCommandService = new FileCommandService(
                fileRemoteClient, sagaOrchestrator, cacheManager, claimSupport, versionChainService);
        shareDownloadService = new ShareDownloadMetadataService(
                fileRemoteClient, fileShareMapper, fileKeyEnvelopeService,
                fileKeyGrantService, chunkManifestService, manifestGovernanceStatusService, shareValidation);
        shareCommandService = new ShareCommandService(
                fileRemoteClient, fileShareMapper, fileSourceMapper,
                shareAuditService, fileKeyEnvelopeService, shareValidation);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Nested
    @DisplayName("ShareDownloadMetadataService")
    class ShareDownloadTests {

        @Test
        @DisplayName("getUserShares maps active, overdue, cancelled, expired, and unknown share statuses")
        void getUserSharesMapsStatuses() {
            FileShare active = new FileShare()
                    .setShareCode("C1")
                    .setShareType(ShareType.PUBLIC.getCode())
                    .setStatus(FileShare.STATUS_ACTIVE)
                    .setExpireTime(new Date(System.currentTimeMillis() + 60_000))
                    .setFileHashes("[\"h1\"]")
                    .setAccessCount(3);
            FileShare overdue = new FileShare()
                    .setShareCode("C2")
                    .setShareType(ShareType.PRIVATE.getCode())
                    .setStatus(FileShare.STATUS_ACTIVE)
                    .setExpireTime(new Date(System.currentTimeMillis() - 60_000))
                    .setFileHashes("[]");
            FileShare cancelled = new FileShare()
                    .setShareCode("C3")
                    .setShareType(ShareType.PUBLIC.getCode())
                    .setStatus(FileShare.STATUS_CANCELLED)
                    .setFileHashes("[]");
            FileShare expired = new FileShare()
                    .setShareCode("C4")
                    .setShareType(ShareType.PUBLIC.getCode())
                    .setStatus(FileShare.STATUS_EXPIRED)
                    .setFileHashes("[]");
            FileShare unknown = new FileShare()
                    .setShareCode("C5")
                    .setShareType(ShareType.PUBLIC.getCode())
                    .setStatus(99)
                    .setFileHashes("[]");

            when(fileShareMapper.selectPage(any(), any())).thenAnswer(inv -> {
                Page<FileShare> p = inv.getArgument(0);
                p.setRecords(List.of(active, overdue, cancelled, expired, unknown));
                p.setTotal(5);
                return p;
            });
            when(shareValidation.parseFileHashes("[\"h1\"]")).thenReturn(List.of("h1"));
            when(shareValidation.parseFileHashes("[]")).thenReturn(List.of());
            when(repo.list(any())).thenReturn(List.of(new File().setFileHash("h1").setFileName("doc.pdf")));

            IPage<FileShareVO> result = shareDownloadService.getUserShares(10L, new Page<>(1, 10), repo);

            assertThat(result.getTotal()).isEqualTo(5);
            assertThat(result.getRecords()).hasSize(5);
            assertThat(result.getRecords().get(0).getStatusDesc()).isEqualTo("有效");
            assertThat(result.getRecords().get(0).getFileNames()).containsExactly("doc.pdf");
            verify(repo, times(1)).list(any());
            assertThat(result.getRecords().get(0).getFileNames()).containsExactly("doc.pdf");
            assertThat(result.getRecords().get(1).getStatus()).isEqualTo(FileShare.STATUS_EXPIRED);
            assertThat(result.getRecords().get(1).getStatusDesc()).isEqualTo("已过期");
            assertThat(result.getRecords().get(2).getStatusDesc()).isEqualTo("已取消");
            assertThat(result.getRecords().get(3).getStatusDesc()).isEqualTo("已过期");
            assertThat(result.getRecords().get(4).getStatusDesc()).isEqualTo("未知");
        }

        @Test
        @DisplayName("getShareInfo handles missing tenant, cancelled/expired states, private share, empty files, and active public")
        void getShareInfoBranches() {
            when(shareValidation.findShareTenantIdGlobally("NONE")).thenReturn(null);
            assertThat(shareDownloadService.getShareInfo("NONE", repo)).isNull();

            when(shareValidation.findShareTenantIdGlobally("CODE1")).thenReturn(1L);
            when(fileShareMapper.markAsExpiredIfNecessary("CODE1")).thenReturn(0, 1, 0, 0, 0, 0);
            when(fileShareMapper.selectByShareCode("CODE1")).thenReturn(null);
            assertThat(shareDownloadService.getShareInfo("CODE1", repo)).isNull();

            // markAsExpiredIfNecessary returned 1 -> forces STATUS_EXPIRED
            FileShare justExpired = new FileShare().setShareCode("CODE1").setStatus(FileShare.STATUS_ACTIVE);
            when(fileShareMapper.selectByShareCode("CODE1")).thenReturn(justExpired);
            ShareInfoVO expiredVo = shareDownloadService.getShareInfo("CODE1", repo);
            assertThat(expiredVo.getStatus()).isEqualTo(FileShare.STATUS_EXPIRED);

            FileShare cancelled = new FileShare().setShareCode("CODE1").setStatus(FileShare.STATUS_CANCELLED);
            when(fileShareMapper.selectByShareCode("CODE1")).thenReturn(cancelled);
            assertThat(shareDownloadService.getShareInfo("CODE1", repo).getStatus()).isEqualTo(FileShare.STATUS_CANCELLED);

            FileShare invalidStatus = new FileShare().setShareCode("CODE1").setStatus(99);
            when(fileShareMapper.selectByShareCode("CODE1")).thenReturn(invalidStatus);
            assertThatThrownBy(() -> shareDownloadService.getShareInfo("CODE1", repo))
                    .isInstanceOf(GeneralException.class)
                    .extracting(e -> ((GeneralException) e).getData())
                    .isEqualTo("分享状态无效");

            FileShare pastDue = new FileShare().setShareCode("CODE1")
                    .setStatus(FileShare.STATUS_ACTIVE)
                    .setExpireTime(new Date(System.currentTimeMillis() - 1000));
            when(fileShareMapper.selectByShareCode("CODE1")).thenReturn(pastDue);
            assertThat(shareDownloadService.getShareInfo("CODE1", repo).getStatus()).isEqualTo(FileShare.STATUS_EXPIRED);

            FileShare priv = new FileShare().setShareCode("CODE1")
                    .setStatus(FileShare.STATUS_ACTIVE)
                    .setShareType(ShareType.PRIVATE.getCode());
            when(fileShareMapper.selectByShareCode("CODE1")).thenReturn(priv);
            assertThatThrownBy(() -> shareDownloadService.getShareInfo("CODE1", repo))
                    .isInstanceOf(GeneralException.class)
                    .extracting(e -> ((GeneralException) e).getResultEnum())
                    .isEqualTo(ResultEnum.PERMISSION_UNAUTHORIZED);

            FileShare emptyPublic = new FileShare().setShareCode("CODE1")
                    .setStatus(FileShare.STATUS_ACTIVE)
                    .setShareType(ShareType.PUBLIC.getCode())
                    .setFileHashes("[]");
            when(fileShareMapper.selectByShareCode("CODE1")).thenReturn(emptyPublic);
            when(shareValidation.parseFileHashes("[]")).thenReturn(List.of());
            assertThat(shareDownloadService.getShareInfo("CODE1", repo).getStatus())
                    .isEqualTo(ShareInfoVO.STATUS_EMPTY_FILES);

            FileShare validPublic = new FileShare().setShareCode("CODE1")
                    .setStatus(FileShare.STATUS_ACTIVE)
                    .setShareType(ShareType.PUBLIC.getCode())
                    .setFileHashes("[\"h1\"]");
            when(fileShareMapper.selectByShareCode("CODE1")).thenReturn(validPublic);
            when(shareValidation.parseFileHashes("[\"h1\"]")).thenReturn(List.of("h1"));
            when(shareValidation.listShareFilesInShareTenant(validPublic, List.of("h1"), repo))
                    .thenReturn(List.of(new File().setFileHash("h1").setFileName("a.txt")));
            ShareInfoVO okVo = shareDownloadService.getShareInfo("CODE1", repo);
            assertThat(okVo.getFiles()).hasSize(1);
        }

        @Test
        @DisplayName("getShareFile validates active public share and handles empty hashes")
        void getShareFileBranches() {
            when(shareValidation.findShareTenantIdGlobally("MISS")).thenReturn(null);
            assertThatThrownBy(() -> shareDownloadService.getShareFile("MISS", repo))
                    .isInstanceOf(GeneralException.class)
                    .extracting(e -> ((GeneralException) e).getResultEnum())
                    .isEqualTo(ResultEnum.SHARE_NOT_FOUND);

            when(shareValidation.findShareTenantIdGlobally("PUB")).thenReturn(1L);
            FileShare pub = new FileShare().setShareCode("PUB")
                    .setStatus(FileShare.STATUS_ACTIVE)
                    .setShareType(ShareType.PUBLIC.getCode())
                    .setFileHashes("[\"h1\"]");
            when(fileShareMapper.markAsExpiredIfNecessary("PUB")).thenReturn(0);
            when(fileShareMapper.selectByShareCode("PUB")).thenReturn(pub);
            when(shareValidation.parseFileHashes("[\"h1\"]")).thenReturn(List.of());
            assertThat(shareDownloadService.getShareFile("PUB", repo)).isEmpty();

            when(shareValidation.parseFileHashes("[\"h1\"]")).thenReturn(List.of("h1"));
            when(shareValidation.listShareFilesInShareTenant(pub, List.of("h1"), repo))
                    .thenReturn(List.of(new File().setFileHash("h1").setFileName("pub.txt")));
            List<ShareFileVO> files = shareDownloadService.getShareFile("PUB", repo);
            assertThat(files).hasSize(1);
        }

        @Test
        @DisplayName("getSharedFileContent and getPublicFile handle missing details, empty content, and valid chunks")
        void shareContentTransfers() {
            FileShare share = new FileShare().setId(5L).setShareCode("S1").setTenantId(1L);
            ShareValidationSupport.ShareAccessContext ctx =
                    new ShareValidationSupport.ShareAccessContext(9L, share);
            when(shareValidation.resolveShareAccess("S1", "H1", null)).thenReturn(ctx);
            when(repo.baseMapper()).thenReturn(fileMapper);

            File ownerFile = new File().setId(10L).setUid(9L).setFileHash("H1").setFileSize(1024L);
            when(fileMapper.selectOne(any())).thenReturn(ownerFile);

            when(fileRemoteClient.getFile("9", "H1")).thenReturn(Result.success(null));
            assertThatThrownBy(() -> shareDownloadService.getSharedFileContent("S1", "H1", repo))
                    .isInstanceOf(GeneralException.class)
                    .extracting(e -> ((GeneralException) e).getData())
                    .isEqualTo("无法获取文件详情");

            when(fileRemoteClient.getFile("9", "H1"))
                    .thenReturn(Result.success(new FileDetailVO("9", "a.txt", "{}", "", "H1", "2026", 1L, 1024L, "text/plain")));
            assertThatThrownBy(() -> shareDownloadService.getSharedFileContent("S1", "H1", repo))
                    .isInstanceOf(GeneralException.class)
                    .extracting(e -> ((GeneralException) e).getData())
                    .isEqualTo("文件内容为空");

            String contentJson = "{\"path/0\":\"cipher0\"}";
            when(fileRemoteClient.getFile("9", "H1"))
                    .thenReturn(Result.success(new FileDetailVO("9", "a.txt", "{}", contentJson, "H1", "2026", 1L, 1024L, "text/plain")));
            byte[] payload = "abc".getBytes(StandardCharsets.UTF_8);
            when(fileRemoteClient.getFileListByHash(any(), any())).thenReturn(Result.success(List.of(payload)));

            List<byte[]> sharedBytes = shareDownloadService.getSharedFileContent("S1", "H1", repo);
            assertThat(sharedBytes).containsExactly(payload);
            verify(fileShareMapper).incrementAccessCount("S1");

            // Public path
            when(shareValidation.findShareTenantIdGlobally("PUB")).thenReturn(1L);
            ShareValidationSupport.ShareAccessContext pubCtx =
                    new ShareValidationSupport.ShareAccessContext(9L, share);
            when(shareValidation.resolveShareAccess("PUB", "H1", ShareType.PUBLIC)).thenReturn(pubCtx);
            List<byte[]> pubBytes = shareDownloadService.getPublicFile("PUB", "H1", repo);
            assertThat(pubBytes).containsExactly(payload);
        }

        @Test
        @DisplayName("getSharedFileDecryptInfo resolves NONE, plaintext-v0, grant-v1, and rejects invalid inputs")
        void shareDecryptInfoProtocols() {
            FileShare share = new FileShare().setId(5L).setShareCode("S1").setTenantId(1L);
            ShareValidationSupport.ShareAccessContext ctx =
                    new ShareValidationSupport.ShareAccessContext(9L, share);
            when(shareValidation.resolveShareAccess("S1", "H1", null)).thenReturn(ctx);

            when(repo.getOne(any())).thenReturn(null);
            assertThatThrownBy(() -> shareDownloadService.getSharedFileDecryptInfo(
                    2L, "S1", "H1", null, "sess", repo))
                    .isInstanceOf(GeneralException.class);

            File missingParam = new File().setId(1L).setFileName("a.txt").setFileParam("");
            when(repo.getOne(any())).thenReturn(missingParam);
            assertThatThrownBy(() -> shareDownloadService.getSharedFileDecryptInfo(
                    2L, "S1", "H1", null, "sess", repo))
                    .isInstanceOf(GeneralException.class)
                    .extracting(e -> ((GeneralException) e).getData())
                    .isEqualTo("文件元数据不完整，缺少解密信息");

            File badJson = new File().setId(1L).setFileName("a.txt").setFileParam("{not-json");
            when(repo.getOne(any())).thenReturn(badJson);
            assertThatThrownBy(() -> shareDownloadService.getSharedFileDecryptInfo(
                    2L, "S1", "H1", null, "sess", repo))
                    .isInstanceOf(GeneralException.class)
                    .extracting(e -> ((GeneralException) e).getData())
                    .isEqualTo("JSON 解析失败");

            File plainFile = new File().setId(1L).setFileName("plain.txt")
                    .setFileParam("{\"encryptionAlgorithm\":\"NONE\",\"fileSize\":12,\"chunkCount\":1,\"chunkSize\":64}");
            when(repo.getOne(any())).thenReturn(plainFile);
            FileDecryptInfoVO plainInfo = shareDownloadService.getSharedFileDecryptInfo(
                    2L, "S1", "H1", null, "sess", repo);
            assertThat(plainInfo.initialKey()).isNull();
            assertThat(plainInfo.keyGrant()).isNull();
            assertThat(plainInfo.fileName()).isEqualTo("plain.txt");

            File encFile = new File().setId(2L).setFileName("enc.bin")
                    .setFileParam("{\"fileSize\":128,\"contentType\":\"application/octet-stream\",\"chunkCount\":1,\"chunkSize\":128}");
            when(repo.getOne(any())).thenReturn(encFile);
            FileKeyGrantEnvelopeBinding binding = mock(FileKeyGrantEnvelopeBinding.class);
            when(fileKeyEnvelopeService.resolveShareGrantBinding(encFile, "H1", share))
                    .thenReturn(Optional.of(binding));

            // grant-v1
            DownloadKeyGrantVO grant = new DownloadKeyGrantVO("ref-123456789012345678901234567890123456789", "grant-v1", Instant.now().plusSeconds(60));
            when(fileKeyGrantService.issue(any())).thenReturn(grant);
            FileDecryptInfoVO grantInfo = shareDownloadService.getSharedFileDecryptInfo(
                    2L, "S1", "H1", "grant-v1", "sess-1", repo);
            assertThat(grantInfo.keyGrant()).isEqualTo(grant);
            assertThat(grantInfo.initialKey()).isNull();

            // plaintext-v0
            when(fileKeyGrantService.deliverLegacyPlaintext(encFile, binding, 2L)).thenReturn("raw-key-hex");
            FileDecryptInfoVO legacyInfo = shareDownloadService.getSharedFileDecryptInfo(
                    2L, "S1", "H1", "plaintext-v0", "sess-1", repo);
            assertThat(legacyInfo.initialKey()).isEqualTo("raw-key-hex");

            // unsupported protocol
            assertThatThrownBy(() -> shareDownloadService.getSharedFileDecryptInfo(
                    2L, "S1", "H1", "unknown-proto", "sess-1", repo))
                    .isInstanceOf(GeneralException.class)
                    .extracting(e -> ((GeneralException) e).getData())
                    .isEqualTo("KEY_DELIVERY_PROTOCOL_UNSUPPORTED");

            // missing key binding
            when(fileKeyEnvelopeService.resolveShareGrantBinding(encFile, "H1", share))
                    .thenReturn(Optional.empty());
            assertThatThrownBy(() -> shareDownloadService.getSharedFileDecryptInfo(
                    2L, "S1", "H1", null, "sess-1", repo))
                    .isInstanceOf(GeneralException.class)
                    .extracting(e -> ((GeneralException) e).getData())
                    .isEqualTo("文件解密密钥不存在");

            verify(fileKeyGrantService).issue(any());

            org.mockito.ArgumentCaptor<LambdaQueryWrapper<File>> wrapperCaptor =
                    org.mockito.ArgumentCaptor.forClass(LambdaQueryWrapper.class);
            verify(repo, atLeastOnce()).getOne(wrapperCaptor.capture());
            assertThat(wrapperCaptor.getValue().getSqlSegment()).contains("LIMIT 1");
        }
    }

    @Nested
    @DisplayName("FileCommandService")
    class FileCommandTests {

        @Test
        @DisplayName("deleteFiles separates IDs and hashes and evicts decrypt cache")
        void deleteFilesMixedIdentifiersAndCacheEviction() {
            try (MockedStatic<IdUtils> idUtils = mockStatic(IdUtils.class)) {
                idUtils.when(() -> IdUtils.fromExternalId(anyString())).thenReturn(null);
                deleteFilesMixedIdentifiersAndCacheEvictionBody();
            }
        }

        /**
         * 保留原断言体，静态 mock 关闭后执行同样的删改流程。
         */
        private void deleteFilesMixedIdentifiersAndCacheEvictionBody() {
            fileCommandService.deleteFiles(1L, List.of(), repo);
            fileCommandService.deleteFiles(1L, Arrays.asList(null, "  ", ""), repo);
            verify(repo, never()).remove(any());

            Cache cache = mock(Cache.class);
            when(cacheManager.getCache("fileDecryptInfo")).thenReturn(cache);
            File f1 = new File().setFileHash("h1");
            File nullEntry = null;
            File noHash = new File();
            when(repo.list(any())).thenReturn(Arrays.asList(f1, nullEntry, noHash));

            // 9999999999999999999999 overflows Long.parseLong -> falls back to fileHashes
            fileCommandService.deleteFiles(7L, List.of("1001", "hashA", "9999999999999999999999"), repo);

            verify(repo).remove(any());
            verify(cache).evict("7:h1");
        }

        @Test
        @DisplayName("deleteFiles resolves encrypted external IDs and rejects unmatched identifiers")
        void deleteFilesExternalIdAndUnmatchedIdentifier() {
            File matched = new File().setFileHash("hash-ext");
            when(repo.list(any())).thenReturn(List.of(matched));

            try (MockedStatic<IdUtils> idUtils = mockStatic(IdUtils.class)) {
                idUtils.when(() -> IdUtils.fromExternalId("E-external-1")).thenReturn(4242L);
                fileCommandService.deleteFiles(9L, List.of("E-external-1"), repo);
            }

            verify(repo, times(1)).remove(any());

            when(repo.list(any())).thenReturn(List.of());
            try (MockedStatic<IdUtils> idUtils = mockStatic(IdUtils.class)) {
                idUtils.when(() -> IdUtils.fromExternalId(anyString())).thenReturn(null);
                assertThatThrownBy(() -> fileCommandService.deleteFiles(9L, List.of("E-unknown"), repo))
                        .isInstanceOf(GeneralException.class)
                        .extracting(e -> ((GeneralException) e).getResultEnum())
                        .isEqualTo(ResultEnum.FILE_NOT_EXIST);
            }
        }

        @Test
        @DisplayName("getFileAddress and getFile enforce authorization, size limit, and detail presence")
        void fileAddressAndInMemoryTransfer() {
            when(repo.baseMapper()).thenReturn(fileMapper);
            try (MockedStatic<SecurityUtils> sec = mockStatic(SecurityUtils.class)) {
                sec.when(SecurityUtils::isAdmin).thenReturn(false);
                when(repo.count(any())).thenReturn(0L);
                assertThatThrownBy(() -> fileCommandService.getFileAddress(1L, "H1", repo))
                        .isInstanceOf(GeneralException.class)
                        .extracting(e -> ((GeneralException) e).getResultEnum())
                        .isEqualTo(ResultEnum.PERMISSION_UNAUTHORIZED);

                sec.when(SecurityUtils::isAdmin).thenReturn(true);
                when(fileRemoteClient.getFile("1", "H1")).thenReturn(Result.success(null));
                assertThatThrownBy(() -> fileCommandService.getFileAddress(1L, "H1", repo))
                        .isInstanceOf(GeneralException.class)
                        .extracting(e -> ((GeneralException) e).getData())
                        .isEqualTo("无法获取文件详情，文件可能不存在");

                when(fileRemoteClient.getFile("1", "H1"))
                        .thenReturn(Result.success(new FileDetailVO("1", "a.txt", "{}", "", "H1", "2026", 1L, 512L, "text/plain")));
                assertThatThrownBy(() -> fileCommandService.getFileAddress(1L, "H1", repo))
                        .isInstanceOf(GeneralException.class)
                        .extracting(e -> ((GeneralException) e).getData())
                        .isEqualTo("文件内容为空");

                String contentJson = "{\"path/0\":\"cipher0\"}";
                when(fileRemoteClient.getFile("1", "H1"))
                        .thenReturn(Result.success(new FileDetailVO("1", "a.txt", "{}", contentJson, "H1", "2026", 1L, 512L, "text/plain")));
                when(fileRemoteClient.getFileUrlListByHash(any(), any()))
                        .thenReturn(Result.success(List.of("https://s3/p0")));
                assertThat(fileCommandService.getFileAddress(1L, "H1", repo))
                        .containsExactly("https://s3/p0");

                // getFile oversized + missing
                when(fileMapper.selectOne(any())).thenReturn(null);
                assertThatThrownBy(() -> fileCommandService.getFile(1L, "H1", repo))
                        .isInstanceOf(GeneralException.class)
                        .extracting(e -> ((GeneralException) e).getResultEnum())
                        .isEqualTo(ResultEnum.PERMISSION_UNAUTHORIZED);

                File oversized = new File().setFileSize(FileCommandService.MAX_IN_MEMORY_TRANSFER_BYTES + 1);
                when(fileMapper.selectOne(any())).thenReturn(oversized);
                assertThatThrownBy(() -> fileCommandService.getFile(1L, "H1", repo))
                        .isInstanceOf(GeneralException.class);

                File okSize = new File().setFileSize(512L);
                when(fileMapper.selectOne(any())).thenReturn(okSize);
                when(fileRemoteClient.getFileListByHash(any(), any()))
                        .thenReturn(Result.success(List.of(new byte[]{1, 2})));
                assertThat(fileCommandService.getFile(1L, "H1", repo)).hasSize(1);
            }
        }

        @Test
        @DisplayName("markFileUploadFailed guards PREPARE state, claim phases, and parent restoration")
        void markFileUploadFailedBranches() {
            assertThat(fileCommandService.markFileUploadFailed(1L, null, repo)).isFalse();

            when(repo.getById(99L)).thenReturn(null);
            assertThat(fileCommandService.markFileUploadFailed(1L, 99L, repo)).isFalse();

            File alreadyFail = new File().setId(10L).setUid(1L).setStatus(FileUploadStatus.FAIL.getCode());
            when(repo.getById(10L)).thenReturn(alreadyFail);
            assertThat(fileCommandService.markFileUploadFailed(1L, 10L, repo)).isTrue();

            File success = new File().setId(11L).setUid(1L).setStatus(FileUploadStatus.SUCCESS.getCode());
            when(repo.getById(11L)).thenReturn(success);
            assertThat(fileCommandService.markFileUploadFailed(1L, 11L, repo)).isFalse();

            File badClaim = new File().setId(12L).setUid(1L).setStatus(FileUploadStatus.PREPARE.getCode())
                    .setFileParam("{broken");
            when(repo.getById(12L)).thenReturn(badClaim);
            assertThat(fileCommandService.markFileUploadFailed(1L, 12L, repo)).isFalse();

            File storagePhase = new File().setId(13L).setUid(1L).setStatus(FileUploadStatus.PREPARE.getCode())
                    .setFileParam("{\"_finalizationClaim\":{\"token\":\"tok\",\"phase\":\"STORAGE_STORED\"}}");
            when(repo.getById(13L)).thenReturn(storagePhase);
            assertThat(fileCommandService.markFileUploadFailed(1L, 13L, repo)).isFalse();

            File prepareWithParent = new File().setId(14L).setUid(1L).setTenantId(1L)
                    .setStatus(FileUploadStatus.PREPARE.getCode())
                    .setVersion(2).setVersionGroupId(100L).setParentVersionId(5L).setIsLatest(1)
                    .setFileParam("{}");
            File parentSuccess = new File().setId(5L).setUid(1L)
                    .setStatus(FileUploadStatus.SUCCESS.getCode()).setIsLatest(0);
            when(repo.baseMapper()).thenReturn(fileMapper);
            when(fileMapper.lockVersionGroupForProofLifecycle(1L, 100L)).thenReturn(5L);
            when(repo.getById(14L)).thenReturn(prepareWithParent);
            when(repo.getById(5L)).thenReturn(parentSuccess);
            when(repo.update(any(), any())).thenReturn(true);

            assertThat(fileCommandService.markFileUploadFailed(1L, 14L, repo)).isTrue();
        }

        @Test
        @DisplayName("prepareStoreFileWithStableId, storeFile, attestDirectUploadedFile, persistDirectUploadedFile, and status updates cover finalization flows")
        void storeFileAndDirectAttestationBranches() {
            // prepareStoreFileWithStableId negative & creation branches
            assertThatThrownBy(() -> fileCommandService.prepareStoreFileWithStableId(
                    1L, null, null, "a.txt", 100L, repo)).isInstanceOf(GeneralException.class);
            assertThatThrownBy(() -> fileCommandService.prepareStoreFileWithStableId(
                    1L, 10L, 11L, "a.txt", 100L, repo)).isInstanceOf(GeneralException.class);

            when(repo.getById(55L)).thenReturn(null);
            assertThatThrownBy(() -> fileCommandService.prepareStoreFileWithStableId(
                    1L, 55L, 55L, "a.txt", 100L, repo)).isInstanceOf(GeneralException.class);

            when(repo.save(any(File.class))).thenReturn(false, true);
            assertThatThrownBy(() -> fileCommandService.prepareStoreFileWithStableId(
                    1L, null, 55L, "a.txt", 100L, repo)).isInstanceOf(GeneralException.class);
            File created = fileCommandService.prepareStoreFileWithStableId(
                    1L, null, 55L, "a.txt", 100L, repo);
            assertThat(created.getId()).isEqualTo(55L);

            // Empty arguments & status updates
            assertThatThrownBy(() -> fileCommandService.storeFile(
                    1L, null, "a.txt", List.of(), List.of(), "{}", "tok", repo))
                    .isInstanceOf(GeneralException.class);
            assertThatThrownBy(() -> fileCommandService.attestDirectUploadedFile(
                    1L, 55L, "a.txt", List.of(), "{}", "tok", repo))
                    .isInstanceOf(GeneralException.class);
            assertThatThrownBy(() -> fileCommandService.attestDirectUploadedFile(
                    1L, null, "a.txt",
                    List.of(new DirectMultipartCompletedPartVO(0, "p", 10L, "e", "pH", "cH", "SHA-256")),
                    "{}", "tok", repo))
                    .isInstanceOf(GeneralException.class);
            assertThatThrownBy(() -> fileCommandService.persistDirectUploadedFile(
                    1L, null, "a.txt", 10L, "{}", new StoreFileResponse("tx", "fh"), "tok", repo))
                    .isInstanceOf(GeneralException.class);

            fileCommandService.changeFileStatusByHash(1L, "fh-1", 1, repo);
            fileCommandService.changeFileStatusById(1L, 55L, 1, repo);

            // Claim-based storeFile & attestDirectUploadedFile & persistDirectUploadedFile flows with mocked ClaimSupport
            FileFinalizationClaimSupport mockClaim = mock(FileFinalizationClaimSupport.class);
            FileCommandService claimedService = new FileCommandService(
                    fileRemoteClient, sagaOrchestrator, cacheManager, mockClaim, versionChainService);
            File prepRow = new File().setId(55L).setUid(1L).setTenantId(1L)
                    .setFileName("a.txt").setStatus(FileUploadStatus.PREPARE.getCode());
            File doneRow = new File().setId(55L).setUid(1L).setTenantId(1L)
                    .setFileName("a.txt").setStatus(FileUploadStatus.SUCCESS.getCode())
                    .setFileHash("fh-1").setTransactionHash("tx-1").setContentHash("sha256:" + "a".repeat(64));

            when(mockClaim.resolvePrepareFileForStore(1L, null, "a.txt", repo)).thenReturn(prepRow);
            when(mockClaim.prepareFileParamEnvelope("{}")).thenReturn(FileParamEnvelopeResult.withoutEnvelope("{}"));
            when(mockClaim.requireContentHash("{}")).thenReturn("sha256:" + "a".repeat(64));
            when(mockClaim.normalizeFinalizationOwnerToken(anyString(), anyString(), eq(55L))).thenReturn("tok");
            when(mockClaim.calculateLegacyFinalizationFingerprint(anyString(), any(), any())).thenReturn("fp");

            FileFinalizationClaimSupport.FinalizationClaim attesting =
                    new FileFinalizationClaimSupport.FinalizationClaim(1, "tok", "LEGACY", "fp",
                            FileFinalizationClaimSupport.FINALIZATION_PHASE_CHAIN_ATTESTING, "", "");
            FileFinalizationClaimSupport.FinalizationClaim attested =
                    new FileFinalizationClaimSupport.FinalizationClaim(1, "tok", "LEGACY", "fp",
                            FileFinalizationClaimSupport.FINALIZATION_PHASE_CHAIN_ATTESTED, "tx-1", "fh-1");
            when(mockClaim.claimFinalization(any(), any(), any(), any(), any(), any(), any()))
                    .thenReturn(new FileFinalizationClaimSupport.FinalizationClaimSnapshot("{}", attesting))
                    .thenReturn(new FileFinalizationClaimSupport.FinalizationClaimSnapshot("{}", attested));
            when(mockClaim.unresolvedFinalizationException(55L))
                    .thenReturn(new GeneralException(ResultEnum.FILE_RECORD_ERROR, "unresolved"));

            assertThatThrownBy(() -> claimedService.storeFile(
                    1L, null, "a.txt", List.of(new java.io.File("c0")), List.of("h0"), "{}", "tok", repo))
                    .isInstanceOf(GeneralException.class);
            when(mockClaim.persistFinalizationSuccess(any(), any(), any(), any(), any(), any(), any(), any(), any()))
                    .thenReturn(doneRow);
            assertThat(claimedService.storeFile(
                    1L, null, "a.txt", List.of(new java.io.File("c0")), List.of("h0"), "{}", "tok", repo).getFileHash())
                    .isEqualTo("fh-1");

            // attestDirectUploadedFile full happy path via fileRemoteClient
            FileFinalizationClaimSupport.FinalizationClaim claimed =
                    new FileFinalizationClaimSupport.FinalizationClaim(1, "tok", "DIRECT", "fp",
                            FileFinalizationClaimSupport.FINALIZATION_PHASE_CLAIMED, "", "");
            when(mockClaim.resolvePrepareFileForStore(1L, 55L, "a.txt", repo)).thenReturn(prepRow);
            when(mockClaim.calculateDirectFinalizationFingerprint(anyString(), any())).thenReturn("fp-dir");
            when(mockClaim.claimFinalization(any(), any(), any(),
                    eq(FileFinalizationClaimSupport.FINALIZATION_MODE_DIRECT), any(), any(), any()))
                    .thenReturn(new FileFinalizationClaimSupport.FinalizationClaimSnapshot("{}", claimed));
            when(mockClaim.transitionFinalizationClaim(any(), any(), any(), anyString(), anyString(), anyString(), any()))
                    .thenReturn(new FileFinalizationClaimSupport.FinalizationClaimSnapshot("{}", attested));
            when(fileRemoteClient.storeFileOnChainOnce(any(StoreFileRequest.class)))
                    .thenReturn(Result.success(new StoreFileResponse("tx-1", "fh-1")));
            when(mockClaim.isValidDirectChainResult(any())).thenReturn(true);

            StoreFileResponse dirRes = claimedService.attestDirectUploadedFile(
                    1L, 55L, "a.txt",
                    List.of(new DirectMultipartCompletedPartVO(0, "p", 10L, "e", "pH", "cH", "SHA-256")),
                    "{}", "tok", repo);
            assertThat(dirRes.fileHash()).isEqualTo("fh-1");

            // persistDirectUploadedFile PREPARE -> persistFinalizationSuccess
            when(repo.getOne(any())).thenReturn(prepRow);
            when(mockClaim.requireOwnedAttestedClaim(any(), anyString(), anyString(), any()))
                    .thenReturn(new FileFinalizationClaimSupport.FinalizationClaimSnapshot("{}", attested));
            assertThat(claimedService.persistDirectUploadedFile(
                    1L, 55L, "a.txt", 10L, "{}", new StoreFileResponse("tx-1", "fh-1"), "tok", repo).getFileHash())
                    .isEqualTo("fh-1");
        }
    }

    @Nested
    @DisplayName("FileVersionChainService")
    class VersionChainTests {

        @Test
        @DisplayName("restoreParentVersionAsLatest handles already latest, invalid parent, CAS retry failure, and success")
        void restoreParentBranches() {
            versionChainService.restoreParentVersionAsLatest(new File().setId(2L).setUid(1L), repo);

            File missingParent = new File().setId(2L).setUid(1L).setParentVersionId(99L);
            when(repo.getById(99L)).thenReturn(null);
            assertThatThrownBy(() -> versionChainService.restoreParentVersionAsLatest(missingParent, repo))
                    .isInstanceOf(GeneralException.class);

            File alreadyLatest = new File().setId(1L).setUid(1L)
                    .setStatus(FileUploadStatus.SUCCESS.getCode()).setIsLatest(1);
            when(repo.getById(1L)).thenReturn(alreadyLatest);
            versionChainService.restoreParentVersionAsLatest(
                    new File().setId(2L).setUid(1L).setParentVersionId(1L), repo);
            verify(repo, never()).update(any(), any());

            File needsRestore = new File().setId(1L).setUid(1L)
                    .setStatus(FileUploadStatus.SUCCESS.getCode()).setIsLatest(0);
            File stillNotLatest = new File().setId(1L).setUid(1L)
                    .setStatus(FileUploadStatus.SUCCESS.getCode()).setIsLatest(0);
            when(repo.getById(1L)).thenReturn(needsRestore, stillNotLatest);
            when(repo.update(any(), any())).thenReturn(false);
            assertThatThrownBy(() -> versionChainService.restoreParentVersionAsLatest(
                    new File().setId(2L).setUid(1L).setParentVersionId(1L), repo))
                    .isInstanceOf(GeneralException.class)
                    .extracting(e -> ((GeneralException) e).getData())
                    .isEqualTo("父版本 latest 恢复失败");
        }

        @Test
        @DisplayName("doCreateNewVersion clears previous latest marker and persists PREPARE child version")
        void doCreateNewVersionBranch() {
            File parent = new File().setId(1L).setUid(1L).setTenantId(1L).setVersion(2);
            when(repo.baseMapper()).thenReturn(fileMapper);
            when(fileMapper.lockVersionGroupForProofLifecycle(1L, 100L)).thenReturn(1L);
            when(repo.save(any(File.class))).thenReturn(true, false);
            try (MockedStatic<IdUtils> idMock = mockStatic(IdUtils.class)) {
                idMock.when(IdUtils::nextEntityId).thenReturn(99L, 100L);
                File child = versionChainService.doCreateNewVersion(
                        1L, parent, 100L, "v3.txt", 1024L, "text/plain", repo);
                assertThat(child.getId()).isEqualTo(99L);
                assertThat(child.getVersion()).isEqualTo(3);
                verify(fileMapper).clearLatestInChain(100L, 1L);
                verify(repo).save(child);

                assertThatThrownBy(() -> versionChainService.doCreateNewVersion(
                        1L, parent, 100L, "v4.txt", 1024L, "text/plain", repo))
                        .isInstanceOf(GeneralException.class)
                        .extracting(e -> ((GeneralException) e).getData())
                        .isEqualTo("创建新版本失败");
            }
        }
    }

    @Nested
    @DisplayName("FileFinalizationClaimSupport")
    class ClaimSupportTests {

        @Test
        @DisplayName("getFinalizationRecoveryPhase covers all claim phases and malformed/non-PREPARE states")
        void recoveryPhaseBranches() {
            assertThat(claimSupport.getFinalizationRecoveryPhase(1L, null, repo))
                    .isEqualTo(cn.flying.service.FileService.FinalizationRecoveryPhase.NONE);

            when(repo.getById(55L)).thenReturn(
                    null,
                    new File().setId(55L).setUid(2L),
                    new File().setId(55L).setUid(1L).setStatus(FileUploadStatus.SUCCESS.getCode()),
                    new File().setId(55L).setUid(1L).setStatus(FileUploadStatus.FAIL.getCode()),
                    new File().setId(55L).setUid(1L).setStatus(FileUploadStatus.PREPARE.getCode()).setFileParam("{bad"),
                    new File().setId(55L).setUid(1L).setStatus(FileUploadStatus.PREPARE.getCode()).setFileParam("{}"),
                    new File().setId(55L).setUid(1L).setStatus(FileUploadStatus.PREPARE.getCode())
                            .setFileParam("{\"_finalizationClaim\":{\"v\":99,\"ownerToken\":\"t\",\"mode\":\"LEGACY\",\"fingerprint\":\"f\",\"phase\":\"CLAIMED\",\"txHash\":\"\",\"fileHash\":\"\"}}"),
                    new File().setId(55L).setUid(1L).setStatus(FileUploadStatus.PREPARE.getCode())
                            .setFileParam("{\"_finalizationClaim\":{\"v\":1,\"ownerToken\":\"t\",\"mode\":\"LEGACY\",\"fingerprint\":\"f\",\"phase\":\"CLAIMED\",\"txHash\":\"\",\"fileHash\":\"\"}}"),
                    new File().setId(55L).setUid(1L).setStatus(FileUploadStatus.PREPARE.getCode())
                            .setFileParam("{\"_finalizationClaim\":{\"v\":1,\"ownerToken\":\"t\",\"mode\":\"LEGACY\",\"fingerprint\":\"f\",\"phase\":\"CHAIN_ATTESTING\",\"txHash\":\"\",\"fileHash\":\"\"}}"),
                    new File().setId(55L).setUid(1L).setStatus(FileUploadStatus.PREPARE.getCode())
                            .setFileParam("{\"_finalizationClaim\":{\"v\":1,\"ownerToken\":\"t\",\"mode\":\"LEGACY\",\"fingerprint\":\"f\",\"phase\":\"CHAIN_ATTESTED\",\"txHash\":\"tx1\",\"fileHash\":\"fh1\"}}")
            );
            assertThat(claimSupport.getFinalizationRecoveryPhase(1L, 55L, repo))
                    .isEqualTo(cn.flying.service.FileService.FinalizationRecoveryPhase.NONE);
            assertThat(claimSupport.getFinalizationRecoveryPhase(1L, 55L, repo))
                    .isEqualTo(cn.flying.service.FileService.FinalizationRecoveryPhase.NONE);
            assertThat(claimSupport.getFinalizationRecoveryPhase(1L, 55L, repo))
                    .isEqualTo(cn.flying.service.FileService.FinalizationRecoveryPhase.SUCCESS);
            assertThat(claimSupport.getFinalizationRecoveryPhase(1L, 55L, repo))
                    .isEqualTo(cn.flying.service.FileService.FinalizationRecoveryPhase.NONE);
            assertThat(claimSupport.getFinalizationRecoveryPhase(1L, 55L, repo))
                    .isEqualTo(cn.flying.service.FileService.FinalizationRecoveryPhase.UNKNOWN);
            assertThat(claimSupport.getFinalizationRecoveryPhase(1L, 55L, repo))
                    .isEqualTo(cn.flying.service.FileService.FinalizationRecoveryPhase.NONE);
            assertThat(claimSupport.getFinalizationRecoveryPhase(1L, 55L, repo))
                    .isEqualTo(cn.flying.service.FileService.FinalizationRecoveryPhase.UNKNOWN);
            assertThat(claimSupport.getFinalizationRecoveryPhase(1L, 55L, repo))
                    .isEqualTo(cn.flying.service.FileService.FinalizationRecoveryPhase.CLAIMED);
            assertThat(claimSupport.getFinalizationRecoveryPhase(1L, 55L, repo))
                    .isEqualTo(cn.flying.service.FileService.FinalizationRecoveryPhase.CHAIN_ATTESTING);
            assertThat(claimSupport.getFinalizationRecoveryPhase(1L, 55L, repo))
                    .isEqualTo(cn.flying.service.FileService.FinalizationRecoveryPhase.CHAIN_ATTESTED);
        }

        @Test
        @DisplayName("claimFinalization, transitionFinalizationClaim, requireOwnedAttestedClaim, and persistFinalizationSuccess enforce CAS and state machine")
        void claimTransitionAndSuccessCasFlow() {
            doAnswer(inv -> {
                @SuppressWarnings("unchecked")
                java.util.function.Consumer<TransactionStatus> action = inv.getArgument(0);
                action.accept(null);
                return null;
            }).when(transactionTemplate).executeWithoutResult(any());

            String cleanParam = "{\"fileSize\":100}";
            File prep = new File().setId(55L).setUid(1L).setTenantId(1L)
                    .setFileName("a.txt").setStatus(FileUploadStatus.PREPARE.getCode()).setFileParam(cleanParam);
            when(repo.update(any(), any())).thenReturn(true);

            FileFinalizationClaimSupport.FinalizationClaimSnapshot claimed = claimSupport.claimFinalization(
                    prep, 1L, "tok1", FileFinalizationClaimSupport.FINALIZATION_MODE_DIRECT, "fp1", cleanParam, repo);
            assertThat(claimed.claim().phase()).isEqualTo(FileFinalizationClaimSupport.FINALIZATION_PHASE_CLAIMED);

            // Idempotent reuse of same owned claim
            FileFinalizationClaimSupport.FinalizationClaimSnapshot reused = claimSupport.claimFinalization(
                    prep, 1L, "tok1", FileFinalizationClaimSupport.FINALIZATION_MODE_DIRECT, "fp1", cleanParam, repo);
            assertThat(reused.claim().phase()).isEqualTo(FileFinalizationClaimSupport.FINALIZATION_PHASE_CLAIMED);

            // Transition CLAIMED -> CHAIN_ATTESTING -> CHAIN_ATTESTED
            FileFinalizationClaimSupport.FinalizationClaimSnapshot attesting = claimSupport.transitionFinalizationClaim(
                    prep, 1L, claimed, FileFinalizationClaimSupport.FINALIZATION_PHASE_CHAIN_ATTESTING, "", "", repo);
            assertThatThrownBy(() -> claimSupport.requireOwnedAttestedClaim(
                    prep, "tok1", FileFinalizationClaimSupport.FINALIZATION_MODE_DIRECT, new StoreFileResponse("tx1", "fh1")))
                    .isInstanceOf(GeneralException.class);

            FileFinalizationClaimSupport.FinalizationClaimSnapshot attested = claimSupport.transitionFinalizationClaim(
                    prep, 1L, attesting, FileFinalizationClaimSupport.FINALIZATION_PHASE_CHAIN_ATTESTED, "tx1", "fh1", repo);
            assertThat(claimSupport.requireOwnedAttestedClaim(
                    prep, "tok1", FileFinalizationClaimSupport.FINALIZATION_MODE_DIRECT, new StoreFileResponse("tx1", "fh1"))
                    .claim().txHash()).isEqualTo("tx1");

            // Invalid persistFinalizationSuccess (wrong param & valid persist)
            assertThatThrownBy(() -> claimSupport.persistFinalizationSuccess(
                    prep, 1L, 100L, "{\"fileSize\":999}", "sha256:" + "a".repeat(64),
                    new StoreFileResponse("tx1", "fh1"), FileParamEnvelopeResult.withoutEnvelope(cleanParam), attested, repo))
                    .isInstanceOf(GeneralException.class);

            File done = claimSupport.persistFinalizationSuccess(
                    prep, 1L, 100L, cleanParam, "sha256:" + "a".repeat(64),
                    new StoreFileResponse("tx1", "fh1"), FileParamEnvelopeResult.withoutEnvelope(cleanParam), attested, repo);
            assertThat(done.getStatus()).isEqualTo(FileUploadStatus.SUCCESS.getCode());
            assertThat(done.getFileHash()).isEqualTo("fh1");

            // CAS conflict retry check
            File freshConflict = new File().setId(56L).setUid(1L).setStatus(FileUploadStatus.PREPARE.getCode()).setFileParam(cleanParam);
            when(repo.getById(56L)).thenReturn(freshConflict, new File().setId(56L).setFileParam("different"));
            when(repo.update(any(), any())).thenReturn(false);
            assertThatThrownBy(() -> claimSupport.claimFinalization(
                    freshConflict, 1L, "tok2", FileFinalizationClaimSupport.FINALIZATION_MODE_DIRECT, "fp2", cleanParam, repo))
                    .isInstanceOf(cn.flying.common.exception.RetryableException.class);
        }
    }

    @Nested
    @DisplayName("ShareCommandService")
    class ShareCommandTests {

        @AfterEach
        void clearMdc() {
            MDC.clear();
        }

        @Test
        @DisplayName("generateSharingCode validates inputs, ownership, remote share code, collision, and saves envelopes")
        void generateSharingCodeBranches() {
            assertThatThrownBy(() -> shareCommandService.generateSharingCode(1L, List.of(), 10, 0, repo))
                    .isInstanceOf(GeneralException.class);
            assertThatThrownBy(() -> shareCommandService.generateSharingCode(1L, List.of("h1"), 0, 0, repo))
                    .isInstanceOf(GeneralException.class);
            assertThatThrownBy(() -> shareCommandService.generateSharingCode(1L, List.of("h1"), null, null, repo))
                    .isInstanceOf(GeneralException.class);

            File ownedFile = new File().setId(10L).setFileHash("h1");
            when(repo.list(any())).thenReturn(
                    List.of(),
                    List.of(ownedFile),
                    List.of(ownedFile),
                    List.of(ownedFile));
            assertThatThrownBy(() -> shareCommandService.generateSharingCode(1L, List.of("h1"), 10, 0, repo))
                    .isInstanceOf(GeneralException.class);

            when(fileRemoteClient.shareFiles(any(ShareFilesRequest.class)))
                    .thenReturn(Result.success(null))
                    .thenReturn(Result.success("SHARE-1"))
                    .thenReturn(Result.success("SHARE-2"));
            assertThatThrownBy(() -> shareCommandService.generateSharingCode(1L, List.of("h1"), 10, 0, repo))
                    .isInstanceOf(GeneralException.class);

            when(shareValidation.findShareTenantIdGlobally("SHARE-1")).thenReturn(1L);
            assertThatThrownBy(() -> shareCommandService.generateSharingCode(1L, List.of("h1"), 10, 0, repo))
                    .isInstanceOf(GeneralException.class);

            when(shareValidation.findShareTenantIdGlobally("SHARE-2")).thenReturn(null);
            assertThat(shareCommandService.generateSharingCode(1L, List.of("h1"), 10, null, repo))
                    .isEqualTo("SHARE-2");
            verify(fileShareMapper).insert(any(FileShare.class));
            verify(fileKeyEnvelopeService).saveShareEnvelopes(any(FileShare.class), any(), eq(1L), eq("SHARE_CREATE"));
        }

        @Test
        @DisplayName("saveShareFile enforces active share checks, MDC login, self-save guard, and provenance persistence")
        void saveShareFileBranches() {
            shareCommandService.saveShareFile(List.of(), "S1", "1.1.1.1", repo);

            assertThatThrownBy(() -> shareCommandService.saveShareFile(List.of("10"), " ", "1.1.1.1", repo))
                    .isInstanceOf(GeneralException.class);

            when(shareValidation.findShareTenantIdGlobally("MISS")).thenReturn(null);
            assertThatThrownBy(() -> shareCommandService.saveShareFile(List.of("10"), "MISS", "1.1.1.1", repo))
                    .isInstanceOf(GeneralException.class);

            when(shareValidation.findShareTenantIdGlobally("S1")).thenReturn(1L);
            when(fileShareMapper.markAsExpiredIfNecessary("S1")).thenReturn(0);
            when(fileShareMapper.selectByShareCode("S1"))
                    .thenReturn(null)
                    .thenReturn(new FileShare().setShareCode("S1").setStatus(FileShare.STATUS_CANCELLED))
                    .thenReturn(new FileShare().setShareCode("S1").setStatus(FileShare.STATUS_ACTIVE)
                            .setExpireTime(new Date(System.currentTimeMillis() - 60_000)))
                    .thenReturn(new FileShare().setShareCode("S1").setStatus(99))
                    .thenReturn(new FileShare().setShareCode("S1").setTenantId(1L).setUserId(1L)
                            .setStatus(FileShare.STATUS_ACTIVE).setFileHashes("[]"));

            assertThatThrownBy(() -> shareCommandService.saveShareFile(List.of("10"), "S1", "1.1.1.1", repo))
                    .isInstanceOf(GeneralException.class);
            assertThatThrownBy(() -> shareCommandService.saveShareFile(List.of("10"), "S1", "1.1.1.1", repo))
                    .isInstanceOf(GeneralException.class);
            assertThatThrownBy(() -> shareCommandService.saveShareFile(List.of("10"), "S1", "1.1.1.1", repo))
                    .isInstanceOf(GeneralException.class);
            assertThatThrownBy(() -> shareCommandService.saveShareFile(List.of("10"), "S1", "1.1.1.1", repo))
                    .isInstanceOf(GeneralException.class);

            when(shareValidation.parseFileHashes("[]")).thenReturn(List.of());
            assertThatThrownBy(() -> shareCommandService.saveShareFile(List.of("10"), "S1", "1.1.1.1", repo))
                    .isInstanceOf(GeneralException.class);

            FileShare activeShare = new FileShare()
                    .setId(7L).setTenantId(1L).setUserId(2L).setShareCode("S1")
                    .setStatus(FileShare.STATUS_ACTIVE)
                    .setExpireTime(new Date(System.currentTimeMillis() + 60_000))
                    .setFileHashes("[\"h1\"]");
            when(fileShareMapper.selectByShareCode("S1")).thenReturn(activeShare);
            when(shareValidation.parseFileHashes("[\"h1\"]")).thenReturn(List.of("h1"));

            // Missing & malformed MDC user id
            assertThatThrownBy(() -> shareCommandService.saveShareFile(List.of("10"), "S1", "1.1.1.1", repo))
                    .isInstanceOf(GeneralException.class);
            MDC.put(Const.ATTR_USER_ID, "abc");
            assertThatThrownBy(() -> shareCommandService.saveShareFile(List.of("10"), "S1", "1.1.1.1", repo))
                    .isInstanceOf(GeneralException.class);

            // Unauthorized missing requested ID & self-file rejection
            MDC.put(Const.ATTR_USER_ID, "2");
            when(repo.list(any())).thenReturn(List.of());
            assertThatThrownBy(() -> shareCommandService.saveShareFile(List.of("10"), "S1", "1.1.1.1", repo))
                    .isInstanceOf(GeneralException.class);

            File ownerFile = new File().setId(10L).setTenantId(1L).setUid(2L)
                    .setFileName("a.txt").setFileHash("h1").setStatus(1);
            when(repo.list(any())).thenReturn(List.of(ownerFile));
            assertThatThrownBy(() -> shareCommandService.saveShareFile(List.of("10"), "S1", "1.1.1.1", repo))
                    .isInstanceOf(GeneralException.class);

            // Happy path with recipient userId=3 and existing FileSource (depth = 2 + 1)
            MDC.put(Const.ATTR_USER_ID, "3");
            when(fileSourceMapper.selectByFileIds(List.of(10L), 1L))
                    .thenReturn(List.of(new FileSource().setFileId(10L).setDepth(2)));
            try (MockedStatic<IdUtils> idMock = mockStatic(IdUtils.class)) {
                idMock.when(IdUtils::nextEntityId).thenReturn(500L);
                shareCommandService.saveShareFile(List.of("10"), "S1", "1.1.1.1", repo);
            }
            verify(repo).save(any(File.class));
            verify(fileKeyEnvelopeService).saveCopiedOwnerEnvelope(
                    eq(ownerFile), any(File.class), eq(activeShare), eq(3L), eq(3L), eq("SHARE_SAVE_OWNER_ENVELOPE"));
            verify(fileSourceMapper).insert(any(FileSource.class));
            verify(shareAuditService).logShareSave(eq("S1"), eq(3L), eq("h1"), eq("a.txt"), eq("1.1.1.1"));
        }

        @Test
        @DisplayName("cancelShare & updateShare validate ownership, status transitions, and optimistic update")
        void cancelAndUpdateShareBranches() {
            when(fileShareMapper.selectByShareCode("SC")).thenReturn(
                    null,
                    new FileShare().setUserId(99L),
                    new FileShare().setUserId(1L).setStatus(FileShare.STATUS_CANCELLED),
                    new FileShare().setId(5L).setUserId(1L).setStatus(FileShare.STATUS_ACTIVE),
                    new FileShare().setId(5L).setUserId(1L).setStatus(FileShare.STATUS_ACTIVE));

            assertThatThrownBy(() -> shareCommandService.cancelShare(1L, "SC")).isInstanceOf(GeneralException.class);
            assertThatThrownBy(() -> shareCommandService.cancelShare(1L, "SC")).isInstanceOf(GeneralException.class);
            assertThatThrownBy(() -> shareCommandService.cancelShare(1L, "SC")).isInstanceOf(GeneralException.class);

            when(fileRemoteClient.cancelShare(any(CancelShareRequest.class)))
                    .thenReturn(Result.success(false))
                    .thenReturn(Result.success(true));
            assertThatThrownBy(() -> shareCommandService.cancelShare(1L, "SC")).isInstanceOf(GeneralException.class);

            shareCommandService.cancelShare(1L, "SC");
            verify(fileShareMapper).update(any(), any());
            verify(fileKeyEnvelopeService).revokeShareEnvelopes(any(FileShare.class), eq(1L), eq("USER_CANCEL_SHARE"));

            UpdateShareVO emptyUpdate = new UpdateShareVO();
            emptyUpdate.setShareCode("SC");
            assertThatThrownBy(() -> shareCommandService.updateShare(1L, emptyUpdate)).isInstanceOf(GeneralException.class);

            UpdateShareVO validUpdate = new UpdateShareVO();
            validUpdate.setShareCode("SC");
            validUpdate.setShareType(1);
            validUpdate.setExtendMinutes(30);
            when(fileShareMapper.selectByShareCode("SC")).thenReturn(
                    null,
                    new FileShare().setUserId(99L),
                    new FileShare().setUserId(1L).setStatus(FileShare.STATUS_CANCELLED),
                    new FileShare().setUserId(1L).setStatus(99),
                    new FileShare().setId(5L).setUserId(1L).setStatus(FileShare.STATUS_EXPIRED),
                    new FileShare().setId(5L).setUserId(1L).setStatus(FileShare.STATUS_ACTIVE));
            assertThatThrownBy(() -> shareCommandService.updateShare(1L, validUpdate)).isInstanceOf(GeneralException.class);
            assertThatThrownBy(() -> shareCommandService.updateShare(1L, validUpdate)).isInstanceOf(GeneralException.class);
            assertThatThrownBy(() -> shareCommandService.updateShare(1L, validUpdate)).isInstanceOf(GeneralException.class);
            assertThatThrownBy(() -> shareCommandService.updateShare(1L, validUpdate)).isInstanceOf(GeneralException.class);

            when(fileShareMapper.update(any(), any())).thenReturn(0, 1);
            assertThatThrownBy(() -> shareCommandService.updateShare(1L, validUpdate)).isInstanceOf(GeneralException.class);
            shareCommandService.updateShare(1L, validUpdate);
        }
    }
}
