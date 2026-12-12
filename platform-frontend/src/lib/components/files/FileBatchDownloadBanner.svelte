<script lang="ts">
  import * as Card from "$components/ui/card";
  import { Button } from "$components/ui/button";
  import type { BatchDownloadState } from "$stores/download.svelte";

  interface Props {
    batchState: BatchDownloadState | null;
    isRetryingFailed: boolean;
    onRetryFailed: () => void;
    onClearBatch: () => void;
  }

  let { batchState, isRetryingFailed, onRetryFailed, onClearBatch }: Props =
    $props();
</script>

{#if batchState}
  <Card.Root
    class="border-sky-200 bg-sky-50/40 dark:border-sky-900 dark:bg-sky-950/20"
  >
    <Card.Content class="space-y-3 p-4">
      <div class="flex flex-wrap items-center justify-between gap-2">
        <div class="text-sm">
          批次状态：{batchState.status === "running" ? "执行中" : "已完成"}，
          成功 {batchState.successCount}， 失败 {batchState.failedCount}
        </div>
        <div class="flex gap-2">
          {#if batchState.status === "completed" && batchState.failedCount > 0}
            <Button
              size="sm"
              variant="outline"
              onclick={onRetryFailed}
              disabled={isRetryingFailed}
            >
              {isRetryingFailed ? "重试中..." : "重试失败项"}
            </Button>
          {/if}
          {#if batchState.status === "completed"}
            <Button size="sm" variant="ghost" onclick={onClearBatch}>
              清空批次
            </Button>
          {/if}
        </div>
      </div>

      {#if batchState.total > 0}
        <div
          class="h-2 overflow-hidden rounded-full bg-sky-200/70 dark:bg-sky-900/60"
        >
          <div
            class="h-full bg-sky-500 transition-all duration-300 dark:bg-sky-400"
            style="width: {(batchState.completedCount / batchState.total) *
              100}%"
          ></div>
        </div>
      {/if}

      {#if batchState.failures.length > 0}
        <div class="text-muted-foreground space-y-1 text-xs">
          {#each batchState.failures as failure}
            <p>{failure.fileName}：{failure.reason}</p>
          {/each}
        </div>
      {/if}
    </Card.Content>
  </Card.Root>
{/if}
