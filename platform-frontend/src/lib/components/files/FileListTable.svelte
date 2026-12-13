<script lang="ts">
  import { FileStatus, FileStatusLabel, type FileVO } from "$api/types";
  import type { DownloadTask } from "$stores/download.svelte";
  import { formatDateTime, formatFileSize } from "$utils/format";
  import { Badge } from "$components/ui/badge";
  import { Button } from "$components/ui/button";
  import * as Card from "$components/ui/card";
  import { Checkbox } from "$components/ui/checkbox";
  import { Skeleton } from "$components/ui/skeleton";
  import * as Table from "$components/ui/table";

  interface Props {
    files: FileVO[];
    loading: boolean;
    page: number;
    total: number;
    pageSize: number;
    selectedFileIds: Set<string>;
    selectableFiles: FileVO[];
    allCurrentPageSelected: boolean;
    downloadTasks: DownloadTask[];
    onPageChange: (targetPage: number) => void;
    onToggleSelectAll: (checked: boolean) => void;
    onToggleFileSelection: (file: FileVO, checked: boolean) => void;
    onNavigateDetail: (fileHash: string) => void;
    onDownload: (file: FileVO) => void;
    onOpenShare: (file: FileVO) => void;
    onOpenDelete: (file: FileVO) => void;
  }

  let {
    files,
    loading,
    page,
    total,
    pageSize,
    selectedFileIds,
    selectableFiles,
    allCurrentPageSelected,
    downloadTasks,
    onPageChange,
    onToggleSelectAll,
    onToggleFileSelection,
    onNavigateDetail,
    onDownload,
    onOpenShare,
    onOpenDelete,
  }: Props = $props();

  function getStatusColorClass(status: FileStatus): string {
    switch (status) {
      case FileStatus.COMPLETED:
        return "bg-green-100 text-green-800 dark:bg-green-900/30 dark:text-green-300 hover:bg-green-100/80";
      case FileStatus.FAILED:
        return "bg-red-100 text-red-800 dark:bg-red-900/30 dark:text-red-300 hover:bg-red-100/80";
      case FileStatus.PROCESSING:
        return "bg-yellow-100 text-yellow-800 dark:bg-yellow-900/30 dark:text-yellow-300 hover:bg-yellow-100/80";
      default:
        return "bg-gray-100 text-gray-800 dark:bg-gray-800 dark:text-gray-300 hover:bg-gray-100/80";
    }
  }
</script>

<Card.Root>
  <Card.Content class="p-0">
    {#if loading}
      <div class="space-y-4 p-6">
        {#each Array(5) as _}
          <div class="flex items-center gap-4">
            <Skeleton class="h-12 w-12 rounded-lg" />
            <div class="flex-1 space-y-2">
              <Skeleton class="h-4 w-1/3" />
              <Skeleton class="h-4 w-1/4" />
            </div>
            <Skeleton class="h-8 w-24" />
          </div>
        {/each}
      </div>
    {:else if files.length === 0}
      <div class="p-12 text-center">
        <div
          class="bg-muted mx-auto mb-4 flex h-16 w-16 items-center justify-center rounded-full"
        >
          <svg
            class="text-muted-foreground h-8 w-8"
            fill="none"
            stroke="currentColor"
            viewBox="0 0 24 24"
          >
            <path
              stroke-linecap="round"
              stroke-linejoin="round"
              stroke-width="2"
              d="M3 7v10a2 2 0 002 2h14a2 2 0 002-2V9a2 2 0 00-2-2h-6l-2-2H5a2 2 0 00-2 2z"
            />
          </svg>
        </div>
        <p class="text-muted-foreground">暂无文件</p>
        <Button variant="link" href="/upload" class="mt-2">立即上传</Button>
      </div>
    {:else}
      <Table.Root>
        <Table.Header>
          <Table.Row>
            <Table.Head class="w-12">
              <Checkbox
                checked={allCurrentPageSelected}
                indeterminate={selectedFileIds.size > 0 &&
                  !allCurrentPageSelected}
                disabled={selectableFiles.length === 0}
                onchange={() => onToggleSelectAll(!allCurrentPageSelected)}
                aria-label="全选可下载文件"
              />
            </Table.Head>
            <Table.Head>文件名</Table.Head>
            <Table.Head>大小</Table.Head>
            <Table.Head>状态</Table.Head>
            <Table.Head>上传时间</Table.Head>
            <Table.Head class="text-right">操作</Table.Head>
          </Table.Row>
        </Table.Header>
        <Table.Body>
          {#each files as file (file.id)}
            <Table.Row>
              <Table.Cell>
                <Checkbox
                  checked={selectedFileIds.has(file.id)}
                  disabled={file.status !== FileStatus.COMPLETED}
                  onchange={() =>
                    onToggleFileSelection(file, !selectedFileIds.has(file.id))}
                  aria-label={`选择文件 ${file.fileName}`}
                />
              </Table.Cell>
              <Table.Cell>
                <div class="flex items-center gap-3">
                  <div
                    class="bg-primary/10 text-primary flex h-10 w-10 shrink-0 items-center justify-center rounded-lg"
                  >
                    <svg
                      class="h-5 w-5"
                      fill="none"
                      stroke="currentColor"
                      viewBox="0 0 24 24"
                    >
                      <path
                        stroke-linecap="round"
                        stroke-linejoin="round"
                        stroke-width="2"
                        d="M9 12h6m-6 4h6m2 5H7a2 2 0 01-2-2V5a2 2 0 012-2h5.586a1 1 0 01.707.293l5.414 5.414a1 1 0 01.293.707V19a2 2 0 01-2 2z"
                      />
                    </svg>
                  </div>
                  <div class="max-w-[200px] min-w-0 lg:max-w-xs">
                    <p class="truncate font-medium">{file.fileName}</p>
                    {#if file.transactionHash}
                      <p
                        class="text-muted-foreground truncate text-xs"
                        title={file.transactionHash}
                      >
                        TX: {file.transactionHash.slice(0, 16)}...
                      </p>
                    {/if}
                  </div>
                </div>
              </Table.Cell>
              <Table.Cell class="text-muted-foreground">
                {formatFileSize(file.fileSize)}
              </Table.Cell>
              <Table.Cell>
                <Badge class={getStatusColorClass(file.status)} variant="outline">
                  {FileStatusLabel[file.status]}
                </Badge>
              </Table.Cell>
              <Table.Cell class="text-muted-foreground">
                {formatDateTime(file.createTime)}
              </Table.Cell>
              <Table.Cell class="text-right">
                <div class="flex justify-end gap-2">
                  <Button
                    variant="ghost"
                    size="icon"
                    class="h-8 w-8"
                    onclick={() => onNavigateDetail(file.fileHash)}
                    title="详情"
                    aria-label="详情"
                  >
                    <svg
                      class="h-4 w-4"
                      fill="none"
                      stroke="currentColor"
                      viewBox="0 0 24 24"
                    >
                      <path
                        stroke-linecap="round"
                        stroke-linejoin="round"
                        stroke-width="2"
                        d="M15 12a3 3 0 11-6 0 3 3 0 016 0z"
                      />
                      <path
                        stroke-linecap="round"
                        stroke-linejoin="round"
                        stroke-width="2"
                        d="M2.458 12C3.732 7.943 7.523 5 12 5c4.478 0 8.268 2.943 9.542 7-1.274 4.057-5.064 7-9.542 7-4.477 0-8.268-2.943-9.542-7z"
                      />
                    </svg>
                  </Button>
                  {#if file.status === FileStatus.COMPLETED}
                    {@const isDownloading = downloadTasks.some(
                      (t) =>
                        t.fileHash === file.fileHash &&
                        t.status !== "completed" &&
                        t.status !== "failed" &&
                        t.status !== "cancelled",
                    )}
                    <Button
                      variant="ghost"
                      size="icon"
                      class="h-8 w-8"
                      onclick={() => onDownload(file)}
                      disabled={isDownloading}
                      title={isDownloading ? "下载中..." : "下载"}
                      aria-label={isDownloading ? "下载中..." : "下载"}
                    >
                      {#if isDownloading}
                        <svg class="h-4 w-4 animate-spin" viewBox="0 0 24 24">
                          <circle
                            class="opacity-25"
                            cx="12"
                            cy="12"
                            r="10"
                            stroke="currentColor"
                            stroke-width="4"
                            fill="none"
                          ></circle>
                          <path
                            class="opacity-75"
                            fill="currentColor"
                            d="M4 12a8 8 0 018-8V0C5.373 0 0 5.373 0 12h4zm2 5.291A7.962 7.962 0 014 12H0c0 3.042 1.135 5.824 3 7.938l3-2.647z"
                          ></path>
                        </svg>
                      {:else}
                        <svg
                          class="h-4 w-4"
                          fill="none"
                          stroke="currentColor"
                          viewBox="0 0 24 24"
                        >
                          <path
                            stroke-linecap="round"
                            stroke-linejoin="round"
                            stroke-width="2"
                            d="M4 16v1a3 3 0 003 3h10a3 3 0 003-3v-1m-4-4l-4 4m0 0l-4-4m4 4V4"
                          />
                        </svg>
                      {/if}
                    </Button>
                    <Button
                      variant="ghost"
                      size="icon"
                      class="h-8 w-8"
                      onclick={() => onOpenShare(file)}
                      title="分享"
                      aria-label="分享"
                    >
                      <svg
                        class="h-4 w-4"
                        fill="none"
                        stroke="currentColor"
                        viewBox="0 0 24 24"
                      >
                        <path
                          stroke-linecap="round"
                          stroke-linejoin="round"
                          stroke-width="2"
                          d="M8.684 13.342C8.886 12.938 9 12.482 9 12c0-.482-.114-.938-.316-1.342m0 2.684a3 3 0 110-2.684m0 2.684l6.632 3.316m-6.632-6l6.632-3.316m0 0a3 3 0 105.367-2.684 3 3 0 00-5.367 2.684zm0 9.316a3 3 0 105.368 2.684 3 3 0 00-5.368-2.684z"
                        />
                      </svg>
                    </Button>
                  {/if}
                  <Button
                    variant="ghost"
                    size="icon"
                    class="text-destructive hover:text-destructive h-8 w-8"
                    onclick={() => onOpenDelete(file)}
                    title="删除"
                    aria-label="删除"
                  >
                    <svg
                      class="h-4 w-4"
                      fill="none"
                      stroke="currentColor"
                      viewBox="0 0 24 24"
                    >
                      <path
                        stroke-linecap="round"
                        stroke-linejoin="round"
                        stroke-width="2"
                        d="M19 7l-.867 12.142A2 2 0 0116.138 21H7.862a2 2 0 01-1.995-1.858L5 7m5 4v6m4-6v6m1-10V4a1 1 0 00-1-1h-4a1 1 0 00-1 1v3M4 7h16"
                      />
                    </svg>
                  </Button>
                </div>
              </Table.Cell>
            </Table.Row>
          {/each}
        </Table.Body>
      </Table.Root>

      {#if total > pageSize}
        <div class="flex items-center justify-between border-t p-4">
          <p class="text-muted-foreground text-sm">
            共 {total} 个文件
          </p>
          <div class="flex gap-2">
            <Button
              variant="outline"
              size="sm"
              disabled={loading || page <= 1}
              onclick={() => onPageChange(page - 1)}
            >
              上一页
            </Button>
            <div class="flex items-center px-2 text-sm">
              {page} / {Math.ceil(total / pageSize)}
            </div>
            <Button
              variant="outline"
              size="sm"
              disabled={loading || page >= Math.ceil(total / pageSize)}
              onclick={() => onPageChange(page + 1)}
            >
              下一页
            </Button>
          </div>
        </div>
      {/if}
    {/if}
  </Card.Content>
</Card.Root>
