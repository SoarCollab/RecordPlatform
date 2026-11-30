<script lang="ts">
  import { goto } from "$app/navigation";
  import { landingForScope } from "$utils/authSession";
  import { useAuth } from "$stores/auth.svelte";
  import { useNotifications } from "$stores/notifications.svelte";
  import { wasRememberMeSelected } from "$api/client";
  import { fly } from "svelte/transition";
  import { page } from "$app/state";
  import { onMount } from "svelte";
  import type { AuthScope } from "$api/types";
  import { Eye, EyeOff } from "@lucide/svelte";
  import { Button } from "$components/ui/button";
  import { Input } from "$components/ui/input";
  import { Label } from "$components/ui/label";
  import { Checkbox } from "$components/ui/checkbox";

  const auth = useAuth();
  const notifications = useNotifications();

  let loginMode = $state<AuthScope>("tenant");
  onMount(() => {
    loginMode =
      page.url.searchParams.get("mode") === "platform" ? "platform" : "tenant";
  });
  let username = $state("");
  let password = $state("");
  let rememberMe = $state(wasRememberMeSelected());
  let showPassword = $state(false);
  let isSubmitting = $state(false);

  $effect(() => {
    if (auth.initialized && auth.isAuthenticated) {
      goto(landingForScope(auth.scope), { replaceState: true });
    }
  });

  /** Authenticate with a named context and route the validated identity. */
  async function handleSubmit(e: Event) {
    e.preventDefault();
    if (isSubmitting) return;

    if (!username || !password) {
      notifications.warning("请填写完整", "用户名和密码不能为空");
      return;
    }

    isSubmitting = true;

    try {
      await auth.login({ username, password }, { rememberMe, mode: loginMode });
      notifications.success("登录成功", `欢迎回来，${auth.displayName}`);
      await goto(landingForScope(auth.scope));
    } catch (err) {
      notifications.error(
        "登录失败",
        err instanceof Error ? err.message : "请检查用户名和密码",
      );
    } finally {
      isSubmitting = false;
    }
  }
</script>

<svelte:head>
  <title>登录 - 存证平台</title>
</svelte:head>

<div class="text-muted-foreground flex min-h-6 justify-end text-[13px]">
  {#if loginMode === "tenant"}
    <span>还没有账户？</span>
    <a
      href="/register"
      class="text-foreground ml-1.5 font-semibold hover:underline"
    >
      立即注册
    </a>
  {/if}
</div>

<div class="flex flex-1 items-center justify-center py-8">
  <div
    class="w-full max-w-[380px]"
    in:fly={{ y: 16, duration: 300 }}
    data-callout="login-form"
  >
    <div>
      <h1 class="text-2xl font-bold tracking-tight sm:text-[26px]">登录账户</h1>
      <p class="text-muted-foreground mt-1.5 text-sm">
        请选择登录入口并输入您的账户凭据
      </p>
    </div>

    <form onsubmit={handleSubmit} class="mt-6 space-y-4">
      <fieldset
        disabled={isSubmitting}
        class="bg-muted grid grid-cols-2 gap-1 rounded-[10px] p-1"
        data-callout="mode-switch"
      >
        <legend class="sr-only">登录入口</legend>
        <label
          class="flex h-9 cursor-pointer items-center justify-center rounded-[7px] text-[13.5px] transition-all {loginMode ===
          'tenant'
            ? 'bg-background text-foreground font-semibold shadow-2xs'
            : 'text-muted-foreground hover:text-foreground font-medium'}"
        >
          <input
            type="radio"
            name="login-mode"
            value="tenant"
            bind:group={loginMode}
            class="sr-only"
          />
          租户工作台
        </label>
        <label
          class="flex h-9 cursor-pointer items-center justify-center rounded-[7px] text-[13.5px] transition-all {loginMode ===
          'platform'
            ? 'bg-background text-foreground font-semibold shadow-2xs'
            : 'text-muted-foreground hover:text-foreground font-medium'}"
        >
          <input
            type="radio"
            name="login-mode"
            value="platform"
            bind:group={loginMode}
            class="sr-only"
          />
          平台管理
        </label>
      </fieldset>

      <div class="space-y-1.5">
        <Label for="username">用户名</Label>
        <Input
          id="username"
          type="text"
          bind:value={username}
          placeholder="请输入用户名"
          autocomplete="username"
          class="h-10"
          disabled={isSubmitting}
          required
        />
      </div>

      <div class="space-y-1.5">
        <div class="flex items-center justify-between">
          <Label for="password">密码</Label>
          <a
            href="/reset-password"
            class="text-muted-foreground hover:text-foreground text-[13px] transition-colors hover:underline"
          >
            忘记密码？
          </a>
        </div>
        <div class="relative">
          <Input
            id="password"
            type={showPassword ? "text" : "password"}
            bind:value={password}
            placeholder="请输入密码"
            autocomplete="current-password"
            class="h-10 pr-10"
            disabled={isSubmitting}
            required
          />
          <button
            type="button"
            onclick={() => (showPassword = !showPassword)}
            aria-label={showPassword ? "隐藏密码" : "显示密码"}
            class="text-muted-foreground hover:text-foreground absolute top-1/2 right-3 -translate-y-1/2 transition-colors"
            tabindex={-1}
          >
            {#if showPassword}
              <EyeOff class="h-4 w-4" />
            {:else}
              <Eye class="h-4 w-4" />
            {/if}
          </button>
        </div>
      </div>

      <div class="flex items-center gap-2 pt-0.5">
        <Checkbox
          id="remember"
          bind:checked={rememberMe}
          disabled={isSubmitting}
        />
        <Label for="remember" class="cursor-pointer text-sm font-normal">
          记住我
        </Label>
      </div>

      <Button type="submit" class="h-10 w-full" disabled={isSubmitting}>
        {#if isSubmitting}
          <svg class="mr-2 h-4 w-4 animate-spin" viewBox="0 0 24 24">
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
          登录中...
        {:else}
          登录
        {/if}
      </Button>
    </form>
  </div>
</div>
