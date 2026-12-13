/**
 * Chunk sizing, SHA-256 hashing, error predicates, and direct upload validation helpers.
 */
import { ApiError } from "$api/client";
import type {
  DirectUploadPartRequest,
  DirectUploadPartUrlVO,
} from "$api/types";
import {
  CHUNK_CONFIG,
  DIRECT_UPLOAD_CHECKSUM_ALGORITHM,
  DIRECT_UPLOAD_HASH_PREFIX,
  DIRECT_URL_EXPIRY_BUFFER_MS,
  MAX_CONCURRENT_CHUNKS,
  RESULT_DATA_NONE_CODE,
  UPLOAD_SESSION_NOT_FOUND_CODE,
  type UploadTask,
} from "./uploadTypes";

export function generateUploadId(): string {
  return `upload-${Date.now()}-${Math.random().toString(36).slice(2, 9)}`;
}

/**
 * Selects the optimal chunk size for the given file byte length.
 */
export function calculateOptimalChunkSize(fileSize: number): number {
  for (const rule of CHUNK_CONFIG.RULES) {
    if (fileSize <= rule.maxFileSize) {
      return rule.chunkSize;
    }
  }
  return CHUNK_CONFIG.RULES[CHUNK_CONFIG.RULES.length - 1].chunkSize;
}

export function calculateChunks(
  fileSize: number,
  chunkSize: number = CHUNK_CONFIG.RULES[1].chunkSize,
): number {
  return Math.ceil(fileSize / chunkSize);
}

function bytesToHex(bytes: Uint8Array): string {
  return Array.from(bytes)
    .map((byte) => byte.toString(16).padStart(2, "0"))
    .join("");
}

/**
 * Computes prefixed SHA-256 digest for a file chunk before direct upload session registration.
 */
export async function calculateChunkHash(chunk: Blob): Promise<string> {
  if (!globalThis.crypto?.subtle) {
    throw new Error("当前浏览器不支持 SHA-256 分片校验");
  }

  const buffer = await chunk.arrayBuffer();
  const digest = await globalThis.crypto.subtle.digest(
    DIRECT_UPLOAD_CHECKSUM_ALGORITHM,
    new Uint8Array(buffer),
  );
  return `${DIRECT_UPLOAD_HASH_PREFIX}${bytesToHex(new Uint8Array(digest))}`;
}

/**
 * Builds per-chunk metadata descriptors required to initiate a direct S3 upload session
 * using bounded concurrent SHA-256 hashing while preserving chunk index ordering.
 */
export async function buildDirectUploadParts(
  file: File,
  chunkSize: number,
  totalChunks: number,
): Promise<DirectUploadPartRequest[]> {
  if (totalChunks <= 0) {
    return [];
  }
  const parts = new Array<DirectUploadPartRequest>(totalChunks);
  let nextIndex = 0;
  const workerCount = Math.min(MAX_CONCURRENT_CHUNKS, totalChunks);

  const runWorker = async (): Promise<void> => {
    while (nextIndex < totalChunks) {
      const index = nextIndex++;
      const start = index * chunkSize;
      const end = Math.min(start + chunkSize, file.size);
      const chunk = file.slice(start, end);
      const hash = await calculateChunkHash(chunk);
      parts[index] = {
        index,
        size: end - start,
        plainHash: hash,
        cipherHash: hash,
        checksumAlgorithm: DIRECT_UPLOAD_CHECKSUM_ALGORITHM,
      };
    }
  };

  await Promise.all(Array.from({ length: workerCount }, () => runWorker()));
  return parts;
}

/**
 * Checks whether a presigned upload part URL is too close to expiry for safe upload.
 */
export function isDirectPartUrlExpired(part: DirectUploadPartUrlVO): boolean {
  return (
    part.expiresAtEpochSeconds * 1000 - Date.now() <=
    DIRECT_URL_EXPIRY_BUFFER_MS
  );
}

/**
 * Checks whether an API error indicates the upload session no longer exists.
 */
export function isUploadSessionNotFoundError(error: unknown): boolean {
  return (
    error instanceof ApiError && error.code === UPLOAD_SESSION_NOT_FOUND_CODE
  );
}

/**
 * Checks whether an abort error confirms the previous direct session is already gone.
 */
export function isDirectAbortSessionGoneError(error: unknown): boolean {
  return (
    error instanceof ApiError &&
    (error.code === UPLOAD_SESSION_NOT_FOUND_CODE ||
      error.code === RESULT_DATA_NONE_CODE)
  );
}

/**
 * Validates that all parts have recorded ETag completion evidence for idempotent completion retries.
 */
export function hasCompleteDirectUploadEvidence(task: UploadTask): boolean {
  if (
    !task.directUpload ||
    !task.clientId ||
    task.totalChunks <= 0 ||
    task.directCompletedParts.length !== task.totalChunks
  ) {
    return false;
  }

  const indexes = new Set(task.directCompletedParts.map((part) => part.index));

  return (
    indexes.size === task.totalChunks &&
    Array.from(indexes).every(
      (index) =>
        Number.isInteger(index) && index >= 0 && index < task.totalChunks,
    )
  );
}
