/**
 * Bounded in-memory, File System Access streaming, and strategy dispatch helpers.
 */
import { arrayToBlob, downloadBlob } from "$utils/crypto";
import {
  executeBoundedDownload,
  executeLegacyFallbackDownload,
} from "$utils/boundedDownloader";
import {
  DownloadMetricsTracker,
  type DownloadStreamMetrics,
} from "$utils/downloadMetrics";
import {
  createFileSystemDownloadSink,
  MemoryDownloadSink,
  type DownloadSink,
} from "$utils/downloadSink";
import {
  saveTask,
  clearTaskData,
  type PersistedDownloadTask,
} from "$utils/downloadStorage";
import { MAX_SAFE_INMEMORY_SIZE } from "$utils/fileSize";
import {
  consumeFetchedDownloadKey,
  fetchPresignedUrls,
  getAuthContextHash,
  isPlainDownload,
  refreshBoundedDownloadMetadata,
} from "./downloadMetadata";
import {
  LegacyDownloadConfirmationRequiredError,
  UNSUPPORTED_LARGE_DOWNLOAD_MESSAGE,
  type DownloadExecutorContext,
  type DownloadTask,
  type PresignedUrlMetadata,
} from "./downloadTypes";

async function transferDownloadParts(
  task: DownloadTask,
  fetchedKeyContext: PresignedUrlMetadata,
  sink: DownloadSink,
  metricsTracker: DownloadMetricsTracker,
  signal: AbortSignal,
  progressStatus: "downloading" | "streaming",
  ctx: DownloadExecutorContext,
): Promise<DownloadStreamMetrics> {
  const consumedInitialKey = await consumeFetchedDownloadKey(fetchedKeyContext);
  const { updateTask } = ctx;
  const totalChunks = fetchedKeyContext.decryptInfo.chunkCount;
  const onPartComplete = (completed: number, total: number) => {
    updateTask(task.id, {
      status: progressStatus,
      downloadedChunks: completed,
      progress: Math.round((completed / total) * 100),
    });
  };
  const transferOptions = fetchedKeyContext.metadata
    ? {
        kind: "bounded" as const,
        options: {
          metadata: fetchedKeyContext.metadata,
          initialKey: consumedInitialKey,
          expectedFileHash: task.fileHash,
          sink,
          metrics: metricsTracker,
          signal,
          refreshMetadata: () =>
            refreshBoundedDownloadMetadata(task, updateTask),
          onPartComplete,
        },
      }
    : {
        kind: "legacy" as const,
        options: {
          urls: fetchedKeyContext.urls,
          fileSize: fetchedKeyContext.decryptInfo.fileSize,
          totalChunks,
          initialKey: consumedInitialKey,
          encrypted: !isPlainDownload(fetchedKeyContext.encryptionAlgorithm),
          sink,
          signal,
          metrics: metricsTracker,
          onPartComplete,
        },
      };

  try {
    const metrics: DownloadStreamMetrics =
      transferOptions.kind === "bounded"
        ? await executeBoundedDownload(transferOptions.options)
        : await executeLegacyFallbackDownload(transferOptions.options);

    if (signal.aborted) {
      throw new Error("Download cancelled");
    }
    return metrics;
  } finally {
    transferOptions.options.initialKey = null;
    fetchedKeyContext.legacyInitialKey = null;
    if (fetchedKeyContext.metadata) {
      fetchedKeyContext.metadata.initialKey = undefined;
    }
  }
}

function handleExecutionFailure(
  task: DownloadTask,
  error: unknown,
  abortController: AbortController,
  metricsTracker: DownloadMetricsTracker | null,
  allowPickerAbort: boolean,
  ctx: DownloadExecutorContext,
): void {
  const err = error as Error;
  const requiresLegacyConfirmation =
    error instanceof LegacyDownloadConfirmationRequiredError;

  if (abortController.signal.aborted || err.message === "Download cancelled") {
    const currentTask = ctx.getTask(task.id);
    if (currentTask?.status !== "paused") {
      ctx.updateTask(task.id, {
        status: "cancelled",
        abortController: null,
        downloadMetrics: metricsTracker?.snapshot() ?? null,
      });
    }
    return;
  }

  if (allowPickerAbort && err.name === "AbortError") {
    ctx.updateTask(task.id, {
      status: "cancelled",
      abortController: null,
    });
    return;
  }

  ctx.updateTask(task.id, {
    status: "failed",
    error: err.message,
    abortController: null,
    downloadMetrics: metricsTracker?.snapshot() ?? null,
    legacyRecoveryAllowed: requiresLegacyConfirmation
      ? true
      : task.legacyRecoveryAllowed,
  });
}

async function fetchAndApplyMetadata(
  task: DownloadTask,
  ctx: DownloadExecutorContext,
  persistResumeRecord: boolean,
): Promise<PresignedUrlMetadata> {
  const authContextHash = persistResumeRecord
    ? await getAuthContextHash()
    : null;
  ctx.updateTask(task.id, { status: "fetching_urls" });

  const fetched = await fetchPresignedUrls(task);
  const { urls, decryptInfo, encryptionAlgorithm, metadata } = fetched;

  ctx.updateTask(task.id, {
    presignedUrls: urls,
    urlsFetchedAt: Date.now(),
    encryptionAlgorithm,
    totalChunks: decryptInfo.chunkCount,
    contentType: decryptInfo.contentType,
    fileName: decryptInfo.fileName,
    fileSize: decryptInfo.fileSize,
    downloadMetadata: metadata,
    chunks: Array.from({ length: decryptInfo.chunkCount }, (_, i) => ({
      index: i,
      status: "pending" as const,
      retryCount: 0,
    })),
  });

  if (persistResumeRecord && authContextHash) {
    const persistedTask: PersistedDownloadTask = {
      id: task.id,
      fileHash: task.fileHash,
      fileName: decryptInfo.fileName,
      fileSize: decryptInfo.fileSize,
      contentType: decryptInfo.contentType,
      totalChunks: decryptInfo.chunkCount,
      source: task.source,
      authContextHash,
      createdAt: task.createdAt,
    };
    await saveTask(persistedTask);
  }

  return fetched;
}

/**
 * Executes an in-memory bounded download (<= 64 MiB) and triggers browser Blob save.
 */
async function executeDownload(
  task: DownloadTask,
  ctx: DownloadExecutorContext,
): Promise<void> {
  const abortController = new AbortController();
  let metricsTracker: DownloadMetricsTracker | null = null;
  ctx.updateTask(task.id, { abortController });

  try {
    const fetched = await fetchAndApplyMetadata(task, ctx, true);
    const { decryptInfo } = fetched;
    const sink = new MemoryDownloadSink(
      decryptInfo.fileSize,
      MAX_SAFE_INMEMORY_SIZE,
    );
    metricsTracker = new DownloadMetricsTracker();
    ctx.updateTask(task.id, { status: "downloading" });

    const metrics = await transferDownloadParts(
      task,
      fetched,
      sink,
      metricsTracker,
      abortController.signal,
      "downloading",
      ctx,
    );

    downloadBlob(
      arrayToBlob(sink.getData(), decryptInfo.contentType),
      decryptInfo.fileName,
    );
    await clearTaskData(task.id);
    ctx.downloadedChunksMap.delete(task.id);
    ctx.updateTask(task.id, {
      status: "completed",
      progress: 100,
      downloadedChunks: decryptInfo.chunkCount,
      completedAt: Date.now(),
      abortController: null,
      downloadMetrics: metrics,
    });
  } catch (error) {
    handleExecutionFailure(
      task,
      error,
      abortController,
      metricsTracker,
      false,
      ctx,
    );
  }
}

/**
 * Executes a streaming download directly to disk via the File System Access API.
 */
async function executeStreamingDownload(
  task: DownloadTask,
  ctx: DownloadExecutorContext,
): Promise<void> {
  const abortController = new AbortController();
  let metricsTracker: DownloadMetricsTracker | null = null;
  ctx.updateTask(task.id, { abortController });

  try {
    // Prompt save picker immediately to preserve user activation.
    const showSaveFilePicker = (
      window as unknown as {
        showSaveFilePicker?: (options?: {
          suggestedName?: string;
        }) => Promise<unknown>;
      }
    ).showSaveFilePicker;

    if (!showSaveFilePicker) {
      throw new Error("Streaming download not supported in this browser");
    }

    const fileHandle = await showSaveFilePicker({
      suggestedName: task.fileName,
    });

    if (abortController.signal.aborted) {
      const currentTask = ctx.getTask(task.id);
      if (currentTask?.status !== "paused") {
        ctx.updateTask(task.id, {
          status: "cancelled",
          abortController: null,
        });
      }
      return;
    }

    const fetched = await fetchAndApplyMetadata(task, ctx, false);
    ctx.updateTask(task.id, {
      status: "streaming",
      startedAt: task.startedAt ?? Date.now(),
    });

    const sink = await createFileSystemDownloadSink(fileHandle);
    metricsTracker = new DownloadMetricsTracker();
    let metrics: Awaited<ReturnType<typeof transferDownloadParts>>;
    try {
      metrics = await transferDownloadParts(
        task,
        fetched,
        sink,
        metricsTracker,
        abortController.signal,
        "streaming",
        ctx,
      );
    } catch (transferError) {
      try {
        await sink.abort(transferError);
      } catch {
        // Preserve primary transfer error if sink was already aborted inside streamChunksToSink.
      }
      throw transferError;
    }

    ctx.updateTask(task.id, {
      status: "completed",
      progress: 100,
      completedAt: Date.now(),
      abortController: null,
      downloadMetrics: metrics,
    });
  } catch (error) {
    handleExecutionFailure(
      task,
      error,
      abortController,
      metricsTracker,
      true,
      ctx,
    );
  }
}

/**
 * Marks tasks that attempt an unbounded fallback as failed without entering Blob allocation.
 */
function rejectUnboundedDownload(
  taskId: string,
  ctx: DownloadExecutorContext,
  reason = UNSUPPORTED_LARGE_DOWNLOAD_MESSAGE,
): void {
  ctx.updateTask(taskId, {
    status: "failed",
    error: reason,
    abortController: null,
  });
}

/**
 * Dispatches a download task according to strategy, browser capability, and in-memory bounds.
 */
export function dispatchDownloadTask(
  task: DownloadTask,
  ctx: DownloadExecutorContext,
): void {
  if (task.strategy === "backend_proxy") {
    rejectUnboundedDownload(task.id, ctx);
    return;
  }

  if (task.strategy === "streaming") {
    if (ctx.canUseStreaming()) {
      void executeStreamingDownload(task, ctx);
      return;
    }
    if (
      Number.isSafeInteger(task.fileSize) &&
      task.fileSize > 0 &&
      task.fileSize <= MAX_SAFE_INMEMORY_SIZE
    ) {
      void executeDownload(task, ctx);
      return;
    }
    rejectUnboundedDownload(task.id, ctx);
    return;
  }

  if (task.fileSize > MAX_SAFE_INMEMORY_SIZE) {
    rejectUnboundedDownload(task.id, ctx);
    return;
  }
  void executeDownload(task, ctx);
}
