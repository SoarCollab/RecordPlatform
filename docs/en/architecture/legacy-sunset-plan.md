# Legacy Compatibility Path Sunset Plan

This document defines the deprecation markers, runtime kill switches, Micrometer telemetry, and phased retirement schedule introduced in **Wave E3** for RecordPlatform compatibility paths.

---

## 1. Sunset Scope & Replacements

| Compatibility Path | Annotated Code Surface (`@Deprecated(since = "Wave-E3")`) | Canonical Replacement | Runtime Switch / Gate | Metric Label |
| --- | --- | --- | --- | --- |
| Backend proxy chunk upload | `cn.flying.service.upload.LegacyChunkUploadService` (`POST /api/v1/upload-sessions`, `PUT /api/v1/upload-sessions/{clientId}/chunks/{chunkNumber}`, `POST /api/v1/upload-sessions/{clientId}/complete`) | S3 presigned direct upload (`POST /api/v1/upload-sessions/direct` and `DirectUploadSessionService`) | `upload.legacy-proxy.enabled` / `UPLOAD_LEGACY_PROXY_ENABLED` (default `true`) | `path="legacy_chunk_proxy_upload"` |
| Unsigned Proof Bundle v1.1 | `ProofBundleService`, `ProofBundleServiceImpl`, `ProofBundleVerifier`, `ProofBundleVerifierImpl` (`GET /api/v1/files/{id}/proof-bundle`) | Ed25519 Signed Proof ZIP v2 (`GET /api/v1/files/{id}/proof-bundle.zip`, `DefaultProofVerifier`) | `proof.legacy-bundle-v1-1.enabled` / `PROOF_LEGACY_BUNDLE_V1_1_ENABLED` (default `true`) | `path="legacy_proof_bundle_v1_1"` |
| `plaintext-v0` key delivery | `FileKeyGrantService#PROTOCOL_PLAINTEXT_V0`, `deliverLegacyPlaintext(...)` | Ephemeral session-bound `grant-v1` consumption protocol | Audited whenever plaintext fallback delivery is triggered | `path="legacy_key_grant_plaintext_v0"` |
| Manifest-less download fallback | Frontend `fetchLegacyPresignedUrls`, `executeLegacyFallbackDownload` | Canonical manifest-backed `executeBoundedDownload` (`FRAMED_V2` / `NONE`) | Only allowed when backend returns `legacyDownloadAllowed=true` and user confirms via `confirmLegacyDownload` | Frontend confirmation & download metadata audit logs |

---

## 2. Telemetry & Kill-Switch Configuration

### 2.1 Micrometer Counters

Every backend compatibility entry point emits counts through Micrometer:

- **Metric Name**: `record_platform_legacy_path_invocations_total`
- **Tags**:
  - `path`: `legacy_chunk_proxy_upload`, `legacy_proof_bundle_v1_1`, `legacy_key_grant_plaintext_v0`
  - `operation`: operation or entry method (for example `startUpload`, `uploadChunk`, `completeUpload`, `exportByFileId`, `deliverLegacyPlaintext`)
  - `outcome`: `allowed` or `disabled`
- **Verification**: `LegacyPathSunsetSwitchTest` verifies enabled execution, live `Environment` property updates, in-flight session draining, and fail-closed rejection when toggles are disabled.

### 2.2 Runtime Switches

Configured in `platform-backend/backend-web/src/main/resources/application.yml`, `.env.example`, and `docs/public/nacos-config-template.yaml`:

```yaml
upload:
  legacy-proxy:
    enabled: ${UPLOAD_LEGACY_PROXY_ENABLED:true}

proof:
  legacy-bundle-v1-1:
    enabled: ${PROOF_LEGACY_BUNDLE_V1_1_ENABLED:true}
```

Services resolve toggles dynamically from Spring `Environment` so Nacos config reloads take effect without restarting. Setting `proof.legacy-bundle-v1-1.enabled=false` immediately rejects `ProofBundleServiceImpl` exports with `FILE_ACCEPT_NOT_SUPPORT` and increments `outcome="disabled"`. Setting `upload.legacy-proxy.enabled=false` rejects new legacy upload sessions at `LegacyChunkUploadService#startUpload` with `outcome="disabled"` while allowing already-started in-flight sessions (`uploadChunk`, `completeUpload`, `pauseUpload`, `resumeUpload`, `getUploadProgress`, `cancelUpload`) to drain cleanly (emitting `outcome="allowed"` so operators can observe traffic converge to zero).

---

## 3. Phased Retirement Schedule (Wave E3 -> Wave E5)

1. **Wave E3 (Current — Instrumentation & Kill Switches)**
   - Mark all targeted legacy interfaces/methods `@Deprecated(since = "Wave-E3", forRemoval = false)`;
   - Keep runtime switches `true` by default while collecting Prometheus metrics on legacy traffic;
   - Route all standard uploads and verifications through direct upload and Signed Proof ZIP v2.
2. **Wave E4 (Zero-Invocation Observation & Controlled Disablement)**
   - Require `record_platform_legacy_path_invocations_total{outcome="allowed"}` to remain at zero increment across an observation window of **>= 30 days** and verify legacy manifest backfill completion;
   - Flip `UPLOAD_LEGACY_PROXY_ENABLED=false` and `PROOF_LEGACY_BUNDLE_V1_1_ENABLED=false` via Nacos/environment rollout while retaining single-config rollback for one release cycle.
3. **Wave E5 (Physical Removal Prerequisites)**
   - After at least one full release cycle with all switches disabled and zero consumer regressions, remove the deprecated classes, frontend fallback paths, and switch keys.
