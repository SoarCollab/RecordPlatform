<script lang="ts">
  import { onDestroy, onMount } from "svelte";
  import { useNotifications } from "$stores/notifications.svelte";
  import {
    forceCancelShare,
    forceDeleteFile,
    getAllFiles,
    getAllShares,
    getFileDetail,
    getShareAccessLogs,
    updateFileStatus,
  } from "$api/endpoints/admin";
  import { downloadFile } from "$api/endpoints/files";
  import {
    AdminFileStatus,
    AdminFileStatusLabel,
    AdminShareStatus,
    type AdminFileDetailVO,
    type AdminFileVO,
    type AdminShareVO,
    type ShareAccessLogVO,
  } from "$api/types";
  import type { BadgeVariant } from "$components/ui/badge";
  import * as Tabs from "$components/ui/tabs";
  import AdminFileDetailDialog from "$components/admin/files/AdminFileDetailDialog.svelte";
  import AdminFilesTab from "$components/admin/files/AdminFilesTab.svelte";
  import AdminForceActionDialog from "$components/admin/files/AdminForceActionDialog.svelte";
  import AdminShareLogsDialog from "$components/admin/files/AdminShareLogsDialog.svelte";
  import AdminSharesTab from "$components/admin/files/AdminSharesTab.svelte";
  import FilePreviewDialog from "$components/files/FilePreviewDialog.svelte";

  const notifications = useNotifications();

  let activeTab = $state<"files" | "shares">("files");

  // File list state
  let files = $state<AdminFileVO[]>([]);
  let filesLoading = $state(true);
  let filesPageNum = $state(1);
  let filesTotalPages = $state(1);
  let filesKeyword = $state("");
  let filesStatus = $state<number | "">("");
  let filesSourceType = $state<"" | "original" | "shared">("");
  let filesOwnerName = $state("");
  let filesStartTime = $state("");
  let filesEndTime = $state("");

  // Share list state
  let shares = $state<AdminShareVO[]>([]);
  let sharesLoading = $state(true);
  let sharesPageNum = $state(1);
  let sharesTotalPages = $state(1);
  let sharesKeyword = $state("");
  let sharesStatus = $state<number | "">("");
  let sharesShareType = $state<number | "">("");
  let sharesSharerName = $state("");
  let sharesStartTime = $state("");
  let sharesEndTime = $state("");

  // Detail dialog state
  let detailDialogOpen = $state(false);
  let selectedFile = $state<AdminFileDetailVO | null>(null);
  let detailLoading = $state(false);
  let statusUpdatingId = $state<string | null>(null);

  // Force delete / cancel dialog state
  let deleteDialogOpen = $state(false);
  let deleteTarget = $state<{
    type: "file" | "share";
    id: string;
    name: string;
  } | null>(null);
  let deleteReason = $state("");
  let deleting = $state(false);

  // Share access logs dialog state
  let logsDialogOpen = $state(false);
  let logsShareCode = $state("");
  let accessLogs = $state<ShareAccessLogVO[]>([]);
  let logsLoading = $state(false);
  let logsPageNum = $state(1);
  let logsTotalPages = $state(1);
  const logsPageSize = 20;

  // Preview dialog state
  let previewDialogOpen = $state(false);
  let previewUrl = $state("");
  let previewContentType = $state("");
  let previewFileName = $state("");
  let previewLoading = $state(false);
  let previewExpanded = $state(false);

  // Download state
  let downloadingHash = $state<string | null>(null);

  onMount(() => {
    loadFiles();
  });

  onDestroy(() => {
    if (previewUrl) URL.revokeObjectURL(previewUrl);
  });

  async function loadFiles() {
    filesLoading = true;
    try {
      const result = await getAllFiles({
        pageNum: filesPageNum,
        pageSize: 20,
        keyword: filesKeyword || undefined,
        status: filesStatus !== "" ? filesStatus : undefined,
        originalOnly: filesSourceType === "original" ? true : undefined,
        sharedOnly: filesSourceType === "shared" ? true : undefined,
        ownerName: filesOwnerName || undefined,
        startTime: filesStartTime || undefined,
        endTime: filesEndTime || undefined,
      });
      files = result.records;
      filesTotalPages = Math.max(1, Math.ceil(result.total / 20));
      if (
        result.records.length === 0 &&
        result.total > 0 &&
        filesPageNum > filesTotalPages
      ) {
        filesPageNum = filesTotalPages;
        await loadFiles();
        return;
      }
    } catch (err) {
      notifications.error(
        "加载失败",
        err instanceof Error ? err.message : "请稍后重试",
      );
    } finally {
      filesLoading = false;
    }
  }

  async function loadShares() {
    sharesLoading = true;
    try {
      const result = await getAllShares({
        pageNum: sharesPageNum,
        pageSize: 20,
        keyword: sharesKeyword || undefined,
        status: sharesStatus !== "" ? sharesStatus : undefined,
        shareType: sharesShareType !== "" ? sharesShareType : undefined,
        sharerName: sharesSharerName || undefined,
        startTime: sharesStartTime || undefined,
        endTime: sharesEndTime || undefined,
      });
      shares = result.records;
      sharesTotalPages = Math.max(1, Math.ceil(result.total / 20));
      if (
        result.records.length === 0 &&
        result.total > 0 &&
        sharesPageNum > sharesTotalPages
      ) {
        sharesPageNum = sharesTotalPages;
        await loadShares();
        return;
      }
    } catch (err) {
      notifications.error(
        "加载失败",
        err instanceof Error ? err.message : "请稍后重试",
      );
    } finally {
      sharesLoading = false;
    }
  }

  async function loadLogsPage() {
    logsLoading = true;
    try {
      const result = await getShareAccessLogs(logsShareCode, {
        pageNum: logsPageNum,
        pageSize: logsPageSize,
      });
      accessLogs = result.records;
      logsTotalPages = Math.max(1, Math.ceil(result.total / logsPageSize));
    } catch (err) {
      notifications.error(
        "加载日志失败",
        err instanceof Error ? err.message : "请稍后重试",
      );
    } finally {
      logsLoading = false;
    }
  }

  function handleFilesSearch() {
    filesPageNum = 1;
    loadFiles();
  }

  function handleSharesSearch() {
    sharesPageNum = 1;
    loadShares();
  }

  function clearFilesFilters() {
    filesKeyword = "";
    filesStatus = "";
    filesSourceType = "";
    filesOwnerName = "";
    filesStartTime = "";
    filesEndTime = "";
    filesPageNum = 1;
    loadFiles();
  }

  function clearSharesFilters() {
    sharesKeyword = "";
    sharesStatus = "";
    sharesShareType = "";
    sharesSharerName = "";
    sharesStartTime = "";
    sharesEndTime = "";
    sharesPageNum = 1;
    loadShares();
  }

  async function handleViewDetail(file: AdminFileVO) {
    detailDialogOpen = true;
    detailLoading = true;
    try {
      selectedFile = await getFileDetail(file.id);
    } catch (err) {
      notifications.error(
        "加载详情失败",
        err instanceof Error ? err.message : "请稍后重试",
      );
      detailDialogOpen = false;
    } finally {
      detailLoading = false;
    }
  }

  async function handleUpdateStatus(fileId: string, newStatus: number) {
    statusUpdatingId = fileId;
    try {
      await updateFileStatus(fileId, { status: newStatus });
      notifications.success("状态更新成功");
      loadFiles();
      if (selectedFile && selectedFile.id === fileId) {
        selectedFile = {
          ...selectedFile,
          status: newStatus,
          statusDesc: AdminFileStatusLabel[newStatus],
        };
      }
    } catch (err) {
      notifications.error(
        "更新失败",
        err instanceof Error ? err.message : "请稍后重试",
      );
    } finally {
      statusUpdatingId = null;
    }
  }

  function confirmDelete(type: "file" | "share", id: string, name: string) {
    deleteTarget = { type, id, name };
    deleteReason = "";
    deleteDialogOpen = true;
  }

  async function executeDelete() {
    if (!deleteTarget) return;
    deleting = true;
    try {
      if (deleteTarget.type === "file") {
        await forceDeleteFile(deleteTarget.id, deleteReason || undefined);
        notifications.success("文件已删除");
        loadFiles();
      } else {
        await forceCancelShare(deleteTarget.id, deleteReason || undefined);
        notifications.success("分享已取消");
        loadShares();
      }
      deleteDialogOpen = false;
    } catch (err) {
      notifications.error(
        "操作失败",
        err instanceof Error ? err.message : "请稍后重试",
      );
    } finally {
      deleting = false;
    }
  }

  async function handleViewLogs(shareCode: string) {
    logsShareCode = shareCode;
    logsDialogOpen = true;
    logsPageNum = 1;
    await loadLogsPage();
  }

  function handleTabChange(tab: string) {
    activeTab = tab as "files" | "shares";
    if (tab === "shares" && shares.length === 0) {
      loadShares();
    }
  }

  async function handlePreview(
    fileHash: string,
    contentType: string,
    fileName: string,
  ) {
    previewLoading = true;
    previewDialogOpen = true;
    previewExpanded = false;
    previewContentType = contentType;
    previewFileName = fileName;
    previewUrl = "";
    try {
      const blob = await downloadFile(fileHash);
      previewUrl = URL.createObjectURL(blob);
    } catch (err) {
      notifications.error(
        "预览失败",
        err instanceof Error ? err.message : "无法加载文件",
      );
      previewDialogOpen = false;
    } finally {
      previewLoading = false;
    }
  }

  function closePreview() {
    previewDialogOpen = false;
    previewExpanded = false;
    if (previewUrl) {
      URL.revokeObjectURL(previewUrl);
      previewUrl = "";
    }
  }

  async function handleDownload(fileHash: string, fileName: string) {
    downloadingHash = fileHash;
    try {
      const blob = await downloadFile(fileHash);
      const url = URL.createObjectURL(blob);
      const a = document.createElement("a");
      a.href = url;
      a.download = fileName;
      document.body.appendChild(a);
      a.click();
      document.body.removeChild(a);
      URL.revokeObjectURL(url);
      notifications.success("下载完成");
    } catch (err) {
      notifications.error(
        "下载失败",
        err instanceof Error ? err.message : "请稍后重试",
      );
    } finally {
      downloadingHash = null;
    }
  }

  function getFileStatusBadgeVariant(status: number): BadgeVariant {
    switch (status) {
      case AdminFileStatus.COMPLETED:
        return "default";
      case AdminFileStatus.FAILED:
        return "destructive";
      case AdminFileStatus.DELETED:
        return "secondary";
      case AdminFileStatus.PROCESSING:
      default:
        return "outline";
    }
  }

  function getShareStatusBadgeVariant(status: number): BadgeVariant {
    switch (status) {
      case AdminShareStatus.ACTIVE:
        return "default";
      case AdminShareStatus.CANCELLED:
        return "destructive";
      case AdminShareStatus.EXPIRED:
        return "secondary";
      default:
        return "outline";
    }
  }
</script>

<svelte:head>
  <title>文件审计 - 管理后台</title>
</svelte:head>

<div class="mx-auto max-w-7xl space-y-6">
  <div>
    <h1 class="text-2xl font-bold">文件审计</h1>
    <p class="text-muted-foreground">管理和审查系统中的所有文件和分享</p>
  </div>

  <Tabs.Root value={activeTab} onValueChange={handleTabChange}>
    <Tabs.List>
      <Tabs.Trigger value="files">文件管理</Tabs.Trigger>
      <Tabs.Trigger value="shares">分享管理</Tabs.Trigger>
    </Tabs.List>

    <Tabs.Content value="files" class="mt-4">
      <AdminFilesTab
        {files}
        {filesLoading}
        bind:filesPageNum
        {filesTotalPages}
        bind:filesKeyword
        bind:filesStatus
        bind:filesSourceType
        bind:filesOwnerName
        bind:filesStartTime
        bind:filesEndTime
        {downloadingHash}
        {getFileStatusBadgeVariant}
        onSearch={handleFilesSearch}
        onClearFilters={clearFilesFilters}
        onLoadFiles={loadFiles}
        onPreview={handlePreview}
        onDownload={handleDownload}
        onViewDetail={handleViewDetail}
        onConfirmDelete={confirmDelete}
      />
    </Tabs.Content>

    <Tabs.Content value="shares" class="mt-4">
      <AdminSharesTab
        {shares}
        {sharesLoading}
        bind:sharesPageNum
        {sharesTotalPages}
        bind:sharesKeyword
        bind:sharesStatus
        bind:sharesShareType
        bind:sharesSharerName
        bind:sharesStartTime
        bind:sharesEndTime
        {getShareStatusBadgeVariant}
        onSearch={handleSharesSearch}
        onClearFilters={clearSharesFilters}
        onLoadShares={loadShares}
        onViewLogs={handleViewLogs}
        onConfirmDelete={confirmDelete}
      />
    </Tabs.Content>
  </Tabs.Root>
</div>

<AdminFileDetailDialog
  bind:open={detailDialogOpen}
  {selectedFile}
  {detailLoading}
  {downloadingHash}
  {statusUpdatingId}
  {getFileStatusBadgeVariant}
  {getShareStatusBadgeVariant}
  onPreview={handlePreview}
  onDownload={handleDownload}
  onUpdateStatus={handleUpdateStatus}
  onForceDelete={(id, name) => confirmDelete("file", id, name)}
/>

<AdminForceActionDialog
  bind:open={deleteDialogOpen}
  {deleteTarget}
  bind:deleteReason
  {deleting}
  onExecuteDelete={executeDelete}
/>

<AdminShareLogsDialog
  bind:open={logsDialogOpen}
  {logsShareCode}
  {accessLogs}
  {logsLoading}
  bind:logsPageNum
  {logsTotalPages}
  onLoadLogsPage={loadLogsPage}
/>

<FilePreviewDialog
  open={previewDialogOpen}
  {previewUrl}
  {previewContentType}
  {previewFileName}
  {previewLoading}
  bind:previewExpanded
  onClose={closePreview}
/>
