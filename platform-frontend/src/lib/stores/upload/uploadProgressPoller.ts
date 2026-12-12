/**
 * SSE subscription, visibility change syncing, and server progress polling for uploads.
 */
import { browser } from "$app/environment";
import * as uploadApi from "$api/endpoints/upload";
import { useSSE } from "$stores/sse.svelte";
import { isUploadSessionNotFoundError } from "./uploadHelpers";
import {
  HIDDEN_POLL_INTERVAL_MS,
  UPLOAD_SESSION_EXPIRED_MESSAGE,
  VISIBLE_POLL_INTERVAL_MS,
  type UploadTask,
} from "./uploadTypes";

export interface UploadProgressPollerParams {
  getTasks: () => UploadTask[];
  getTask: (id: string) => UploadTask | undefined;
  updateTask: (id: string, updates: Partial<UploadTask>) => void;
  onTaskSessionExpired: (id: string, err: unknown, fallback: string) => void;
}

export interface UploadProgressPoller {
  startProgressPolling: (id: string, immediate?: boolean) => void;
  stopProgressPolling: (id: string) => void;
  cleanup: () => void;
}

/**
 * Creates a coordinator for upload server progress polling, visibility sync, and SSE triggers.
 */
export function createUploadProgressPoller(
  params: UploadProgressPollerParams,
): UploadProgressPoller {
  const sse = useSSE();
  let unsubscribeSSE: (() => void) | null = null;
  let visibilityListenerBound = false;
  let visibilityHandler: (() => void) | null = null;
  const progressPollTimeouts = new Map<string, ReturnType<typeof setTimeout>>();

  function isPageVisible(): boolean {
    return browser && document.visibilityState === "visible";
  }

  function ensureSideEffectsInitialized(): void {
    if (!browser) return;

    if (!visibilityListenerBound) {
      visibilityHandler = () => {
        if (document.visibilityState === "visible") {
          for (const t of params.getTasks()) {
            if (
              t.clientId &&
              (t.status === "uploading" || t.status === "processing")
            ) {
              startProgressPolling(t.id, true);
            }
          }
        }
      };
      document.addEventListener("visibilitychange", visibilityHandler);
      visibilityListenerBound = true;
    }

    if (!unsubscribeSSE) {
      unsubscribeSSE = sse.subscribe((message) => {
        if (
          message.type === "file-record-success" ||
          message.type === "file-record-failed"
        ) {
          for (const t of params.getTasks()) {
            if (t.clientId && t.status === "processing") {
              startProgressPolling(t.id, true);
            }
          }
        }
      });
    }
  }

  function stopProgressPolling(id: string): void {
    const timeout = progressPollTimeouts.get(id);
    if (timeout) {
      clearTimeout(timeout);
      progressPollTimeouts.delete(id);
    }
  }

  function scheduleNextPoll(id: string): void {
    stopProgressPolling(id);

    const delay = isPageVisible()
      ? VISIBLE_POLL_INTERVAL_MS
      : HIDDEN_POLL_INTERVAL_MS;
    const timeout = setTimeout(() => {
      void pollServerProgress(id);
    }, delay);
    progressPollTimeouts.set(id, timeout);
  }

  async function pollServerProgress(id: string): Promise<void> {
    const task = params.getTask(id);
    if (!task?.clientId) {
      stopProgressPolling(id);
      return;
    }

    if (!(task.status === "uploading" || task.status === "processing")) {
      stopProgressPolling(id);
      return;
    }

    try {
      const progress = await uploadApi.getUploadProgress(task.clientId);
      const nextProgress = Math.max(task.progress, progress.uploadProgress);

      params.updateTask(id, {
        progress: nextProgress,
        processProgress: progress.processProgress,
        serverProgress: progress.progress,
      });

      if (
        task.status === "processing" &&
        (progress.status === "completed" ||
          progress.progress >= 100 ||
          progress.processProgress >= 100)
      ) {
        params.updateTask(id, {
          status: "completed",
          progress: 100,
          processProgress: 100,
          serverProgress: 100,
          endTime: Date.now(),
        });
        stopProgressPolling(id);
        return;
      }
    } catch (error) {
      if (isUploadSessionNotFoundError(error)) {
        params.onTaskSessionExpired(
          id,
          new Error(UPLOAD_SESSION_EXPIRED_MESSAGE),
          UPLOAD_SESSION_EXPIRED_MESSAGE,
        );
        return;
      }
      // Continue retrying on transient polling errors.
    }

    scheduleNextPoll(id);
  }

  function startProgressPolling(id: string, immediate: boolean = false): void {
    ensureSideEffectsInitialized();

    if (immediate) {
      stopProgressPolling(id);
      void pollServerProgress(id);
      return;
    }

    scheduleNextPoll(id);
  }

  function cleanup(): void {
    if (unsubscribeSSE) {
      unsubscribeSSE();
      unsubscribeSSE = null;
    }
    if (visibilityHandler) {
      document.removeEventListener("visibilitychange", visibilityHandler);
      visibilityHandler = null;
      visibilityListenerBound = false;
    }
    for (const [id] of progressPollTimeouts) {
      stopProgressPolling(id);
    }
  }

  return {
    startProgressPolling,
    stopProgressPolling,
    cleanup,
  };
}
