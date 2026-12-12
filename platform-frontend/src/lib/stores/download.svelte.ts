/**
 * Download Manager Store
 * Manages file download tasks with presigned URL direct S3 access.
 * Supports concurrent downloads, progress tracking, resumable downloads, and streaming for large files.
 */
import { browser } from "$app/env";
import {
  clearAllDownloadData,
  clearTaskData,
  cleanupExpiredData,
  getChunks,
  getPendingTasks,
  type DownloadSource,
} from "$utils/downloadStorage";
import {
  formatFileSize,
  isStreamingSupported,
  performPreDownloadCheck,
  type DownloadStrategy,
} from "$utils/fileSize";
import { runBatchDownload } from "./download/downloadBatchRunner";
import { dispatchDownloadTask } from "./download/downloadExecutor";
import {
  getAuthContextHash,
  isLegacyDownloadEligible,
} from "./download/downloadMetadata";
import {
  DEFAULT_BATCH_CONCURRENCY,
  DEFAULT_BATCH_RETRIES,
  DEFAULT_CONCURRENCY,
  type BatchDownloadFailure,
  type BatchDownloadItem,
  type BatchDownloadState,
  type BatchDownloadStatus,
  type BrowserCapabilities,
  type ChunkState,
  type DownloadDecision,
  type DownloadExecutorContext,
  type DownloadStatus,
  type DownloadTask,
  type PreDownloadCheckResult,
} from "./download/downloadTypes";

// Re-export public types and helpers for existing callers and tests.
export type {
  DownloadSource,
  DownloadStrategy,
  DownloadDecision,
  BrowserCapabilities,
  DownloadStatus,
  ChunkState,
  DownloadTask,
  BatchDownloadItem,
  BatchDownloadFailure,
  BatchDownloadStatus,
  BatchDownloadState,
  PreDownloadCheckResult,
};
export { isLegacyDownloadEligible };

// ===== State =====

let tasks = $state<DownloadTask[]>([]);
let concurrency = $state(DEFAULT_CONCURRENCY);
let initialized = $state(false);
let batchState = $state<BatchDownloadState | null>(null);

// Track downloaded chunks in memory for active downloads
const downloadedChunksMap = new Map<string, Map<number, Uint8Array>>();

// ===== Derived =====

const pendingTasks = $derived(tasks.filter((t) => t.status === "pending"));
const activeTasks = $derived(
  tasks.filter(
    (t) =>
      t.status === "downloading" ||
      t.status === "fetching_urls" ||
      t.status === "streaming" ||
      t.status === "writing",
  ),
);
const streamingTasks = $derived(
  tasks.filter((t) => t.status === "streaming" || t.status === "writing"),
);
const pausedTasks = $derived(tasks.filter((t) => t.status === "paused"));
const completedTasks = $derived(tasks.filter((t) => t.status === "completed"));
const failedTasks = $derived(tasks.filter((t) => t.status === "failed"));

// ===== Internal Helpers =====

function generateId(): string {
  return `download-${Date.now()}-${Math.random().toString(36).slice(2, 9)}`;
}

function updateTask(id: string, updates: Partial<DownloadTask>): void {
  tasks = tasks.map((t) => (t.id === id ? { ...t, ...updates } : t));
}

function getTask(id: string): DownloadTask | undefined {
  return tasks.find((t) => t.id === id);
}

/**
 * Checks file size and computes recommended download strategy for the current browser.
 */
function checkFileSize(fileSizeBytes: number): PreDownloadCheckResult {
  const check = performPreDownloadCheck(fileSizeBytes);
  return {
    ...check,
    formattedSize: formatFileSize(fileSizeBytes),
  };
}

/**
 * Checks whether File System Access streaming download is supported in this browser.
 */
function canUseStreaming(): boolean {
  return isStreamingSupported();
}

const executorContext: DownloadExecutorContext = {
  getTask,
  updateTask,
  downloadedChunksMap,
  canUseStreaming,
};

// ===== Actions =====

/**
 * Starts a new download task and dispatches it according to size and browser capabilities.
 */
async function startDownload(
  fileHash: string,
  fileName: string,
  source: DownloadSource = { type: "owned" },
  fileSize?: number,
  forceStrategy?: DownloadStrategy,
): Promise<string> {
  const id = generateId();

  let strategy: DownloadStrategy = forceStrategy ?? "inmemory";
  if (!forceStrategy) {
    if (fileSize) {
      const check = checkFileSize(fileSize);
      strategy = check.decision.strategy;
    } else if (canUseStreaming()) {
      // If size is unknown, prefer streaming to avoid OOM on large files.
      strategy = "streaming";
    }
  }

  const task: DownloadTask = {
    id,
    fileHash,
    fileName,
    fileSize: fileSize ?? 0,
    contentType: "application/octet-stream",
    status: "pending",
    error: null,
    totalChunks: 0,
    downloadedChunks: 0,
    progress: 0,
    presignedUrls: [],
    urlsFetchedAt: null,
    chunks: [],
    encryptionAlgorithm: null,
    source,
    createdAt: Date.now(),
    startedAt: null,
    completedAt: null,
    abortController: null,
    strategy,
    downloadMetadata: null,
    downloadMetrics: null,
    legacyRecoveryAllowed: false,
    legacyRecoveryConfirmed: false,
  };

  tasks = [...tasks, task];
  dispatchDownloadTask(task, executorContext);

  return id;
}

/**
 * Runs a concurrent batch download across multiple files with bounded retries.
 */
async function startBatchDownload(
  items: BatchDownloadItem[],
  options?: { concurrency?: number; retryTimes?: number },
): Promise<BatchDownloadState> {
  return runBatchDownload(items, options, {
    getTask,
    getBatchState: () => batchState,
    setBatchState: (next) => {
      batchState = next;
    },
    startDownload,
    retryDownload,
  });
}

/**
 * Retries all failed items from the most recent batch download.
 */
async function retryBatchFailed(): Promise<BatchDownloadState | null> {
  if (!batchState || batchState.failures.length === 0) {
    return null;
  }
  const retryItems = batchState.failures.map((failure) => ({
    fileHash: failure.fileHash,
    fileName: failure.fileName,
    fileSize: failure.fileSize,
    source: failure.source,
  }));
  return startBatchDownload(retryItems, {
    concurrency: DEFAULT_BATCH_CONCURRENCY,
    retryTimes: DEFAULT_BATCH_RETRIES,
  });
}

/**
 * Clears the current batch download snapshot.
 */
function clearBatchState(): void {
  batchState = null;
}

/**
 * Pauses an active downloading or streaming task.
 */
function pauseDownload(id: string): void {
  const task = getTask(id);

  if (
    !task ||
    (task.status !== "downloading" &&
      task.status !== "streaming" &&
      task.status !== "writing")
  ) {
    return;
  }

  task.abortController?.abort();
  updateTask(id, {
    status: "paused",
    abortController: null,
  });
}

/**
 * Resumes a paused download task.
 */
async function resumeDownload(id: string): Promise<void> {
  const task = getTask(id);
  if (!task || task.status !== "paused") return;

  updateTask(id, { status: "pending", error: null });

  const updatedTask = getTask(id);
  if (!updatedTask) return;

  dispatchDownloadTask(updatedTask, executorContext);
}

/**
 * Cancels a download task and removes its persisted state.
 */
async function cancelDownload(id: string): Promise<void> {
  const task = getTask(id);
  if (!task) return;

  task.abortController?.abort();

  updateTask(id, {
    status: "cancelled",
    abortController: null,
  });

  await clearTaskData(id);
  downloadedChunksMap.delete(id);
}

/**
 * Retries a failed or cancelled download task.
 */
async function retryDownload(id: string): Promise<void> {
  const task = getTask(id);
  if (!task || !["failed", "cancelled"].includes(task.status)) return;

  updateTask(id, {
    status: "pending",
    error: null,
    downloadedChunks: 0,
    progress: 0,
    downloadMetrics: null,
  });

  const updatedTask = getTask(id);
  if (!updatedTask) return;

  dispatchDownloadTask(updatedTask, executorContext);
}

/**
 * Restarts an eligible failed task only after explicit user confirmation of legacy recovery.
 */
async function confirmLegacyDownload(id: string): Promise<void> {
  const task = getTask(id);
  if (!task || task.status !== "failed" || !task.legacyRecoveryAllowed) {
    return;
  }

  updateTask(id, {
    status: "pending",
    error: null,
    downloadedChunks: 0,
    progress: 0,
    downloadMetrics: null,
    legacyRecoveryConfirmed: true,
  });

  const updatedTask = getTask(id);
  if (updatedTask) {
    dispatchDownloadTask(updatedTask, executorContext);
  }
}

/**
 * Removes a task from the list and cleans up persisted chunks.
 */
async function removeTask(id: string): Promise<void> {
  const task = getTask(id);
  if (!task) return;

  if (
    task.status === "downloading" ||
    task.status === "fetching_urls" ||
    task.status === "streaming" ||
    task.status === "writing"
  ) {
    task.abortController?.abort();
  }

  await clearTaskData(id);
  downloadedChunksMap.delete(id);

  tasks = tasks.filter((t) => t.id !== id);
}

/**
 * Clears all completed tasks from the task list.
 */
function clearCompleted(): void {
  const completedIds = completedTasks.map((t) => t.id);
  tasks = tasks.filter((t) => t.status !== "completed");

  completedIds.forEach((id) => {
    downloadedChunksMap.delete(id);
  });
}

/**
 * Clears all in-memory and persisted download state for the active browser profile.
 */
async function clearAllDownloads(): Promise<void> {
  for (const task of tasks) {
    if (
      task.status === "downloading" ||
      task.status === "fetching_urls" ||
      task.status === "streaming" ||
      task.status === "writing"
    ) {
      task.abortController?.abort();
    }
  }

  tasks = [];
  batchState = null;
  downloadedChunksMap.clear();
  initialized = false;
  await clearAllDownloadData();
}

/**
 * Restores pending download tasks from IndexedDB for the matching auth context.
 */
async function restoreTasks(): Promise<void> {
  if (!browser || initialized) return;

  try {
    await cleanupExpiredData();

    const persistedTasks = await getPendingTasks();
    const authContextHash = await getAuthContextHash();

    for (const pt of persistedTasks) {
      if (!authContextHash || pt.authContextHash !== authContextHash) {
        await clearTaskData(pt.id);
        continue;
      }

      if (tasks.find((t) => t.id === pt.id)) continue;

      const chunks = await getChunks(pt.id);

      const task: DownloadTask = {
        id: pt.id,
        fileHash: pt.fileHash,
        fileName: pt.fileName,
        fileSize: pt.fileSize,
        contentType: pt.contentType,
        status: "paused",
        error: null,
        totalChunks: pt.totalChunks,
        downloadedChunks: chunks.size,
        progress:
          pt.totalChunks > 0
            ? Math.round((chunks.size / pt.totalChunks) * 100)
            : 0,
        presignedUrls: [],
        urlsFetchedAt: null,
        chunks: Array.from({ length: pt.totalChunks }, (_, i) => ({
          index: i,
          status: chunks.has(i) ? ("completed" as const) : ("pending" as const),
          retryCount: 0,
        })),
        encryptionAlgorithm: null,
        source: pt.source,
        createdAt: pt.createdAt,
        startedAt: null,
        completedAt: null,
        abortController: null,
        // Restored tasks use in-memory strategy because streaming cannot resume partial chunks.
        strategy: "inmemory",
        downloadMetadata: null,
        downloadMetrics: null,
        legacyRecoveryAllowed: false,
        legacyRecoveryConfirmed: false,
      };

      tasks = [...tasks, task];
      downloadedChunksMap.set(pt.id, chunks);
    }

    initialized = true;
  } catch (error) {
    console.error("Failed to restore download tasks:", error);
    initialized = true;
  }
}

/**
 * Sets concurrent download limit (clamped between 1 and 10).
 */
function setConcurrency(value: number): void {
  concurrency = Math.max(1, Math.min(10, value));
}

// ===== Network Status Handling =====

if (browser) {
  window.addEventListener("online", () => {
    // Could auto-resume paused tasks here if desired
  });

  window.addEventListener("offline", () => {
    activeTasks.forEach((t) => {
      pauseDownload(t.id);
      updateTask(t.id, { error: "network_offline" });
    });
  });
}

// ===== Export Hook =====

/**
 * Exposes reactive download state and task control actions.
 */
export function useDownload() {
  return {
    get tasks() {
      return tasks;
    },
    get isDownloading() {
      return activeTasks.length > 0;
    },
    get pendingTasks() {
      return pendingTasks;
    },
    get activeTasks() {
      return activeTasks;
    },
    get streamingTasks() {
      return streamingTasks;
    },
    get pausedTasks() {
      return pausedTasks;
    },
    get completedTasks() {
      return completedTasks;
    },
    get failedTasks() {
      return failedTasks;
    },
    get concurrency() {
      return concurrency;
    },
    get initialized() {
      return initialized;
    },
    get batchState() {
      return batchState;
    },
    startDownload,
    startBatchDownload,
    retryBatchFailed,
    clearBatchState,
    pauseDownload,
    resumeDownload,
    cancelDownload,
    retryDownload,
    confirmLegacyDownload,
    removeTask,
    clearCompleted,
    clearAllDownloads,
    restoreTasks,
    setConcurrency,
    checkFileSize,
    canUseStreaming,
  };
}
