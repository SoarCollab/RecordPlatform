<script lang="ts">
  import { Button } from "$components/ui/button";
  import * as Dialog from "$components/ui/dialog";
  import { Input } from "$components/ui/input";

  interface Props {
    open: boolean;
    deleteTarget: { type: "file" | "share"; id: string; name: string } | null;
    deleteReason: string;
    deleting: boolean;
    onExecuteDelete: () => void;
  }

  let {
    open = $bindable(false),
    deleteTarget,
    deleteReason = $bindable(""),
    deleting,
    onExecuteDelete,
  }: Props = $props();
</script>

<Dialog.Root bind:open>
  <Dialog.Content class="sm:max-w-md">
    <Dialog.Header>
      <Dialog.Title>
        确认{deleteTarget?.type === "file" ? "删除文件" : "取消分享"}
      </Dialog.Title>
      <Dialog.Description>
        {#if deleteTarget?.type === "file"}
          确定要永久删除文件 "{deleteTarget?.name}" 吗？此操作不可撤销。
        {:else}
          确定要取消分享 "{deleteTarget?.name}" 吗？
        {/if}
      </Dialog.Description>
    </Dialog.Header>

    <div class="space-y-4">
      <div>
        <label for="delete-reason" class="mb-2 block text-sm font-medium">
          操作原因（可选）
        </label>
        <Input
          id="delete-reason"
          bind:value={deleteReason}
          placeholder="请输入原因..."
        />
      </div>
    </div>

    <Dialog.Footer>
      <Button variant="outline" onclick={() => (open = false)}>取消</Button>
      <Button variant="destructive" onclick={onExecuteDelete} disabled={deleting}>
        {deleting ? "处理中..." : "确认"}
      </Button>
    </Dialog.Footer>
  </Dialog.Content>
</Dialog.Root>
