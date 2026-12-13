<script lang="ts">
  import {
    ShareType,
    ShareTypeDesc,
    ShareTypeLabel,
    type FileVO,
  } from "$api/types";
  import { Button } from "$components/ui/button";
  import * as Dialog from "$components/ui/dialog";
  import { Input } from "$components/ui/input";
  import { Label } from "$components/ui/label";

  interface Props {
    open: boolean;
    shareFile: FileVO | null;
    shareExpireHours: number;
    shareType: ShareType;
    shareCode: string;
    shareLink: string;
    isSharing: boolean;
    onShare: () => void;
    onCopyShareLink: () => void;
  }

  let {
    open = $bindable(false),
    shareFile,
    shareExpireHours = $bindable(72),
    shareType = $bindable(ShareType.PUBLIC),
    shareCode,
    shareLink,
    isSharing,
    onShare,
    onCopyShareLink,
  }: Props = $props();
</script>

<Dialog.Root bind:open>
  <Dialog.Content class="sm:max-w-md">
    <Dialog.Header>
      <Dialog.Title>分享文件</Dialog.Title>
      <Dialog.Description>
        {#if shareFile}
          正在分享：{shareFile.fileName}
        {/if}
      </Dialog.Description>
    </Dialog.Header>
    {#if shareCode}
      <div class="space-y-4 py-4">
        <p class="text-muted-foreground text-sm">
          分享链接已创建，请复制以下链接：
        </p>
        <div class="flex gap-2">
          <Input readonly value={shareLink} />
          <Button onclick={onCopyShareLink}>复制</Button>
        </div>
      </div>
      <Dialog.Footer>
        <Button variant="secondary" onclick={() => (open = false)}>关闭</Button>
      </Dialog.Footer>
    {:else}
      <div class="space-y-4 py-4">
        <div class="space-y-2">
          <Label>分享类型</Label>
          <div class="flex gap-3">
            {#each [ShareType.PUBLIC, ShareType.PRIVATE] as type}
              <label
                class="hover:bg-accent/50 flex flex-1 cursor-pointer items-start gap-3 rounded-lg border p-3 text-left transition-colors {shareType ===
                type
                  ? 'border-primary bg-primary/5'
                  : ''}"
              >
                <input
                  type="radio"
                  name="share-type"
                  value={type}
                  checked={shareType === type}
                  onchange={() => (shareType = type)}
                  class="mt-0.5"
                />
                <div>
                  <div class="font-medium">{ShareTypeLabel[type]}</div>
                  <div class="text-muted-foreground text-xs">
                    {ShareTypeDesc[type]}
                  </div>
                </div>
              </label>
            {/each}
          </div>
        </div>

        <div class="space-y-2">
          <Label for="share-expire">有效期</Label>
          <select
            id="share-expire"
            bind:value={shareExpireHours}
            class="border-input bg-background w-full rounded-md border px-3 py-2 text-sm"
          >
            <option value={24}>24 小时</option>
            <option value={72}>3 天</option>
            <option value={168}>7 天</option>
            <option value={720}>30 天</option>
          </select>
        </div>
      </div>
      <Dialog.Footer>
        <Button variant="outline" onclick={() => (open = false)}>取消</Button>
        <Button onclick={onShare} disabled={isSharing}>
          {#if isSharing}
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
            创建中...
          {:else}
            创建分享
          {/if}
        </Button>
      </Dialog.Footer>
    {/if}
  </Dialog.Content>
</Dialog.Root>
