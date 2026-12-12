/**
 * Format resolution, part validation, canonical manifest verification, and refresh drift checks.
 */
import type { FileDownloadMetadataVO, FileDownloadPartVO } from "$api/types";
import { assertSha256, createSha256 } from "../downloadIntegrity";
import { MAX_FRAMES_PER_PART } from "../framedAead";
import {
  LEGACY_ENCRYPTION_ALGORITHMS,
  MANIFEST_SECRET_KEYS,
  MAX_PARTS_PER_FILE,
  type DownloadFormat,
  type ManifestRecord,
} from "./types";

/**
 * Resolves download format explicitly from metadata algorithm and formatVersion.
 */
export function resolveDownloadFormat(
  metadata: FileDownloadMetadataVO,
): DownloadFormat {
  const algorithm = metadata.encryptionAlgorithm?.trim().toUpperCase();
  const version = metadata.encryption?.formatVersion;
  if (version === 0) {
    if (algorithm != null && algorithm !== "NONE") {
      throw new Error("下载加密算法与 formatVersion 冲突");
    }
    return "NONE";
  }
  if (algorithm === "NONE") {
    if (version != null) {
      throw new Error("下载加密算法与 formatVersion 冲突");
    }
    return "NONE";
  }
  if (version === 2) {
    if (algorithm !== "FRAMED_AEAD_V2") {
      throw new Error("下载加密算法与 formatVersion 冲突");
    }
    return "FRAMED_V2";
  }
  if (version == null || version === 1) {
    if (algorithm == null || LEGACY_ENCRYPTION_ALGORITHMS.has(algorithm)) {
      return "LEGACY_V1";
    }
    if (algorithm === "FRAMED_AEAD_V2") {
      throw new Error("下载加密算法与 formatVersion 冲突");
    }
    throw new Error(`不支持的下载加密算法: ${algorithm}`);
  }
  throw new Error(`不支持的下载格式版本: ${version}`);
}

/**
 * Validates that download parts are ordered, contiguous, and match metadata counts.
 */
export function validateParts(
  metadata: FileDownloadMetadataVO,
): FileDownloadPartVO[] {
  if (
    !Number.isSafeInteger(metadata.fileSize) ||
    metadata.fileSize < 0 ||
    !Number.isSafeInteger(metadata.totalChunks) ||
    metadata.totalChunks <= 0 ||
    metadata.totalChunks > MAX_PARTS_PER_FILE ||
    metadata.parts.length !== metadata.totalChunks
  ) {
    throw new Error("下载 metadata 的文件或分片数量无效");
  }
  // Preserve backend order; sorting would mask reordering tampering.
  const parts = [...metadata.parts];
  for (let index = 0; index < parts.length; index++) {
    const part = parts[index];
    if (
      part.index !== index ||
      !Number.isSafeInteger(part.size) ||
      part.size <= 0 ||
      !part.downloadUrl
    ) {
      throw new Error("下载 metadata 的分片顺序或大小无效");
    }
    if (
      part.plainSize != null &&
      (!Number.isSafeInteger(part.plainSize) || part.plainSize <= 0)
    ) {
      throw new Error("下载 metadata 的明文分片大小无效");
    }
    if (
      part.frameCount != null &&
      (!Number.isSafeInteger(part.frameCount) ||
        part.frameCount <= 0 ||
        part.frameCount > MAX_FRAMES_PER_PART)
    ) {
      throw new Error("下载 metadata 的 frame 数量无效");
    }
    if (
      part.storageBackend != null &&
      typeof part.storageBackend !== "string"
    ) {
      throw new Error("下载 metadata 的存储后端无效");
    }
    if (part.etag != null && typeof part.etag !== "string") {
      throw new Error("下载 metadata 的 ETag 无效");
    }
  }
  return parts;
}

function asManifestRecord(value: unknown, label: string): ManifestRecord {
  if (value === null || typeof value !== "object" || Array.isArray(value)) {
    throw new Error(`${label} 不是有效对象`);
  }
  return value as ManifestRecord;
}

function requireManifestString(
  record: ManifestRecord,
  key: string,
  expected: string,
): void {
  if (record[key] !== expected) {
    throw new Error(`下载 manifest 字段 ${key} 与 metadata 不一致`);
  }
}

function requireManifestInteger(
  record: ManifestRecord,
  key: string,
  expected: number,
): void {
  if (!Number.isSafeInteger(record[key]) || record[key] !== expected) {
    throw new Error(`下载 manifest 字段 ${key} 与 metadata 不一致`);
  }
}

function requireOptionalManifestValue(
  record: ManifestRecord,
  key: string,
  expected: string | number | null | undefined,
): void {
  const hasValue = Object.prototype.hasOwnProperty.call(record, key);
  if (expected == null) {
    if (hasValue) {
      throw new Error(`下载 manifest 字段 ${key} 不应存在`);
    }
    return;
  }
  if (!hasValue || record[key] !== expected) {
    throw new Error(`下载 manifest 字段 ${key} 与 metadata 不一致`);
  }
}

function rejectManifestSecrets(value: unknown): void {
  if (Array.isArray(value)) {
    value.forEach(rejectManifestSecrets);
    return;
  }
  if (value === null || typeof value !== "object") return;
  for (const [key, nested] of Object.entries(value)) {
    const normalizedKey = key.toLowerCase().replace(/[^a-z0-9]/g, "");
    if (MANIFEST_SECRET_KEYS.has(normalizedKey)) {
      throw new Error("canonical manifest 不得包含密钥材料");
    }
    rejectManifestSecrets(nested);
  }
}

/**
 * Verifies canonical manifest digest, file binding, and per-part contract before any part fetch.
 */
export function validateCanonicalManifest(
  metadata: FileDownloadMetadataVO,
  parts: FileDownloadPartVO[],
  format: DownloadFormat,
  expectedFileHash?: string,
): void {
  if (!metadata.canonicalManifestJson?.trim()) {
    throw new Error("下载 metadata 缺少 canonical manifest JSON");
  }
  if (
    !metadata.fileHash ||
    (expectedFileHash && metadata.fileHash !== expectedFileHash)
  ) {
    throw new Error("下载 metadata 的 fileHash 与任务不一致");
  }
  const manifestBytes = new TextEncoder().encode(
    metadata.canonicalManifestJson,
  );
  const manifestDigest = createSha256();
  manifestDigest.update(manifestBytes);
  assertSha256(manifestDigest.digest(), metadata.manifestHash, "manifest");

  let parsed: unknown;
  try {
    parsed = JSON.parse(metadata.canonicalManifestJson);
  } catch {
    throw new Error("下载 metadata 的 canonical manifest JSON 无效");
  }
  rejectManifestSecrets(parsed);
  const root = asManifestRecord(parsed, "canonical manifest");
  requireManifestString(root, "schema", metadata.manifestSchemaId);
  requireManifestString(root, "fileHash", metadata.fileHash);
  requireManifestString(root, "hashAlgorithm", metadata.hashAlgorithm);
  requireManifestInteger(root, "chunkSize", metadata.chunkSize);
  if (metadata.encryptionAlgorithm == null) {
    requireOptionalManifestValue(root, "encryptionAlgorithm", null);
  } else {
    requireManifestString(
      root,
      "encryptionAlgorithm",
      metadata.encryptionAlgorithm,
    );
  }
  requireManifestString(root, "storageBackend", metadata.storageBackend);

  const expectedTotalSize = parts.reduce((sum, part) => {
    const value = format === "FRAMED_V2" ? (part.plainSize ?? -1) : part.size;
    if (
      !Number.isSafeInteger(value) ||
      value <= 0 ||
      !Number.isSafeInteger(sum + value)
    ) {
      throw new Error("下载 manifest 分片总量无效");
    }
    return sum + value;
  }, 0);
  const rootTotalSize = root.totalSize;
  if (
    !Number.isSafeInteger(rootTotalSize) ||
    rootTotalSize !== expectedTotalSize
  ) {
    throw new Error("下载 manifest 总大小与 metadata 不一致");
  }
  if (format !== "LEGACY_V1" && rootTotalSize !== metadata.fileSize) {
    throw new Error("下载 manifest 明文总量与文件大小不一致");
  }

  const manifestChunks = root.chunks;
  if (
    !Array.isArray(manifestChunks) ||
    manifestChunks.length !== parts.length
  ) {
    throw new Error("下载 manifest 分片数量与 metadata 不一致");
  }
  for (let index = 0; index < parts.length; index++) {
    const part = parts[index];
    const chunk = asManifestRecord(
      manifestChunks[index],
      `canonical manifest chunk ${index}`,
    );
    requireManifestInteger(chunk, "index", index);
    requireManifestString(chunk, "plainHash", part.plainHash);
    requireManifestString(chunk, "cipherHash", part.cipherHash);
    requireManifestInteger(chunk, "size", part.size);
    requireManifestString(chunk, "storagePath", part.storagePath);
    requireManifestString(
      chunk,
      "storageBackend",
      part.storageBackend ?? metadata.storageBackend,
    );
    requireManifestString(
      chunk,
      "checksumAlgorithm",
      part.checksumAlgorithm ?? "SHA-256",
    );
    requireOptionalManifestValue(chunk, "etag", part.etag);
    requireOptionalManifestValue(chunk, "plainSize", part.plainSize);
    requireOptionalManifestValue(chunk, "frameCount", part.frameCount);
  }

  const manifestEncryption = Object.prototype.hasOwnProperty.call(
    root,
    "encryption",
  )
    ? asManifestRecord(root.encryption, "canonical manifest encryption")
    : null;
  if (metadata.encryption == null) {
    if (manifestEncryption !== null) {
      throw new Error("下载 manifest encryption 与 metadata 不一致");
    }
  } else {
    if (manifestEncryption === null) {
      throw new Error("下载 manifest 缺少 encryption 描述");
    }
    for (const [key, value] of Object.entries(metadata.encryption)) {
      requireOptionalManifestValue(
        manifestEncryption,
        key,
        value as string | number | null | undefined,
      );
    }
  }
}

function requireRefreshFieldEqual(
  current: unknown,
  refreshed: unknown,
  field: string,
): void {
  if (current !== refreshed) {
    throw new Error(`下载 metadata 刷新后 ${field} 发生漂移`);
  }
}

/**
 * Ensures metadata refreshes only rotate download URLs/expirations without altering file identity.
 */
export function validateRefreshedMetadata(
  current: FileDownloadMetadataVO,
  refreshed: FileDownloadMetadataVO,
  expectedFileHash?: string,
): FileDownloadPartVO[] {
  const refreshedParts = validateParts(refreshed);
  const refreshedFormat = resolveDownloadFormat(refreshed);
  validateCanonicalManifest(
    refreshed,
    refreshedParts,
    refreshedFormat,
    expectedFileHash,
  );

  const stableTopLevelFields: Array<keyof FileDownloadMetadataVO> = [
    "fileId",
    "fileHash",
    "fileName",
    "fileSize",
    "contentType",
    "manifestSchemaId",
    "manifestHash",
    "canonicalManifestJson",
    "manifestStatus",
    "manifestClassification",
    "manifestErrorCode",
    "legacyDownloadAllowed",
    "hashAlgorithm",
    "encryptionAlgorithm",
    "storageBackend",
    "chunkSize",
    "totalChunks",
  ];
  for (const field of stableTopLevelFields) {
    requireRefreshFieldEqual(current[field], refreshed[field], field);
  }
  if (
    JSON.stringify(current.encryption ?? null) !==
    JSON.stringify(refreshed.encryption ?? null)
  ) {
    throw new Error("下载 metadata 刷新后 encryption 发生漂移");
  }
  if (
    current.accessIdentity.accessKind !== refreshed.accessIdentity.accessKind ||
    current.accessIdentity.identityHash !==
      refreshed.accessIdentity.identityHash ||
    current.accessIdentity.fileVersion !==
      refreshed.accessIdentity.fileVersion ||
    current.accessIdentity.manifestHash !==
      refreshed.accessIdentity.manifestHash ||
    current.accessIdentity.algorithmSuite !==
      refreshed.accessIdentity.algorithmSuite
  ) {
    throw new Error("下载 metadata 刷新后 accessIdentity 发生漂移");
  }

  for (let index = 0; index < current.parts.length; index++) {
    const before = current.parts[index];
    const after = refreshedParts[index];
    const stablePartFields: Array<keyof FileDownloadPartVO> = [
      "index",
      "size",
      "storagePath",
      "storageBackend",
      "etag",
      "plainHash",
      "cipherHash",
      "checksumAlgorithm",
      "plainSize",
      "frameCount",
    ];
    for (const field of stablePartFields) {
      requireRefreshFieldEqual(
        before[field],
        after[field],
        `parts[${index}].${field}`,
      );
    }
  }
  return refreshedParts;
}
