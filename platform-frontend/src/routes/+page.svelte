<script lang="ts">
  import { goto } from "$app/navigation";
  import { fly } from "svelte/transition";
  import { onMount } from "svelte";
  import { getToken } from "$api/client";
  import { getStoredScopeHint, landingForScope } from "$utils/authSession";
  import { Button } from "$components/ui/button";
  import { Badge } from "$components/ui/badge";
  import { AppIcon, type AppIconName } from "$components/ui/app-icon";
  import logo from "$lib/assets/logo.png";

  onMount(() => {
    if (getToken())
      void goto(landingForScope(getStoredScopeHint()), { replaceState: true });
  });

  const features = [
    {
      icon: "shield-check",
      title: "区块链存证",
      description: "基于 FISCO BCOS 联盟链，文件哈希永久上链，不可篡改",
    },
    {
      icon: "lock",
      title: "安全加密",
      description: "文件分片加密存储，多节点冗余备份，数据安全有保障",
    },
    {
      icon: "share-2",
      title: "便捷分享",
      description: "一键生成分享链接，支持密码保护和有效期设置",
    },
    {
      icon: "activity",
      title: "实时追踪",
      description: "完整的操作审计日志，文件状态实时追踪",
    },
  ];

  interface PreviewNavItem {
    label: string;
    icon: AppIconName;
    active?: boolean;
  }

  interface PreviewStatItem {
    label: string;
    value: string;
  }

  interface PreviewFileItem {
    format: string;
    name: string;
    meta: string;
    statusLabel: string;
    done: boolean;
  }

  interface PreviewQuickAction {
    title: string;
    description: string;
  }

  // Static workspace preview items mirroring the authenticated dashboard view.
  const previewNavItems: PreviewNavItem[] = [
    { label: "概览", icon: "home", active: true },
    { label: "我的文件", icon: "folder" },
    { label: "上传文件", icon: "upload" },
    { label: "我的分享", icon: "share" },
    { label: "好友", icon: "users" },
    { label: "消息", icon: "message" },
    { label: "工单", icon: "ticket" },
  ];

  const previewStats: PreviewStatItem[] = [
    { label: "文件总数", value: "24" },
    { label: "存储用量", value: "186.4 MB" },
    { label: "未读消息", value: "2" },
    { label: "待处理工单", value: "1" },
  ];

  const previewFiles: PreviewFileItem[] = [
    {
      format: "PDF",
      name: "2026年度审计报告.pdf",
      meta: "4.2 MB · 2026-11-28 · 0x8a3f...c91b",
      statusLabel: "已完成",
      done: true,
    },
    {
      format: "DOC",
      name: "服务合作协议_v2.docx",
      meta: "1.8 MB · 2026-11-27 · 0x4e10...7b2a",
      statusLabel: "已完成",
      done: true,
    },
    {
      format: "PDF",
      name: "系统架构说明.pdf",
      meta: "12.6 MB · 2026-11-29 · 正在上链",
      statusLabel: "处理中",
      done: false,
    },
  ];

  const previewQuickActions: PreviewQuickAction[] = [
    { title: "上传文件", description: "存证您的文件" },
    { title: "文件管理", description: "管理存证文件" },
    { title: "提交工单", description: "反馈问题" },
  ];

  /** Smoothly scrolls the viewport to an in-page landing section. */
  function scrollToSection(sectionId: string): void {
    document.getElementById(sectionId)?.scrollIntoView({ behavior: "smooth" });
  }
</script>

<svelte:head>
  <title>存证平台 - 区块链文件存证服务</title>
</svelte:head>

<div class="flex min-h-screen flex-col">
  <!-- 页头 -->
  <header data-callout="header" class="bg-card border-b">
    <div
      class="container mx-auto flex h-16 max-w-6xl items-center justify-between gap-6 px-6"
    >
      <div class="flex items-center gap-2.5">
        <img src={logo} alt="Logo" class="h-8 w-8 rounded-lg" />
        <span class="text-lg font-bold tracking-tight">存证平台</span>
      </div>
      <nav
        aria-label="页面导航"
        class="text-muted-foreground hidden items-center gap-7 text-sm font-medium md:flex"
      >
        <button
          type="button"
          class="hover:text-foreground transition-colors"
          onclick={() => scrollToSection("overview")}
        >
          产品概览
        </button>
        <button
          type="button"
          class="hover:text-foreground transition-colors"
          onclick={() => scrollToSection("features")}
        >
          核心功能
        </button>
      </nav>
      <div class="flex items-center gap-3">
        <Button variant="ghost" onclick={() => goto("/login")}>登录</Button>
        <Button onclick={() => goto("/register")}>注册</Button>
      </div>
    </div>
  </header>

  <!-- 主视觉 -->
  <main class="flex-1">
    <section class="container mx-auto max-w-6xl px-6 pt-16 pb-14 text-center">
      <h1
        class="mx-auto mb-4 max-w-3xl text-4xl font-bold tracking-tight sm:text-5xl"
      >
        安全可靠的区块链存证服务
      </h1>
      <p class="text-muted-foreground mx-auto mb-7 max-w-2xl text-lg">
        基于联盟链技术，为您的重要文件提供不可篡改的存证服务。上传即上链，安全永久保存。
      </p>
      <div class="flex justify-center gap-3">
        <Button size="lg" onclick={() => goto("/register")}>立即开始</Button>
        <Button
          variant="outline"
          size="lg"
          onclick={() => scrollToSection("features")}
        >
          了解更多
        </Button>
      </div>

      <!-- 工作台预览 -->
      <section
        id="overview"
        data-callout="preview"
        aria-label="存证平台工作台界面预览"
        class="bg-card mx-auto mt-11 max-w-[1060px] overflow-hidden rounded-2xl border text-left shadow-lg"
      >
        <div
          class="bg-muted/50 flex h-10 items-center justify-between border-b px-4"
        >
          <div class="flex items-center gap-1.5" aria-hidden="true">
            <span class="bg-border h-2.5 w-2.5 rounded-full"></span>
            <span class="bg-border h-2.5 w-2.5 rounded-full"></span>
            <span class="bg-border h-2.5 w-2.5 rounded-full"></span>
          </div>
          <span class="text-muted-foreground text-xs font-medium">
            存证平台 · 数字资产概览
          </span>
          <span class="text-muted-foreground text-xs font-medium">
            FISCO BCOS 已连接
          </span>
        </div>

        <div class="bg-background grid md:grid-cols-[200px_minmax(0,1fr)]">
          <aside class="bg-card hidden flex-col gap-1 border-r p-3 md:flex">
            {#each previewNavItems as item (item.label)}
              <div
                class="flex items-center gap-2.5 rounded-md px-2.5 py-2 text-xs font-medium {item.active
                  ? 'bg-secondary text-foreground font-semibold'
                  : 'text-muted-foreground'}"
              >
                <AppIcon name={item.icon} class="h-3.5 w-3.5 shrink-0" />
                <span>{item.label}</span>
              </div>
            {/each}
          </aside>

          <div class="bg-muted/30 space-y-4 p-5 sm:p-6">
            <div class="flex items-center justify-between gap-4">
              <div>
                <h2 class="text-base font-bold">概览</h2>
                <p class="text-muted-foreground text-xs">
                  欢迎回来，这里是您的数字资产中心。
                </p>
              </div>
              <Button size="sm" onclick={() => goto("/register")}>
                上传文件
              </Button>
            </div>

            <div class="grid grid-cols-2 gap-3 sm:grid-cols-4">
              {#each previewStats as stat (stat.label)}
                <div class="bg-card rounded-xl border px-3.5 py-3">
                  <p class="text-muted-foreground mb-1.5 text-xs">
                    {stat.label}
                  </p>
                  <p class="text-xl font-bold">{stat.value}</p>
                </div>
              {/each}
            </div>

            <div class="grid gap-3.5 lg:grid-cols-[2fr_1fr]">
              <div class="bg-card rounded-xl border p-4">
                <div class="mb-3 flex items-center justify-between">
                  <span class="text-sm font-semibold">最近文件</span>
                  <span class="text-muted-foreground text-xs">查看全部</span>
                </div>
                <div class="divide-y">
                  {#each previewFiles as file (file.name)}
                    <div
                      class="flex items-center justify-between gap-3 py-2.5 first:pt-1 last:pb-1"
                    >
                      <div class="flex min-w-0 items-center gap-2.5">
                        <div
                          class="bg-primary/10 text-primary flex h-7 w-7 shrink-0 items-center justify-center rounded-md text-[11px] font-bold"
                        >
                          {file.format}
                        </div>
                        <div class="min-w-0">
                          <p class="truncate text-xs font-medium">
                            {file.name}
                          </p>
                          <p class="text-muted-foreground truncate text-[11px]">
                            {file.meta}
                          </p>
                        </div>
                      </div>
                      <Badge
                        variant="outline"
                        class={file.done
                          ? "border-green-200 bg-green-100 text-green-800 dark:border-green-800 dark:bg-green-900/30 dark:text-green-300"
                          : "border-yellow-200 bg-yellow-100 text-yellow-800 dark:border-yellow-800 dark:bg-yellow-900/30 dark:text-yellow-300"}
                      >
                        {file.statusLabel}
                      </Badge>
                    </div>
                  {/each}
                </div>
              </div>

              <div class="bg-card rounded-xl border p-4">
                <div class="mb-3">
                  <span class="text-sm font-semibold">快速操作</span>
                </div>
                <div class="space-y-2">
                  {#each previewQuickActions as action (action.title)}
                    <div class="rounded-lg border px-3 py-2.5">
                      <p class="text-xs font-semibold">{action.title}</p>
                      <p class="text-muted-foreground text-[11px]">
                        {action.description}
                      </p>
                    </div>
                  {/each}
                </div>
              </div>
            </div>
          </div>
        </div>
      </section>
    </section>

    <!-- 功能特性 -->
    <section id="features" class="bg-muted/50 border-t py-16">
      <div class="container mx-auto max-w-6xl px-6">
        <h2 class="mb-9 text-center text-3xl font-bold">核心功能</h2>
        <div class="grid gap-6 sm:grid-cols-2 lg:grid-cols-4">
          {#each features as feature, i (feature.title)}
            <div
              class="bg-card rounded-xl border p-6"
              in:fly={{ y: 20, duration: 400, delay: i * 100 }}
            >
              <div
                class="bg-primary/10 text-primary mb-4 flex h-11 w-11 items-center justify-center rounded-lg"
              >
                <svg
                  class="h-6 w-6"
                  fill="none"
                  stroke="currentColor"
                  viewBox="0 0 24 24"
                >
                  {#if feature.icon === "shield-check"}
                    <path
                      stroke-linecap="round"
                      stroke-linejoin="round"
                      stroke-width="2"
                      d="M9 12l2 2 4-4m5.618-4.016A11.955 11.955 0 0112 2.944a11.955 11.955 0 01-8.618 3.04A12.02 12.02 0 003 9c0 5.591 3.824 10.29 9 11.622 5.176-1.332 9-6.03 9-11.622 0-1.042-.133-2.052-.382-3.016z"
                    />
                  {:else if feature.icon === "lock"}
                    <path
                      stroke-linecap="round"
                      stroke-linejoin="round"
                      stroke-width="2"
                      d="M12 15v2m-6 4h12a2 2 0 002-2v-6a2 2 0 00-2-2H6a2 2 0 00-2 2v6a2 2 0 002 2zm10-10V7a4 4 0 00-8 0v4h8z"
                    />
                  {:else if feature.icon === "share-2"}
                    <path
                      stroke-linecap="round"
                      stroke-linejoin="round"
                      stroke-width="2"
                      d="M8.684 13.342C8.886 12.938 9 12.482 9 12c0-.482-.114-.938-.316-1.342m0 2.684a3 3 0 110-2.684m0 2.684l6.632 3.316m-6.632-6l6.632-3.316m0 0a3 3 0 105.367-2.684 3 3 0 00-5.367 2.684zm0 9.316a3 3 0 105.368 2.684 3 3 0 00-5.368-2.684z"
                    />
                  {:else if feature.icon === "activity"}
                    <path
                      stroke-linecap="round"
                      stroke-linejoin="round"
                      stroke-width="2"
                      d="M9 19v-6a2 2 0 00-2-2H5a2 2 0 00-2 2v6a2 2 0 002 2h2a2 2 0 002-2zm0 0V9a2 2 0 012-2h2a2 2 0 012 2v10m-6 0a2 2 0 002 2h2a2 2 0 002-2m0 0V5a2 2 0 012-2h2a2 2 0 012 2v14a2 2 0 01-2 2h-2a2 2 0 01-2-2z"
                    />
                  {/if}
                </svg>
              </div>
              <h3 class="mb-2 font-semibold">{feature.title}</h3>
              <p class="text-muted-foreground text-sm">{feature.description}</p>
            </div>
          {/each}
        </div>
      </div>
    </section>
  </main>

  <!-- 页脚 -->
  <footer class="border-t py-7">
    <div
      class="text-muted-foreground container mx-auto max-w-6xl px-6 text-center text-sm"
    >
      <p>&copy; {new Date().getFullYear()} 存证平台. All rights reserved.</p>
    </div>
  </footer>
</div>
