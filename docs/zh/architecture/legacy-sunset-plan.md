# Legacy 兼容路径日落计划（Legacy Sunset Plan）

本文档定义 RecordPlatform 在 **Wave E3** 中对历史兼容路径的显式弃用标记、运行时开关（Kill Switch）、可观测性埋点以及下线时间表，确保在不破坏存量数据读取和灰度回滚能力的前提下，平稳淘汰高风险兼容逻辑。

---

## 1. 日落范围与替代方案

| 兼容路径 | 代码落点（`@Deprecated(since = "Wave-E3")`） | 替代方案 | 运行时开关 / 门槛 | 观测指标标签 |
| --- | --- | --- | --- | --- |
| 后端代理分片上传 | `cn.flying.service.upload.LegacyChunkUploadService`（服务接口 `POST /api/v1/upload-sessions`、`PUT /api/v1/upload-sessions/{clientId}/chunks/{chunkNumber}`、`POST /api/v1/upload-sessions/{clientId}/complete`） | S3 预签名直传（`POST /api/v1/upload-sessions/direct` 与 `DirectUploadSessionService`） | `upload.legacy-proxy.enabled` / `UPLOAD_LEGACY_PROXY_ENABLED`（默认 `true`） | `path="legacy_chunk_proxy_upload"` |
| 非签名存证包 v1.1 | `ProofBundleService`、`ProofBundleServiceImpl`、`ProofBundleVerifier`、`ProofBundleVerifierImpl`（端点 `GET /api/v1/files/{id}/proof-bundle`） | Ed25519 Signed Proof ZIP v2（`GET /api/v1/files/{id}/proof-bundle.zip`，`DefaultProofVerifier`） | `proof.legacy-bundle-v1-1.enabled` / `PROOF_LEGACY_BUNDLE_V1_1_ENABLED`（默认 `true`） | `path="legacy_proof_bundle_v1_1"` |
| `plaintext-v0` 明文密钥下发 | `FileKeyGrantService#PROTOCOL_PLAINTEXT_V0`、`deliverLegacyPlaintext(...)` | 一次性受绑会话令牌 `grant-v1` 消费协议 | 上下文无会话绑定时按兼容开关收口 | `path="legacy_key_grant_plaintext_v0"` |
| 无 Manifest 历史下载回退 | 前端 `fetchLegacyPresignedUrls`、`executeLegacyFallbackDownload` | 基于 Canonical Manifest 的 `executeBoundedDownload`（`FRAMED_V2` / `NONE`） | 仅当后端明确返回 `legacyDownloadAllowed=true` 且用户显式调用 `confirmLegacyDownload` | 前端与下载元数据审计日志 |

---

## 2. 运行时监控与开关控制

### 2.1 Micrometer 指标埋点

所有后端兼容路径均统一通过 Micrometer Counter 上报调用频次与结果：

- **指标名称**: `record_platform_legacy_path_invocations_total`
- **维度标签**:
  - `path`: 区分兼容路径（`legacy_chunk_proxy_upload`、`legacy_proof_bundle_v1_1`、`legacy_key_grant_plaintext_v0`）
  - `operation`: 具体操作方法（如 `startUpload`、`uploadChunk`、`completeUpload`、`exportByFileId`、`deliverLegacyPlaintext`）
  - `outcome`: `allowed` 或 `disabled`
- **校验测试**: `LegacyPathSunsetSwitchTest` 覆盖开关开启与关闭行为、Nacos 动态环境刷新以及计数上报。

### 2.2 配置开关与 Nacos 覆盖

在 `platform-backend/backend-web/src/main/resources/application.yml`、`.env.example` 与 `docs/public/nacos-config-template.yaml` 中已暴露如下开关：

```yaml
upload:
  legacy-proxy:
    enabled: ${UPLOAD_LEGACY_PROXY_ENABLED:true}

proof:
  legacy-bundle-v1-1:
    enabled: ${PROOF_LEGACY_BUNDLE_V1_1_ENABLED:true}
```

当开关设为 `false` 时，对应服务直接从 Spring `Environment` 动态读取最新配置并在入口拒绝对外新建/导出请求（`LegacyChunkUploadService#startUpload` 拒绝新建代理上传会话并记录 `outcome="disabled"`，已创建的在途会话仍允许通过 `uploadChunk` / `completeUpload` / `pauseUpload` / `resumeUpload` / `getUploadProgress` / `cancelUpload` 平滑完成或取消收敛，同时上报 `outcome="allowed"` 供观察清零进度；`ProofBundleServiceImpl` 直接以 `FILE_ACCEPT_NOT_SUPPORT` 拒绝并记录 `outcome="disabled"`）。

---

## 3. 淘汰阶段表（Wave E3 -> Wave E5）

1. **Wave E3（当前阶段 — 标记与可观测性就位）**
   - 在源码中添加 `@Deprecated(since = "Wave-E3", forRemoval = false)` 注解；
   - 默认保持开关为 `true`，通过 Prometheus 连续采集生产流量调用计数；
   - 新接入客户端与前端上传默认全部走 `POST /api/v1/upload-sessions/direct` 与 Signed Proof ZIP v2。
2. **Wave E4（灰度关闭与零调用观测窗口）**
   - 在目标环境确认 `record_platform_legacy_path_invocations_total{outcome="allowed"}` **连续 30 天及以上保持零增长**，且全部历史存量文件完成 Manifest 回填评估；
   - 将默认值或 Nacos 运行配置灰度切换为 `UPLOAD_LEGACY_PROXY_ENABLED=false` 与 `PROOF_LEGACY_BUNDLE_V1_1_ENABLED=false`，保留紧急回滚能力一个发布周期。
3. **Wave E5（物理代码移除条件）**
   - 确认所有开关已处于 `false` 状态至少一个完整版本周期、无客户/外部集成方回归告警后，在 `forRemoval = true` 公告后移除对应遗留类、前端兼容分支与配置项。
