<script lang="ts">
  import type { FileVO } from "$api/types";
  import { Button } from "$components/ui/button";
  import * as Dialog from "$components/ui/dialog";

  interface Props {
    open: boolean;
    deleteTarget: FileVO | null;
    isDeleting: boolean;
    onConfirmDelete: () => void;
  }

  let {
    open = $bindable(false),
    deleteTarget,
    isDeleting,
    onConfirmDelete,
  }: Props = $props();
</script>

<Dialog.Root bind:open>
  <Dialog.Content
    class="sm:max-w-md"
    showCloseButton={!isDeleting}
    interactOutsideBehavior={isDeleting ? "ignore" : "close"}
    escapeKeydownBehavior={isDeleting ? "ignore" : "close"}
  >
    <Dialog.Header>
      <Dialog.Title>确认删除</Dialog.Title>
      <Dialog.Description>此操作不可撤销，请确认。</Dialog.Description>
    </Dialog.Header>

    <div class="space-y-2 py-4">
      <p class="text-sm">
        确定要删除文件
        <span class="font-medium">{deleteTarget?.fileName}</span>
        吗？
      </p>
    </div>

    <Dialog.Footer>
      <Button
        variant="outline"
        disabled={isDeleting}
        onclick={() => (open = false)}
      >
        取消
      </Button>
      <Button
        variant="destructive"
        disabled={isDeleting}
        onclick={onConfirmDelete}
      >
        {#if isDeleting}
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
          删除中...
        {:else}
          删除
        {/if}
      </Button>
    </Dialog.Footer>
  </Dialog.Content>
</Dialog.Root>
