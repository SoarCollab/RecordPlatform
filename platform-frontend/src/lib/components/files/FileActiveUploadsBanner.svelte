<script lang="ts">
  import * as Card from "$components/ui/card";
  import type { UploadTask } from "$stores/upload.svelte";

  interface Props {
    activeTasks: UploadTask[];
    totalProgress: number;
  }

  let { activeTasks, totalProgress }: Props = $props();
</script>

{#if activeTasks.length > 0}
  <Card.Root
    class="border-blue-200 bg-blue-50/50 dark:border-blue-800 dark:bg-blue-950/20"
  >
    <Card.Content class="p-4">
      <div class="mb-3 flex items-center justify-between">
        <h3 class="text-sm font-medium text-blue-900 dark:text-blue-100">
          正在上传 ({activeTasks.length})
        </h3>
        <span class="text-xs text-blue-700 dark:text-blue-300">
          总进度 {totalProgress}%
        </span>
      </div>
      <div class="space-y-3">
        {#each activeTasks as task (task.id)}
          <div>
            <div class="mb-1 flex justify-between text-xs">
              <span
                class="truncate font-medium text-blue-800 dark:text-blue-200"
              >
                {task.file.name}
              </span>
              <span class="text-blue-600 dark:text-blue-400">
                {task.progress}%
              </span>
            </div>
            <div
              class="h-1.5 overflow-hidden rounded-full bg-blue-200 dark:bg-blue-900"
              role="progressbar"
              aria-label="{task.file.name} 上传进度"
              aria-valuemin={0}
              aria-valuemax={100}
              aria-valuenow={task.progress}
            >
              <div
                class="h-full bg-blue-500 transition-all duration-300 dark:bg-blue-400"
                style="width: {task.progress}%"
              ></div>
            </div>
          </div>
        {/each}
      </div>
    </Card.Content>
  </Card.Root>
{/if}
