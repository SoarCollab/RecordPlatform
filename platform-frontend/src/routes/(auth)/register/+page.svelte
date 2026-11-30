<script lang="ts">
  import { goto } from "$app/navigation";
  import { landingForScope } from "$utils/authSession";
  import { useAuth } from "$stores/auth.svelte";
  import { useNotifications } from "$stores/notifications.svelte";
  import * as validation from "$utils/validation";
  import { sendRegisterCode } from "$api/endpoints/auth";
  import { fly } from "svelte/transition";
  import { Eye, EyeOff } from "@lucide/svelte";
  import { Button } from "$components/ui/button";
  import { Input } from "$components/ui/input";
  import { Label } from "$components/ui/label";

  const auth = useAuth();
  const notifications = useNotifications();

  let username = $state("");
  let password = $state("");
  let confirmPwd = $state("");
  let nickname = $state("");
  let email = $state("");
  let verifyCode = $state("");
  let showPassword = $state(false);
  let showConfirmPassword = $state(false);
  let isSubmitting = $state(false);
  let sendingCode = $state(false);
  let countdown = $state(0);

  $effect(() => {
    if (auth.initialized && auth.isAuthenticated) {
      goto(landingForScope(auth.scope), { replaceState: true });
    }
  });

  // Countdown timer for resending the email verification code.
  $effect(() => {
    if (countdown > 0) {
      const timer = setTimeout(() => {
        countdown--;
      }, 1000);
      return () => clearTimeout(timer);
    }
  });

  /** Validates the email address and requests a registration verification code. */
  async function handleSendCode() {
    const emailResult = validation.email(email);
    if (!emailResult.valid) {
      notifications.warning("邮箱格式错误", emailResult.message);
      return;
    }

    sendingCode = true;
    try {
      await sendRegisterCode(email);
      notifications.success("验证码已发送", "请查收邮件");
      countdown = 60;
    } catch (err) {
      notifications.error(
        "发送失败",
        err instanceof Error ? err.message : "请稍后重试",
      );
    } finally {
      sendingCode = false;
    }
  }

  /** Validates form fields, registers the user account, and routes to the workspace. */
  async function handleSubmit(e: Event) {
    e.preventDefault();

    const usernameResult = validation.username(username);
    if (!usernameResult.valid) {
      notifications.warning("用户名格式错误", usernameResult.message);
      return;
    }

    const emailResult = validation.email(email);
    if (!emailResult.valid) {
      notifications.warning("邮箱格式错误", emailResult.message);
      return;
    }

    if (!verifyCode.trim()) {
      notifications.warning("验证码不能为空", "请输入邮箱验证码");
      return;
    }

    const passwordResult = validation.password(password);
    if (!passwordResult.valid) {
      notifications.warning("密码格式错误", passwordResult.message);
      return;
    }

    const confirmResult = validation.confirmPassword(confirmPwd, password);
    if (!confirmResult.valid) {
      notifications.warning("确认密码错误", confirmResult.message);
      return;
    }

    isSubmitting = true;

    try {
      await auth.register({
        username,
        password,
        nickname,
        email,
        code: verifyCode,
      });
      notifications.success("注册成功", "欢迎使用存证平台");
      await goto(landingForScope(auth.scope));
    } catch (err) {
      notifications.error(
        "注册失败",
        err instanceof Error ? err.message : "请稍后重试",
      );
    } finally {
      isSubmitting = false;
    }
  }
</script>

<svelte:head>
  <title>注册 - 存证平台</title>
</svelte:head>

<div class="text-muted-foreground flex min-h-6 justify-end text-[13px]">
  <span>已有账户？</span>
  <a
    href="/login"
    class="text-foreground ml-1.5 font-semibold hover:underline"
  >
    立即登录
  </a>
</div>

<div class="flex flex-1 items-center justify-center py-6">
  <div
    class="w-full max-w-[440px]"
    in:fly={{ y: 16, duration: 300 }}
    data-callout="register-form"
  >
    <div>
      <h1 class="text-2xl font-bold tracking-tight sm:text-[26px]">创建账户</h1>
      <p class="text-muted-foreground mt-1.5 text-sm">
        完成邮箱验证即可开启您的存证工作空间
      </p>
    </div>

    <form onsubmit={handleSubmit} class="mt-6 space-y-4">
      <div class="grid gap-3 sm:grid-cols-2">
        <div class="space-y-1.5">
          <Label for="username">
            用户名 <span class="text-destructive">*</span>
          </Label>
          <Input
            id="username"
            type="text"
            bind:value={username}
            placeholder="4-20位字母、数字或下划线"
            autocomplete="username"
            class="h-10"
            disabled={isSubmitting}
          />
        </div>

        <div class="space-y-1.5">
          <Label for="nickname">
            昵称 <span class="text-muted-foreground text-xs font-normal"
              >（选填）</span
            >
          </Label>
          <Input
            id="nickname"
            type="text"
            bind:value={nickname}
            placeholder="用于页面展示"
            autocomplete="nickname"
            class="h-10"
            disabled={isSubmitting}
          />
        </div>
      </div>

      <div class="space-y-1.5">
        <Label for="email">
          邮箱 <span class="text-destructive">*</span>
        </Label>
        <Input
          id="email"
          type="email"
          bind:value={email}
          placeholder="用于接收验证码"
          autocomplete="email"
          class="h-10"
          disabled={isSubmitting}
          required
        />
      </div>

      <div class="space-y-1.5">
        <Label for="verifyCode">
          验证码 <span class="text-destructive">*</span>
        </Label>
        <div class="flex gap-2">
          <Input
            id="verifyCode"
            type="text"
            bind:value={verifyCode}
            placeholder="输入邮箱验证码"
            autocomplete="one-time-code"
            class="h-10 flex-1"
            disabled={isSubmitting}
            required
          />
          <Button
            type="button"
            variant="outline"
            class="h-10 shrink-0 px-4"
            onclick={handleSendCode}
            disabled={sendingCode || countdown > 0 || !email}
          >
            {#if sendingCode}
              发送中...
            {:else if countdown > 0}
              {countdown}秒后重试
            {:else}
              发送验证码
            {/if}
          </Button>
        </div>
      </div>

      <div class="grid gap-3 sm:grid-cols-2">
        <div class="space-y-1.5">
          <Label for="password">
            密码 <span class="text-destructive">*</span>
          </Label>
          <div class="relative">
            <Input
              id="password"
              type={showPassword ? "text" : "password"}
              bind:value={password}
              placeholder="设置密码"
              autocomplete="new-password"
              class="h-10 pr-9"
              disabled={isSubmitting}
            />
            <button
              type="button"
              onclick={() => (showPassword = !showPassword)}
              aria-label={showPassword ? "隐藏密码" : "显示密码"}
              class="text-muted-foreground hover:text-foreground absolute top-1/2 right-2.5 -translate-y-1/2 transition-colors"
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

        <div class="space-y-1.5">
          <Label for="confirmPwd">
            确认密码 <span class="text-destructive">*</span>
          </Label>
          <div class="relative">
            <Input
              id="confirmPwd"
              type={showConfirmPassword ? "text" : "password"}
              bind:value={confirmPwd}
              placeholder="再次输入密码"
              autocomplete="new-password"
              class="h-10 pr-9"
              disabled={isSubmitting}
            />
            <button
              type="button"
              onclick={() => (showConfirmPassword = !showConfirmPassword)}
              aria-label={showConfirmPassword ? "隐藏确认密码" : "显示确认密码"}
              class="text-muted-foreground hover:text-foreground absolute top-1/2 right-2.5 -translate-y-1/2 transition-colors"
              tabindex={-1}
            >
              {#if showConfirmPassword}
                <EyeOff class="h-4 w-4" />
              {:else}
                <Eye class="h-4 w-4" />
              {/if}
            </button>
          </div>
        </div>
      </div>

      <p class="text-muted-foreground -mt-1 text-xs">
        至少 8 位，需包含字母和数字
      </p>

      <Button type="submit" class="h-10 w-full" disabled={isSubmitting}>
        {#if isSubmitting}
          <svg class="mr-2 h-4 w-4 animate-spin" fill="none" viewBox="0 0 24 24">
            <circle
              class="opacity-25"
              cx="12"
              cy="12"
              r="10"
              stroke="currentColor"
              stroke-width="4"
            ></circle>
            <path
              class="opacity-75"
              fill="currentColor"
              d="M4 12a8 8 0 018-8V0C5.373 0 0 5.373 0 12h4zm2 5.291A7.962 7.962 0 014 12H0c0 3.042 1.135 5.824 3 7.938l3-2.647z"
            ></path>
          </svg>
          注册中...
        {:else}
          创建账户
        {/if}
      </Button>
    </form>
  </div>
</div>
