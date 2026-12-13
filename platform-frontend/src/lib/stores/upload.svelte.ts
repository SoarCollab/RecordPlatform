/**
 * Upload Manager Store
 * Manages chunked direct and resume-capable file uploads with live server progress tracking.
 */
import * as uploadApi from "$api/endpoints/upload";
import {
  buildDirectUploadParts,
  calculateChunks,
  calculateOptimalChunkSize,
  generateUploadId,
  hasCompleteDirectUploadEvidence,
} from "./upload/uploadHelpers";
import {
  cleanupDirectSessionBeforeFreshRetry,
  retryDirectCompletion,
  uploadChunks,
  uploadDirectParts,
} from "./upload/uploadChunkWorkers";
import { createUploadProgressPoller } from "./upload/uploadProgressPoller";
import {
  MAX_CONCURRENT_UPLOADS,
  type AddFileOptions,
  type UploadStatus,
  type UploadStoreContext,
  type UploadTask,
} from "./upload/uploadTypes";

export type { AddFileOptions, UploadStatus, UploadTask };

// ===== State =====

let tasks = $state<UploadTask[]>([]);
const uploadedChunkSets = new Map<string, Set<number>>();

// ===== Derived =====

const pendingTasks = $derived(tasks.filter((t) => t.status === "pending"));
const activeTasks = $derived(tasks.filter((t) => t.status === "uploading"));
const processingTasks = $derived(
  tasks.filter((t) => t.status === "processing"),
);
const completedTasks = $derived(tasks.filter((t) => t.status === "completed"));
const failedTasks = $derived(tasks.filter((t) => t.status === "failed"));
const cancelledTasks = $derived(tasks.filter((t) => t.status === "cancelled"));
const totalProgress = $derived(
  tasks.length > 0
    ? Math.round(
        tasks.reduce((sum, t) => {
          const visibleProgress =
            t.status === "processing" ? t.processProgress : t.progress;
          return sum + visibleProgress;
        }, 0) / tasks.length,
      )
    : 0,
);

// ===== Internal Helpers =====

function getTask(id: string): UploadTask | undefined {
  return tasks.find((t) => t.id === id);
}

function updateTask(id: string, updates: Partial<UploadTask>): void {
  tasks = tasks.map((t) => (t.id === id ? { ...t, ...updates } : t));
}

function markTaskFailed(
  id: string,
  err: unknown,
  fallbackMessage: string,
): void {
  poller.stopProgressPolling(id);
  updateTask(id, {
    status: "failed",
    error: err instanceof Error ? err.message : fallbackMessage,
    endTime: Date.now(),
  });
}

function markTaskProcessing(id: string, task: UploadTask): void {
  updateTask(id, {
    status: "processing",
    progress: 100,
    processProgress: Math.max(task.processProgress, 0),
    serverProgress: Math.max(task.serverProgress, 0),
  });
  poller.startProgressPolling(id, true);
}

const poller = createUploadProgressPoller({
  getTasks: () => tasks,
  getTask,
  updateTask,
  onTaskSessionExpired: markTaskFailed,
});

const storeContext: UploadStoreContext = {
  getTask,
  updateTask,
  uploadedChunkSets,
  markTaskFailed,
  markTaskProcessing,
};

// ===== Actions =====

/**
 * Adds a file upload task and starts it automatically when within concurrency limits.
 */
async function addFile(
  file: File,
  options: AddFileOptions = {},
): Promise<string> {
  const id = generateUploadId();
  const chunkSize = calculateOptimalChunkSize(file.size);
  const totalChunks = calculateChunks(file.size, chunkSize);
  const shouldAutoStart = options.autoStart ?? true;

  const task: UploadTask = {
    id,
    file,
    targetFileId: options.targetFileId ?? null,
    clientId: null,
    status: "pending",
    progress: 0,
    processProgress: 0,
    serverProgress: 0,
    uploadedChunks: [],
    directUpload: false,
    directParts: [],
    directCompletedParts: [],
    totalChunks,
    chunkSize,
    speed: 0,
    error: null,
    startTime: null,
    endTime: null,
  };

  tasks = [...tasks, task];

  if (shouldAutoStart && activeTasks.length < MAX_CONCURRENT_UPLOADS) {
    startUpload(id);
  }

  return id;
}

/**
 * Adds multiple upload tasks in batch.
 */
async function addFiles(
  files: File[],
  options?: AddFileOptions,
): Promise<string[]> {
  return Promise.all(files.map((f) => addFile(f, options)));
}

/**
 * Starts a pending upload task using direct S3 upload orchestration.
 */
async function startUpload(id: string): Promise<void> {
  const task = getTask(id);
  if (!task || task.status === "uploading") return;

  updateTask(id, {
    status: "uploading",
    startTime: Date.now(),
    error: null,
    processProgress: 0,
    serverProgress: 0,
  });

  try {
    const parts = await buildDirectUploadParts(
      task.file,
      task.chunkSize,
      task.totalChunks,
    );
    const result = await uploadApi.startDirectUpload({
      fileName: task.file.name,
      fileSize: task.file.size,
      contentType: task.file.type || "application/octet-stream",
      chunkSize: task.chunkSize,
      totalChunks: task.totalChunks,
      fileId: task.targetFileId ?? undefined,
      parts,
    });

    updateTask(id, {
      clientId: result.clientId,
      directUpload: true,
      directParts: result.parts,
      directCompletedParts: [],
      uploadedChunks: [],
      progress: 0,
      processProgress: 0,
      serverProgress: 0,
    });

    const taskAfterSessionCreation = getTask(id);
    if (
      !taskAfterSessionCreation ||
      taskAfterSessionCreation.status === "cancelled"
    ) {
      await uploadApi.abortDirectUpload(result.clientId);
      return;
    }
    if (taskAfterSessionCreation.status === "paused") {
      await uploadApi.pauseUpload(result.clientId);
      return;
    }
    if (taskAfterSessionCreation.status !== "uploading") {
      await uploadApi.abortDirectUpload(result.clientId);
      return;
    }

    poller.startProgressPolling(id, true);
    uploadedChunkSets.set(id, new Set());

    const activeDirectTask = getTask(id);
    if (!activeDirectTask || activeDirectTask.status !== "uploading") {
      return;
    }
    await uploadDirectParts(activeDirectTask, storeContext);

    const finalTask = getTask(id);
    if (finalTask?.status === "uploading") {
      await uploadApi.completeDirectUpload(finalTask.clientId!, {
        parts: finalTask.directCompletedParts,
      });
      markTaskProcessing(id, finalTask);
    }
  } catch (err) {
    markTaskFailed(id, err, "上传失败");
  }

  const next = tasks.find((t) => t.status === "pending");
  if (
    next &&
    tasks.filter((t) => t.status === "uploading").length <
      MAX_CONCURRENT_UPLOADS
  ) {
    void startUpload(next.id);
  }
}

/**
 * Pauses an active uploading task and halts progress polling.
 */
async function pauseUpload(id: string): Promise<void> {
  const task = getTask(id);
  if (!task || task.status !== "uploading") return;

  updateTask(id, { status: "paused" });
  poller.stopProgressPolling(id);

  try {
    if (task.clientId) {
      await uploadApi.pauseUpload(task.clientId);
    }
  } catch (error) {
    markTaskFailed(id, error, "暂停失败");
    throw error;
  }
}

/**
 * Resumes a paused upload task (either direct S3 or legacy proxy path).
 */
async function resumeUpload(id: string): Promise<void> {
  const task = getTask(id);
  if (!task || task.status !== "paused") return;

  try {
    if (task.clientId) {
      const result = await uploadApi.resumeUpload(task.clientId);
      if (!task.directUpload) {
        uploadedChunkSets.set(id, new Set(result.processedChunks));
        updateTask(id, {
          uploadedChunks: result.processedChunks,
          progress: Math.round(
            (result.processedChunks.length / task.totalChunks) * 100,
          ),
        });
      }
    }

    updateTask(id, { status: "uploading", error: null });
    poller.startProgressPolling(id, true);
    const resumedTask = getTask(id);
    if (!resumedTask || resumedTask.status !== "uploading") {
      return;
    }
    if (resumedTask.directUpload) {
      await uploadDirectParts(resumedTask, storeContext);
    } else {
      await uploadChunks(resumedTask, storeContext);
    }

    const finalTask = getTask(id);
    if (finalTask?.status === "uploading") {
      if (finalTask.directUpload) {
        await uploadApi.completeDirectUpload(finalTask.clientId!, {
          parts: finalTask.directCompletedParts,
        });
      } else {
        await uploadApi.completeUpload(finalTask.clientId!);
      }
      markTaskProcessing(id, finalTask);
    }
  } catch (err) {
    markTaskFailed(id, err, "恢复失败");
    throw err;
  }
}

/**
 * Cancels an upload task and notifies the backend session API if registered.
 */
async function cancelUpload(id: string): Promise<void> {
  const task = getTask(id);
  if (!task) return;

  updateTask(id, { status: "cancelled", endTime: Date.now() });
  poller.stopProgressPolling(id);

  if (task.clientId) {
    if (task.directUpload) {
      await uploadApi.abortDirectUpload(task.clientId);
    } else {
      await uploadApi.cancelUpload(task.clientId);
    }
  }
}

/**
 * Retries a failed or cancelled upload, reusing completed direct ETag evidence when available.
 */
async function retryUpload(id: string): Promise<void> {
  const task = getTask(id);
  if (!task || !["failed", "cancelled"].includes(task.status)) return;

  poller.stopProgressPolling(id);

  if (task.status === "failed" && hasCompleteDirectUploadEvidence(task)) {
    const outcome = await retryDirectCompletion(id, task, storeContext);
    if (outcome === "handled") {
      return;
    }
  }

  if (!(await cleanupDirectSessionBeforeFreshRetry(id, task, storeContext))) {
    return;
  }

  uploadedChunkSets.delete(id);

  updateTask(id, {
    status: "pending",
    progress: 0,
    processProgress: 0,
    serverProgress: 0,
    uploadedChunks: [],
    directUpload: false,
    directParts: [],
    directCompletedParts: [],
    clientId: null,
    speed: 0,
    startTime: null,
    endTime: null,
    error: null,
  });

  await startUpload(id);
}

/**
 * Removes a task from the list, cancelling it first if active.
 */
function removeTask(id: string): void {
  const task = getTask(id);
  if (task && ["uploading", "paused", "processing"].includes(task.status)) {
    cancelUpload(id);
  }

  poller.stopProgressPolling(id);
  tasks = tasks.filter((t) => t.id !== id);
  uploadedChunkSets.delete(id);
}

/**
 * Clears all completed tasks from the list.
 */
function clearCompleted(): void {
  const completedIds = tasks
    .filter((t) => t.status === "completed")
    .map((t) => t.id);
  tasks = tasks.filter((t) => t.status !== "completed");
  completedIds.forEach((id) => {
    poller.stopProgressPolling(id);
    uploadedChunkSets.delete(id);
  });
}

/**
 * Clears all failed and cancelled tasks from the list.
 */
function clearFailedAndCancelled(): void {
  const ids = tasks
    .filter((t) => t.status === "failed" || t.status === "cancelled")
    .map((t) => t.id);

  tasks = tasks.filter(
    (t) => t.status !== "failed" && t.status !== "cancelled",
  );

  ids.forEach((id) => {
    poller.stopProgressPolling(id);
    uploadedChunkSets.delete(id);
  });
}

/**
 * Sequentially retries all failed and cancelled tasks.
 */
async function retryAllFailedAndCancelled(): Promise<number> {
  const ids = tasks
    .filter((t) => t.status === "failed" || t.status === "cancelled")
    .map((t) => t.id);

  for (const id of ids) {
    await retryUpload(id);
  }

  return ids.length;
}

/**
 * Cancels all uploading, paused, and processing tasks.
 */
async function cancelAllActiveAndProcessing(): Promise<number> {
  const ids = tasks
    .filter(
      (t) =>
        t.status === "uploading" ||
        t.status === "paused" ||
        t.status === "processing",
    )
    .map((t) => t.id);

  for (const id of ids) {
    await cancelUpload(id);
  }

  return ids.length;
}

/**
 * Releases SSE listeners, visibility handlers, and active polling timers.
 */
function cleanup(): void {
  poller.cleanup();
}

// ===== Export Hook =====

/**
 * Exposes reactive upload state and task management actions.
 */
export function useUpload() {
  return {
    get tasks() {
      return tasks;
    },
    get isUploading() {
      return activeTasks.length > 0;
    },
    get pendingTasks() {
      return pendingTasks;
    },
    get activeTasks() {
      return activeTasks;
    },
    get processingTasks() {
      return processingTasks;
    },
    get completedTasks() {
      return completedTasks;
    },
    get failedTasks() {
      return failedTasks;
    },
    get cancelledTasks() {
      return cancelledTasks;
    },
    get totalProgress() {
      return totalProgress;
    },
    addFile,
    addFiles,
    startUpload,
    pauseUpload,
    resumeUpload,
    cancelUpload,
    retryUpload,
    retryAllFailedAndCancelled,
    cancelAllActiveAndProcessing,
    removeTask,
    clearCompleted,
    clearFailedAndCancelled,
    cleanup,
  };
}
