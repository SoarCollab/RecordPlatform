<script lang="ts">
  import {
    AdminFileStatus,
    AdminFileStatusLabel,
    type AdminFileVO,
  } from "$api/types";
  import { formatDateTime, formatFileSize } from "$utils/format";
  import { isFilePreviewable } from "$utils/file-preview";
  import { Badge, type BadgeVariant } from "$components/ui/badge";
  import { Button } from "$components/ui/button";
  import * as Card from "$components/ui/card";
  import DateTimePicker from "$components/ui/date-picker/date-time-picker.svelte";
  import { Input } from "$components/ui/input";
  import * as Table from "$components/ui/table";

  interface Props {
    files: AdminFileVO[];
    filesLoading: boolean;
    filesPageNum: number;
    filesTotalPages: number;
    filesKeyword: string;
    filesStatus: number | "";
    filesSourceType: "" | "original" | "shared";
    filesOwnerName: string;
    filesStartTime: string;
    filesEndTime: string;
    downloadingHash: string | null;
    getFileStatusBadgeVariant: (status: number) => BadgeVariant;
    onSearch: () => void;
    onClearFilters: () => void;
    onLoadFiles: () => void;
    onPreview: (fileHash: string, contentType: string, fileName: string) => void;
    onDownload: (fileHash: string, fileName: string) => void;
    onViewDetail: (file: AdminFileVO) => void;
    onConfirmDelete: (type: "file" | "share", id: string, name: string) => void;
  }

  let {
    files,
    filesLoading,
    filesPageNum = $bindable(1),
    filesTotalPages,
    filesKeyword = $bindable(""),
    filesStatus = $bindable(""),
    filesSourceType = $bindable(""),
    filesOwnerName = $bindable(""),
    filesStartTime = $bindable(""),
    filesEndTime = $bindable(""),
    downloadingHash,
    getFileStatusBadgeVariant,
    onSearch,
    onClearFilters,
    onLoadFiles,
    onPreview,
    onDownload,
    onViewDetail,
    onConfirmDelete,
  }: Props = $props();
</script>

<Card.Root>
  <Card.Header class="pb-4">
    <div class="flex items-center justify-between">
      <Card.Title>所有文件</Card.Title>
    </div>

    <!-- 筛选面板 -->
    <div class="bg-muted/30 mt-4 rounded-lg border p-4">
      <div class="grid gap-4 md:grid-cols-2 lg:grid-cols-3 xl:grid-cols-4">
        <Input
          placeholder="搜索文件名或哈希..."
          bind:value={filesKeyword}
          onkeydown={(e) => e.key === "Enter" && onSearch()}
        />

        <select
          aria-label="文件状态筛选"
          bind:value={filesStatus}
          class="bg-background focus:border-primary h-9 w-full rounded-md border px-3 text-sm focus:outline-none"
        >
          <option value="">全部状态</option>
          {#each [AdminFileStatus.PROCESSING, AdminFileStatus.COMPLETED, AdminFileStatus.DELETED, AdminFileStatus.FAILED] as statusValue}
            <option value={statusValue}>{AdminFileStatusLabel[statusValue]}</option>
          {/each}
        </select>

        <select
          aria-label="文件来源筛选"
          bind:value={filesSourceType}
          class="bg-background focus:border-primary h-9 w-full rounded-md border px-3 text-sm focus:outline-none"
        >
          <option value="">全部来源</option>
          <option value="original">原始上传</option>
          <option value="shared">分享保存</option>
        </select>

        <Input
          placeholder="所有者用户名"
          bind:value={filesOwnerName}
          onkeydown={(e) => e.key === "Enter" && onSearch()}
        />

        <DateTimePicker bind:value={filesStartTime} placeholder="开始时间" />
        <DateTimePicker bind:value={filesEndTime} placeholder="结束时间" />

        <div class="flex gap-2">
          <Button onclick={onSearch} class="flex-1">搜索</Button>
          <Button variant="secondary" onclick={onClearFilters}>重置</Button>
        </div>
      </div>
    </div>
  </Card.Header>
  <Card.Content>
    {#if filesLoading}
      <div class="flex items-center justify-center p-12">
        <div
          class="border-primary h-8 w-8 animate-spin rounded-full border-4 border-t-transparent"
        ></div>
      </div>
    {:else if files.length === 0}
      <div class="text-muted-foreground p-12 text-center">暂无文件</div>
    {:else}
      <Table.Root>
        <Table.Header>
          <Table.Row>
            <Table.Head>文件名</Table.Head>
            <Table.Head>所有者</Table.Head>
            <Table.Head>来源</Table.Head>
            <Table.Head>大小</Table.Head>
            <Table.Head>状态</Table.Head>
            <Table.Head>创建时间</Table.Head>
            <Table.Head class="text-right">操作</Table.Head>
          </Table.Row>
        </Table.Header>
        <Table.Body>
          {#each files as file}
            <Table.Row>
              <Table.Cell class="max-w-[200px] truncate font-medium">
                {file.fileName}
              </Table.Cell>
              <Table.Cell>{file.ownerName}</Table.Cell>
              <Table.Cell>
                {#if file.isOriginal}
                  <Badge variant="outline">原始上传</Badge>
                {:else}
                  <span class="text-muted-foreground text-sm">
                    来自 {file.sharedFromUserName || "未知"}
                  </span>
                {/if}
              </Table.Cell>
              <Table.Cell>{formatFileSize(file.fileSize)}</Table.Cell>
              <Table.Cell>
                <Badge variant={getFileStatusBadgeVariant(file.status)}>
                  {file.statusDesc}
                </Badge>
              </Table.Cell>
              <Table.Cell class="text-muted-foreground text-sm">
                {formatDateTime(file.createTime)}
              </Table.Cell>
              <Table.Cell class="text-right">
                <div class="flex justify-end gap-1">
                  {#if file.status === AdminFileStatus.COMPLETED && isFilePreviewable(file.fileName, file.contentType)}
                    <Button
                      variant="ghost"
                      size="sm"
                      title="预览"
                      onclick={() =>
                        onPreview(
                          file.fileHash,
                          file.contentType,
                          file.fileName,
                        )}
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
                  {/if}
                  {#if file.status === AdminFileStatus.COMPLETED}
                    <Button
                      variant="ghost"
                      size="sm"
                      title="下载"
                      disabled={downloadingHash === file.fileHash}
                      onclick={() => onDownload(file.fileHash, file.fileName)}
                    >
                      {#if downloadingHash === file.fileHash}
                        <div
                          class="h-4 w-4 animate-spin rounded-full border-2 border-current border-t-transparent"
                        ></div>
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
                  {/if}
                  <Button
                    variant="ghost"
                    size="sm"
                    onclick={() => onViewDetail(file)}
                  >
                    详情
                  </Button>
                  <Button
                    variant="ghost"
                    size="sm"
                    class="text-destructive"
                    onclick={() =>
                      onConfirmDelete("file", file.id, file.fileName)}
                  >
                    删除
                  </Button>
                </div>
              </Table.Cell>
            </Table.Row>
          {/each}
        </Table.Body>
      </Table.Root>

      <!-- 分页 -->
      <div class="mt-4 flex items-center justify-between">
        <span class="text-muted-foreground text-sm">
          第 {filesPageNum} / {filesTotalPages} 页
        </span>
        <div class="flex gap-2">
          <Button
            variant="outline"
            size="sm"
            disabled={filesPageNum <= 1 || filesLoading}
            onclick={() => {
              filesPageNum--;
              onLoadFiles();
            }}
          >
            上一页
          </Button>
          <Button
            variant="outline"
            size="sm"
            disabled={filesPageNum >= filesTotalPages || filesLoading}
            onclick={() => {
              filesPageNum++;
              onLoadFiles();
            }}
          >
            下一页
          </Button>
        </div>
      </div>
    {/if}
  </Card.Content>
</Card.Root>
