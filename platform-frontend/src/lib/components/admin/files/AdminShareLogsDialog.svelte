<script lang="ts">
  import type { ShareAccessLogVO } from "$api/types";
  import { formatDateTime } from "$utils/format";
  import { Badge } from "$components/ui/badge";
  import { Button } from "$components/ui/button";
  import * as Dialog from "$components/ui/dialog";

  interface Props {
    open: boolean;
    logsShareCode: string;
    accessLogs: ShareAccessLogVO[];
    logsLoading: boolean;
    logsPageNum: number;
    logsTotalPages: number;
    onLoadLogsPage: () => void;
  }

  let {
    open = $bindable(false),
    logsShareCode,
    accessLogs,
    logsLoading,
    logsPageNum = $bindable(1),
    logsTotalPages,
    onLoadLogsPage,
  }: Props = $props();
</script>

<Dialog.Root bind:open>
  <Dialog.Content class="max-h-[80vh] max-w-2xl overflow-y-auto">
    <Dialog.Header>
      <Dialog.Title>分享访问日志</Dialog.Title>
      <Dialog.Description>分享码: {logsShareCode}</Dialog.Description>
    </Dialog.Header>

    {#if logsLoading}
      <div class="flex items-center justify-center p-12">
        <div
          class="border-primary h-8 w-8 animate-spin rounded-full border-4 border-t-transparent"
        ></div>
      </div>
    {:else if accessLogs.length === 0}
      <div class="text-muted-foreground p-12 text-center">暂无访问日志</div>
    {:else}
      <div class="space-y-2">
        {#each accessLogs as log}
          <div
            class="bg-muted/50 flex items-center justify-between rounded-lg p-3"
          >
            <div class="space-y-1">
              <div class="flex items-center gap-2">
                <span class="font-medium">{log.actorUserName}</span>
                <Badge variant="outline">{log.actionTypeDesc}</Badge>
              </div>
              {#if log.fileName}
                <p class="text-muted-foreground text-sm">{log.fileName}</p>
              {/if}
              <p class="text-muted-foreground text-xs">IP: {log.actorIp}</p>
            </div>
            <span class="text-muted-foreground text-sm">
              {formatDateTime(log.accessTime)}
            </span>
          </div>
        {/each}
      </div>

      {#if logsTotalPages > 1}
        <div class="mt-4 flex items-center justify-between border-t pt-4">
          <span class="text-muted-foreground text-sm">
            第 {logsPageNum} / {logsTotalPages} 页
          </span>
          <div class="flex gap-2">
            <Button
              variant="outline"
              size="sm"
              disabled={logsPageNum <= 1 || logsLoading}
              onclick={() => {
                logsPageNum--;
                onLoadLogsPage();
              }}
            >
              上一页
            </Button>
            <Button
              variant="outline"
              size="sm"
              disabled={logsPageNum >= logsTotalPages || logsLoading}
              onclick={() => {
                logsPageNum++;
                onLoadLogsPage();
              }}
            >
              下一页
            </Button>
          </div>
        </div>
      {/if}
    {/if}

    <Dialog.Footer>
      <Button onclick={() => (open = false)}>关闭</Button>
    </Dialog.Footer>
  </Dialog.Content>
</Dialog.Root>
