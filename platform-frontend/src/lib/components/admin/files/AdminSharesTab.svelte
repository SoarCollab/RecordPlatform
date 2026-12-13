<script lang="ts">
  import {
    AdminShareStatus,
    AdminShareStatusLabel,
    ShareType,
    ShareTypeLabel,
    type AdminShareVO,
  } from "$api/types";
  import { formatDateTime } from "$utils/format";
  import { Badge, type BadgeVariant } from "$components/ui/badge";
  import { Button } from "$components/ui/button";
  import * as Card from "$components/ui/card";
  import DateTimePicker from "$components/ui/date-picker/date-time-picker.svelte";
  import { Input } from "$components/ui/input";
  import * as Table from "$components/ui/table";

  interface Props {
    shares: AdminShareVO[];
    sharesLoading: boolean;
    sharesPageNum: number;
    sharesTotalPages: number;
    sharesKeyword: string;
    sharesStatus: number | "";
    sharesShareType: number | "";
    sharesSharerName: string;
    sharesStartTime: string;
    sharesEndTime: string;
    getShareStatusBadgeVariant: (status: number) => BadgeVariant;
    onSearch: () => void;
    onClearFilters: () => void;
    onLoadShares: () => void;
    onViewLogs: (shareCode: string) => void;
    onConfirmDelete: (type: "file" | "share", id: string, name: string) => void;
  }

  let {
    shares,
    sharesLoading,
    sharesPageNum = $bindable(1),
    sharesTotalPages,
    sharesKeyword = $bindable(""),
    sharesStatus = $bindable(""),
    sharesShareType = $bindable(""),
    sharesSharerName = $bindable(""),
    sharesStartTime = $bindable(""),
    sharesEndTime = $bindable(""),
    getShareStatusBadgeVariant,
    onSearch,
    onClearFilters,
    onLoadShares,
    onViewLogs,
    onConfirmDelete,
  }: Props = $props();
</script>

<Card.Root>
  <Card.Header class="pb-4">
    <div class="flex items-center justify-between">
      <Card.Title>所有分享</Card.Title>
    </div>

    <!-- 筛选面板 -->
    <div class="bg-muted/30 mt-4 rounded-lg border p-4">
      <div class="grid gap-4 md:grid-cols-2 lg:grid-cols-3 xl:grid-cols-4">
        <Input
          placeholder="搜索分享码或文件名..."
          bind:value={sharesKeyword}
          onkeydown={(e) => e.key === "Enter" && onSearch()}
        />

        <select
          aria-label="分享状态筛选"
          bind:value={sharesStatus}
          class="bg-background focus:border-primary h-9 w-full rounded-md border px-3 text-sm focus:outline-none"
        >
          <option value="">全部状态</option>
          {#each [AdminShareStatus.ACTIVE, AdminShareStatus.CANCELLED, AdminShareStatus.EXPIRED] as statusValue}
            <option value={statusValue}>{AdminShareStatusLabel[statusValue]}</option>
          {/each}
        </select>

        <select
          aria-label="分享类型筛选"
          bind:value={sharesShareType}
          class="bg-background focus:border-primary h-9 w-full rounded-md border px-3 text-sm focus:outline-none"
        >
          <option value="">全部类型</option>
          {#each [ShareType.PUBLIC, ShareType.PRIVATE] as typeValue}
            <option value={typeValue}>{ShareTypeLabel[typeValue]}</option>
          {/each}
        </select>

        <Input
          placeholder="分享者用户名"
          bind:value={sharesSharerName}
          onkeydown={(e) => e.key === "Enter" && onSearch()}
        />

        <DateTimePicker bind:value={sharesStartTime} placeholder="开始时间" />
        <DateTimePicker bind:value={sharesEndTime} placeholder="结束时间" />

        <div class="flex gap-2">
          <Button onclick={onSearch} class="flex-1">搜索</Button>
          <Button variant="secondary" onclick={onClearFilters}>重置</Button>
        </div>
      </div>
    </div>
  </Card.Header>
  <Card.Content>
    {#if sharesLoading}
      <div class="flex items-center justify-center p-12">
        <div
          class="border-primary h-8 w-8 animate-spin rounded-full border-4 border-t-transparent"
        ></div>
      </div>
    {:else if shares.length === 0}
      <div class="text-muted-foreground p-12 text-center">暂无分享</div>
    {:else}
      <Table.Root>
        <Table.Header>
          <Table.Row>
            <Table.Head>分享码</Table.Head>
            <Table.Head>分享者</Table.Head>
            <Table.Head>类型</Table.Head>
            <Table.Head>文件数</Table.Head>
            <Table.Head>访问统计</Table.Head>
            <Table.Head>状态</Table.Head>
            <Table.Head>创建时间</Table.Head>
            <Table.Head class="text-right">操作</Table.Head>
          </Table.Row>
        </Table.Header>
        <Table.Body>
          {#each shares as share}
            <Table.Row>
              <Table.Cell class="font-mono">{share.shareCode}</Table.Cell>
              <Table.Cell>{share.sharerName}</Table.Cell>
              <Table.Cell>
                <Badge
                  variant={share.shareType === ShareType.PUBLIC
                    ? "default"
                    : "secondary"}
                >
                  {share.shareTypeDesc}
                </Badge>
              </Table.Cell>
              <Table.Cell>{share.fileCount} 个</Table.Cell>
              <Table.Cell class="text-sm">
                <div class="text-muted-foreground flex gap-2">
                  <span>👁 {share.viewCount}</span>
                  <span>⬇ {share.downloadCount}</span>
                  <span>💾 {share.saveCount}</span>
                </div>
              </Table.Cell>
              <Table.Cell>
                <Badge variant={getShareStatusBadgeVariant(share.status)}>
                  {share.statusDesc}
                </Badge>
              </Table.Cell>
              <Table.Cell class="text-muted-foreground text-sm">
                {formatDateTime(share.createTime)}
              </Table.Cell>
              <Table.Cell class="text-right">
                <div class="flex justify-end gap-1">
                  <Button
                    variant="ghost"
                    size="sm"
                    onclick={() => onViewLogs(share.shareCode)}
                  >
                    日志
                  </Button>
                  {#if share.status === AdminShareStatus.ACTIVE}
                    <Button
                      variant="ghost"
                      size="sm"
                      class="text-destructive"
                      onclick={() =>
                        onConfirmDelete(
                          "share",
                          share.shareCode,
                          share.shareCode,
                        )}
                    >
                      取消
                    </Button>
                  {/if}
                </div>
              </Table.Cell>
            </Table.Row>
          {/each}
        </Table.Body>
      </Table.Root>

      <!-- 分页 -->
      <div class="mt-4 flex items-center justify-between">
        <span class="text-muted-foreground text-sm">
          第 {sharesPageNum} / {sharesTotalPages} 页
        </span>
        <div class="flex gap-2">
          <Button
            variant="outline"
            size="sm"
            disabled={sharesPageNum <= 1 || sharesLoading}
            onclick={() => {
              sharesPageNum--;
              onLoadShares();
            }}
          >
            上一页
          </Button>
          <Button
            variant="outline"
            size="sm"
            disabled={sharesPageNum >= sharesTotalPages || sharesLoading}
            onclick={() => {
              sharesPageNum++;
              onLoadShares();
            }}
          >
            下一页
          </Button>
        </div>
      </div>
    {/if}
  </Card.Content>
</Card.Root>
