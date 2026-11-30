<script lang="ts">
  import { onMount, type Snippet } from "svelte";
  import { goto } from "$app/navigation";
  import { page } from "$app/state";
  import { getToken } from "$api/client";
  import { getStoredScopeHint, landingForScope } from "$utils/authSession";
  import logo from "$lib/assets/logo.png";
  import { ArrowLeft, Layers, Lock, ShieldCheck } from "@lucide/svelte";

  let { children }: { children: Snippet } = $props();
  let redirecting = $state(false);

  /** Keeps password recovery centered inside its narrower single-card layout. */
  const isResetPassword = $derived(
    page.url.pathname.startsWith("/reset-password"),
  );

  onMount(() => {
    if (getToken()) {
      redirecting = true;
      void goto(landingForScope(getStoredScopeHint()), { replaceState: true });
    }
  });
</script>

{#if !redirecting}
  <div
    class="bg-background min-h-screen lg:grid lg:grid-cols-[minmax(440px,520px)_1fr]"
  >
    <aside
      data-callout="brand-panel"
      class="dark:border-border hidden flex-col justify-between bg-zinc-900 px-11 py-9 text-zinc-50 lg:flex dark:border-r dark:bg-zinc-950"
    >
      <div class="flex items-center justify-between">
        <a href="/" class="flex items-center gap-2.5">
          <img
            src={logo}
            alt="存证平台"
            class="h-8 w-8 rounded-lg bg-white p-0.5"
          />
          <span class="text-base font-bold tracking-tight">存证平台</span>
        </a>
        <a
          href="/"
          class="inline-flex items-center gap-1.5 text-[13px] text-zinc-400 transition-colors hover:text-zinc-100"
        >
          <ArrowLeft class="h-3.5 w-3.5" />
          返回首页
        </a>
      </div>

      <div class="my-6">
        <p class="mb-3 text-xs font-medium tracking-widest text-zinc-400">
          可信数字资产基础设施
        </p>
        <h2 class="text-3xl leading-tight font-bold tracking-tight">
          安全、可追溯的<br />企业级文件存证
        </h2>
        <p class="mt-3.5 mb-7 text-sm leading-relaxed text-zinc-300">
          融合区块链存证与分布式加密存储，让每一份核心文件都有据可查。
        </p>

        <div class="border-t border-white/15">
          <div class="flex items-start gap-3.5 border-b border-white/15 py-4">
            <div
              class="flex h-8 w-8 shrink-0 items-center justify-center rounded-lg bg-white/10"
            >
              <ShieldCheck class="h-4 w-4 text-zinc-100" />
            </div>
            <div>
              <p class="text-sm font-semibold">链上不可篡改存证</p>
              <p class="mt-0.5 text-xs text-zinc-400">
                文件哈希写入区块链，支持随时核验完整性
              </p>
            </div>
          </div>

          <div class="flex items-start gap-3.5 border-b border-white/15 py-4">
            <div
              class="flex h-8 w-8 shrink-0 items-center justify-center rounded-lg bg-white/10"
            >
              <Lock class="h-4 w-4 text-zinc-100" />
            </div>
            <div>
              <p class="text-sm font-semibold">分布式加密分片存储</p>
              <p class="mt-0.5 text-xs text-zinc-400">
                传输与存储全链路加密，多副本容灾可用
              </p>
            </div>
          </div>

          <div class="flex items-start gap-3.5 border-b border-white/15 py-4">
            <div
              class="flex h-8 w-8 shrink-0 items-center justify-center rounded-lg bg-white/10"
            >
              <Layers class="h-4 w-4 text-zinc-100" />
            </div>
            <div>
              <p class="text-sm font-semibold">多租户隔离工作空间</p>
              <p class="mt-0.5 text-xs text-zinc-400">
                租户工作台与平台管理双入口独立鉴权
              </p>
            </div>
          </div>
        </div>
      </div>

      <p class="text-xs text-zinc-400">
        © 2026 存证平台 · 企业级文件存证与管理
      </p>
    </aside>

    <main class="bg-background flex min-h-screen flex-col">
      <header
        class="border-border flex items-center justify-between border-b px-5 py-3.5 lg:hidden"
      >
        <a href="/" class="flex items-center gap-2">
          <img src={logo} alt="存证平台" class="h-7 w-7 rounded-md" />
          <span class="text-sm font-bold tracking-tight">存证平台</span>
        </a>
        <a
          href="/"
          class="text-muted-foreground hover:text-foreground inline-flex items-center gap-1 text-xs transition-colors"
        >
          <ArrowLeft class="h-3.5 w-3.5" />
          返回首页
        </a>
      </header>

      {#if isResetPassword}
        <div class="flex flex-1 items-center justify-center px-4 py-10">
          <div class="w-full max-w-md">{@render children()}</div>
        </div>
      {:else}
        <div class="flex flex-1 flex-col px-6 py-6 sm:px-10 lg:px-12 lg:py-9">
          {@render children()}
        </div>
      {/if}
    </main>
  </div>
{/if}
