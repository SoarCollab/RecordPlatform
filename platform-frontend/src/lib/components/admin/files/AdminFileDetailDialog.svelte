<script lang="ts">
  import { tick } from "svelte";
  import {
    AdminFileStatus,
    AdminShareStatusLabel,
    type AdminFileDetailVO,
  } from "$api/types";
  import { formatDateTime, formatFileSize } from "$utils/format";
  import { isFilePreviewable } from "$utils/file-preview";
  import { Badge, type BadgeVariant } from "$components/ui/badge";
  import { Button } from "$components/ui/button";
  import * as Dialog from "$components/ui/dialog";
  import { Separator } from "$components/ui/separator";

  interface Props {
    open: boolean;
    selectedFile: AdminFileDetailVO | null;
    detailLoading: boolean;
    downloadingHash: string | null;
    statusUpdatingId: string | null;
    getFileStatusBadgeVariant: (status: number) => BadgeVariant;
    getShareStatusBadgeVariant: (status: number) => BadgeVariant;
    onPreview: (fileHash: string, contentType: string, fileName: string) => void;
    onDownload: (fileHash: string, fileName: string) => void;
    onUpdateStatus: (fileId: string, newStatus: number) => void;
    onForceDelete: (id: string, name: string) => void;
  }

  let {
    open = $bindable(false),
    selectedFile,
    detailLoading,
    downloadingHash,
    statusUpdatingId,
    getFileStatusBadgeVariant,
    getShareStatusBadgeVariant,
    onPreview,
    onDownload,
    onUpdateStatus,
    onForceDelete,
  }: Props = $props();
</script>

<Dialog.Root bind:open>
  <Dialog.Content class="max-h-[90vh] max-w-3xl overflow-y-auto">
    <Dialog.Header>
      <Dialog.Title>文件详情</Dialog.Title>
      <Dialog.Description>查看文件元数据、分享链路与访问日志</Dialog.Description>
    </Dialog.Header>

    {#if detailLoading}
      <div class="flex items-center justify-center p-12">
        <div
          class="border-primary h-8 w-8 animate-spin rounded-full border-4 border-t-transparent"
        ></div>
      </div>
    {:else if selectedFile}
      <div class="space-y-6">
        <!-- 基本信息 -->
        <div>
          <h3 class="mb-3 font-semibold">基本信息</h3>
          <div class="bg-muted/50 grid gap-4 rounded-lg p-4 sm:grid-cols-2">
            <div>
              <p class="text-muted-foreground text-sm">文件名</p>
              <p class="font-medium">{selectedFile.fileName}</p>
            </div>
            <div>
              <p class="text-muted-foreground text-sm">大小</p>
              <p class="font-medium">{formatFileSize(selectedFile.fileSize)}</p>
            </div>
            <div>
              <p class="text-muted-foreground text-sm">类型</p>
              <p class="font-medium">{selectedFile.contentType}</p>
            </div>
            <div>
              <p class="text-muted-foreground text-sm">状态</p>
              <Badge variant={getFileStatusBadgeVariant(selectedFile.status)}>
                {selectedFile.statusDesc}
              </Badge>
            </div>
            <div class="sm:col-span-2">
              <p class="text-muted-foreground text-sm">文件哈希</p>
              <p class="font-mono text-sm break-all">{selectedFile.fileHash}</p>
            </div>
          </div>
        </div>

        <Separator />

        <!-- 所有权信息 -->
        <div>
          <h3 class="mb-3 font-semibold">所有权信息</h3>
          <div class="bg-muted/50 grid gap-4 rounded-lg p-4 sm:grid-cols-2">
            <div>
              <p class="text-muted-foreground text-sm">当前所有者</p>
              <p class="font-medium">{selectedFile.ownerName}</p>
            </div>
            <div>
              <p class="text-muted-foreground text-sm">来源类型</p>
              <Badge variant={selectedFile.isOriginal ? "default" : "secondary"}>
                {selectedFile.isOriginal ? "原始上传" : "分享保存"}
              </Badge>
            </div>
            {#if !selectedFile.isOriginal}
              <div>
                <p class="text-muted-foreground text-sm">原始上传者</p>
                <p class="font-medium">
                  {selectedFile.originOwnerName || "未知"}
                </p>
              </div>
              <div>
                <p class="text-muted-foreground text-sm">直接分享者</p>
                <p class="font-medium">
                  {selectedFile.sharedFromUserName || "未知"}
                </p>
              </div>
              <div>
                <p class="text-muted-foreground text-sm">分享链路深度</p>
                <p class="font-medium">{selectedFile.depth} 级</p>
              </div>
            {/if}
          </div>
        </div>

        <!-- 分享链路 -->
        {#if selectedFile.provenanceChain && selectedFile.provenanceChain.length > 0}
          <Separator />
          <div>
            <h3 class="mb-3 font-semibold">分享链路</h3>
            <div class="space-y-2">
              {#each selectedFile.provenanceChain as node, i}
                <div class="flex items-center gap-2">
                  <div
                    class="bg-primary text-primary-foreground flex h-6 w-6 items-center justify-center rounded-full text-xs"
                  >
                    {node.depth}
                  </div>
                  <span class="font-medium">{node.userName}</span>
                  {#if node.shareCode}
                    <span class="text-muted-foreground text-sm">
                      (分享码: {node.shareCode})
                    </span>
                  {/if}
                  {#if i < selectedFile.provenanceChain.length - 1}
                    <span class="text-muted-foreground">→</span>
                  {/if}
                </div>
              {/each}
            </div>
          </div>
        {/if}

        <!-- 相关分享 -->
        {#if selectedFile.relatedShares && selectedFile.relatedShares.length > 0}
          <Separator />
          <div>
            <h3 class="mb-3 font-semibold">相关分享</h3>
            <div class="space-y-2">
              {#each selectedFile.relatedShares as share}
                <div
                  class="bg-muted/50 flex items-center justify-between rounded-lg p-3"
                >
                  <div>
                    <span class="font-mono">{share.shareCode}</span>
                    <span class="text-muted-foreground ml-2 text-sm">
                      by {share.sharerName}
                    </span>
                  </div>
                  <Badge variant={getShareStatusBadgeVariant(share.status)}>
                    {AdminShareStatusLabel[share.status] ?? "未知"}
                  </Badge>
                </div>
              {/each}
            </div>
          </div>
        {/if}

        <!-- 最近访问日志 -->
        {#if selectedFile.recentAccessLogs && selectedFile.recentAccessLogs.length > 0}
          <Separator />
          <div>
            <h3 class="mb-3 font-semibold">最近访问日志</h3>
            <div class="space-y-2">
              {#each selectedFile.recentAccessLogs as log}
                <div
                  class="bg-muted/50 flex items-center justify-between rounded-lg p-3 text-sm"
                >
                  <div>
                    <span class="font-medium">{log.actorUserName}</span>
                    <Badge variant="outline" class="ml-2"
                      >{log.actionTypeDesc}</Badge
                    >
                  </div>
                  <span class="text-muted-foreground"
                    >{formatDateTime(log.accessTime)}</span
                  >
                </div>
              {/each}
            </div>
          </div>
        {/if}

        <!-- 操作按钮 -->
        <Separator />
        <div class="flex items-center justify-between">
          <div class="flex gap-2">
            {#if selectedFile.status === AdminFileStatus.COMPLETED}
              {#if isFilePreviewable(selectedFile.fileName, selectedFile.contentType)}
                <Button
                  variant="outline"
                  onclick={() =>
                    onPreview(
                      selectedFile!.fileHash,
                      selectedFile!.contentType,
                      selectedFile!.fileName,
                    )}
                >
                  <svg
                    class="mr-2 h-4 w-4"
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
                  预览
                </Button>
              {/if}
              <Button
                variant="outline"
                disabled={downloadingHash === selectedFile.fileHash}
                onclick={() =>
                  onDownload(selectedFile!.fileHash, selectedFile!.fileName)}
              >
                {#if downloadingHash === selectedFile.fileHash}
                  <div
                    class="mr-2 h-4 w-4 animate-spin rounded-full border-2 border-current border-t-transparent"
                  ></div>
                {:else}
                  <svg
                    class="mr-2 h-4 w-4"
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
                下载
              </Button>
            {/if}
          </div>
          <div class="flex gap-2">
            {#if selectedFile.status === AdminFileStatus.COMPLETED}
              <Button
                variant="outline"
                onclick={() =>
                  onUpdateStatus(selectedFile!.id, AdminFileStatus.DELETED)}
                disabled={statusUpdatingId === selectedFile!.id}
              >
                {statusUpdatingId === selectedFile!.id ? "处理中..." : "标记删除"}
              </Button>
            {:else if selectedFile.status === AdminFileStatus.DELETED}
              <Button
                variant="outline"
                onclick={() =>
                  onUpdateStatus(selectedFile!.id, AdminFileStatus.COMPLETED)}
                disabled={statusUpdatingId === selectedFile!.id}
              >
                {statusUpdatingId === selectedFile!.id ? "处理中..." : "恢复文件"}
              </Button>
            {/if}
            <Button
              variant="destructive"
              onclick={() => {
                if (selectedFile) {
                  const target = selectedFile;
                  open = false;
                  void tick().then(() =>
                    onForceDelete(target.id, target.fileName),
                  );
                }
              }}
            >
              强制删除
            </Button>
          </div>
        </div>
      </div>
    {/if}
  </Dialog.Content>
</Dialog.Root>
