/**
 * Metadata, auth-context hashing, and key-grant helpers for download tasks.
 */
import { browser } from "$app/env";
import { PUBLIC_TENANT_ID } from "$app/env/public";
import { ApiError, getToken } from "$api/client";
import * as fileApi from "$api/endpoints/files";
import type { FileDownloadMetadataVO, ManifestErrorDetail } from "$api/types";
import {
  LegacyDownloadConfirmationRequiredError,
  type DownloadTask,
  type PresignedUrlMetadata,
} from "./downloadTypes";

/**
 * Checks whether the download metadata declares unencrypted frontend chunks.
 */
export function isPlainDownload(
  encryptionAlgorithm: string | null | undefined,
): boolean {
  return encryptionAlgorithm?.trim().toUpperCase() === "NONE";
}

/**
 * Computes an irreversible digest of the active tenant + token to isolate persisted resume records.
 */
export async function getAuthContextHash(): Promise<string | null> {
  if (!browser || !globalThis.crypto?.subtle) return null;

  const token = getToken();
  if (!token) return null;

  const tenantId = PUBLIC_TENANT_ID || "0";
  const digest = await globalThis.crypto.subtle.digest(
    "SHA-256",
    new TextEncoder().encode(`${tenantId}:${token}`),
  );

  return Array.from(new Uint8Array(digest))
    .map((byte) => byte.toString(16).padStart(2, "0"))
    .join("");
}

/**
 * Allows legacy download only when the backend explicitly authorizes that compatibility path.
 */
export function isLegacyDownloadEligible(error: unknown): boolean {
  if (
    !(error instanceof ApiError) ||
    !error.detail ||
    typeof error.detail !== "object"
  ) {
    return false;
  }
  const detail = error.detail as ManifestErrorDetail;

  return (
    detail.manifestStatus === "REUPLOAD_REQUIRED" &&
    detail.manifestClassification === "REUPLOAD_REQUIRED" &&
    detail.legacyDownloadAllowed === true
  );
}

/**
 * Fetches presigned download URLs and key-grant context via the modern manifest endpoint,
 * falling back to explicit user-confirmed legacy recovery when authorized.
 */
export async function fetchPresignedUrls(
  task: DownloadTask,
): Promise<PresignedUrlMetadata> {
  const downloadSessionId = fileApi.createDownloadSessionId();
  try {
    let metadata: FileDownloadMetadataVO;
    if (task.source.type === "owned") {
      metadata = await fileApi.getDownloadMetadata(
        task.fileHash,
        downloadSessionId,
      );
    } else {
      if (!task.source.shareCode) {
        throw new Error("共享下载缺少 shareCode");
      }
      metadata =
        task.source.type === "public_share"
          ? await fileApi.getPublicShareDownloadMetadata(
              task.source.shareCode,
              task.fileHash,
              downloadSessionId,
            )
          : await fileApi.getAuthenticatedShareDownloadMetadata(
              task.source.shareCode,
              task.fileHash,
              downloadSessionId,
            );
    }
    const urls = metadata.parts.map((part) => part.downloadUrl);
    const decryptInfo: fileApi.FileDecryptInfoVO = {
      fileName: metadata.fileName,
      fileSize: metadata.fileSize,
      contentType: metadata.contentType,
      chunkCount: metadata.totalChunks,
      fileHash: metadata.fileHash,
    };
    const safeMetadata: FileDownloadMetadataVO = {
      ...metadata,
      initialKey: undefined,
      keyGrant: undefined,
    };
    return {
      urls,
      decryptInfo,
      encryptionAlgorithm: metadata.encryptionAlgorithm ?? null,
      metadata: safeMetadata,
      keyGrant: metadata.keyGrant ?? null,
      downloadSessionId,
      legacyInitialKey: metadata.initialKey ?? null,
      publicAccess: task.source.type === "public_share",
    };
  } catch (metadataError) {
    if (task.source.type === "owned") {
      if (!isLegacyDownloadEligible(metadataError)) {
        throw metadataError;
      }
      if (!task.legacyRecoveryConfirmed) {
        throw new LegacyDownloadConfirmationRequiredError();
      }
      console.warn(
        "[download] explicitly eligible legacy manifest recovery path selected",
      );
      return fetchLegacyPresignedUrls(task.fileHash);
    }
    throw metadataError;
  }
}

/**
 * Recovers metadata for owned legacy files without a persisted manifest via address/decryptInfo endpoints.
 */
export async function fetchLegacyPresignedUrls(
  fileHash: string,
): Promise<PresignedUrlMetadata> {
  const downloadSessionId = fileApi.createDownloadSessionId();
  const [urls, decryptInfo] = await Promise.all([
    fileApi.getDownloadAddress(fileHash),
    fileApi.getDecryptInfo(fileHash, downloadSessionId),
  ]);
  return {
    urls,
    decryptInfo: {
      ...decryptInfo,
      initialKey: undefined,
      keyGrant: undefined,
    },
    encryptionAlgorithm:
      decryptInfo.keyGrant || decryptInfo.initialKey ? null : "NONE",
    metadata: null,
    keyGrant: decryptInfo.keyGrant ?? null,
    downloadSessionId,
    legacyInitialKey: decryptInfo.initialKey ?? null,
    publicAccess: false,
  };
}

/**
 * Consumes a one-time key grant just before decryption, returning null for plaintext files.
 */
export async function consumeFetchedDownloadKey(
  fetched: PresignedUrlMetadata,
): Promise<string | null> {
  if (!fetched.keyGrant) {
    if (fetched.legacyInitialKey) return fetched.legacyInitialKey;
    if (isPlainDownload(fetched.encryptionAlgorithm)) return null;
    throw new Error("加密文件缺少短期下载密钥授权");
  }
  if (!fetched.downloadSessionId) {
    throw new Error("下载密钥授权缺少会话绑定");
  }
  const material = await fileApi.consumeDownloadKeyGrant(
    fetched.keyGrant,
    fetched.downloadSessionId,
    fetched.publicAccess,
  );
  if (material.protocol !== fetched.keyGrant.protocol) {
    throw new Error("下载密钥授权协议不一致");
  }
  if (!material.initialKey) {
    throw new Error("下载密钥授权未返回可用密钥");
  }
  return material.initialKey;
}

/**
 * Re-issues metadata and proves active authorization when presigned URLs expire mid-download.
 */
export async function refreshBoundedDownloadMetadata(
  task: DownloadTask,
  updateTask: (id: string, updates: Partial<DownloadTask>) => void,
): Promise<FileDownloadMetadataVO> {
  const refreshed = await fetchPresignedUrls(task);
  if (!refreshed.metadata) {
    throw new Error("刷新下载 metadata 时 manifest 不再可用");
  }
  // Consume the refreshed one-time grant to prove current authorization; the
  // active key remains bound to the unchanged file/manifest identity.
  await consumeFetchedDownloadKey(refreshed);
  updateTask(task.id, {
    presignedUrls: refreshed.urls,
    urlsFetchedAt: Date.now(),
    downloadMetadata: refreshed.metadata,
  });
  return refreshed.metadata;
}
