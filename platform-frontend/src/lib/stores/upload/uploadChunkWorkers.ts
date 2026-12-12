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

/**
 * Uploads remaining chunks through the legacy backend proxy path concurrently.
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

  const chunksToUpload: number[] = [];
  for (let i = 0; i < task.totalChunks; i++) {
    if (!chunkSet.has(i)) {
      chunksToUpload.push(i);
    }
  }

  let lastTime = Date.now();

  const uploadChunk = async (chunkNumber: number): Promise<void> => {
    const currentTask = ctx.getTask(task.id);
    if (!currentTask || currentTask.status !== "uploading") {
      return;
    }

    const start = chunkNumber * chunkSize;
    const end = Math.min(start + chunkSize, file.size);
    const chunk = file.slice(start, end);
    const chunkBytes = end - start;

    await uploadApi.uploadChunk(task.clientId!, chunkNumber, chunk);

    chunkSet.add(chunkNumber);

    const now = Date.now();
    const timeDiff = (now - lastTime) / 1000;
    const speed = timeDiff > 0 ? chunkBytes / timeDiff : 0;
    lastTime = now;

    const nextProgress = Math.round((chunkSet.size / task.totalChunks) * 100);
    const current = ctx.getTask(task.id);
    const nextServerProgress = Math.max(
      current?.serverProgress ?? 0,
      nextProgress,
    );

    ctx.updateTask(task.id, {
      uploadedChunks: Array.from(chunkSet),
      progress: nextProgress,
      serverProgress: nextServerProgress,
      speed,
    });
  };

  const queue = [...chunksToUpload];
  const workers: Promise<void>[] = [];

  const processQueue = async () => {
    while (queue.length > 0) {
      const currentTask = ctx.getTask(task.id);
      if (!currentTask || currentTask.status !== "uploading") {
        break;
      }

      const chunkNumber = queue.shift()!;
      await uploadChunk(chunkNumber);
    }
  };

  for (let i = 0; i < MAX_CONCURRENT_CHUNKS; i++) {
    workers.push(processQueue());
  }

  await Promise.all(workers);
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

  const chunksToUpload: number[] = [];
  for (let index = 0; index < task.totalChunks; index++) {
    if (!chunkSet.has(index)) {
      chunksToUpload.push(index);
    }
  }

  let lastTime = Date.now();

  const uploadPart = async (index: number): Promise<void> => {
    const currentTask = ctx.getTask(task.id);
    if (!currentTask || currentTask.status !== "uploading") {
      return;
    }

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
    const chunkBytes = end - start;
    const eTag = await uploadApi.uploadDirectPart(part.uploadUrl, chunk);

    chunkSet.add(index);
    completedParts.set(index, { index, eTag });

    const now = Date.now();
    const timeDiff = (now - lastTime) / 1000;
    const speed = timeDiff > 0 ? chunkBytes / timeDiff : 0;
    lastTime = now;

    const nextProgress = Math.round((chunkSet.size / task.totalChunks) * 100);
    const current = ctx.getTask(task.id);
    const nextServerProgress = Math.max(
      current?.serverProgress ?? 0,
      nextProgress,
    );

    ctx.updateTask(task.id, {
      uploadedChunks: Array.from(chunkSet).sort((a, b) => a - b),
      directCompletedParts: Array.from(completedParts.values()).sort(
        (a, b) => a.index - b.index,
      ),
      progress: nextProgress,
      serverProgress: nextServerProgress,
      speed,
    });
  };

  const queue = [...chunksToUpload];
  const workers: Promise<void>[] = [];

  const processQueue = async () => {
    while (queue.length > 0) {
      const currentTask = ctx.getTask(task.id);
      if (!currentTask || currentTask.status !== "uploading") {
        break;
      }

      const index = queue.shift()!;
      await uploadPart(index);
    }
  };

  for (let i = 0; i < MAX_CONCURRENT_CHUNKS; i++) {
    workers.push(processQueue());
  }

  await Promise.all(workers);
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
