/**
 * Type definitions and constants for the download store.
 */
import type { FileDecryptInfoVO } from "$api/endpoints/files";
import type { DownloadKeyGrantVO, FileDownloadMetadataVO } from "$api/types";
import type { DownloadStreamMetrics } from "$utils/downloadMetrics";
import type { DownloadSource } from "$utils/downloadStorage";
import {
  MAX_SAFE_INMEMORY_SIZE,
  type BrowserCapabilities,
  type DownloadDecision,
  type DownloadStrategy,
} from "$utils/fileSize";

export type { DownloadSource } from "$utils/downloadStorage";
export type {
  BrowserCapabilities,
  DownloadDecision,
  DownloadStrategy,
} from "$utils/fileSize";

export type DownloadStatus =
  | "pending"
  | "fetching_urls"
  | "downloading"
  | "streaming"
  | "paused"
  | "decrypting"
  | "writing"
  | "completed"
  | "failed"
  | "cancelled";

export interface ChunkState {
  index: number;
  status: "pending" | "downloading" | "completed" | "failed";
  retryCount: number;
  error?: string;
}

export interface DownloadTask {
  id: string;
  fileHash: string;
  fileName: string;
  fileSize: number;
  contentType: string;
  status: DownloadStatus;
  error: string | null;
  totalChunks: number;
  downloadedChunks: number;
  progress: number;
  presignedUrls: string[];
  urlsFetchedAt: number | null;
  chunks: ChunkState[];
  encryptionAlgorithm: string | null;
  source: DownloadSource;
  createdAt: number;
  startedAt: number | null;
  completedAt: number | null;
  abortController: AbortController | null;
  /** Download strategy used for this task */
  strategy: DownloadStrategy;
  /** Verified manifest metadata reused across retry attempts. */
  downloadMetadata: FileDownloadMetadataVO | null;
  /** Latest bounded download metrics (memory, auth, and write stats). */
  downloadMetrics: DownloadStreamMetrics | null;
  /** Whether backend explicitly authorizes user-confirmed legacy recovery. */
  legacyRecoveryAllowed: boolean;
  /** Whether the user has explicitly confirmed legacy recovery for this task. */
  legacyRecoveryConfirmed: boolean;
}

export interface BatchDownloadItem {
  fileHash: string;
  fileName: string;
  fileSize?: number;
  source?: DownloadSource;
}

export interface BatchDownloadFailure extends BatchDownloadItem {
  reason: string;
  attempts: number;
}

export type BatchDownloadStatus = "idle" | "running" | "completed";

export interface BatchDownloadState {
  id: string;
  status: BatchDownloadStatus;
  total: number;
  completedCount: number;
  activeCount: number;
  successCount: number;
  failedCount: number;
  failures: BatchDownloadFailure[];
  startedAt: number;
  completedAt: number | null;
}

export type PresignedUrlMetadata = {
  urls: string[];
  decryptInfo: FileDecryptInfoVO;
  encryptionAlgorithm: string | null;
  metadata: FileDownloadMetadataVO | null;
  keyGrant: DownloadKeyGrantVO | null;
  downloadSessionId: string | null;
  legacyInitialKey: string | null;
  publicAccess: boolean;
};

/**
 * Signals that a typed backend response permits compatibility recovery but still requires user choice.
 */
export class LegacyDownloadConfirmationRequiredError extends Error {
  constructor() {
    super("该历史文件缺少可信 Manifest；如需继续，请明确选择“兼容下载”");
    this.name = "LegacyDownloadConfirmationRequiredError";
  }
}

export interface PreDownloadCheckResult {
  canProceed: boolean;
  decision: DownloadDecision;
  capabilities: BrowserCapabilities;
  formattedSize: string;
}

export interface DownloadExecutorContext {
  getTask: (id: string) => DownloadTask | undefined;
  updateTask: (id: string, updates: Partial<DownloadTask>) => void;
  downloadedChunksMap: Map<string, Map<number, Uint8Array>>;
  canUseStreaming: () => boolean;
}

export const DEFAULT_CONCURRENCY = 3;
export const DEFAULT_BATCH_CONCURRENCY = 3;
export const MAX_BATCH_FILES = 100;
export const DEFAULT_BATCH_RETRIES = 2;
export const UNSUPPORTED_LARGE_DOWNLOAD_MESSAGE = `当前浏览器不支持超过 ${MAX_SAFE_INMEMORY_SIZE / (1024 * 1024)} MiB 的有界保存，请使用 Chrome 或 Edge。`;
