import { beforeEach, describe, expect, it, vi } from "vitest";

const mocks = vi.hoisted(() => {
  class MockApiError extends Error {
    code: number;
    detail?: unknown;

    constructor(code: number, message: string, detail?: unknown) {
      super(message);
      this.name = "ApiError";
      this.code = code;
      this.detail = detail;
    }
  }

  return {
    MockApiError,
    fileApi: {
      getDownloadAddress: vi.fn(),
      getDownloadMetadata: vi.fn(),
      getPublicShareDownloadMetadata: vi.fn(),
      getAuthenticatedShareDownloadMetadata: vi.fn(),
      getDecryptInfo: vi.fn(),
      createDownloadSessionId: vi.fn(),
      consumeDownloadKeyGrant: vi.fn(),
      downloadFile: vi.fn(),
      reportBatchDownloadMetrics: vi.fn(),
    },
    apiClient: {
      getToken: vi.fn(),
    },
    chunkDownloader: {
      downloadAllChunks: vi.fn(),
    },
    downloadStorage: {
      saveTask: vi.fn(),
      saveChunk: vi.fn(),
      getChunks: vi.fn(),
      getPendingTasks: vi.fn(),
      clearTaskData: vi.fn(),
      clearAllDownloadData: vi.fn(),
      cleanupExpiredData: vi.fn(),
    },
    crypto: {
      decryptFile: vi.fn(),
      arrayToBlob: vi.fn(),
      downloadBlob: vi.fn(),
    },
    fileSize: {
      performPreDownloadCheck: vi.fn(),
      formatFileSize: vi.fn(),
      isStreamingSupported: vi.fn(),
      MAX_SAFE_INMEMORY_SIZE: 64 * 1024 * 1024,
    },
    streaming: {
      executeBufferedStreamingDownload: vi.fn(),
    },
    boundedDownloader: {
      executeBoundedDownload: vi.fn(),
      executeLegacyFallbackDownload: vi.fn(),
    },
  };
});

vi.mock("$api/endpoints/files", () => mocks.fileApi);
vi.mock("$api/client", () => ({
  getToken: mocks.apiClient.getToken,
  ApiError: mocks.MockApiError,
}));
vi.mock("$app/env/public", () => ({
  PUBLIC_TENANT_ID: "0",
  PUBLIC_API_BASE_URL: "http://localhost:8000/record-platform",
}));
vi.mock("$utils/chunkDownloader", () => mocks.chunkDownloader);
vi.mock("$utils/downloadStorage", () => mocks.downloadStorage);
vi.mock("$utils/crypto", () => mocks.crypto);
vi.mock("$utils/fileSize", () => mocks.fileSize);
vi.mock("$utils/streamingDownloader", () => mocks.streaming);
vi.mock("$utils/boundedDownloader", async (importOriginal) => {
  const actual =
    await importOriginal<typeof import("$utils/boundedDownloader")>();
  return {
    ...actual,
    executeBoundedDownload: mocks.boundedDownloader.executeBoundedDownload,
    executeLegacyFallbackDownload:
      mocks.boundedDownloader.executeLegacyFallbackDownload,
  };
});

const AUTH_CONTEXT_HASH =
  "ef7b394c6766be8db576d762d728771fb2bc198bb24831d7a2b5cc628c4210e1";

/**
 * Builds the explicit backend permission required for bounded legacy recovery.
 */
function legacyManifestRecoveryError(): Error {
  return new mocks.MockApiError(50010, "manifest recovery required", {
    manifestStatus: "REUPLOAD_REQUIRED",
    manifestClassification: "REUPLOAD_REQUIRED",
    manifestErrorCode: "LEGACY_ORDER_UNTRUSTED",
    legacyDownloadAllowed: true,
  });
}

/**
 * 重新导入 download store，隔离模块状态。
 *
 * @returns download store 实例。
 */
async function loadDownloadStore() {
  vi.resetModules();
  const mod = await import("./download.svelte");
  return mod.useDownload();
}

/**
 * 轮询等待任务达到目标状态，避免异步流程引发时序抖动。
 *
 * @param getTaskStatus 读取当前状态的方法。
 * @param expected 目标状态。
 */
async function waitForStatus(
  getTaskStatus: () => string | undefined,
  expected: string,
): Promise<void> {
  for (let i = 0; i < 40; i++) {
    if (getTaskStatus() === expected) {
      return;
    }
    await new Promise((resolve) => setTimeout(resolve, 0));
  }
  expect(getTaskStatus()).toBe(expected);
}

/**
 * 轮询等待批次任务到达目标状态。
 *
 * @param getBatchStatus 读取批次状态的方法。
 * @param expected 目标状态。
 */
async function waitForBatchStatus(
  getBatchStatus: () => string | undefined,
  expected: string,
): Promise<void> {
  for (let i = 0; i < 60; i++) {
    if (getBatchStatus() === expected) {
      return;
    }
    await new Promise((resolve) => setTimeout(resolve, 0));
  }
  expect(getBatchStatus()).toBe(expected);
}

/**
 * 构造标准 Blob 结果。
 *
 * @returns 可复用 Blob。
 */
function createBlob(): Blob {
  return new Blob(["content"], { type: "application/octet-stream" });
}

/**
 * 完成一次 store 级有界下载 mock，并保持 sink 的 close/读取语义。
 */
async function completeBoundedDownload(options: {
  sink: { write(data: Uint8Array): Promise<void>; close(): Promise<void> };
  metadata?: { fileSize: number; totalChunks: number };
  fileSize?: number;
  totalChunks?: number;
  onPartComplete?: (completed: number, total: number) => void;
}) {
  const fileSize = options.metadata?.fileSize ?? options.fileSize ?? 0;
  const totalChunks = options.metadata?.totalChunks ?? options.totalChunks ?? 0;
  await options.sink.write(new Uint8Array(fileSize));
  options.onPartComplete?.(totalChunks, totalChunks);
  await options.sink.close();
  return {
    currentBufferedBytes: 0,
    peakBufferedBytes: fileSize > 0 ? 1 : 0,
    framesAuthenticated: 0,
    partsCompleted: totalChunks,
    bytesWritten: fileSize,
  };
}

/** 创建可供 FileSystemDownloadSink 包装的事务性测试句柄。 */
function createWritableHandle() {
  return {
    createWritable: vi.fn(async () => ({
      write: vi.fn(async () => {}),
      seek: vi.fn(async () => {}),
      close: vi.fn(async () => {}),
      abort: vi.fn(async () => {}),
    })),
  };
}

/**
 * 构造下载 metadata 测试响应。
 *
 * @param fileHash 文件哈希。
 * @param downloadUrl 分片下载 URL。
 * @returns metadata 响应。
 */
function createDownloadMetadata(fileHash = "hash-1", downloadUrl = "u1") {
  return {
    fileId: "file-1",
    fileHash,
    fileName: "report.pdf",
    fileSize: 1024,
    contentType: "application/pdf",
    keyGrant: {
      reference: "grant-reference",
      protocol: "grant-v1",
      expiresAt: "2026-07-27T12:00:00Z",
    },
    manifestSchemaId: "cn.flying.chunk-manifest.v1",
    manifestHash: `sha256:${"b".repeat(64)}`,
    canonicalManifestJson: "{}",
    manifestStatus: "ACTIVE",
    manifestClassification: "ALREADY_MANIFEST",
    legacyDownloadAllowed: false,
    hashAlgorithm: "SHA-256",
    encryptionAlgorithm: "AES-GCM",
    storageBackend: "S3",
    chunkSize: 1024,
    totalChunks: 1,
    accessIdentity: {
      accessKind: "OWNER",
      identityHash: `sha256:${"a".repeat(64)}`,
      fileVersion: 1,
      manifestHash: `sha256:${"b".repeat(64)}`,
      algorithmSuite: "AES-GCM",
    },
    parts: [
      {
        index: 0,
        size: 1024,
        downloadUrl,
        expiresAtEpochSeconds: Math.floor(Date.now() / 1000) + 86_400,
        storagePath: "chunks/0",
        plainHash: "plain-0",
        cipherHash: "cipher-0",
        checksumAlgorithm: "SHA-256",
      },
    ],
  };
}

/**
 * 构造可手动控制完成时机的 Promise。
 *
 *  deferred 结构体。
 */
function createDeferred<T>() {
  let resolve!: (value: T | PromiseLike<T>) => void;
  const promise = new Promise<T>((res) => {
    resolve = res;
  });
  return { promise, resolve };
}

describe("download store", () => {
  beforeEach(() => {
    vi.clearAllMocks();

    mocks.fileApi.getDownloadAddress.mockResolvedValue(["legacy-u1"]);
    mocks.fileApi.getDownloadMetadata.mockResolvedValue(
      createDownloadMetadata(),
    );
    mocks.fileApi.getPublicShareDownloadMetadata.mockImplementation(
      async (_shareCode: string, fileHash: string) =>
        createDownloadMetadata(fileHash),
    );
    mocks.fileApi.getAuthenticatedShareDownloadMetadata.mockImplementation(
      async (_shareCode: string, fileHash: string) =>
        createDownloadMetadata(fileHash),
    );
    mocks.fileApi.getDecryptInfo.mockResolvedValue({
      keyGrant: {
        reference: "grant-reference",
        protocol: "grant-v1",
        expiresAt: "2026-07-27T12:00:00Z",
      },
      chunkCount: 1,
      contentType: "application/pdf",
      fileName: "report.pdf",
      fileSize: 1024,
    });
    mocks.fileApi.createDownloadSessionId.mockReturnValue(
      "download-session-123456",
    );
    mocks.fileApi.consumeDownloadKeyGrant.mockResolvedValue({
      initialKey: "k1",
      protocol: "grant-v1",
    });
    mocks.fileApi.downloadFile.mockResolvedValue(createBlob());
    mocks.fileApi.reportBatchDownloadMetrics.mockResolvedValue("ok");
    mocks.apiClient.getToken.mockReturnValue("test-token");

    mocks.chunkDownloader.downloadAllChunks.mockImplementation(
      async (
        _urls: string[],
        options: {
          onChunkComplete?: (result: {
            index: number;
            data: Uint8Array;
          }) => Promise<void>;
          onProgress?: (progress: { completed: number; total: number }) => void;
        },
      ) => {
        const data = new Uint8Array([1]);
        await options.onChunkComplete?.({ index: 0, data });
        options.onProgress?.({ completed: 1, total: 1 });
        return [data];
      },
    );

    mocks.downloadStorage.saveTask.mockResolvedValue(undefined);
    mocks.downloadStorage.saveChunk.mockResolvedValue(undefined);
    mocks.downloadStorage.getChunks.mockResolvedValue(new Map());
    mocks.downloadStorage.getPendingTasks.mockResolvedValue([]);
    mocks.downloadStorage.clearTaskData.mockResolvedValue(undefined);
    mocks.downloadStorage.clearAllDownloadData.mockResolvedValue(undefined);
    mocks.downloadStorage.cleanupExpiredData.mockResolvedValue(undefined);

    mocks.crypto.decryptFile.mockResolvedValue(new Uint8Array([2]));
    mocks.crypto.arrayToBlob.mockReturnValue(createBlob());
    mocks.crypto.downloadBlob.mockImplementation(() => {});

    mocks.fileSize.performPreDownloadCheck.mockReturnValue({
      canProceed: true,
      decision: { strategy: "inmemory" },
      capabilities: { memoryEstimate: 1024 },
    });
    mocks.fileSize.formatFileSize.mockReturnValue("1.00 KB");
    mocks.fileSize.isStreamingSupported.mockReturnValue(true);

    mocks.streaming.executeBufferedStreamingDownload.mockResolvedValue({
      success: true,
      bytesWritten: 100,
    });
    mocks.boundedDownloader.executeBoundedDownload.mockImplementation(
      completeBoundedDownload,
    );
    mocks.boundedDownloader.executeLegacyFallbackDownload.mockImplementation(
      completeBoundedDownload,
    );

    Object.defineProperty(window, "showSaveFilePicker", {
      value: vi.fn().mockResolvedValue(createWritableHandle()),
      configurable: true,
    });
  });

  it("checkFileSize/canUseStreaming 应返回工具函数结果", async () => {
    const download = await loadDownloadStore();

    const check = download.checkFileSize(1024);

    expect(check.formattedSize).toBe("1.00 KB");
    expect(check.decision.strategy).toBe("inmemory");
    expect(download.canUseStreaming()).toBe(true);
  });

  it("owned 文件默认应走内存下载并最终 completed", async () => {
    const download = await loadDownloadStore();

    const id = await download.startDownload(
      "hash-1",
      "report.pdf",
      { type: "owned" },
      1024,
      "inmemory",
    );

    await waitForStatus(
      () => download.tasks.find((task) => task.id === id)?.status,
      "completed",
    );

    expect(mocks.fileApi.getDownloadMetadata).toHaveBeenCalledWith(
      "hash-1",
      "download-session-123456",
    );
    expect(mocks.fileApi.getDownloadAddress).not.toHaveBeenCalled();
    expect(mocks.fileApi.getDecryptInfo).not.toHaveBeenCalled();
    expect(mocks.boundedDownloader.executeBoundedDownload).toHaveBeenCalled();
    expect(mocks.crypto.decryptFile).not.toHaveBeenCalled();
    expect(mocks.crypto.downloadBlob).toHaveBeenCalled();
    expect(mocks.downloadStorage.saveTask).toHaveBeenCalledWith(
      expect.objectContaining({
        authContextHash: AUTH_CONTEXT_HASH,
        source: { type: "owned" },
      }),
    );
    expect(mocks.downloadStorage.clearTaskData).toHaveBeenCalledWith(id);
  });

  it("owned legacy 文件必须由用户明确选择后才调用旧下载接口", async () => {
    mocks.fileApi.getDownloadMetadata.mockRejectedValue(
      legacyManifestRecoveryError(),
    );
    const download = await loadDownloadStore();

    const id = await download.startDownload(
      "hash-legacy",
      "legacy.pdf",
      { type: "owned" },
      1024,
      "inmemory",
    );

    await waitForStatus(
      () => download.tasks.find((task) => task.id === id)?.status,
      "failed",
    );

    expect(download.tasks.find((task) => task.id === id)).toEqual(
      expect.objectContaining({
        legacyRecoveryAllowed: true,
        legacyRecoveryConfirmed: false,
      }),
    );
    expect(mocks.fileApi.getDownloadAddress).not.toHaveBeenCalled();
    expect(mocks.fileApi.getDecryptInfo).not.toHaveBeenCalled();

    await download.confirmLegacyDownload(id);
    await waitForStatus(
      () => download.tasks.find((task) => task.id === id)?.status,
      "completed",
    );

    expect(mocks.fileApi.getDownloadMetadata).toHaveBeenCalledWith(
      "hash-legacy",
      "download-session-123456",
    );
    expect(mocks.fileApi.getDownloadAddress).toHaveBeenCalledWith(
      "hash-legacy",
    );
    expect(mocks.fileApi.getDecryptInfo).toHaveBeenCalledWith(
      "hash-legacy",
      "download-session-123456",
    );
    expect(
      mocks.boundedDownloader.executeLegacyFallbackDownload,
    ).toHaveBeenCalledWith(
      expect.objectContaining({
        urls: ["legacy-u1"],
        encrypted: true,
        fileSize: 1024,
        totalChunks: 1,
      }),
    );
  });

  it("owned legacy 回退接口失败时应保留回退错误", async () => {
    mocks.fileApi.getDownloadMetadata.mockRejectedValue(
      legacyManifestRecoveryError(),
    );
    mocks.fileApi.getDownloadAddress.mockRejectedValueOnce(
      new Error("legacy address failed"),
    );
    const download = await loadDownloadStore();

    const id = await download.startDownload(
      "hash-legacy-failed",
      "legacy-failed.pdf",
      { type: "owned" },
      1024,
      "inmemory",
    );

    await waitForStatus(
      () => download.tasks.find((task) => task.id === id)?.status,
      "failed",
    );

    expect(mocks.fileApi.getDownloadAddress).not.toHaveBeenCalled();
    await download.confirmLegacyDownload(id);
    await waitForStatus(
      () => download.tasks.find((task) => task.id === id)?.status,
      "failed",
    );

    expect(mocks.fileApi.getDownloadAddress).toHaveBeenCalledWith(
      "hash-legacy-failed",
    );
    expect(download.tasks.find((task) => task.id === id)?.error).toBe(
      "legacy address failed",
    );
  });

  it("owned metadata 的其他 manifest 错误不应触发旧接口回退", async () => {
    mocks.fileApi.getDownloadMetadata.mockRejectedValueOnce(
      new Error("文件分片 manifest 为空"),
    );
    const download = await loadDownloadStore();

    const id = await download.startDownload(
      "hash-empty-manifest",
      "empty-manifest.pdf",
      { type: "owned" },
      1024,
      "inmemory",
    );

    await waitForStatus(
      () => download.tasks.find((task) => task.id === id)?.status,
      "failed",
    );

    expect(mocks.fileApi.getDownloadAddress).not.toHaveBeenCalled();
    expect(mocks.fileApi.getDecryptInfo).not.toHaveBeenCalled();
    expect(download.tasks.find((task) => task.id === id)?.error).toBe(
      "文件分片 manifest 为空",
    );
  });

  it("NONE 加密直传文件应按明文分片下载且不调用 decryptFile", async () => {
    mocks.fileApi.getDownloadMetadata.mockResolvedValueOnce({
      ...createDownloadMetadata("hash-direct", "u-direct-0"),
      initialKey: null,
      keyGrant: undefined,
      encryptionAlgorithm: "NONE",
      contentType: "application/octet-stream",
      fileSize: 3,
      totalChunks: 2,
      parts: [
        {
          index: 0,
          size: 2,
          downloadUrl: "u-direct-0",
          expiresAtEpochSeconds: Math.floor(Date.now() / 1000) + 86_400,
          storagePath: "chunks/0",
          plainHash: "plain-0",
          cipherHash: "plain-0",
          checksumAlgorithm: "SHA-256",
        },
        {
          index: 1,
          size: 1,
          downloadUrl: "u-direct-1",
          expiresAtEpochSeconds: Math.floor(Date.now() / 1000) + 86_400,
          storagePath: "chunks/1",
          plainHash: "plain-1",
          cipherHash: "plain-1",
          checksumAlgorithm: "SHA-256",
        },
      ],
    });
    mocks.boundedDownloader.executeBoundedDownload.mockImplementationOnce(
      async (options: {
        sink: {
          write(data: Uint8Array): Promise<void>;
          close(): Promise<void>;
        };
      }) => {
        await options.sink.write(new Uint8Array([1, 2, 3]));
        await options.sink.close();
        return {
          currentBufferedBytes: 0,
          peakBufferedBytes: 3,
          framesAuthenticated: 0,
          partsCompleted: 2,
          bytesWritten: 3,
        };
      },
    );

    const download = await loadDownloadStore();
    const id = await download.startDownload(
      "hash-direct",
      "direct.bin",
      { type: "owned" },
      3,
      "inmemory",
    );

    await waitForStatus(
      () => download.tasks.find((task) => task.id === id)?.status,
      "completed",
    );

    expect(mocks.crypto.decryptFile).not.toHaveBeenCalled();
    expect(mocks.crypto.arrayToBlob).toHaveBeenCalledWith(
      new Uint8Array([1, 2, 3]),
      "application/octet-stream",
    );
    expect(mocks.crypto.downloadBlob).toHaveBeenCalled();
  });

  it("缺少登录上下文绑定时应继续下载但不持久化断点缓存", async () => {
    mocks.apiClient.getToken.mockReturnValue(null);

    const download = await loadDownloadStore();
    const id = await download.startDownload(
      "hash-no-context",
      "no-context.pdf",
      { type: "owned" },
      1024,
      "inmemory",
    );

    await waitForStatus(
      () => download.tasks.find((task) => task.id === id)?.status,
      "completed",
    );

    expect(mocks.downloadStorage.saveTask).not.toHaveBeenCalled();
    expect(mocks.downloadStorage.saveChunk).not.toHaveBeenCalled();
    expect(mocks.downloadStorage.getChunks).not.toHaveBeenCalled();
    expect(mocks.crypto.downloadBlob).toHaveBeenCalled();
  });

  it("public/private share 应统一走 metadata 与有界下载分支", async () => {
    const download = await loadDownloadStore();

    const publicId = await download.startDownload("hash-public", "public.pdf", {
      type: "public_share",
      shareCode: "share-public",
    });

    const privateId = await download.startDownload(
      "hash-private",
      "private.pdf",
      { type: "private_share", shareCode: "share-private" },
    );

    await waitForStatus(
      () => download.tasks.find((task) => task.id === publicId)?.status,
      "completed",
    );
    await waitForStatus(
      () => download.tasks.find((task) => task.id === privateId)?.status,
      "completed",
    );

    expect(mocks.fileApi.getPublicShareDownloadMetadata).toHaveBeenCalledWith(
      "share-public",
      "hash-public",
      "download-session-123456",
    );
    expect(
      mocks.fileApi.getAuthenticatedShareDownloadMetadata,
    ).toHaveBeenCalledWith(
      "share-private",
      "hash-private",
      "download-session-123456",
    );
    expect(
      mocks.boundedDownloader.executeBoundedDownload,
    ).toHaveBeenCalledTimes(2);
  });

  it("公开分享刷新 metadata 时应同步消费新 grant 并保留公开身份", async () => {
    const initialMetadata = createDownloadMetadata(
      "hash-refresh-share",
      "https://storage.example/old-part",
    );
    const refreshedMetadata = {
      ...createDownloadMetadata(
        "hash-refresh-share",
        "https://storage.example/new-part",
      ),
      keyGrant: {
        reference: "refreshed-grant-reference",
        protocol: "grant-v1",
        expiresAt: "2026-07-27T12:05:00Z",
      },
    };
    mocks.fileApi.getPublicShareDownloadMetadata
      .mockResolvedValueOnce(initialMetadata)
      .mockResolvedValueOnce(refreshedMetadata);
    mocks.fileApi.consumeDownloadKeyGrant
      .mockResolvedValueOnce({ initialKey: "k1", protocol: "grant-v1" })
      .mockResolvedValueOnce({ initialKey: "k2", protocol: "grant-v1" });
    mocks.boundedDownloader.executeBoundedDownload.mockImplementationOnce(
      async (options: {
        sink: {
          write(data: Uint8Array): Promise<void>;
          close(): Promise<void>;
        };
        metadata: ReturnType<typeof createDownloadMetadata>;
        refreshMetadata?: () => Promise<
          ReturnType<typeof createDownloadMetadata>
        >;
        onPartComplete?: (completed: number, total: number) => void;
      }) => {
        const refreshed = await options.refreshMetadata?.();
        expect(refreshed?.parts[0]?.downloadUrl).toBe(
          "https://storage.example/new-part",
        );
        return completeBoundedDownload(options);
      },
    );
    const download = await loadDownloadStore();

    const id = await download.startDownload(
      "hash-refresh-share",
      "refresh.bin",
      { type: "public_share", shareCode: "share-refresh" },
      1024,
      "inmemory",
    );

    await waitForStatus(
      () => download.tasks.find((task) => task.id === id)?.status,
      "completed",
    );
    expect(mocks.fileApi.getPublicShareDownloadMetadata).toHaveBeenCalledTimes(
      2,
    );
    expect(mocks.fileApi.consumeDownloadKeyGrant).toHaveBeenNthCalledWith(
      1,
      initialMetadata.keyGrant,
      "download-session-123456",
      true,
    );
    expect(mocks.fileApi.consumeDownloadKeyGrant).toHaveBeenNthCalledWith(
      2,
      refreshedMetadata.keyGrant,
      "download-session-123456",
      true,
    );
  });

  it("owned 文件在 streaming 策略下应走流式下载", async () => {
    const download = await loadDownloadStore();

    const id = await download.startDownload(
      "hash-stream",
      "big.zip",
      { type: "owned" },
      undefined,
      "streaming",
    );

    await waitForStatus(
      () => download.tasks.find((task) => task.id === id)?.status,
      "completed",
    );

    expect(mocks.boundedDownloader.executeBoundedDownload).toHaveBeenCalled();
    expect(mocks.fileApi.getDownloadMetadata).toHaveBeenCalledWith(
      "hash-stream",
      "download-session-123456",
    );
  });

  it("streaming 失败为用户取消时应标记 cancelled", async () => {
    mocks.boundedDownloader.executeBoundedDownload.mockRejectedValue(
      new Error("Download cancelled"),
    );

    const download = await loadDownloadStore();
    const id = await download.startDownload(
      "hash-cancel",
      "cancel.bin",
      { type: "owned" },
      undefined,
      "streaming",
    );

    await waitForStatus(
      () => download.tasks.find((task) => task.id === id)?.status,
      "cancelled",
    );
  });

  it("streaming 下载器在取消后返回也不得覆盖 cancelled 状态", async () => {
    const deferred = createDeferred<{
      currentBufferedBytes: number;
      peakBufferedBytes: number;
      framesAuthenticated: number;
      partsCompleted: number;
      bytesWritten: number;
    }>();
    mocks.boundedDownloader.executeBoundedDownload.mockImplementationOnce(
      async () => deferred.promise,
    );

    const download = await loadDownloadStore();
    const id = await download.startDownload(
      "hash-finalize-cancel",
      "cancel-finalize.bin",
      { type: "owned" },
      undefined,
      "streaming",
    );

    await waitForStatus(
      () => download.tasks.find((task) => task.id === id)?.status,
      "streaming",
    );
    await download.cancelDownload(id);
    deferred.resolve({
      currentBufferedBytes: 0,
      peakBufferedBytes: 1,
      framesAuthenticated: 0,
      partsCompleted: 1,
      bytesWritten: 1024,
    });
    await new Promise((resolve) => setTimeout(resolve, 0));
    await new Promise((resolve) => setTimeout(resolve, 0));

    expect(download.tasks.find((task) => task.id === id)?.status).toBe(
      "cancelled",
    );
  });

  it("pause/resume/cancel/retry/remove/clearCompleted 应按预期工作", async () => {
    const deferred = createDeferred<{
      currentBufferedBytes: number;
      peakBufferedBytes: number;
      framesAuthenticated: number;
      partsCompleted: number;
      bytesWritten: number;
    }>();
    mocks.boundedDownloader.executeBoundedDownload
      .mockImplementationOnce(async () => deferred.promise)
      .mockImplementation(completeBoundedDownload);

    const download = await loadDownloadStore();

    const id = await download.startDownload(
      "hash-ops",
      "ops.bin",
      { type: "owned" },
      1024,
      "inmemory",
    );
    await waitForStatus(
      () => download.tasks.find((task) => task.id === id)?.status,
      "downloading",
    );

    download.pauseDownload(id);
    expect(download.tasks.find((task) => task.id === id)?.status).toBe(
      "paused",
    );

    deferred.resolve({
      currentBufferedBytes: 0,
      peakBufferedBytes: 1,
      framesAuthenticated: 0,
      partsCompleted: 1,
      bytesWritten: 1024,
    });

    await download.resumeDownload(id);
    await waitForStatus(
      () => download.tasks.find((task) => task.id === id)?.status,
      "completed",
    );

    await download.cancelDownload(id);
    expect(download.tasks.find((task) => task.id === id)?.status).toBe(
      "cancelled",
    );

    await download.retryDownload(id);
    await waitForStatus(
      () => download.tasks.find((task) => task.id === id)?.status,
      "completed",
    );

    download.clearCompleted();
    expect(download.tasks.some((task) => task.status === "completed")).toBe(
      false,
    );

    await download.removeTask(id);
    expect(download.tasks.some((task) => task.id === id)).toBe(false);
  });

  it("restoreTasks 应从存储恢复任务并标记为 paused", async () => {
    mocks.downloadStorage.getPendingTasks.mockResolvedValue([
      {
        id: "restored-1",
        fileHash: "h1",
        fileName: "r1.bin",
        fileSize: 200,
        contentType: "application/octet-stream",
        totalChunks: 2,
        source: { type: "owned" },
        authContextHash: AUTH_CONTEXT_HASH,
        createdAt: Date.now(),
      },
    ]);
    mocks.downloadStorage.getChunks.mockResolvedValue(
      new Map([[0, new Uint8Array([1])]]),
    );

    const download = await loadDownloadStore();
    await download.restoreTasks();

    expect(download.tasks).toHaveLength(1);
    expect(download.tasks[0].status).toBe("paused");
    expect(download.tasks[0].downloadedChunks).toBe(1);
    expect(download.tasks[0].presignedUrls).toEqual([]);
    expect(download.tasks[0]).not.toHaveProperty("initialKey");
  });

  it("clearAllDownloads 应清空内存任务和 IndexedDB 缓存", async () => {
    mocks.downloadStorage.getPendingTasks.mockResolvedValue([
      {
        id: "restored-clear-all",
        fileHash: "h-clear",
        fileName: "clear.bin",
        fileSize: 200,
        contentType: "application/octet-stream",
        totalChunks: 1,
        source: { type: "owned" },
        authContextHash: AUTH_CONTEXT_HASH,
        createdAt: Date.now(),
      },
    ]);
    mocks.downloadStorage.getChunks.mockResolvedValue(
      new Map([[0, new Uint8Array([1])]]),
    );

    const download = await loadDownloadStore();
    await download.restoreTasks();
    expect(download.tasks).toHaveLength(1);

    await download.clearAllDownloads();

    expect(download.tasks).toHaveLength(0);
    expect(download.batchState).toBeNull();
    expect(download.initialized).toBe(false);
    expect(mocks.downloadStorage.clearAllDownloadData).toHaveBeenCalled();
  });

  it("restoreTasks 应删除不属于当前登录上下文的旧任务", async () => {
    mocks.downloadStorage.getPendingTasks.mockResolvedValue([
      {
        id: "restored-other-user",
        fileHash: "h-other",
        fileName: "other.bin",
        fileSize: 200,
        contentType: "application/octet-stream",
        totalChunks: 1,
        source: { type: "owned" },
        authContextHash: "other-context",
        createdAt: Date.now(),
      },
    ]);

    const download = await loadDownloadStore();
    await download.restoreTasks();

    expect(download.tasks).toHaveLength(0);
    expect(mocks.downloadStorage.clearTaskData).toHaveBeenCalledWith(
      "restored-other-user",
    );
  });

  it("restoreTasks 应删除缺失登录上下文绑定的历史任务", async () => {
    mocks.downloadStorage.getPendingTasks.mockResolvedValue([
      {
        id: "restored-legacy",
        fileHash: "h-legacy",
        fileName: "legacy.bin",
        fileSize: 200,
        contentType: "application/octet-stream",
        totalChunks: 1,
        source: { type: "owned" },
        createdAt: Date.now(),
      },
    ]);

    const download = await loadDownloadStore();
    await download.restoreTasks();

    expect(download.tasks).toHaveLength(0);
    expect(mocks.downloadStorage.clearTaskData).toHaveBeenCalledWith(
      "restored-legacy",
    );
  });

  it("setConcurrency 应限制在 [1,10] 区间", async () => {
    const download = await loadDownloadStore();

    download.setConcurrency(0);
    expect(download.concurrency).toBe(1);

    download.setConcurrency(20);
    expect(download.concurrency).toBe(10);

    download.setConcurrency(4);
    expect(download.concurrency).toBe(4);
  });

  it("startBatchDownload 应按批次并发执行并产出汇总", async () => {
    const download = await loadDownloadStore();

    const batch = await download.startBatchDownload(
      [
        { fileHash: "hash-batch-1", fileName: "b1.pdf", fileSize: 1024 },
        { fileHash: "hash-batch-2", fileName: "b2.pdf", fileSize: 2048 },
      ],
      { concurrency: 2, retryTimes: 2 },
    );

    await waitForBatchStatus(() => download.batchState?.status, "completed");

    expect(batch.status).toBe("completed");
    expect(batch.total).toBe(2);
    expect(batch.successCount).toBe(2);
    expect(batch.failedCount).toBe(0);
    expect(mocks.fileApi.reportBatchDownloadMetrics).toHaveBeenCalledWith(
      expect.objectContaining({
        batchId: batch.id,
        total: 2,
        successCount: 2,
        failedCount: 0,
        retryCount: 0,
        failureReasons: {},
      }),
    );
  });

  it("批次指标上报失败不应影响批量下载主流程", async () => {
    const warnSpy = vi.spyOn(console, "warn").mockImplementation(() => {});
    mocks.fileApi.reportBatchDownloadMetrics.mockRejectedValueOnce(
      new Error("report failed"),
    );

    const download = await loadDownloadStore();
    const batch = await download.startBatchDownload(
      [{ fileHash: "hash-batch-report", fileName: "r1.pdf", fileSize: 1024 }],
      { concurrency: 1, retryTimes: 1 },
    );

    await waitForBatchStatus(() => download.batchState?.status, "completed");

    expect(batch.status).toBe("completed");
    expect(batch.successCount).toBe(1);
    expect(warnSpy).toHaveBeenCalled();
    warnSpy.mockRestore();
  });

  it("批量下载中出现 paused 任务时应结束批次并标记失败", async () => {
    const deferred = createDeferred<{
      currentBufferedBytes: number;
      peakBufferedBytes: number;
      framesAuthenticated: number;
      partsCompleted: number;
      bytesWritten: number;
    }>();
    mocks.boundedDownloader.executeBoundedDownload.mockImplementationOnce(
      async () => deferred.promise,
    );

    const download = await loadDownloadStore();
    const batchPromise = download.startBatchDownload(
      [{ fileHash: "hash-paused", fileName: "paused.bin", fileSize: 1024 }],
      { concurrency: 1, retryTimes: 0 },
    );

    await waitForStatus(() => download.tasks[0]?.status, "downloading");

    download.pauseDownload(download.tasks[0].id);
    deferred.resolve({
      currentBufferedBytes: 0,
      peakBufferedBytes: 1,
      framesAuthenticated: 0,
      partsCompleted: 1,
      bytesWritten: 1024,
    });

    const batch = await batchPromise;
    expect(batch.status).toBe("completed");
    expect(batch.failedCount).toBe(1);
    expect(batch.failures[0].reason).toBe("下载已暂停");
  });

  it("批量下载中用户取消任务时应立即结束该项且不重试", async () => {
    const deferred = createDeferred<{
      currentBufferedBytes: number;
      peakBufferedBytes: number;
      framesAuthenticated: number;
      partsCompleted: number;
      bytesWritten: number;
    }>();
    mocks.boundedDownloader.executeBoundedDownload.mockImplementationOnce(
      async () => deferred.promise,
    );

    const download = await loadDownloadStore();
    const batchPromise = download.startBatchDownload(
      [
        {
          fileHash: "hash-cancelled",
          fileName: "cancelled.bin",
          fileSize: 1024,
        },
      ],
      { concurrency: 1, retryTimes: 2 },
    );

    await waitForStatus(() => download.tasks[0]?.status, "downloading");

    download.cancelDownload(download.tasks[0].id);
    deferred.resolve({
      currentBufferedBytes: 0,
      peakBufferedBytes: 1,
      framesAuthenticated: 0,
      partsCompleted: 1,
      bytesWritten: 1024,
    });

    const batch = await batchPromise;
    expect(batch.status).toBe("completed");
    expect(batch.failedCount).toBe(1);
    expect(batch.failures[0]).toEqual(
      expect.objectContaining({
        fileName: "cancelled.bin",
        attempts: 1,
        reason: "下载已取消",
      }),
    );
    expect(mocks.fileApi.getDownloadMetadata).toHaveBeenCalledTimes(1);
  });

  it("批量下载失败项应自动重试 2 次并支持 retryBatchFailed", async () => {
    let failCalls = 0;
    mocks.fileApi.getDownloadMetadata.mockImplementation(
      async (fileHash: string) => {
        if (fileHash === "hash-fail") {
          failCalls++;
          throw new Error("network_error");
        }
        return createDownloadMetadata(fileHash);
      },
    );

    const download = await loadDownloadStore();

    const firstBatch = await download.startBatchDownload(
      [
        { fileHash: "hash-fail", fileName: "failed.bin", fileSize: 1024 },
        { fileHash: "hash-ok", fileName: "ok.bin", fileSize: 1024 },
      ],
      { concurrency: 2, retryTimes: 2 },
    );

    expect(firstBatch.status).toBe("completed");
    expect(firstBatch.successCount).toBe(1);
    expect(firstBatch.failedCount).toBe(1);
    expect(firstBatch.failures[0].fileHash).toBe("hash-fail");
    expect(failCalls).toBe(3);
    expect(mocks.fileApi.reportBatchDownloadMetrics).toHaveBeenCalledWith(
      expect.objectContaining({
        batchId: firstBatch.id,
        total: 2,
        successCount: 1,
        failedCount: 1,
        retryCount: 2,
        failureReasons: { network_error: 1 },
      }),
    );

    mocks.fileApi.getDownloadMetadata.mockResolvedValue(
      createDownloadMetadata(),
    );
    const retryBatch = await download.retryBatchFailed();

    expect(retryBatch).not.toBeNull();
    expect(retryBatch?.status).toBe("completed");
    expect(retryBatch?.failedCount).toBe(0);
    expect(retryBatch?.successCount).toBe(1);
  });
});

describe("download store extra branches", () => {
  beforeEach(() => {
    vi.clearAllMocks();

    mocks.fileApi.getDownloadAddress.mockResolvedValue(["legacy-u1"]);
    mocks.fileApi.getDownloadMetadata.mockResolvedValue(
      createDownloadMetadata(),
    );
    mocks.fileApi.getDecryptInfo.mockResolvedValue({
      initialKey: "k1",
      chunkCount: 1,
      contentType: "application/pdf",
      fileName: "report.pdf",
      fileSize: 1024,
    });
    mocks.fileApi.downloadFile.mockResolvedValue(createBlob());
    mocks.apiClient.getToken.mockReturnValue("test-token");

    mocks.chunkDownloader.downloadAllChunks.mockResolvedValue([
      new Uint8Array([1]),
    ]);
    mocks.downloadStorage.saveTask.mockResolvedValue(undefined);
    mocks.downloadStorage.saveChunk.mockResolvedValue(undefined);
    mocks.downloadStorage.getChunks.mockResolvedValue(new Map());
    mocks.downloadStorage.getPendingTasks.mockResolvedValue([]);
    mocks.downloadStorage.clearTaskData.mockResolvedValue(undefined);
    mocks.downloadStorage.clearAllDownloadData.mockResolvedValue(undefined);
    mocks.downloadStorage.cleanupExpiredData.mockResolvedValue(undefined);
    mocks.crypto.decryptFile.mockResolvedValue(new Uint8Array([2]));
    mocks.crypto.arrayToBlob.mockReturnValue(createBlob());
    mocks.crypto.downloadBlob.mockImplementation(() => {});
    mocks.fileSize.performPreDownloadCheck.mockReturnValue({
      canProceed: true,
      decision: { strategy: "inmemory" },
      capabilities: { memoryEstimate: 1024 },
    });
    mocks.fileSize.formatFileSize.mockReturnValue("1.00 KB");
    mocks.fileSize.isStreamingSupported.mockReturnValue(true);
    mocks.streaming.executeBufferedStreamingDownload.mockResolvedValue({
      success: true,
      bytesWritten: 10,
    });
    mocks.boundedDownloader.executeBoundedDownload.mockImplementation(
      completeBoundedDownload,
    );
    mocks.boundedDownloader.executeLegacyFallbackDownload.mockImplementation(
      completeBoundedDownload,
    );

    Object.defineProperty(window, "showSaveFilePicker", {
      value: vi.fn().mockResolvedValue(createWritableHandle()),
      configurable: true,
    });
  });

  it("共享 metadata 缺少 shareCode 时应失败且不得回退 backend proxy", async () => {
    const download = await loadDownloadStore();
    const id = await download.startDownload("hash-fallback", "fallback.bin", {
      type: "private_share",
    });

    await waitForStatus(
      () => download.tasks.find((task) => task.id === id)?.status,
      "failed",
    );

    expect(mocks.fileApi.downloadFile).not.toHaveBeenCalled();
    expect(download.tasks.find((task) => task.id === id)?.error).toContain(
      "shareCode",
    );
  });

  it("无 FSA 的未知大小共享文件应在 metadata 后、对象读取前执行 64 MiB 硬上限", async () => {
    mocks.fileSize.isStreamingSupported.mockReturnValue(false);
    mocks.fileApi.getPublicShareDownloadMetadata.mockResolvedValueOnce({
      ...createDownloadMetadata("hash-oversized-share"),
      fileSize: 64 * 1024 * 1024 + 1,
    });
    const download = await loadDownloadStore();
    const id = await download.startDownload(
      "hash-oversized-share",
      "oversized.bin",
      { type: "public_share", shareCode: "share-oversized" },
    );

    await waitForStatus(
      () => download.tasks.find((task) => task.id === id)?.status,
      "failed",
    );

    expect(mocks.crypto.downloadBlob).not.toHaveBeenCalled();
    expect(download.tasks.find((task) => task.id === id)?.error).toContain(
      "64 MiB",
    );
    expect(
      mocks.boundedDownloader.executeBoundedDownload,
    ).not.toHaveBeenCalled();
  });

  it("有 FSA 时超过 64 MiB 的公开分享应走事务性 streaming sink", async () => {
    const largeSize = 64 * 1024 * 1024 + 1;
    mocks.fileSize.performPreDownloadCheck.mockReturnValue({
      canProceed: true,
      decision: { strategy: "streaming" },
      capabilities: { memoryEstimate: 1024 },
    });
    mocks.fileApi.getPublicShareDownloadMetadata.mockResolvedValueOnce({
      ...createDownloadMetadata("hash-large-share"),
      fileSize: largeSize,
    });
    mocks.boundedDownloader.executeBoundedDownload.mockImplementationOnce(
      async (options: {
        sink: { close(): Promise<void> };
        onPartComplete?: (completed: number, total: number) => void;
      }) => {
        options.onPartComplete?.(1, 1);
        await options.sink.close();
        return {
          currentBufferedBytes: 0,
          peakBufferedBytes: 1,
          framesAuthenticated: 0,
          partsCompleted: 1,
          bytesWritten: largeSize,
        };
      },
    );
    const download = await loadDownloadStore();
    const id = await download.startDownload(
      "hash-large-share",
      "large.bin",
      { type: "public_share", shareCode: "share-large" },
      largeSize,
    );

    await waitForStatus(
      () => download.tasks.find((task) => task.id === id)?.status,
      "completed",
    );

    expect(mocks.crypto.downloadBlob).not.toHaveBeenCalled();
    expect(mocks.fileApi.getPublicShareDownloadMetadata).toHaveBeenCalledWith(
      "share-large",
      "hash-large-share",
      "download-session-123456",
    );
  });

  it("dispatch 应拒绝无界策略并允许无 picker 的小文件 fallback", async () => {
    mocks.fileSize.isStreamingSupported.mockReturnValue(false);
    const download = await loadDownloadStore();

    const oversizedShareId = await download.startDownload(
      "hash-share-too-large",
      "share-too-large.bin",
      { type: "public_share", shareCode: "share-too-large" },
      64 * 1024 * 1024 + 1,
      "inmemory",
    );
    const backendProxyId = await download.startDownload(
      "hash-owned-proxy",
      "owned-proxy.bin",
      { type: "owned" },
      1024,
      "backend_proxy",
    );
    const streamingFallbackId = await download.startDownload(
      "hash-streaming-fallback",
      "streaming-fallback.bin",
      { type: "owned" },
      1024,
      "streaming",
    );
    const oversizedStreamingId = await download.startDownload(
      "hash-streaming-too-large",
      "streaming-too-large.bin",
      { type: "owned" },
      64 * 1024 * 1024 + 1,
      "streaming",
    );
    const oversizedMemoryId = await download.startDownload(
      "hash-memory-too-large",
      "memory-too-large.bin",
      { type: "owned" },
      64 * 1024 * 1024 + 1,
      "inmemory",
    );

    await waitForStatus(
      () =>
        download.tasks.find((task) => task.id === streamingFallbackId)?.status,
      "completed",
    );

    expect(
      download.tasks.find((task) => task.id === oversizedShareId)?.error,
    ).toContain("Chrome 或 Edge");
    expect(
      download.tasks.find((task) => task.id === backendProxyId)?.error,
    ).toContain("Chrome 或 Edge");
    expect(
      download.tasks.find((task) => task.id === oversizedStreamingId)?.status,
    ).toBe("failed");
    expect(
      download.tasks.find((task) => task.id === oversizedMemoryId)?.status,
    ).toBe("failed");
    expect(
      mocks.boundedDownloader.executeBoundedDownload,
    ).toHaveBeenCalledOnce();
  });

  it("streaming 缺少文件保存 API 时应明确失败", async () => {
    Object.defineProperty(window, "showSaveFilePicker", {
      value: undefined,
      configurable: true,
    });

    const download = await loadDownloadStore();
    const id = await download.startDownload(
      "hash-no-picker",
      "no-picker.bin",
      { type: "owned" },
      1024,
      "streaming",
    );

    await waitForStatus(
      () => download.tasks.find((task) => task.id === id)?.status,
      "failed",
    );

    expect(download.tasks.find((task) => task.id === id)?.error).toBe(
      "Streaming download not supported in this browser",
    );
    expect(mocks.fileApi.getDownloadMetadata).not.toHaveBeenCalled();
  });

  it("streaming 在文件选择器打开期间取消后不得继续请求 metadata", async () => {
    const picker = createDeferred<ReturnType<typeof createWritableHandle>>();
    Object.defineProperty(window, "showSaveFilePicker", {
      value: vi.fn(() => picker.promise),
      configurable: true,
    });

    const download = await loadDownloadStore();
    const id = await download.startDownload(
      "hash-picker-cancel",
      "picker-cancel.bin",
      { type: "owned" },
      1024,
      "streaming",
    );

    await download.cancelDownload(id);
    picker.resolve(createWritableHandle());
    await waitForStatus(
      () => download.tasks.find((task) => task.id === id)?.status,
      "cancelled",
    );
    await new Promise((resolve) => setTimeout(resolve, 0));

    expect(mocks.fileApi.getDownloadMetadata).not.toHaveBeenCalled();
    expect(
      mocks.boundedDownloader.executeBoundedDownload,
    ).not.toHaveBeenCalled();
  });

  it("legacy streaming 应通过文件系统 sink 完成并记录进度", async () => {
    mocks.fileApi.getDownloadMetadata.mockRejectedValue(
      legacyManifestRecoveryError(),
    );

    const download = await loadDownloadStore();
    const id = await download.startDownload(
      "hash-legacy-stream",
      "legacy-stream.bin",
      { type: "owned" },
      1024,
      "streaming",
    );

    await waitForStatus(
      () => download.tasks.find((task) => task.id === id)?.status,
      "failed",
    );

    expect(mocks.fileApi.getDownloadAddress).not.toHaveBeenCalled();
    await download.confirmLegacyDownload(id);
    await waitForStatus(
      () => download.tasks.find((task) => task.id === id)?.status,
      "completed",
    );

    expect(
      mocks.boundedDownloader.executeLegacyFallbackDownload,
    ).toHaveBeenCalledWith(
      expect.objectContaining({
        urls: ["legacy-u1"],
        fileSize: 1024,
        totalChunks: 1,
        encrypted: true,
      }),
    );
    expect(download.tasks.find((task) => task.id === id)).toEqual(
      expect.objectContaining({
        status: "completed",
        progress: 100,
        downloadedChunks: 1,
        downloadMetrics: expect.objectContaining({
          partsCompleted: 1,
          bytesWritten: 1024,
        }),
      }),
    );
    expect(mocks.crypto.downloadBlob).not.toHaveBeenCalled();
  });

  it("legacy streaming 在下载器返回前取消后不得覆盖 cancelled", async () => {
    mocks.fileApi.getDownloadMetadata.mockRejectedValue(
      legacyManifestRecoveryError(),
    );
    const deferred = createDeferred<{
      currentBufferedBytes: number;
      peakBufferedBytes: number;
      framesAuthenticated: number;
      partsCompleted: number;
      bytesWritten: number;
    }>();
    mocks.boundedDownloader.executeLegacyFallbackDownload.mockImplementationOnce(
      async () => deferred.promise,
    );

    const download = await loadDownloadStore();
    const id = await download.startDownload(
      "hash-legacy-stream-cancel",
      "legacy-stream-cancel.bin",
      { type: "owned" },
      1024,
      "streaming",
    );

    await waitForStatus(
      () => download.tasks.find((task) => task.id === id)?.status,
      "failed",
    );
    await download.confirmLegacyDownload(id);
    await waitForStatus(
      () => download.tasks.find((task) => task.id === id)?.status,
      "streaming",
    );
    await download.cancelDownload(id);
    deferred.resolve({
      currentBufferedBytes: 0,
      peakBufferedBytes: 1,
      framesAuthenticated: 0,
      partsCompleted: 1,
      bytesWritten: 1024,
    });
    await new Promise((resolve) => setTimeout(resolve, 0));
    await new Promise((resolve) => setTimeout(resolve, 0));

    expect(download.tasks.find((task) => task.id === id)?.status).toBe(
      "cancelled",
    );
  });

  it("legacy 内存下载在下载器返回前取消后不得提交 Blob", async () => {
    mocks.fileApi.getDownloadMetadata.mockRejectedValue(
      legacyManifestRecoveryError(),
    );
    const deferred = createDeferred<{
      currentBufferedBytes: number;
      peakBufferedBytes: number;
      framesAuthenticated: number;
      partsCompleted: number;
      bytesWritten: number;
    }>();
    mocks.boundedDownloader.executeLegacyFallbackDownload.mockImplementationOnce(
      async () => deferred.promise,
    );

    const download = await loadDownloadStore();
    const id = await download.startDownload(
      "hash-legacy-memory-cancel",
      "legacy-memory-cancel.bin",
      { type: "owned" },
      1024,
      "inmemory",
    );

    await waitForStatus(
      () => download.tasks.find((task) => task.id === id)?.status,
      "failed",
    );
    await download.confirmLegacyDownload(id);
    await waitForStatus(
      () => download.tasks.find((task) => task.id === id)?.status,
      "downloading",
    );
    await download.cancelDownload(id);
    deferred.resolve({
      currentBufferedBytes: 0,
      peakBufferedBytes: 1,
      framesAuthenticated: 0,
      partsCompleted: 1,
      bytesWritten: 1024,
    });
    await new Promise((resolve) => setTimeout(resolve, 0));
    await new Promise((resolve) => setTimeout(resolve, 0));

    expect(download.tasks.find((task) => task.id === id)?.status).toBe(
      "cancelled",
    );
    expect(mocks.crypto.downloadBlob).not.toHaveBeenCalled();
  });

  it("streaming 选择文件阶段 AbortError 应标记 cancelled", async () => {
    Object.defineProperty(window, "showSaveFilePicker", {
      value: vi
        .fn()
        .mockRejectedValue(
          Object.assign(new Error("abort"), { name: "AbortError" }),
        ),
      configurable: true,
    });

    const download = await loadDownloadStore();
    const id = await download.startDownload(
      "hash-abort",
      "abort.bin",
      { type: "owned" },
      undefined,
      "streaming",
    );

    await waitForStatus(
      () => download.tasks.find((task) => task.id === id)?.status,
      "cancelled",
    );
  });

  it("streaming 执行返回普通失败时应进入 failed", async () => {
    mocks.boundedDownloader.executeBoundedDownload.mockRejectedValue(
      new Error("decrypt failed"),
    );

    const download = await loadDownloadStore();
    const id = await download.startDownload(
      "hash-failed",
      "failed.bin",
      { type: "owned" },
      undefined,
      "streaming",
    );

    await waitForStatus(
      () => download.tasks.find((task) => task.id === id)?.status,
      "failed",
    );
  });

  it("未加密 streaming 下载拿到无效 file handle 时应进入 failed", async () => {
    mocks.fileApi.getDownloadMetadata.mockResolvedValueOnce({
      ...createDownloadMetadata("hash-plain-stream", "u-plain-stream"),
      initialKey: null,
      keyGrant: undefined,
      encryptionAlgorithm: "NONE",
      contentType: "application/octet-stream",
    });
    Object.defineProperty(window, "showSaveFilePicker", {
      value: vi.fn().mockResolvedValue({ handle: "h" }),
      configurable: true,
    });

    const download = await loadDownloadStore();
    const id = await download.startDownload(
      "hash-plain-stream",
      "plain-stream.bin",
      { type: "owned" },
      undefined,
      "streaming",
    );

    await waitForStatus(
      () => download.tasks.find((task) => task.id === id)?.status,
      "failed",
    );
    expect(download.tasks.find((task) => task.id === id)?.error).toBe(
      "下载文件句柄无效",
    );
  });

  it("下载中 cancel 后应命中取消分支，resume/retry 非法状态应提前返回", async () => {
    const deferred = createDeferred<{
      currentBufferedBytes: number;
      peakBufferedBytes: number;
      framesAuthenticated: number;
      partsCompleted: number;
      bytesWritten: number;
    }>();
    mocks.boundedDownloader.executeBoundedDownload.mockImplementationOnce(
      async () => deferred.promise,
    );

    const download = await loadDownloadStore();
    const id = await download.startDownload(
      "hash-cancel2",
      "c.bin",
      { type: "owned" },
      1024,
      "inmemory",
    );

    await waitForStatus(
      () => download.tasks.find((task) => task.id === id)?.status,
      "downloading",
    );

    await download.cancelDownload(id);
    expect(download.tasks.find((task) => task.id === id)?.status).toBe(
      "cancelled",
    );

    deferred.resolve({
      currentBufferedBytes: 0,
      peakBufferedBytes: 1,
      framesAuthenticated: 0,
      partsCompleted: 1,
      bytesWritten: 1024,
    });

    await download.resumeDownload("not-exist");
    await download.retryDownload("not-exist");

    expect(mocks.downloadStorage.clearTaskData).toHaveBeenCalledWith(id);
  });

  it("removeTask 在活动任务上应触发 abort 与清理", async () => {
    const deferred = createDeferred<{
      currentBufferedBytes: number;
      peakBufferedBytes: number;
      framesAuthenticated: number;
      partsCompleted: number;
      bytesWritten: number;
    }>();
    mocks.boundedDownloader.executeBoundedDownload.mockImplementationOnce(
      async () => deferred.promise,
    );

    const download = await loadDownloadStore();
    const id = await download.startDownload(
      "hash-remove",
      "r.bin",
      { type: "owned" },
      1024,
      "inmemory",
    );

    await waitForStatus(
      () => download.tasks.find((task) => task.id === id)?.status,
      "downloading",
    );

    await download.removeTask(id);
    expect(download.tasks.some((task) => task.id === id)).toBe(false);

    deferred.resolve({
      currentBufferedBytes: 0,
      peakBufferedBytes: 1,
      framesAuthenticated: 0,
      partsCompleted: 1,
      bytesWritten: 1024,
    });
  });

  it("restoreTasks 出错时应记录日志并完成初始化", async () => {
    const errorSpy = vi.spyOn(console, "error").mockImplementation(() => {});
    mocks.downloadStorage.cleanupExpiredData.mockRejectedValue(
      new Error("db failed"),
    );

    const download = await loadDownloadStore();
    await download.restoreTasks();

    expect(download.initialized).toBe(true);
    expect(errorSpy).toHaveBeenCalled();
    errorSpy.mockRestore();
  });

  it("导出 getter 应可访问", async () => {
    const download = await loadDownloadStore();

    expect(Array.isArray(download.pendingTasks)).toBe(true);
    expect(Array.isArray(download.activeTasks)).toBe(true);
    expect(Array.isArray(download.streamingTasks)).toBe(true);
    expect(Array.isArray(download.pausedTasks)).toBe(true);
    expect(Array.isArray(download.completedTasks)).toBe(true);
    expect(Array.isArray(download.failedTasks)).toBe(true);
    expect(typeof download.isDownloading).toBe("boolean");
  });

  it("streaming 在 key grant 消费失败时应中止已打开的可写文件流", async () => {
    const writable = {
      write: vi.fn(async () => {}),
      seek: vi.fn(async () => {}),
      close: vi.fn(async () => {}),
      abort: vi.fn(async () => {}),
    };
    const fileHandle = {
      createWritable: vi.fn(async () => writable),
    };
    Object.defineProperty(window, "showSaveFilePicker", {
      value: vi.fn().mockResolvedValue(fileHandle),
      configurable: true,
    });
    mocks.fileApi.consumeDownloadKeyGrant.mockRejectedValueOnce(
      new Error("key grant expired"),
    );

    const download = await loadDownloadStore();
    const id = await download.startDownload(
      "hash-grant-fail",
      "grant-fail.bin",
      { type: "owned" },
      1024,
      "streaming",
    );

    await waitForStatus(
      () => download.tasks.find((task) => task.id === id)?.status,
      "failed",
    );

    expect(fileHandle.createWritable).toHaveBeenCalledTimes(1);
    expect(writable.abort).toHaveBeenCalledTimes(1);
    expect(writable.close).not.toHaveBeenCalled();
    expect(download.tasks.find((task) => task.id === id)?.error).toBe(
      "key grant expired",
    );
  });
});

it("restoreTasks 在 totalChunks=0 时进度应回退为 0", async () => {
  mocks.downloadStorage.getPendingTasks.mockResolvedValue([
    {
      id: "restored-zero",
      fileHash: "hz",
      fileName: "z.bin",
      fileSize: 0,
      contentType: "application/octet-stream",
      totalChunks: 0,
      source: { type: "owned" },
      authContextHash: AUTH_CONTEXT_HASH,
      createdAt: Date.now(),
    },
  ]);
  mocks.downloadStorage.getChunks.mockResolvedValue(new Map());

  const download = await loadDownloadStore();
  await download.restoreTasks();

  expect(
    download.tasks.find((task) => task.id === "restored-zero")?.progress,
  ).toBe(0);
});
