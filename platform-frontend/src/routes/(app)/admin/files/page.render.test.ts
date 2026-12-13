import { cleanup, fireEvent, render, waitFor } from "@testing-library/svelte";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

const adminApiMocks = vi.hoisted(() => ({
  getAllFiles: vi.fn(),
  getFileDetail: vi.fn(),
  updateFileStatus: vi.fn(),
  forceDeleteFile: vi.fn(),
  getAllShares: vi.fn(),
  forceCancelShare: vi.fn(),
  getShareAccessLogs: vi.fn(),
}));
const fileApiMocks = vi.hoisted(() => ({ downloadFile: vi.fn() }));

vi.mock("$api/endpoints/admin", () => adminApiMocks);
vi.mock("$api/endpoints/files", () => fileApiMocks);

import AdminFilesPage from "./+page.svelte";

describe("admin file preview dialog", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    adminApiMocks.getAllFiles.mockResolvedValue({
      records: [
        {
          id: "file-1",
          fileName: "wide.sql",
          fileHash: "hash-1",
          fileSize: 1024,
          contentType: "text/plain",
          status: 1,
          statusDesc: "已完成",
          ownerId: "owner-1",
          ownerName: "tester",
          isOriginal: true,
          depth: 0,
          createTime: "2026-09-03 09:45:50",
        },
      ],
      total: 1,
    });
    fileApiMocks.downloadFile.mockResolvedValue(
      new Blob(["SELECT " + "column_name,".repeat(200)], {
        type: "text/plain",
      }),
    );
    vi.stubGlobal(
      "fetch",
      vi.fn().mockResolvedValue(new Response("wide line")),
    );
    vi.stubGlobal("URL", {
      ...URL,
      createObjectURL: vi.fn(() => "blob:preview-file-1"),
      revokeObjectURL: vi.fn(),
    });
  });

  afterEach(() => {
    cleanup();
    vi.unstubAllGlobals();
  });

  it("provides a bounded scroll region and resets expanded mode after close", async () => {
    const view = render(AdminFilesPage);
    await waitFor(() => expect(view.getByText("wide.sql")).toBeTruthy());

    await fireEvent.click(view.getByTitle("预览"));
    await waitFor(() => expect(view.getByText("放大查看")).toBeTruthy());

    const scrollRegion = view.getByTestId("file-preview-scroll-region");
    expect(scrollRegion.className).toContain("overflow-auto");
    await waitFor(() =>
      expect(scrollRegion.querySelector("pre")).not.toBeNull(),
    );
    expect(scrollRegion.querySelector("pre")?.className).toContain("min-w-max");
    expect(scrollRegion.querySelector("pre")?.className).not.toContain(
      "overflow-auto",
    );
    const dialog = scrollRegion.closest('[data-slot="dialog-content"]');
    expect(dialog?.getAttribute("data-preview-expanded")).toBe("false");

    await fireEvent.click(view.getByRole("button", { name: "放大查看" }));
    expect(view.getByRole("button", { name: "恢复窗口" })).toBeTruthy();
    expect(dialog?.getAttribute("data-preview-expanded")).toBe("true");

    await fireEvent.click(view.getByRole("button", { name: "关闭" }));
    await fireEvent.click(view.getByTitle("预览"));
    await waitFor(() => expect(view.getByText("放大查看")).toBeTruthy());
    expect(
      view
        .getByTestId("file-preview-scroll-region")
        .closest('[data-slot="dialog-content"]')
        ?.getAttribute("data-preview-expanded"),
    ).toBe("false");
  });

  it("distinguishes processing file badge from cancelled share badge and loads shares tab filters", async () => {
    adminApiMocks.getAllFiles.mockResolvedValueOnce({
      records: [
        {
          id: "file-processing",
          fileName: "pending.bin",
          fileHash: "hash-proc",
          fileSize: 512,
          contentType: "application/octet-stream",
          status: 0,
          statusDesc: "处理中",
          ownerId: "owner-1",
          ownerName: "tester",
          isOriginal: true,
          depth: 0,
          createTime: "2026-09-03 10:00:00",
        },
        {
          id: "file-failed",
          fileName: "broken.bin",
          fileHash: "hash-fail",
          fileSize: 256,
          contentType: "application/octet-stream",
          status: -1,
          statusDesc: "失败",
          ownerId: "owner-1",
          ownerName: "tester",
          isOriginal: true,
          depth: 0,
          createTime: "2026-09-03 10:01:00",
        },
      ],
      total: 2,
    });
    adminApiMocks.getFileDetail.mockResolvedValueOnce({
      id: "file-processing",
      fileName: "pending.bin",
      fileHash: "hash-proc",
      fileSize: 512,
      contentType: "application/octet-stream",
      status: 0,
      statusDesc: "处理中",
      createTime: "2026-09-03 10:00:00",
      ownerId: "owner-1",
      ownerName: "tester",
      isOriginal: true,
      depth: 0,
      provenanceChain: [],
      refCount: 1,
      relatedShares: [
        {
          shareCode: "SHARE-001",
          sharerName: "tester",
          shareType: 0,
          status: 0,
          createTime: "2026-09-03 10:05:00",
          accessCount: 0,
        },
      ],
      recentAccessLogs: [],
    });
    adminApiMocks.getAllShares.mockResolvedValueOnce({
      records: [
        {
          id: "share-1",
          shareCode: "SHARE-CANCELLED",
          sharerId: "owner-1",
          sharerName: "tester",
          shareType: 0,
          shareTypeDesc: "公开分享",
          status: 0,
          statusDesc: "已取消",
          fileCount: 1,
          fileHashes: ["hash-proc"],
          fileNames: ["pending.bin"],
          accessCount: 0,
          hasPassword: false,
          createTime: "2026-09-03 10:05:00",
          viewCount: 0,
          downloadCount: 0,
          saveCount: 0,
          uniqueActors: 0,
        },
      ],
      total: 1,
    });

    const view = render(AdminFilesPage);
    await waitFor(() => expect(view.getByText("pending.bin")).toBeTruthy());

    const statusSelect = view.getByLabelText(
      "文件状态筛选",
    ) as HTMLSelectElement;
    expect(statusSelect.options[1]?.textContent).toBe("处理中");

    const processingBadge = view
      .getAllByText("处理中")
      .find((el) => el.getAttribute("data-slot") === "badge");
    const failedBadge = view
      .getAllByText("失败")
      .find((el) => el.getAttribute("data-slot") === "badge");
    expect(processingBadge?.className).not.toContain("bg-destructive");
    expect(failedBadge?.className).toContain("bg-destructive");

    await fireEvent.click(view.getAllByRole("button", { name: "详情" })[0]);
    await waitFor(() => expect(view.getByText("SHARE-001")).toBeTruthy());
    const cancelledShareBadge = view
      .getAllByText("已取消")
      .find((el) => el.getAttribute("data-slot") === "badge");
    expect(cancelledShareBadge?.className).toContain("bg-destructive");

    await fireEvent.click(view.getByRole("tab", { name: "分享管理" }));
    await waitFor(() => expect(view.getByText("SHARE-CANCELLED")).toBeTruthy());
    const shareTypeSelect = view.getByLabelText(
      "分享类型筛选",
    ) as HTMLSelectElement;
    expect(shareTypeSelect.options[1]?.textContent).toBe("公开分享");
    expect(shareTypeSelect.options[2]?.textContent).toBe("私密分享");
  });
});
