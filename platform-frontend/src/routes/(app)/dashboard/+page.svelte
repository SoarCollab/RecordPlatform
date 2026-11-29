<script lang="ts">
  import { onMount } from "svelte";
  import { useAuth } from "$stores/auth.svelte";
  import { useNotifications } from "$stores/notifications.svelte";
  import { formatDateTime, formatFileSize } from "$utils/format";
  import { getFiles, getUserFileStats } from "$api/endpoints/files";
  import {
    getUnreadConversationCount,
    getUnreadAnnouncementCount,
  } from "$api/endpoints/messages";
  import { getPendingCount as getTicketPendingCount } from "$api/endpoints/tickets";
  import type { FileVO } from "$api/types";
  import { FileStatus, FileStatusLabel } from "$api/types";
  import { fly } from "svelte/transition";
  import { AppIcon } from "$components/ui/app-icon";
  import { Skeleton } from "$components/ui/skeleton";
  import * as Card from "$components/ui/card";
  import { Button } from "$components/ui/button";
  import { Badge } from "$components/ui/badge";

  const auth = useAuth();
  const notifications = useNotifications();

  let loading = $state(true);
  let fileCount = $state(0);
  let storageUsed = $state(0);
  let unreadMessages = $state(0);
  let unreadAnnouncements = $state(0);
  let pendingTickets = $state(0);
  let recentFiles = $state<FileVO[]>([]);

  type MetricItem = {
    label: string;
    value: string;
    href: string;
  };

  /** Compact status metrics rendered below the primary action tiles. */
  const metrics = $derived<MetricItem[]>([
    {
      label: "文件总数",
      value: fileCount.toString(),
      href: "/files",
    },
    {
      label: "存储用量",
      value: formatFileSize(storageUsed),
      href: "/files",
    },
    {
      label: "未读消息",
      value: unreadMessages.toString(),
      href: "/messages",
    },
    {
      label: "待处理工单",
      value: pendingTickets.toString(),
      href: "/tickets",
    },
  ]);

  onMount(() => {
    loadDashboardData();
  });

  /** Fetches dashboard statistics, recent files, and unread/pending counters in parallel. */
  async function loadDashboardData() {
    loading = true;

    try {
      const [
        statsResult,
        filesResult,
        messagesResult,
        announcementsResult,
        ticketsResult,
      ] = await Promise.allSettled([
        getUserFileStats(),
        getFiles({ pageNum: 1, pageSize: 5 }),
        getUnreadConversationCount(),
        getUnreadAnnouncementCount(),
        getTicketPendingCount(),
      ]);

      if (statsResult.status === "fulfilled") {
        const stats = statsResult.value;
        fileCount = stats.totalFiles;
        storageUsed = stats.totalStorage;
      }

      if (filesResult.status === "fulfilled") {
        recentFiles = filesResult.value.records;
      }

      if (messagesResult.status === "fulfilled") {
        unreadMessages = messagesResult.value.count;
      }

      if (announcementsResult.status === "fulfilled") {
        unreadAnnouncements = announcementsResult.value.count;
      }

      if (ticketsResult.status === "fulfilled") {
        pendingTickets = ticketsResult.value.count;
      }
    } catch (err) {
      notifications.error(
        "加载失败",
        err instanceof Error ? err.message : "请稍后重试",
      );
    } finally {
      loading = false;
    }
  }

  /** Maps file processing status to semantic badge utility classes. */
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

<svelte:head>
  <title>仪表盘 - 存证平台</title>
</svelte:head>

<div class="space-y-5">
  {#if unreadAnnouncements > 0}
    <div in:fly={{ y: -8, duration: 240 }} data-callout="announcement">
      <a
        href="/announcements"
        class="group flex items-center justify-between gap-3 rounded-lg border border-amber-200 bg-amber-50 px-3.5 py-2.5 text-sm font-medium text-amber-900 transition-colors hover:bg-amber-100 dark:border-amber-800 dark:bg-amber-900/20 dark:text-amber-100 dark:hover:bg-amber-900/30"
      >
        <div class="flex min-w-0 items-center gap-2.5">
          <AppIcon
            name="megaphone"
            class="h-4 w-4 shrink-0 text-amber-600 dark:text-amber-400"
          />
          <span class="truncate">
            您有 {unreadAnnouncements} 条未读系统公告
          </span>
        </div>
        <span
          class="inline-flex shrink-0 items-center gap-1 text-xs font-medium text-amber-700 dark:text-amber-300"
        >
          查看系统公告
          <AppIcon
            name="chevron-right"
            class="h-3.5 w-3.5 transition-transform group-hover:translate-x-0.5"
          />
        </span>
      </a>
    </div>
  {/if}

  <div>
    <h1 class="text-2xl font-bold tracking-tight sm:text-3xl">概览</h1>
    <p class="text-muted-foreground mt-1 text-sm">
      欢迎回来，{auth.displayName}，这里是您的数字资产中心。
    </p>
  </div>

  <section class="space-y-3.5" data-callout="actions-and-metrics">
    <div class="grid gap-3.5 sm:grid-cols-3">
      <a
        href="/upload"
        class="group bg-primary text-primary-foreground border-primary hover:bg-primary/90 flex flex-col justify-between gap-4 rounded-xl border px-5 py-4.5 shadow-xs transition-colors"
      >
        <div class="flex items-center justify-between">
          <AppIcon name="upload" class="h-[18px] w-[18px]" />
          <AppIcon
            name="chevron-right"
            class="h-4 w-4 opacity-75 transition-transform group-hover:translate-x-0.5"
          />
        </div>
        <div>
          <p class="text-[15px] font-semibold leading-snug">上传文件</p>
          <p class="text-primary-foreground/75 mt-1 text-xs">
            存证您的文件并自动上链
          </p>
        </div>
      </a>

      <a
        href="/files"
        class="group bg-card text-card-foreground hover:border-foreground/20 hover:bg-accent/50 flex flex-col justify-between gap-4 rounded-xl border px-5 py-4.5 shadow-xs transition-colors"
      >
        <div class="flex items-center justify-between">
          <AppIcon name="folder" class="text-foreground h-[18px] w-[18px]" />
          <AppIcon
            name="chevron-right"
            class="text-muted-foreground h-4 w-4 transition-transform group-hover:translate-x-0.5"
          />
        </div>
        <div>
          <p class="text-[15px] font-semibold leading-snug">文件管理</p>
          {#if loading}
            <Skeleton class="mt-1.5 h-3.5 w-24" />
          {:else}
            <p class="text-muted-foreground mt-1 text-xs">
              共 {fileCount} 个存证文件
            </p>
          {/if}
        </div>
      </a>

      <a
        href="/tickets/new"
        class="group bg-card text-card-foreground hover:border-foreground/20 hover:bg-accent/50 flex flex-col justify-between gap-4 rounded-xl border px-5 py-4.5 shadow-xs transition-colors"
      >
        <div class="flex items-center justify-between">
          <AppIcon name="ticket" class="text-foreground h-[18px] w-[18px]" />
          <AppIcon
            name="chevron-right"
            class="text-muted-foreground h-4 w-4 transition-transform group-hover:translate-x-0.5"
          />
        </div>
        <div>
          <p class="text-[15px] font-semibold leading-snug">提交工单</p>
          {#if loading}
            <Skeleton class="mt-1.5 h-3.5 w-24" />
          {:else}
            <p class="text-muted-foreground mt-1 text-xs">
              {pendingTickets} 条待处理工单
            </p>
          {/if}
        </div>
      </a>
    </div>

    {#if loading}
      <div class="grid gap-3 sm:grid-cols-2 lg:grid-cols-4">
        {#each Array(4) as _}
          <div
            class="bg-card flex items-center justify-between rounded-lg border px-4 py-3"
          >
            <Skeleton class="h-3.5 w-16" />
            <Skeleton class="h-5 w-12" />
          </div>
        {/each}
      </div>
    {:else}
      <div class="grid gap-3 sm:grid-cols-2 lg:grid-cols-4">
        {#each metrics as metric, i (metric.label)}
          <div in:fly={{ y: 12, duration: 240, delay: i * 40 }}>
            <a
              href={metric.href}
              class="bg-card text-card-foreground hover:border-foreground/20 hover:bg-accent/50 flex items-baseline justify-between rounded-lg border px-4 py-3 shadow-2xs transition-colors"
            >
              <span class="text-muted-foreground text-xs font-medium sm:text-[13px]">
                {metric.label}
              </span>
              <span class="text-base font-bold tabular-nums">
                {metric.value}
              </span>
            </a>
          </div>
        {/each}
      </div>
    {/if}
  </section>

  <div data-callout="recent-files">
    <Card.Root class="gap-0 overflow-hidden py-0">
      <Card.Header
        class="flex flex-row items-center justify-between border-b px-5 py-4 [.border-b]:pb-4"
      >
        <Card.Title class="text-base font-semibold">最近文件</Card.Title>
        <Button
          variant="ghost"
          size="sm"
          href="/files"
          class="text-muted-foreground hover:text-foreground h-8 gap-1 px-2"
        >
          查看全部
          <AppIcon name="chevron-right" class="h-3.5 w-3.5" />
        </Button>
      </Card.Header>

      <Card.Content class="p-0">
        {#if loading}
          <div
            class="bg-muted/40 text-muted-foreground hidden border-b px-5 py-2.5 text-xs font-medium sm:grid sm:grid-cols-[minmax(0,2.4fr)_110px_130px_100px_24px] sm:items-center sm:gap-3"
          >
            <span>文件名</span>
            <span>大小</span>
            <span>上传日期</span>
            <span>状态</span>
            <span></span>
          </div>
          <div class="divide-border divide-y">
            {#each Array(5) as _}
              <div
                class="grid grid-cols-[minmax(0,1fr)_auto] items-center gap-3 px-5 py-3.5 sm:grid-cols-[minmax(0,2.4fr)_110px_130px_100px_24px]"
              >
                <div class="flex items-center gap-2.5">
                  <Skeleton class="h-8 w-8 shrink-0 rounded-md" />
                  <Skeleton class="h-4 w-40" />
                </div>
                <Skeleton class="hidden h-3.5 w-14 sm:block" />
                <Skeleton class="hidden h-3.5 w-20 sm:block" />
                <Skeleton class="h-6 w-14 rounded-full" />
                <span class="hidden sm:block"></span>
              </div>
            {/each}
          </div>
        {:else if recentFiles.length === 0}
          <div
            class="flex flex-col items-center justify-center px-5 py-12 text-center"
          >
            <div
              class="bg-muted mb-4 flex h-14 w-14 items-center justify-center rounded-full"
            >
              <AppIcon name="folder" class="text-muted-foreground h-7 w-7" />
            </div>
            <p class="text-muted-foreground text-sm">暂无文件</p>
            <Button variant="link" href="/upload" class="mt-2">
              上传您的第一个文件
            </Button>
          </div>
        {:else}
          <div
            class="bg-muted/40 text-muted-foreground hidden border-b px-5 py-2.5 text-xs font-medium sm:grid sm:grid-cols-[minmax(0,2.4fr)_110px_130px_100px_24px] sm:items-center sm:gap-3"
          >
            <span>文件名</span>
            <span>大小</span>
            <span>上传日期</span>
            <span>状态</span>
            <span></span>
          </div>
          <div class="divide-border divide-y">
            {#each recentFiles as file, i (file.id)}
              <a
                href="/files/{file.fileHash}"
                class="group hover:bg-muted/50 grid grid-cols-[minmax(0,1fr)_auto] items-center gap-3 px-5 py-3.5 text-sm transition-colors sm:grid-cols-[minmax(0,2.4fr)_110px_130px_100px_24px]"
                in:fly={{ y: 8, duration: 240, delay: i * 40 }}
              >
                <div class="flex min-w-0 items-center gap-2.5">
                  <div
                    class="bg-primary/8 text-primary flex h-8 w-8 shrink-0 items-center justify-center rounded-md"
                  >
                    <AppIcon name="file-text" class="h-4 w-4" />
                  </div>
                  <div class="min-w-0">
                    <p class="truncate font-medium">{file.fileName}</p>
                    <p class="text-muted-foreground text-xs sm:hidden">
                      {formatFileSize(file.fileSize)} · {formatDateTime(
                        file.createTime,
                        "date",
                      )}
                    </p>
                  </div>
                </div>
                <span
                  class="text-muted-foreground hidden text-[13px] tabular-nums sm:block"
                >
                  {formatFileSize(file.fileSize)}
                </span>
                <span
                  class="text-muted-foreground hidden text-[13px] tabular-nums sm:block"
                >
                  {formatDateTime(file.createTime, "date")}
                </span>
                <div>
                  <Badge
                    class={getStatusColorClass(file.status)}
                    variant="outline"
                  >
                    {FileStatusLabel[file.status]}
                  </Badge>
                </div>
                <div class="hidden justify-end sm:flex">
                  <AppIcon
                    name="chevron-right"
                    class="text-muted-foreground h-4 w-4 transition-transform group-hover:translate-x-0.5"
                  />
                </div>
              </a>
            {/each}
          </div>
        {/if}
      </Card.Content>
    </Card.Root>
  </div>
</div>
