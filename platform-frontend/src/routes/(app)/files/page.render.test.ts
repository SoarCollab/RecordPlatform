import { cleanup, fireEvent, render, waitFor } from "@testing-library/svelte";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

const fileApiMocks = vi.hoisted(() => ({
  getFiles: vi.fn(),
  deleteFile: vi.fn(),
  createShare: vi.fn(),
  getFileByHash: vi.fn(),
}));
const notificationMocks = vi.hoisted(() => ({
  success: vi.fn(),
  warning: vi.fn(),
  info: vi.fn(),
  error: vi.fn(),
}));
const downloadMocks = vi.hoisted(() => ({
  tasks: [],
  batchState: null,
  startDownload: vi.fn(),
  startBatchDownload: vi.fn(),
  retryBatchFailed: vi.fn(),
  clearBatchState: vi.fn(),
}));
const uploadMocks = vi.hoisted(() => ({
  activeTasks: [],
  completedTasks: [],
  totalProgress: 0,
}));
const gotoMock = vi.hoisted(() => vi.fn());

vi.mock("$api/endpoints/files", () => fileApiMocks);
vi.mock("$stores/notifications.svelte", () => ({
  useNotifications: () => notificationMocks,
}));
vi.mock("$stores/download.svelte", () => ({
  useDownload: () => downloadMocks,
}));
vi.mock("$stores/upload.svelte", () => ({
  useUpload: () => uploadMocks,
}));
vi.mock("$app/environment", () => ({
  browser: true,
}));
vi.mock("$app/navigation", () => ({
  goto: gotoMock,
}));
vi.mock("$app/state", () => ({
  page: { url: new URL("https://example.com/files") },
}));

import FilesPage from "./+page.svelte";

function createFileRecord(id: string, fileName: string) {
  return {
    id,
    fileName,
    fileHash: `hash-${id}`,
    fileSize: 1024,
    contentType: "application/pdf",
    status: 1,
    createTime: "2026-09-03 10:00:00",
  };
}

describe("user files page", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    fileApiMocks.getFiles.mockResolvedValue({
      records: [createFileRecord("file-1", "contract.pdf")],
      total: 15,
    });
    fileApiMocks.createShare.mockResolvedValue("SHARE123");
  });

  afterEach(cleanup);

  it("renders accessible status filter and keeps page in sync when pagination fails", async () => {
    const view = render(FilesPage);
    await waitFor(() => expect(view.getByText("contract.pdf")).toBeTruthy());
    expect(view.getByText("1 / 2")).toBeTruthy();

    const statusSelect = view.getByLabelText("文件状态") as HTMLSelectElement;
    expect(statusSelect).toBeTruthy();

    fileApiMocks.getFiles.mockRejectedValueOnce(new Error("network timeout"));
    await fireEvent.click(view.getByRole("button", { name: "下一页" }));

    await waitFor(() =>
      expect(notificationMocks.error).toHaveBeenCalledWith(
        "加载失败",
        "network timeout",
      ),
    );
    expect(fileApiMocks.getFiles).toHaveBeenLastCalledWith(
      expect.objectContaining({ pageNum: 2, pageSize: 10 }),
    );
    expect(view.getByText("1 / 2")).toBeTruthy();

    fileApiMocks.getFiles.mockResolvedValueOnce({
      records: [createFileRecord("file-2", "appendix.pdf")],
      total: 15,
    });
    await fireEvent.click(view.getByRole("button", { name: "下一页" }));

    await waitFor(() => expect(view.getByText("appendix.pdf")).toBeTruthy());
    expect(view.getByText("2 / 2")).toBeTruthy();
  });

  it("uses semantic label-wrapped radio inputs in FileShareDialog without nested interactive buttons", async () => {
    const view = render(FilesPage);
    await waitFor(() => expect(view.getByText("contract.pdf")).toBeTruthy());

    await fireEvent.click(view.getByTitle("分享"));
    await waitFor(() => expect(view.getByText("分享文件")).toBeTruthy());

    const radios = view.getAllByRole("radio") as HTMLInputElement[];
    expect(radios).toHaveLength(2);
    radios.forEach((radio) => {
      expect(radio.closest("label")).not.toBeNull();
      expect(radio.closest("button")).toBeNull();
    });

    await fireEvent.click(radios[1]);
    await fireEvent.click(view.getByRole("button", { name: "创建分享" }));

    await waitFor(() =>
      expect(fileApiMocks.createShare).toHaveBeenCalledWith({
        fileHash: ["hash-file-1"],
        expireMinutes: 72 * 60,
        shareType: 1,
      }),
    );
    expect(
      view.getByDisplayValue("https://example.com/share/SHARE123"),
    ).toBeTruthy();
  });
});
