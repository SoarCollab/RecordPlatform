/**
 * Concurrent chunked upload workers (direct S3 and legacy proxy) and session completion retries.
 */
import * as uploadApi from "$api/endpoints/upload";
import type { DirectUploadCompletePartRequest } from "$api/types";
import {
  isDirectAbortSessionGoneError,
  isDirectPartUrlExpired,
  isUploadSessionNotFoundError,
} from "./uploadHelpers";
import {
  MAX_CONCURRENT_CHUNKS,
  type DirectCompletionRetryOutcome,
  type UploadStoreContext,
  type UploadTask,
} from "./uploadTypes";

interface ChunkTransferResult {
  chunkBytes: number;
  extraUpdates?: Partial<UploadTask>;
}

/**
 * Executes pending chunk transfers using bounded concurrency while keeping upload progress,
 * speed metrics, and status-cancellation guards consistent across upload paths.
 */
async function runConcurrentChunkWorkers(
  task: UploadTask,
  chunkSet: Set<number>,
  ctx: UploadStoreContext,
  sortUploadedChunks: boolean,
  transferChunk: (index: number) => Promise<ChunkTransferResult>,
): Promise<void> {
  const queue: number[] = [];
  for (let index = 0; index < task.totalChunks; index++) {
    if (!chunkSet.has(index)) {
      queue.push(index);
    }
  }
  if (queue.length === 0) {
    return;
  }

  let lastTime = Date.now();
  const expectedClientId = task.clientId;
  const workerCount = Math.min(MAX_CONCURRENT_CHUNKS, queue.length);

  const processQueue = async (): Promise<void> => {
    while (queue.length > 0) {
      const currentTask = ctx.getTask(task.id);
      if (
        !currentTask ||
        currentTask.status !== "uploading" ||
        currentTask.clientId !== expectedClientId
      ) {
        break;
      }

      const index = queue.shift();
      if (index === undefined) {
        break;
      }

      const { chunkBytes, extraUpdates } = await transferChunk(index);
      const latestTask = ctx.getTask(task.id);
      if (
        !latestTask ||
        latestTask.status !== "uploading" ||
        latestTask.clientId !== expectedClientId
      ) {
        break;
      }

      chunkSet.add(index);

      const now = Date.now();
      const timeDiff = (now - lastTime) / 1000;
      const speed = timeDiff > 0 ? chunkBytes / timeDiff : 0;
      lastTime = now;

      const nextProgress = Math.round((chunkSet.size / task.totalChunks) * 100);
      const nextServerProgress = Math.max(
        latestTask.serverProgress ?? 0,
        nextProgress,
      );
      const uploadedChunks = Array.from(chunkSet);
      if (sortUploadedChunks) {
        uploadedChunks.sort((a, b) => a - b);
      }

      ctx.updateTask(task.id, {
        uploadedChunks,
        progress: nextProgress,
        serverProgress: nextServerProgress,
        speed,
        ...extraUpdates,
      });
    }
  };

  await Promise.all(Array.from({ length: workerCount }, () => processQueue()));
}

/**
 * Uploads remaining chunks through the legacy backend proxy path concurrently.
 * Retained only to drain resumed legacy proxy upload sessions until Wave E5 removal.
 */
export async function uploadChunks(
  task: UploadTask,
  ctx: UploadStoreContext,
): Promise<void> {
  if (!task.clientId) return;

  const chunkSize = task.chunkSize;
  const file = task.file;

  if (!ctx.uploadedChunkSets.has(task.id)) {
    ctx.uploadedChunkSets.set(task.id, new Set(task.uploadedChunks));
  }
  const chunkSet = ctx.uploadedChunkSets.get(task.id)!;

  await runConcurrentChunkWorkers(
    task,
    chunkSet,
    ctx,
    false,
    async (chunkNumber) => {
      const start = chunkNumber * chunkSize;
      const end = Math.min(start + chunkSize, file.size);
      const chunk = file.slice(start, end);
      await uploadApi.uploadChunk(task.clientId!, chunkNumber, chunk);
      return { chunkBytes: end - start };
    },
  );
}

/**
 * Uploads remaining direct-to-S3 parts concurrently using presigned URLs.
 */
export async function uploadDirectParts(
  task: UploadTask,
  ctx: UploadStoreContext,
): Promise<void> {
  if (!task.clientId) return;

  const chunkSize = task.chunkSize;
  const file = task.file;
  const partsByIndex = new Map(
    task.directParts.map((part) => [part.index, part]),
  );
  const completedParts = new Map<number, DirectUploadCompletePartRequest>(
    task.directCompletedParts.map((part) => [part.index, part]),
  );

  if (!ctx.uploadedChunkSets.has(task.id)) {
    ctx.uploadedChunkSets.set(
      task.id,
      new Set([
        ...task.uploadedChunks,
        ...task.directCompletedParts.map((part) => part.index),
      ]),
    );
  }
  const chunkSet = ctx.uploadedChunkSets.get(task.id)!;

  await runConcurrentChunkWorkers(task, chunkSet, ctx, true, async (index) => {
    const part = partsByIndex.get(index);
    if (!part) {
      throw new Error(`缺少直传分片 URL: ${index}`);
    }
    if (isDirectPartUrlExpired(part)) {
      throw new Error("直传 URL 已过期，请重试上传");
    }

    const start = index * chunkSize;
    const end = Math.min(start + chunkSize, file.size);
    const chunk = file.slice(start, end);
    const eTag = await uploadApi.uploadDirectPart(part.uploadUrl, chunk);

    completedParts.set(index, { index, eTag });

    return {
      chunkBytes: end - start,
      extraUpdates: {
        directCompletedParts: Array.from(completedParts.values()).sort(
          (a, b) => a.index - b.index,
        ),
      },
    };
  });
}

/**
 * Retries direct upload finalization using existing clientId and collected ETag parts.
 */
export async function retryDirectCompletion(
  id: string,
  task: UploadTask,
  ctx: UploadStoreContext,
): Promise<DirectCompletionRetryOutcome> {
  const clientId = task.clientId;
  if (!clientId) {
    return "session-missing";
  }

  ctx.updateTask(id, {
    status: "uploading",
    error: null,
    endTime: null,
  });

  try {
    await uploadApi.completeDirectUpload(clientId, {
      parts: task.directCompletedParts,
    });
  } catch (error) {
    if (isUploadSessionNotFoundError(error)) {
      return "session-missing";
    }
    ctx.markTaskFailed(id, error, "完成上传失败");
    return "handled";
  }

  const currentTask = ctx.getTask(id);
  if (currentTask?.status === "uploading") {
    ctx.markTaskProcessing(id, currentTask);
  }
  return "handled";
}

/**
 * Aborts an obsolete direct upload session before initiating a fresh retry.
 */
export async function cleanupDirectSessionBeforeFreshRetry(
  id: string,
  task: UploadTask,
  ctx: UploadStoreContext,
): Promise<boolean> {
  if (!task.directUpload || !task.clientId) {
    return true;
  }

  try {
    await uploadApi.abortDirectUpload(task.clientId);
    return true;
  } catch (error) {
    if (isDirectAbortSessionGoneError(error)) {
      return true;
    }
    ctx.markTaskFailed(id, error, "清理旧直传会话失败");
    return false;
  }
}
