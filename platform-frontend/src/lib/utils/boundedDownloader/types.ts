/**
 * Shared constants, option types, and cancellation helpers for bounded downloads.
 */
import type { FileDownloadMetadataVO } from "$api/types";
import type { DownloadMetricsTracker } from "../downloadMetrics";
import type { DownloadSink } from "../downloadSink";

export const LEGACY_MAX_CIPHER_PART_BYTES = 80 * 1024 * 1024 + 4 * 1024;
export const MAX_PARTS_PER_FILE = 10_000;
export const MAX_NETWORK_CHUNK_BYTES = 1 * 1024 * 1024;
export const MAX_FETCH_ATTEMPTS = 3;

export const LEGACY_ENCRYPTION_ALGORITHMS = new Set([
  "AES-GCM",
  "AES-256-GCM",
  "CHACHA20",
  "CHACHA20-POLY1305",
]);

export const MANIFEST_SECRET_KEYS = new Set([
  "key",
  "keys",
  "secret",
  "initialkey",
  "filedek",
  "dek",
  "datakey",
  "encrypteddatakey",
  "wrappeddatakey",
  "decryptkey",
  "decryptionkey",
  "encryptionkey",
  "filekey",
  "filedatakey",
  "wrappingiv",
  "kmskeyid",
  "privatekey",
  "secretkey",
]);

export type DownloadFormat = "NONE" | "LEGACY_V1" | "FRAMED_V2";

export type ManifestRecord = Record<string, unknown>;

export interface BoundedDownloadOptions {
  metadata: FileDownloadMetadataVO;
  /** Transient key present only inside the current execution scope after grant-v1 consumption. */
  initialKey?: string | null;
  /** Expected file hash confirmed by the calling task to prevent cross-file metadata swaps. */
  expectedFileHash?: string;
  sink: DownloadSink;
  signal?: AbortSignal;
  fetchImpl?: typeof fetch;
  metrics?: DownloadMetricsTracker;
  onPartComplete?: (completed: number, total: number) => void;
  /** Re-authorizes and returns updated metadata with identical identity on 401/403 (max once). */
  refreshMetadata?: (
    error: DownloadMetadataExpiredError,
  ) => Promise<FileDownloadMetadataVO>;
}

/**
 * Signals that a presigned URL expired; callers may refresh metadata once under identity fences.
 */
export class DownloadMetadataExpiredError extends Error {
  constructor(
    readonly status: 401 | 403,
    readonly partIndex: number,
  ) {
    super(`分片 ${partIndex + 1} 下载地址已过期`);
    this.name = "DownloadMetadataExpiredError";
  }
}

/**
 * Options for bounded downloads over manifest-less legacy endpoints.
 */
export interface LegacyFallbackDownloadOptions {
  urls: string[];
  fileSize: number;
  totalChunks: number;
  initialKey?: string | null;
  encrypted: boolean;
  sink: DownloadSink;
  signal?: AbortSignal;
  fetchImpl?: typeof fetch;
  metrics?: DownloadMetricsTracker;
  onPartComplete?: (completed: number, total: number) => void;
}

/**
 * Re-checks signal abortion before committing output to prevent closing on cancelled streams.
 */
export function throwIfDownloadCancelled(signal?: AbortSignal): void {
  if (signal?.aborted) {
    throw new Error("Download cancelled");
  }
}
