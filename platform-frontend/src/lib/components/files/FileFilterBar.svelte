<script lang="ts">
  import {
    FILE_STATUS_FILTER_OPTIONS,
    type FileStatusFilter,
  } from "$utils/file-status-filter";
  import { Button } from "$components/ui/button";
  import { Input } from "$components/ui/input";
  import DateTimePicker from "$components/ui/date-picker/date-time-picker.svelte";

  interface Props {
    keyword: string;
    statusFilter: FileStatusFilter;
    startTime: string;
    endTime: string;
    selectedCount: number;
    isBatchStarting: boolean;
    onSearch: () => void;
    onReset: () => void;
    onStartBatchDownload: () => void;
  }

  let {
    keyword = $bindable(""),
    statusFilter = $bindable(""),
    startTime = $bindable(""),
    endTime = $bindable(""),
    selectedCount,
    isBatchStarting,
    onSearch,
    onReset,
    onStartBatchDownload,
  }: Props = $props();
</script>

<div class="flex flex-wrap gap-4">
  <div class="w-full max-w-sm">
    <Input
      placeholder="搜索文件名..."
      bind:value={keyword}
      onkeydown={(e) => {
        if (e.key === "Enter") {
          onSearch();
        }
      }}
    />
  </div>
  <select
    aria-label="文件状态"
    bind:value={statusFilter}
    onchange={onSearch}
    class="border-input bg-background ring-offset-background focus-visible:ring-ring h-10 rounded-md border px-3 py-2 text-sm focus-visible:ring-2 focus-visible:ring-offset-2 focus-visible:outline-none"
  >
    <option value="">全部状态</option>
    {#each FILE_STATUS_FILTER_OPTIONS as option}
      <option value={option.value}>{option.label}</option>
    {/each}
  </select>
  <DateTimePicker bind:value={startTime} placeholder="开始时间" />
  <DateTimePicker bind:value={endTime} placeholder="结束时间" />
  <Button variant="outline" onclick={onSearch}>搜索</Button>
  <Button variant="outline" onclick={onReset}>重置</Button>
  <Button
    disabled={selectedCount === 0 || isBatchStarting}
    onclick={onStartBatchDownload}
  >
    {#if isBatchStarting}
      批量下载中...
    {:else}
      批量下载 ({selectedCount})
    {/if}
  </Button>
</div>
