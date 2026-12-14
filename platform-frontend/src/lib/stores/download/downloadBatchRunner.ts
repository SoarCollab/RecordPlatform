/**
 * Concurrent batch download queue, retry backoff, and metrics reporting helpers.
 */
import * as fileApi from "$api/endpoints/files";
import type { DownloadSource } from "$utils/downloadStorage";
import {
  buildBatchMetricsPayload,
  calculateRetryCount,
} from "$utils/downloadBatchMetrics";
import {
  DEFAULT_BATCH_CONCURRENCY,
  DEFAULT_BATCH_RETRIES,
  MAX_BATCH_FILES,
  type BatchDownloadFailure,
  type BatchDownloadItem,
  type BatchDownloadState,
  type DownloadTask,
} from "./downloadTypes";

export interface BatchRunnerContext {
  getTask: (id: string) => DownloadTask | undefined;
  getBatchState: () => BatchDownloadState | null;
  setBatchState: (state: BatchDownloadState | null) => void;
  startDownload: (
    fileHash: string,
    fileName: string,
    source?: DownloadSource,
    fileSize?: number,
  ) => Promise<string>;
  retryDownload: (id: string) => Promise<void>;
}

function generateBatchId(): string {
  return `batch-${Date.now()}-${Math.random().toString(36).slice(2, 9)}`;
}

async function sleep(ms: number): Promise<void> {
  await new Promise((resolve) => setTimeout(resolve, ms));
}

function getTaskFailureReason(
  taskId: string,
  getTask: (id: string) => DownloadTask | undefined,
): string {
  const task = getTask(taskId);
  if (!task) return "任务不存在";
  return task.error ?? "下载失败";
}

async function waitForTaskTerminal(
  taskId: string,
  getTask: (id: string) => DownloadTask | undefined,
): Promise<DownloadTask | undefined> {
  while (true) {
    const task = getTask(taskId);
    if (!task) return undefined;
    if (
      task.status === "completed" ||
      task.status === "failed" ||
      task.status === "cancelled" ||
      task.status === "paused"
    ) {
      return task;
    }
    await sleep(120);
  }
}

async function reportBatchMetricsInBackground(
  snapshot: BatchDownloadState,
  retryCount: number,
): Promise<void> {
  try {
    const payload = buildBatchMetricsPayload(snapshot, retryCount);
    await fileApi.reportBatchDownloadMetrics(payload);
  } catch (error) {
    console.warn("[download-batch-metrics] report failed", error);
  }
}

async function executeBatchItem(
  item: BatchDownloadItem,
  retryTimes: number,
  ctx: BatchRunnerContext,
): Promise<
  | { success: true; attempts: number }
  | { success: false; reason: string; attempts: number }
> {
  let taskId: string | null = null;
  let attempts = 0;

  while (attempts <= retryTimes) {
    attempts++;
    try {
      if (!taskId) {
        taskId = await ctx.startDownload(
          item.fileHash,
          item.fileName,
          item.source ?? { type: "owned" },
          item.fileSize,
        );
      } else {
        await ctx.retryDownload(taskId);
      }

      const terminalTask = await waitForTaskTerminal(taskId, ctx.getTask);
      if (terminalTask?.status === "completed") {
        return { success: true, attempts };
      }
      if (
        terminalTask?.status === "paused" ||
        terminalTask?.status === "cancelled"
      ) {
        const defaultReason =
          terminalTask.status === "paused" ? "下载已暂停" : "下载已取消";
        return {
          success: false,
          reason: terminalTask.error ?? defaultReason,
          attempts,
        };
      }
    } catch (error) {
      if (attempts > retryTimes) {
        const reason = (error as Error).message || "下载失败";
        return { success: false, reason, attempts };
      }
    }

    if (attempts <= retryTimes) {
      const backoff = 500 * 2 ** (attempts - 1);
      await sleep(backoff);
    }
  }

  const fallbackReason = taskId
    ? getTaskFailureReason(taskId, ctx.getTask)
    : "下载失败";
  return { success: false, reason: fallbackReason, attempts };
}

/**
 * Runs a bounded-concurrency batch download across the provided items with exponential retry backoff.
 */
export async function runBatchDownload(
  items: BatchDownloadItem[],
  options: { concurrency?: number; retryTimes?: number } | undefined,
  ctx: BatchRunnerContext,
): Promise<BatchDownloadState> {
  if (items.length === 0) {
    throw new Error("至少选择一个文件");
  }
  if (items.length > MAX_BATCH_FILES) {
    throw new Error(`批量下载文件数不能超过 ${MAX_BATCH_FILES} 个`);
  }
  if (ctx.getBatchState()?.status === "running") {
    throw new Error("已有批量下载正在执行");
  }

  const batchId = generateBatchId();
  const batchConcurrency = Math.max(
    1,
    Math.min(10, options?.concurrency ?? DEFAULT_BATCH_CONCURRENCY),
  );
  const retryTimes = Math.max(0, options?.retryTimes ?? DEFAULT_BATCH_RETRIES);
  const queue = [...items];
  const failures: BatchDownloadFailure[] = [];
  let cursor = 0;
  let activeCount = 0;
  let completedCount = 0;
  let successCount = 0;
  let totalRetryCount = 0;

  const updateBatchProgress = (): void => {
    const current = ctx.getBatchState();
    if (!current) return;
    ctx.setBatchState({
      ...current,
      activeCount,
      completedCount,
      successCount,
      failedCount: failures.length,
      failures: [...failures],
    });
  };

  ctx.setBatchState({
    id: batchId,
    status: "running",
    total: queue.length,
    completedCount: 0,
    activeCount: 0,
    successCount: 0,
    failedCount: 0,
    failures: [],
    startedAt: Date.now(),
    completedAt: null,
  });

  const worker = async (): Promise<void> => {
    while (true) {
      const index = cursor++;
      if (index >= queue.length) {
        return;
      }
      const item = queue[index];
      activeCount++;
      updateBatchProgress();

      const result = await executeBatchItem(item, retryTimes, ctx);
      totalRetryCount += calculateRetryCount(result.attempts);

      activeCount--;
      completedCount++;
      if (result.success) {
        successCount++;
      } else {
        failures.push({
          ...item,
          reason: result.reason,
          attempts: result.attempts,
        });
      }
      updateBatchProgress();
    }
  };

  const workers = Array.from(
    { length: Math.min(batchConcurrency, queue.length) },
    () => worker(),
  );

  await Promise.all(workers);
  updateBatchProgress();

  const currentBatch = ctx.getBatchState();
  if (currentBatch) {
    const completedSnapshot: BatchDownloadState = {
      ...currentBatch,
      status: "completed",
      completedAt: Date.now(),
    };
    ctx.setBatchState(completedSnapshot);
    void reportBatchMetricsInBackground(completedSnapshot, totalRetryCount);
    return completedSnapshot;
  }

  throw new Error("批量下载状态异常");
}
