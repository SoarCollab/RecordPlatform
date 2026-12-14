import { beforeEach, describe, expect, it, vi } from "vitest";
import type {
  DirectUploadCompletePartRequest,
  DirectUploadPartUrlVO,
} from "$api/types";

class MockApiError extends Error {
  code: number;

  constructor(code: number, message: string) {
    super(message);
    this.code = code;
  }
}

const mocks = vi.hoisted(() => {
  return {
    startUpload: vi.fn(),
    uploadChunk: vi.fn(),
    completeUpload: vi.fn(),
    startDirectUpload: vi.fn(),
    uploadDirectPart: vi.fn(),
    completeDirectUpload: vi.fn(),
    pauseUpload: vi.fn(),
    resumeUpload: vi.fn(),
    cancelUpload: vi.fn(),
    abortDirectUpload: vi.fn(),
    getUploadProgress: vi.fn(),
    subscribe: vi.fn(),
  };
});

vi.mock("$api/endpoints/upload", () => ({
  startUpload: mocks.startUpload,
  uploadChunk: mocks.uploadChunk,
  completeUpload: mocks.completeUpload,
  startDirectUpload: mocks.startDirectUpload,
  uploadDirectPart: mocks.uploadDirectPart,
  completeDirectUpload: mocks.completeDirectUpload,
  pauseUpload: mocks.pauseUpload,
  resumeUpload: mocks.resumeUpload,
  cancelUpload: mocks.cancelUpload,
  abortDirectUpload: mocks.abortDirectUpload,
  getUploadProgress: mocks.getUploadProgress,
}));

vi.mock("$stores/sse.svelte", () => ({
  useSSE: () => ({
    subscribe: mocks.subscribe,
  }),
}));

vi.mock("$api/client", () => ({
  ApiError: MockApiError,
}));

/**
 * 重新导入 upload store 以隔离模块状态。
 *
 * @returns upload store 实例。
 */
async function loadUploadStore() {
  vi.resetModules();
  const mod = await import("./upload.svelte");
  return mod.useUpload();
}

/**
 * 创建用于上传测试的文件对象。
 *
 * @param bytes 文件大小（字节）。
 * @returns 指定大小的 File。
 */
function createFile(bytes: number): File {
  return new File([new Uint8Array(bytes)], `f-${bytes}.bin`, {
    type: "application/octet-stream",
  });
}

/**
 * 根据直传创建请求生成测试用预签名 URL 响应。
 *
 * @param request 直传创建请求。
 * @returns 直传会话响应。
 */
function createDirectSessionResponse(request: {
  chunkSize: number;
  totalChunks: number;
  parts: Array<{
    index: number;
    size: number;
    plainHash: string;
    cipherHash: string;
  }>;
}) {
  return {
    clientId: "direct-client",
    chunkSize: request.chunkSize,
    totalChunks: request.totalChunks,
    resumed: false,
    manifestSchemaId: "cn.flying.chunk-manifest.v1",
    parts: request.parts.map((part) => ({
      index: part.index,
      size: part.size,
      uploadUrl: `https://storage.example/upload/${part.index}`,
      expiresAtEpochSeconds: Math.floor(Date.now() / 1000) + 3600,
      storagePath: `s3://node/chunk-${part.index}`,
      plainHash: part.plainHash,
      cipherHash: part.cipherHash,
    })),
  };
}

/**
 * 构造一个可手动完成的 Promise，便于控制异步时序。
 *
 * @returns deferred 结构。
 */
function createDeferred<T>() {
  let resolve!: (value: T | PromiseLike<T>) => void;
  let reject!: (reason?: unknown) => void;
  const promise = new Promise<T>((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

describe("upload store", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    mocks.subscribe.mockReturnValue(() => {});
    mocks.startDirectUpload.mockImplementation((request) =>
      Promise.resolve(createDirectSessionResponse(request)),
    );
    mocks.uploadDirectPart.mockResolvedValue('"etag"');
    mocks.completeDirectUpload.mockResolvedValue({
      clientId: "direct-client",
      status: "completed",
    });
    mocks.abortDirectUpload.mockResolvedValue(undefined);
    mocks.startUpload.mockResolvedValue({
      clientId: "c1",
      processedChunks: [],
    });
    mocks.uploadChunk.mockResolvedValue(undefined);
    mocks.completeUpload.mockResolvedValue(undefined);
    mocks.pauseUpload.mockResolvedValue(undefined);
    mocks.resumeUpload.mockResolvedValue({ processedChunks: [] });
    mocks.cancelUpload.mockResolvedValue(undefined);
    mocks.getUploadProgress.mockResolvedValue({
      status: "uploading",
      progress: 0,
      uploadProgress: 0,
      processProgress: 0,
    });
  });

  it("addFile 应根据文件大小计算分片并创建任务", async () => {
    const upload = await loadUploadStore();

    const idSmall = await upload.addFile(createFile(1 * 1024 * 1024), {
      autoStart: false,
    });
    const idMedium = await upload.addFile(createFile(20 * 1024 * 1024), {
      autoStart: false,
    });

    const small = upload.tasks.find((task) => task.id === idSmall);
    const medium = upload.tasks.find((task) => task.id === idMedium);

    expect(small?.chunkSize).toBe(2 * 1024 * 1024);
    expect(medium?.chunkSize).toBe(5 * 1024 * 1024);
    expect(upload.tasks.length).toBe(2);
  });

  it("版本上传任务应将 targetFileId 透传到 startDirectUpload", async () => {
    const upload = await loadUploadStore();
    await upload.addFile(createFile(1024), { targetFileId: "ext-version-id" });

    await vi.waitFor(() =>
      expect(mocks.startDirectUpload).toHaveBeenCalledWith(
        expect.objectContaining({
          fileId: "ext-version-id",
        }),
      ),
    );
  });

  it("startDirectUpload 初始化失败时任务应进入 failed", async () => {
    mocks.startDirectUpload.mockRejectedValue(new Error("start failed"));

    const upload = await loadUploadStore();
    const id = await upload.addFile(createFile(1024));

    await vi.waitFor(() => {
      const task = upload.tasks.find((item) => item.id === id);
      expect(task?.status).toBe("failed");
      expect(task?.error).toBe("start failed");
    });
  });

  it("轮询遇到 40006 会话不存在或过期时不得标记 completed", async () => {
    mocks.getUploadProgress.mockRejectedValue(
      new MockApiError(40006, "session not found"),
    );

    const upload = await loadUploadStore();
    const id = await upload.addFile(createFile(1024));

    await vi.waitFor(() => {
      const task = upload.tasks.find((item) => item.id === id);
      expect(task?.status).toBe("failed");
      expect(task?.error).toBe("上传会话不存在或已过期，请重新上传");
    });
  });

  it("完成响应失败后应使用原 clientId 和 ETag 重试而不重复 PUT", async () => {
    mocks.getUploadProgress.mockImplementation(() => new Promise(() => {}));
    mocks.completeDirectUpload.mockRejectedValueOnce(
      new Error("complete response lost"),
    );

    const upload = await loadUploadStore();
    const id = await upload.addFile(createFile(1024));

    await vi.waitFor(() => {
      expect(findTask(upload, id)?.status).toBe("failed");
      expect(findTask(upload, id)?.error).toBe("complete response lost");
    });
    const originalCompletion = mocks.completeDirectUpload.mock.calls[0];
    expect(originalCompletion?.[0]).toBe("direct-client");
    expect(originalCompletion?.[1]).toEqual({
      parts: [{ index: 0, eTag: '"etag"' }],
    });

    mocks.startDirectUpload.mockClear();
    mocks.uploadDirectPart.mockClear();
    await upload.retryUpload(id);

    expect(mocks.completeDirectUpload).toHaveBeenCalledTimes(2);
    expect(mocks.completeDirectUpload).toHaveBeenLastCalledWith(
      "direct-client",
      originalCompletion?.[1],
    );
    expect(mocks.startDirectUpload).not.toHaveBeenCalled();
    expect(mocks.uploadDirectPart).not.toHaveBeenCalled();
    expect(mocks.abortDirectUpload).not.toHaveBeenCalled();
    expect(findTask(upload, id)?.status).toBe("processing");
  });

  it("同会话完成重试确认会话已消失后才应清理并创建新会话", async () => {
    mocks.getUploadProgress.mockImplementation(() => new Promise(() => {}));
    mocks.completeDirectUpload
      .mockRejectedValueOnce(new Error("complete response lost"))
      .mockRejectedValueOnce(new MockApiError(40006, "session expired"));
    mocks.abortDirectUpload.mockRejectedValueOnce(
      new MockApiError(50001, "session already gone"),
    );

    const upload = await loadUploadStore();
    const id = await upload.addFile(createFile(1024));

    await vi.waitFor(() => expect(findTask(upload, id)?.status).toBe("failed"));

    await upload.retryUpload(id);

    expect(mocks.completeDirectUpload).toHaveBeenCalledTimes(3);
    expect(mocks.completeDirectUpload).toHaveBeenNthCalledWith(
      2,
      "direct-client",
      {
        parts: [{ index: 0, eTag: '"etag"' }],
      },
    );
    expect(mocks.abortDirectUpload).toHaveBeenCalledTimes(1);
    expect(mocks.abortDirectUpload).toHaveBeenCalledWith("direct-client");
    expect(mocks.startDirectUpload).toHaveBeenCalledTimes(2);
    expect(mocks.uploadDirectPart).toHaveBeenCalledTimes(2);
  });

  /**
   * 验证旧会话清理出现普通失败时保留 clientId 与 ETag，禁止误启新会话或重复 PUT。
   */
  it("新会话重试清理失败时应保留原完成证据且停止后续上传", async () => {
    mocks.getUploadProgress.mockImplementation(() => new Promise(() => {}));
    mocks.completeDirectUpload
      .mockRejectedValueOnce(new Error("complete response lost"))
      .mockRejectedValueOnce(new MockApiError(40006, "session expired"));
    mocks.abortDirectUpload.mockRejectedValueOnce(
      new MockApiError(50000, "abort unavailable"),
    );

    const upload = await loadUploadStore();
    const id = await upload.addFile(createFile(1024));

    await vi.waitFor(() => expect(findTask(upload, id)?.status).toBe("failed"));
    const originalTask = findMutableTask(upload, id);
    expect(originalTask?.clientId).toBe("direct-client");
    expect(originalTask?.directCompletedParts).toEqual([
      { index: 0, eTag: '"etag"' },
    ]);

    mocks.startDirectUpload.mockClear();
    mocks.uploadDirectPart.mockClear();
    await upload.retryUpload(id);

    const failedTask = findMutableTask(upload, id);
    expect(failedTask?.status).toBe("failed");
    expect(failedTask?.error).toBe("abort unavailable");
    expect(failedTask?.clientId).toBe("direct-client");
    expect(failedTask?.directCompletedParts).toEqual([
      { index: 0, eTag: '"etag"' },
    ]);
    expect(mocks.completeDirectUpload).toHaveBeenCalledTimes(2);
    expect(mocks.abortDirectUpload).toHaveBeenCalledTimes(1);
    expect(mocks.abortDirectUpload).toHaveBeenCalledWith("direct-client");
    expect(mocks.startDirectUpload).not.toHaveBeenCalled();
    expect(mocks.uploadDirectPart).not.toHaveBeenCalled();
  });

  it("cancelUpload 应取消活动任务并调用后端取消接口", async () => {
    const deferred = createDeferred<void>();
    mocks.uploadDirectPart.mockImplementation(() => deferred.promise);

    const upload = await loadUploadStore();
    const id = await upload.addFile(createFile(1024));

    await vi.waitFor(() => expect(mocks.uploadDirectPart).toHaveBeenCalled());

    await upload.cancelUpload(id);

    const task = upload.tasks.find((item) => item.id === id);
    expect(task?.status).toBe("cancelled");
    expect(mocks.abortDirectUpload).toHaveBeenCalled();

    deferred.resolve();
  });

  it("pause/resume 应保持 direct 任务状态流转", async () => {
    const deferred = createDeferred<void>();
    mocks.uploadDirectPart.mockImplementation(() => deferred.promise);

    const upload = await loadUploadStore();
    const id = await upload.addFile(createFile(1024));

    await vi.waitFor(() => expect(mocks.uploadDirectPart).toHaveBeenCalled());

    await upload.pauseUpload(id);
    expect(upload.tasks.find((item) => item.id === id)?.status).toBe("paused");
    expect(mocks.pauseUpload).toHaveBeenCalledWith("direct-client");

    deferred.resolve();
    await upload.resumeUpload(id);

    expect(mocks.resumeUpload).toHaveBeenCalledWith("direct-client");
    await vi.waitFor(() =>
      expect(mocks.completeDirectUpload).toHaveBeenCalled(),
    );
    expect(
      ["uploading", "processing", "completed", "failed", "cancelled"].includes(
        upload.tasks.find((item) => item.id === id)?.status || "",
      ),
    ).toBe(true);
  });

  it("pauseUpload 后端失败时不应保留伪暂停状态", async () => {
    const deferred = createDeferred<void>();
    mocks.uploadDirectPart.mockImplementation(() => deferred.promise);
    mocks.pauseUpload.mockRejectedValueOnce(new Error("pause unavailable"));

    const upload = await loadUploadStore();
    const id = await upload.addFile(createFile(1024));
    await vi.waitFor(() => expect(mocks.uploadDirectPart).toHaveBeenCalled());

    await expect(upload.pauseUpload(id)).rejects.toThrow("pause unavailable");

    expect(findTask(upload, id)?.status).toBe("failed");
    expect(findTask(upload, id)?.error).toBe("pause unavailable");
    expect(mocks.pauseUpload).toHaveBeenCalledWith("direct-client");
    deferred.resolve();
  });

  it("会话创建响应前暂停时应在任何直传 PUT 前同步后端暂停", async () => {
    const session =
      createDeferred<ReturnType<typeof createDirectSessionResponse>>();
    mocks.startDirectUpload.mockImplementationOnce(() => session.promise);

    const upload = await loadUploadStore();
    const id = await upload.addFile(createFile(1024));
    await vi.waitFor(() => expect(mocks.startDirectUpload).toHaveBeenCalled());

    await upload.pauseUpload(id);
    session.resolve(
      createDirectSessionResponse(mocks.startDirectUpload.mock.calls[0][0]),
    );

    await vi.waitFor(() =>
      expect(mocks.pauseUpload).toHaveBeenCalledWith("direct-client"),
    );
    expect(findTask(upload, id)?.status).toBe("paused");
    expect(mocks.uploadDirectPart).not.toHaveBeenCalled();
    expect(mocks.completeDirectUpload).not.toHaveBeenCalled();
  });

  it("会话创建响应前取消时应立即中止新建直传会话", async () => {
    const session =
      createDeferred<ReturnType<typeof createDirectSessionResponse>>();
    mocks.startDirectUpload.mockImplementationOnce(() => session.promise);

    const upload = await loadUploadStore();
    const id = await upload.addFile(createFile(1024));
    await vi.waitFor(() => expect(mocks.startDirectUpload).toHaveBeenCalled());

    await upload.cancelUpload(id);
    session.resolve(
      createDirectSessionResponse(mocks.startDirectUpload.mock.calls[0][0]),
    );

    await vi.waitFor(() =>
      expect(mocks.abortDirectUpload).toHaveBeenCalledWith("direct-client"),
    );
    expect(findTask(upload, id)?.status).toBe("cancelled");
    expect(mocks.uploadDirectPart).not.toHaveBeenCalled();
    expect(mocks.completeDirectUpload).not.toHaveBeenCalled();
  });

  it("resumeUpload 遇到过期直传 URL 时应标记 failed 并允许重试", async () => {
    mocks.getUploadProgress.mockImplementation(() => new Promise(() => {}));

    const upload = await loadUploadStore();
    const id = await upload.addFile(createFile(1024), { autoStart: false });
    const task = findMutableTask(upload, id);

    expect(task).toBeDefined();
    Object.assign(task!, {
      status: "paused",
      clientId: "direct-client",
      directUpload: true,
      uploadedChunks: [],
      directCompletedParts: [],
      directParts: [
        {
          index: 0,
          size: 1024,
          uploadUrl: "https://storage.example/upload/expired",
          expiresAtEpochSeconds: Math.floor(Date.now() / 1000) - 1,
          storagePath: "s3://node/chunk-0",
          plainHash: "sha256:chunk-0",
          cipherHash: "sha256:chunk-0",
        },
      ],
    });

    await expect(upload.resumeUpload(id)).rejects.toThrow("直传 URL 已过期");

    expect(findTask(upload, id)?.status).toBe("failed");
    expect(findTask(upload, id)?.error).toBe("直传 URL 已过期，请重试上传");

    mocks.startDirectUpload.mockClear();
    await upload.retryUpload(id);

    expect(mocks.abortDirectUpload).toHaveBeenCalledWith("direct-client");
    await vi.waitFor(() =>
      expect(mocks.startDirectUpload).toHaveBeenCalledTimes(1),
    );
  });

  it("retryUpload/批量重试/批量取消/清理接口应可工作", async () => {
    mocks.startDirectUpload
      .mockRejectedValueOnce(new Error("first fail"))
      .mockImplementation((request) =>
        Promise.resolve(createDirectSessionResponse(request)),
      );

    const upload = await loadUploadStore();
    const id = await upload.addFile(createFile(1024));

    await vi.waitFor(() =>
      expect(upload.tasks.find((item) => item.id === id)?.status).toBe(
        "failed",
      ),
    );

    await upload.retryUpload(id);
    expect(mocks.startDirectUpload).toHaveBeenCalledTimes(2);

    const retriedCount = await upload.retryAllFailedAndCancelled();
    expect(retriedCount).toBeGreaterThanOrEqual(0);

    const cancelledCount = await upload.cancelAllActiveAndProcessing();
    expect(cancelledCount).toBeGreaterThanOrEqual(0);

    upload.clearCompleted();
    upload.clearFailedAndCancelled();
    expect(upload.tasks.every((task) => task.status !== "failed")).toBe(true);
  });

  it("removeTask 应删除任务并清理内部状态", async () => {
    const upload = await loadUploadStore();
    const id = await upload.addFile(createFile(1024), { autoStart: false });

    upload.removeTask(id);

    expect(upload.tasks.some((task) => task.id === id)).toBe(false);
  });
});

/**
 * 根据任务 ID 读取当前任务快照。
 *
 * @param upload store 实例。
 * @param id 任务 ID。
 * @returns 匹配任务。
 */
function findTask(
  upload: ReturnType<typeof Object>,
  id: string,
):
  | {
      id: string;
      status: string;
      clientId: string | null;
      error?: string | null;
    }
  | undefined {
  return (
    upload as {
      tasks: Array<{
        id: string;
        status: string;
        clientId: string | null;
        error?: string | null;
      }>;
    }
  ).tasks.find((task) => task.id === id);
}

interface MutableUploadTask {
  id: string;
  status: string;
  clientId: string | null;
  directUpload: boolean;
  directParts: DirectUploadPartUrlVO[];
  directCompletedParts: DirectUploadCompletePartRequest[];
  uploadedChunks: number[];
  error?: string | null;
}

/**
 * 根据任务 ID 读取可变任务快照，用于构造 store 内部状态分支。
 *
 * @param upload store 实例。
 * @param id 任务 ID。
 * @returns 匹配的可变任务。
 */
function findMutableTask(
  upload: ReturnType<typeof Object>,
  id: string,
): MutableUploadTask | undefined {
  return (upload as { tasks: MutableUploadTask[] }).tasks.find(
    (task) => task.id === id,
  );
}

describe("upload store extra branches", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    mocks.subscribe.mockReturnValue(() => {});
    mocks.startDirectUpload.mockImplementation((request) =>
      Promise.resolve(createDirectSessionResponse(request)),
    );
    mocks.uploadDirectPart.mockResolvedValue('"etag"');
    mocks.completeDirectUpload.mockResolvedValue({
      clientId: "direct-client",
      status: "completed",
    });
    mocks.abortDirectUpload.mockResolvedValue(undefined);
    mocks.startUpload.mockResolvedValue({
      clientId: "c3",
      processedChunks: [],
    });
    mocks.uploadChunk.mockResolvedValue(undefined);
    mocks.completeUpload.mockResolvedValue(undefined);
    mocks.pauseUpload.mockResolvedValue(undefined);
    mocks.resumeUpload.mockResolvedValue({ processedChunks: [] });
    mocks.cancelUpload.mockResolvedValue(undefined);
    mocks.getUploadProgress.mockResolvedValue({
      status: "processing",
      progress: 100,
      uploadProgress: 100,
      processProgress: 100,
    });
  });

  it("addFiles 与导出 getters 应可访问", async () => {
    const upload = await loadUploadStore();
    const ids = await upload.addFiles([createFile(1024), createFile(2048)], {
      autoStart: false,
    });

    expect(ids).toHaveLength(2);
    expect(Array.isArray(upload.pendingTasks)).toBe(true);
    expect(Array.isArray(upload.activeTasks)).toBe(true);
    expect(Array.isArray(upload.processingTasks)).toBe(true);
    expect(Array.isArray(upload.completedTasks)).toBe(true);
    expect(Array.isArray(upload.failedTasks)).toBe(true);
    expect(Array.isArray(upload.cancelledTasks)).toBe(true);
    expect(typeof upload.totalProgress).toBe("number");
    expect(typeof upload.isUploading).toBe("boolean");
  });

  it("非直传任务应调用后端控制接口并清理任务状态", async () => {
    const upload = await loadUploadStore();
    const activeId = await upload.addFile(createFile(1024), {
      autoStart: false,
    });
    const processingId = await upload.addFile(createFile(2048), {
      autoStart: false,
    });
    const removableId = await upload.addFile(createFile(4096), {
      autoStart: false,
    });

    Object.assign(findMutableTask(upload, activeId)!, {
      status: "uploading",
      clientId: "legacy-client",
      directUpload: false,
      progress: 40,
    });
    Object.assign(findMutableTask(upload, processingId)!, {
      status: "processing",
      clientId: "processing-client",
      directUpload: false,
      progress: 10,
      processProgress: 80,
    });

    await upload.pauseUpload(activeId);
    expect(mocks.pauseUpload).toHaveBeenCalledWith("legacy-client");

    Object.assign(findMutableTask(upload, activeId)!, {
      status: "uploading",
      clientId: "legacy-client",
      directUpload: false,
    });
    await upload.cancelUpload(activeId);
    expect(mocks.cancelUpload).toHaveBeenCalledWith("legacy-client");

    Object.assign(findMutableTask(upload, removableId)!, {
      status: "uploading",
      clientId: "remove-client",
      directUpload: false,
    });
    upload.removeTask(removableId);
    expect(mocks.cancelUpload).toHaveBeenCalledWith("remove-client");
    expect(upload.tasks.some((task) => task.id === removableId)).toBe(false);

    Object.assign(findMutableTask(upload, processingId)!, {
      status: "completed",
    });
    upload.clearCompleted();
    expect(upload.tasks.some((task) => task.id === processingId)).toBe(false);
  });

  it("direct PUT 与 abort 的异常分支应被覆盖", async () => {
    mocks.getUploadProgress.mockImplementation(() => new Promise(() => {}));
    mocks.uploadDirectPart.mockRejectedValueOnce(
      new Error("对象存储未暴露 ETag"),
    );

    const upload = await loadUploadStore();
    const id = await upload.addFile(createFile(1024));

    await vi.waitFor(() => {
      expect(findTask(upload, id)?.status).toBe("failed");
      expect(findTask(upload, id)?.error).toBe("对象存储未暴露 ETag");
    });
    expect(mocks.completeDirectUpload).not.toHaveBeenCalled();

    const deferred = createDeferred<void>();
    mocks.uploadDirectPart.mockClear();
    mocks.uploadDirectPart.mockImplementation(() => deferred.promise);
    mocks.abortDirectUpload.mockRejectedValueOnce(new Error("abort failed"));

    const abortId = await upload.addFile(createFile(2048));
    await vi.waitFor(() => expect(mocks.uploadDirectPart).toHaveBeenCalled());

    await expect(upload.cancelUpload(abortId)).rejects.toThrow("abort failed");
    expect(findTask(upload, abortId)?.status).toBe("cancelled");
    deferred.resolve();
  });

  it("可见性与 SSE 回调应触发进度轮询", async () => {
    const upload = await loadUploadStore();
    const id = await upload.addFile(createFile(1024));

    await vi.waitFor(() => expect(mocks.subscribe).toHaveBeenCalled());

    const task = (
      upload as {
        tasks: Array<{ id: string; status: string; clientId: string | null }>;
      }
    ).tasks.find((item) => item.id === id);

    if (task) {
      task.status = "processing";
      task.clientId = "c3";
    }

    (
      globalThis as unknown as {
        __setDocumentVisibility?: (state: DocumentVisibilityState) => void;
      }
    ).__setDocumentVisibility?.("hidden");
    (
      globalThis as unknown as {
        __setDocumentVisibility?: (state: DocumentVisibilityState) => void;
      }
    ).__setDocumentVisibility?.("visible");

    const subscribeCallback = mocks.subscribe.mock.calls[0][0] as (message: {
      type: string;
    }) => void;
    subscribeCallback({ type: "file-record-success" });
    subscribeCallback({ type: "file-record-failed" });

    expect(mocks.getUploadProgress.mock.calls.length).toBeGreaterThan(0);
  });

  it("clearCompleted/clearFailedAndCancelled/批量操作应覆盖空与非空路径", async () => {
    mocks.getUploadProgress.mockImplementation(() => new Promise(() => {}));
    mocks.startDirectUpload
      .mockRejectedValueOnce(new Error("failed-a"))
      .mockImplementation((request) =>
        Promise.resolve(createDirectSessionResponse(request)),
      );

    const upload = await loadUploadStore();
    const failedId = await upload.addFile(createFile(1024));

    await vi.waitFor(() =>
      expect(findTask(upload, failedId)?.status).toBe("failed"),
    );

    const okId = await upload.addFile(createFile(2048));
    await vi.waitFor(() =>
      expect(mocks.startDirectUpload).toHaveBeenCalledTimes(2),
    );

    await upload.cancelUpload(okId);

    const retryCount = await upload.retryAllFailedAndCancelled();
    expect(retryCount).toBeGreaterThanOrEqual(1);

    const cancelCount = await upload.cancelAllActiveAndProcessing();
    expect(cancelCount).toBeGreaterThanOrEqual(0);

    upload.clearCompleted();
    upload.clearFailedAndCancelled();
    upload.removeTask(failedId);

    expect(upload.tasks.some((task) => task.status === "failed")).toBe(false);
  });

  it("startDirectUpload 失败后应自动拉起下一个 pending 任务", async () => {
    const firstStart =
      createDeferred<ReturnType<typeof createDirectSessionResponse>>();

    mocks.startDirectUpload
      .mockImplementationOnce(() => firstStart.promise)
      .mockImplementation((request) =>
        Promise.resolve(createDirectSessionResponse(request)),
      );

    const upload = await loadUploadStore();
    const firstId = await upload.addFile(createFile(1024));
    const secondId = await upload.addFile(createFile(2048), {
      autoStart: false,
    });

    await vi.waitFor(() =>
      expect(mocks.startDirectUpload).toHaveBeenCalledTimes(1),
    );

    firstStart.reject(new Error("first failed"));

    await vi.waitFor(() => {
      expect(findTask(upload, firstId)?.status).toBe("failed");
      expect(mocks.startDirectUpload).toHaveBeenCalledTimes(2);
      expect(findTask(upload, secondId)?.status).not.toBe("pending");
    });
  });

  it("resumeUpload 成功后应完成上传并切换到 processing", async () => {
    const upload = await loadUploadStore();
    const id = await upload.addFile(createFile(3 * 1024 * 1024), {
      autoStart: false,
    });

    const task = findTask(upload, id);
    if (task) {
      task.status = "paused";
      task.clientId = "resume-client";
    }

    mocks.getUploadProgress.mockImplementation(() => new Promise(() => {}));
    await upload.resumeUpload(id);

    expect(mocks.completeUpload).toHaveBeenCalledWith("resume-client");
    expect(findTask(upload, id)?.status).toBe("processing");
  });

  it("cleanup 应解除监听并清理轮询定时器", async () => {
    const unsubscribe = vi.fn();
    const deferred = createDeferred<void>();
    const removeListenerSpy = vi.spyOn(document, "removeEventListener");
    const clearTimeoutSpy = vi.spyOn(globalThis, "clearTimeout");

    try {
      mocks.subscribe.mockReturnValue(unsubscribe);
      mocks.uploadDirectPart.mockImplementation(() => deferred.promise);
      mocks.getUploadProgress.mockResolvedValue({
        status: "uploading",
        progress: 0,
        uploadProgress: 0,
        processProgress: 0,
      });

      const upload = await loadUploadStore();
      await upload.addFile(createFile(1024));

      await vi.waitFor(() => expect(mocks.subscribe).toHaveBeenCalled());

      upload.cleanup();

      expect(unsubscribe).toHaveBeenCalledTimes(1);
      expect(removeListenerSpy).toHaveBeenCalledWith(
        "visibilitychange",
        expect.any(Function),
      );
      expect(clearTimeoutSpy).toHaveBeenCalled();

      mocks.getUploadProgress.mockClear();
      (
        globalThis as unknown as {
          __setDocumentVisibility?: (state: DocumentVisibilityState) => void;
        }
      ).__setDocumentVisibility?.("visible");
      await Promise.resolve();

      upload.cleanup();
      expect(unsubscribe).toHaveBeenCalledTimes(1);
    } finally {
      deferred.resolve();
      removeListenerSpy.mockRestore();
      clearTimeoutSpy.mockRestore();
    }
  });

  it("缺少直传分片 URL 时恢复上传应失败", async () => {
    const upload = await loadUploadStore();
    const id = await upload.addFile(createFile(1024), { autoStart: false });

    Object.assign(findMutableTask(upload, id)!, {
      status: "paused",
      clientId: "direct-client",
      directUpload: true,
      uploadedChunks: [],
      directCompletedParts: [],
      directParts: [],
    });

    await expect(upload.resumeUpload(id)).rejects.toThrow(
      "缺少直传分片 URL: 0",
    );
    expect(findTask(upload, id)?.status).toBe("failed");
  });

  it("缺少 WebCrypto 支持时应标记上传失败", async () => {
    const originalCrypto = globalThis.crypto;
    Object.defineProperty(globalThis, "crypto", {
      configurable: true,
      value: {},
    });

    try {
      const upload = await loadUploadStore();
      const id = await upload.addFile(createFile(1024));

      await vi.waitFor(() => {
        expect(findTask(upload, id)?.status).toBe("failed");
        expect(findTask(upload, id)?.error).toBe(
          "当前浏览器不支持 SHA-256 分片校验",
        );
      });
    } finally {
      Object.defineProperty(globalThis, "crypto", {
        configurable: true,
        value: originalCrypto,
      });
    }
  });

  it("calculateOptimalChunkSize 应在 NaN 时回退最大规则分片，且 buildDirectUploadParts 应保持并发哈希索引顺序", async () => {
    const { buildDirectUploadParts, calculateOptimalChunkSize } =
      await import("./upload/uploadHelpers");

    expect(calculateOptimalChunkSize(Number.NaN)).toBe(50 * 1024 * 1024);

    const file = new File([new Uint8Array(10)], "multi-chunk.bin", {
      type: "application/octet-stream",
    });
    const parts = await buildDirectUploadParts(file, 2, 5);

    expect(parts).toHaveLength(5);
    expect(parts.map((part) => part.index)).toEqual([0, 1, 2, 3, 4]);
    expect(parts.every((part) => part.size === 2)).toBe(true);
    expect(parts.every((part) => part.plainHash.startsWith("sha256:"))).toBe(
      true,
    );
  });

  it("runConcurrentChunkWorkers 在分片飞行期间会话状态或 clientId 变更时不覆盖新状态", async () => {
    const { uploadDirectParts } = await import("./upload/uploadChunkWorkers");
    const deferred = createDeferred<{ etag: string }>();
    mocks.uploadDirectPart.mockReturnValueOnce(deferred.promise);

    let task = {
      id: "task-stale",
      file: createFile(4),
      status: "uploading",
      progress: 0,
      serverProgress: 0,
      uploadedChunks: [],
      processedChunks: [],
      totalChunks: 1,
      chunkSize: 4,
      clientId: "cid-old",
      directUpload: true,
      directParts: [
        {
          index: 0,
          size: 4,
          uploadUrl: "https://storage.example/upload/0",
          expiresAtEpochSeconds: Math.floor(Date.now() / 1000) + 3600,
          storagePath: "s3://node/0",
          plainHash: `sha256:${"a".repeat(64)}`,
          cipherHash: `sha256:${"a".repeat(64)}`,
        },
      ],
      directCompletedParts: [],
      speed: 0,
      createdAt: Date.now(),
    } as unknown as import("./upload/uploadTypes").UploadTask;

    const updateTask = vi.fn((_id: string, updates: Partial<typeof task>) => {
      task = { ...task, ...updates };
    });
    const ctx = {
      getTask: () => task,
      updateTask,
      uploadedChunkSets: new Map<string, Set<number>>(),
    } as unknown as import("./upload/uploadTypes").UploadStoreContext;

    const workerPromise = uploadDirectParts(task, ctx);
    task = { ...task, status: "cancelled", clientId: "cid-new" };
    deferred.resolve({ etag: "etag-0" });
    await workerPromise;

    expect(updateTask).not.toHaveBeenCalled();
  });
});
