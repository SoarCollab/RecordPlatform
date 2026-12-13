/**
 * Type definitions, chunking configuration, and shared constants for the upload store.
 */
import {
  ResultCode,
  type DirectUploadCompletePartRequest,
  type DirectUploadPartUrlVO,
} from "$api/types";

export type UploadStatus =
  | "pending"
  | "uploading"
  | "processing"
  | "paused"
  | "completed"
  | "failed"
  | "cancelled";

export interface UploadTask {
  id: string;
  file: File;
  targetFileId: string | null;
  clientId: string | null;
  status: UploadStatus;
  progress: number;
  processProgress: number;
  serverProgress: number;
  uploadedChunks: number[];
  directUpload: boolean;
  directParts: DirectUploadPartUrlVO[];
  directCompletedParts: DirectUploadCompletePartRequest[];
  totalChunks: number;
  chunkSize: number;
  speed: number;
  error: string | null;
  startTime: number | null;
  endTime: number | null;
}

export type DirectCompletionRetryOutcome = "handled" | "session-missing";

/**
 * Optional configuration when creating a new upload task.
 */
export interface AddFileOptions {
  targetFileId?: string;
  autoStart?: boolean;
}

export interface UploadStoreContext {
  getTask: (id: string) => UploadTask | undefined;
  updateTask: (id: string, updates: Partial<UploadTask>) => void;
  uploadedChunkSets: Map<string, Set<number>>;
  markTaskFailed: (id: string, err: unknown, fallbackMessage: string) => void;
  markTaskProcessing: (id: string, task: UploadTask) => void;
}

export const CHUNK_CONFIG = {
  RULES: [
    { maxFileSize: 10 * 1024 * 1024, chunkSize: 2 * 1024 * 1024 },
    { maxFileSize: 100 * 1024 * 1024, chunkSize: 5 * 1024 * 1024 },
    { maxFileSize: 500 * 1024 * 1024, chunkSize: 10 * 1024 * 1024 },
    {
      maxFileSize: 2 * 1024 * 1024 * 1024,
      chunkSize: 20 * 1024 * 1024,
    },
    { maxFileSize: Infinity, chunkSize: 50 * 1024 * 1024 },
  ],
} as const;

export const DEFAULT_CHUNK_SIZE = CHUNK_CONFIG.RULES[1].chunkSize;
export const MAX_CONCURRENT_UPLOADS = 3;
export const MAX_CONCURRENT_CHUNKS = 3;
export const MAX_CONCURRENT_HASH_WORKERS = 2;
export const DIRECT_UPLOAD_CHECKSUM_ALGORITHM = "SHA-256";
export const DIRECT_UPLOAD_HASH_PREFIX = "sha256:";
export const DIRECT_URL_EXPIRY_BUFFER_MS = 60 * 1000;
export const UPLOAD_SESSION_NOT_FOUND_CODE =
  ResultCode.UPLOAD_SESSION_NOT_FOUND;
export const RESULT_DATA_NONE_CODE = ResultCode.RESULT_DATA_NONE;
export const UPLOAD_SESSION_EXPIRED_MESSAGE =
  "上传会话不存在或已过期，请重新上传";
export const VISIBLE_POLL_INTERVAL_MS = 1500;
export const HIDDEN_POLL_INTERVAL_MS = 8000;
