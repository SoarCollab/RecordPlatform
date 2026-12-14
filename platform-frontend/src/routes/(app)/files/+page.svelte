<script lang="ts">
  import { onMount } from "svelte";
  import { browser } from "$app/environment";
  import { goto } from "$app/navigation";
  import { page as appPage } from "$app/state";
  import { useNotifications } from "$stores/notifications.svelte";
  import { useDownload } from "$stores/download.svelte";
  import { useUpload } from "$stores/upload.svelte";
  import { formatFileSize } from "$utils/format";
  import {
    toFileStatusQuery,
    type FileStatusFilter,
  } from "$utils/file-status-filter";
  import {
    deleteFile,
    createShare,
    getFileByHash,
  } from "$api/endpoints/files";
  import { resolveAppQueryClient } from "$lib/queries/client";
  import {
    filesListQueryOptions,
    invalidateFileQueries,
  } from "$lib/queries/files";
  import { m } from "$lib/i18n/locale.svelte";
  import { FileStatus, ShareType, type FileVO } from "$api/types";
  import { Button } from "$components/ui/button";
  import FileActiveUploadsBanner from "$components/files/FileActiveUploadsBanner.svelte";
  import FileBatchDownloadBanner from "$components/files/FileBatchDownloadBanner.svelte";
  import FileDeleteDialog from "$components/files/FileDeleteDialog.svelte";
  import FileFilterBar from "$components/files/FileFilterBar.svelte";
  import FileListTable from "$components/files/FileListTable.svelte";
  import FileShareDialog from "$components/files/FileShareDialog.svelte";

  const notifications = useNotifications();
  const download = useDownload();
  const upload = useUpload();
  const queryClient = resolveAppQueryClient();

  let files = $state<FileVO[]>([]);
  let loading = $state(true);
  let page = $state(1);
  let total = $state(0);
  let pageSize = $state(10);
  let keyword = $state("");
  let statusFilter = $state<FileStatusFilter>("");
  let startTime = $state("");
  let endTime = $state("");
  let selectedFileIds = $state<Set<string>>(new Set());
  let isBatchStarting = $state(false);
  let isRetryingFailed = $state(false);
  let loadRequestSeq = 0;
  let foregroundLoadSeq = 0;
  let lastLoadedPage = 1;

  const MAX_BATCH_FILES = 100;
  const MAX_BATCH_TOTAL_SIZE = 500 * 1024 * 1024;

  // Share dialog state
  let shareDialogOpen = $state(false);
  let shareFile = $state<FileVO | null>(null);
  let shareExpireHours = $state(72);
  let shareType = $state<ShareType>(ShareType.PUBLIC);
  let shareCode = $state("");
  let shareLink = $derived(
    shareCode ? `${appPage.url.origin}/share/${shareCode}` : "",
  );
  let isSharing = $state(false);

  // Delete dialog state
  let deleteDialogOpen = $state(false);
  let deleteTarget = $state<FileVO | null>(null);
  let isDeleting = $state(false);

  onMount(() => {
    loadFiles();

    const interval = setInterval(() => {
      if (!browser) return;
      if (document.visibilityState !== "visible") return;

      const hasProcessing = files.some(
        (f) => f.status === FileStatus.PROCESSING,
      );
      if (hasProcessing) {
        loadFiles(true);
      }
    }, 3000);

    return () => clearInterval(interval);
  });

  let selectableFiles = $derived(
    files.filter((file) => file.status === FileStatus.COMPLETED),
  );
  let selectedCount = $derived(
    selectableFiles.filter((file) => selectedFileIds.has(file.id)).length,
  );
  let allCurrentPageSelected = $derived(
    selectableFiles.length > 0 &&
      selectableFiles.every((file) => selectedFileIds.has(file.id)),
  );

  function toQueryDateTime(value: string): string | undefined {
    if (!value) return undefined;
    const date = new Date(value);
    if (Number.isNaN(date.getTime())) {
      return undefined;
    }
    return date.toISOString();
  }

  function pruneSelectedFiles(): void {
    const downloadableIdSet = new Set(
      files
        .filter((file) => file.status === FileStatus.COMPLETED)
        .map((file) => file.id),
    );
    selectedFileIds = new Set(
      [...selectedFileIds].filter((id) => downloadableIdSet.has(id)),
    );
  }

  async function loadFiles(silent = false, targetPage = page) {
    if (
      startTime &&
      endTime &&
      new Date(startTime).getTime() > new Date(endTime).getTime()
    ) {
      if (!silent) {
        notifications.warning("时间范围无效", "开始时间不能晚于结束时间");
      }
      return;
    }

    if (silent && foregroundLoadSeq !== 0) {
      return;
    }

    const requestSeq = ++loadRequestSeq;
    page = targetPage;
    if (!silent) {
      foregroundLoadSeq = requestSeq;
      loading = true;
    }
    try {
      const result = await queryClient.fetchQuery(
        filesListQueryOptions(
          {
            pageNum: targetPage,
            pageSize,
            keyword: keyword || undefined,
            status: toFileStatusQuery(statusFilter),
            startTime: toQueryDateTime(startTime),
            endTime: toQueryDateTime(endTime),
          },
          { staleTime: 0 },
        ),
      );
      if (requestSeq !== loadRequestSeq) {
        return;
      }
      const maxPage = Math.max(1, Math.ceil(result.total / pageSize));
      if (
        result.records.length === 0 &&
        result.total > 0 &&
        targetPage > maxPage
      ) {
        await loadFiles(silent, maxPage);
        return;
      }
      files = result.records;
      total = result.total;
      lastLoadedPage = targetPage;
      pruneSelectedFiles();
    } catch (err) {
      if (requestSeq !== loadRequestSeq) {
        return;
      }
      page = lastLoadedPage;
      if (!silent)
        notifications.error(
          "加载失败",
          err instanceof Error ? err.message : "请稍后重试",
        );
    } finally {
      if (!silent && foregroundLoadSeq === requestSeq) {
        foregroundLoadSeq = 0;
        loading = false;
      }
    }
  }

  function handleSearch(): void {
    loadFiles(false, 1);
  }

  function handleReset(): void {
    keyword = "";
    statusFilter = "";
    startTime = "";
    endTime = "";
    selectedFileIds = new Set();
    loadFiles(false, 1);
  }

  function toggleSelectAll(checked: boolean): void {
    if (!checked) {
      selectedFileIds = new Set();
      return;
    }
    selectedFileIds = new Set(selectableFiles.map((file) => file.id));
  }

  function toggleFileSelection(file: FileVO, checked: boolean): void {
    if (file.status !== FileStatus.COMPLETED) {
      return;
    }
    const next = new Set(selectedFileIds);
    if (checked) {
      next.add(file.id);
    } else {
      next.delete(file.id);
    }
    selectedFileIds = next;
  }

  async function resolveBatchFileSizes(): Promise<
    Array<FileVO & { resolvedSize: number }>
  > {
    const selectedFiles = files.filter((file) => selectedFileIds.has(file.id));
    return Promise.all(
      selectedFiles.map(async (file) => {
        if (file.fileSize && file.fileSize > 0) {
          return { ...file, resolvedSize: file.fileSize };
        }
        const refreshedFile = await getFileByHash(file.fileHash);
        const resolvedSize = Number(refreshedFile.fileSize);
        if (!Number.isFinite(resolvedSize) || resolvedSize <= 0) {
          throw new Error(
            `文件“${file.fileName}”缺少有效大小信息，无法加入批量下载`,
          );
        }
        return { ...file, resolvedSize };
      }),
    );
  }

  async function startBatchDownload(): Promise<void> {
    if (isBatchStarting || selectedCount === 0) return;

    isBatchStarting = true;
    try {
      const selectedFiles = await resolveBatchFileSizes();
      if (selectedFiles.length > MAX_BATCH_FILES) {
        notifications.warning(
          "批量下载受限",
          `单次最多选择 ${MAX_BATCH_FILES} 个文件`,
        );
        return;
      }

      const totalSize = selectedFiles.reduce(
        (sum, file) => sum + file.resolvedSize,
        0,
      );
      if (totalSize > MAX_BATCH_TOTAL_SIZE) {
        notifications.warning(
          "批量下载受限",
          `总大小不能超过 ${formatFileSize(MAX_BATCH_TOTAL_SIZE)}`,
        );
        return;
      }

      const summary = await download.startBatchDownload(
        selectedFiles.map((file) => ({
          fileHash: file.fileHash,
          fileName: file.fileName,
          fileSize: file.resolvedSize,
          source: { type: "owned" as const },
        })),
        { concurrency: 3, retryTimes: 2 },
      );

      selectedFileIds = new Set();
      if (summary.failedCount === 0) {
        notifications.success(
          "批量下载完成",
          `成功 ${summary.successCount}/${summary.total}`,
        );
      } else {
        const topReasons = summary.failures
          .slice(0, 3)
          .map((failure) => `${failure.fileName}: ${failure.reason}`)
          .join("；");
        notifications.warning(
          "批量下载部分失败",
          `成功 ${summary.successCount}，失败 ${summary.failedCount}${topReasons ? `。${topReasons}` : ""}`,
        );
      }
    } catch (err) {
      notifications.error(
        "批量下载失败",
        err instanceof Error ? err.message : "请稍后重试",
      );
    } finally {
      isBatchStarting = false;
    }
  }

  async function retryBatchFailed(): Promise<void> {
    isRetryingFailed = true;
    try {
      const summary = await download.retryBatchFailed();
      if (!summary) {
        notifications.info("没有可重试的失败项");
        return;
      }
      if (summary.failedCount === 0) {
        notifications.success("失败项已全部重试成功");
      } else {
        notifications.warning(
          "仍有失败项",
          `成功 ${summary.successCount}，失败 ${summary.failedCount}`,
        );
      }
    } catch (err) {
      notifications.error(
        "重试失败",
        err instanceof Error ? err.message : "请稍后重试",
      );
    } finally {
      isRetryingFailed = false;
    }
  }

  $effect(() => {
    if (upload.completedTasks.length > 0) {
      loadFiles(true);
    }
  });

  function openDeleteDialog(file: FileVO): void {
    deleteTarget = file;
    deleteDialogOpen = true;
  }

  async function confirmDelete(): Promise<void> {
    if (!deleteTarget) return;

    isDeleting = true;
    try {
      await deleteFile(deleteTarget.id);
      await invalidateFileQueries(queryClient);
      notifications.success("删除成功");
      deleteDialogOpen = false;
      selectedFileIds = new Set(
        [...selectedFileIds].filter((id) => id !== deleteTarget?.id),
      );
      deleteTarget = null;
      await loadFiles();
    } catch (err) {
      notifications.error(
        "删除失败",
        err instanceof Error ? err.message : "请稍后重试",
      );
    } finally {
      isDeleting = false;
    }
  }

  async function handleDownload(file: FileVO) {
    download.startDownload(
      file.fileHash,
      file.fileName,
      { type: "owned" },
      file.fileSize,
    );
    notifications.info("下载已开始", "可在右下角查看下载进度");
  }

  function openShareDialog(file: FileVO) {
    shareFile = file;
    shareCode = "";
    shareType = ShareType.PUBLIC;
    isSharing = false;
    shareDialogOpen = true;
  }

  async function handleShare() {
    if (!shareFile || isSharing) return;

    isSharing = true;
    try {
      shareCode = await createShare({
        fileHash: [shareFile.fileHash],
        expireMinutes: shareExpireHours * 60,
        shareType,
      });
      notifications.success("分享链接已创建");
    } catch (err) {
      notifications.error(
        "创建分享失败",
        err instanceof Error ? err.message : "请稍后重试",
      );
    } finally {
      isSharing = false;
    }
  }

  async function copyShareLink(): Promise<void> {
    if (!shareLink || !browser) return;

    try {
      await navigator.clipboard.writeText(shareLink);
      notifications.success("已复制到剪贴板");
      return;
    } catch {
      // Fallback to legacy copy command
    }

    try {
      const textarea = document.createElement("textarea");
      textarea.value = shareLink;
      textarea.setAttribute("readonly", "");
      textarea.style.position = "fixed";
      textarea.style.top = "0";
      textarea.style.left = "0";
      textarea.style.opacity = "0";
      document.body.appendChild(textarea);
      textarea.select();
      textarea.setSelectionRange(0, textarea.value.length);

      const ok = document.execCommand("copy");
      document.body.removeChild(textarea);

      if (ok) {
        notifications.success("已复制到剪贴板");
      } else {
        notifications.warning("复制失败", "请手动复制分享链接");
      }
    } catch {
      notifications.warning("复制失败", "请手动复制分享链接");
    }
  }
</script>

<svelte:head>
  <title>文件管理 - 存证平台</title>
</svelte:head>

<div class="space-y-6">
  <div class="flex items-center justify-between">
    <div>
      <h1 class="text-3xl font-bold tracking-tight">{m.files_heading()}</h1>
      <p class="text-muted-foreground mt-1">管理您的存证文件</p>
    </div>
    <Button href="/upload">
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
          d="M12 4v16m8-8H4"
        />
      </svg>
      {m.files_upload_cta()}
    </Button>
  </div>

  <FileActiveUploadsBanner
    activeTasks={upload.activeTasks}
    totalProgress={upload.totalProgress}
  />

  <FileFilterBar
    bind:keyword
    bind:statusFilter
    bind:startTime
    bind:endTime
    {selectedCount}
    {isBatchStarting}
    onSearch={handleSearch}
    onReset={handleReset}
    onStartBatchDownload={startBatchDownload}
  />

  <FileBatchDownloadBanner
    batchState={download.batchState}
    {isRetryingFailed}
    onRetryFailed={retryBatchFailed}
    onClearBatch={() => download.clearBatchState()}
  />

  <FileListTable
    {files}
    {loading}
    {page}
    {total}
    {pageSize}
    {selectedFileIds}
    {selectableFiles}
    {allCurrentPageSelected}
    downloadTasks={download.tasks}
    onPageChange={(nextPage) => loadFiles(false, nextPage)}
    onToggleSelectAll={toggleSelectAll}
    onToggleFileSelection={toggleFileSelection}
    onNavigateDetail={(fileHash) => goto(`/files/${fileHash}`)}
    onDownload={handleDownload}
    onOpenShare={openShareDialog}
    onOpenDelete={openDeleteDialog}
  />
</div>

<FileShareDialog
  bind:open={shareDialogOpen}
  {shareFile}
  bind:shareExpireHours
  bind:shareType
  {shareCode}
  {shareLink}
  {isSharing}
  onShare={handleShare}
  onCopyShareLink={copyShareLink}
/>

<FileDeleteDialog
  bind:open={deleteDialogOpen}
  {deleteTarget}
  {isDeleting}
  onConfirmDelete={confirmDelete}
/>
