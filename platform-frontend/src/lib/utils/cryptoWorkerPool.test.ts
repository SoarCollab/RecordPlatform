import { describe, it, expect, vi, afterEach } from "vitest";
import {
  CryptoWorkerPool,
  getCryptoWorkerPool,
  resetCryptoWorkerPool,
} from "./cryptoWorkerPool";
import type {
  CryptoWorkerRequest,
  CryptoWorkerResponse,
} from "$lib/workers/crypto.worker";

class FakeCryptoWorker {
  onmessage: ((event: MessageEvent<CryptoWorkerResponse>) => void) | null =
    null;
  onerror: ((event: ErrorEvent) => void) | null = null;
  terminated = false;
  readonly transfers: Transferable[][] = [];

  constructor(
    private readonly handler: (
      msg: CryptoWorkerRequest,
    ) => CryptoWorkerResponse,
  ) {}

  postMessage(message: CryptoWorkerRequest, transfer: Transferable[] = []) {
    this.transfers.push(transfer);
    queueMicrotask(() => {
      const response = this.handler(message);
      this.onmessage?.({
        data: response,
      } as MessageEvent<CryptoWorkerResponse>);
    });
  }

  terminate() {
    this.terminated = true;
  }
}

describe("CryptoWorkerPool", () => {
  afterEach(() => {
    resetCryptoWorkerPool();
    vi.unstubAllGlobals();
  });

  it("computes SHA-256 via main-thread fallback when Web Workers are disabled", async () => {
    const pool = new CryptoWorkerPool({ disableWorkers: true });
    expect(pool.isWorkerModeAvailable()).toBe(false);

    const payload = new TextEncoder().encode("record-platform-e4").buffer;
    const hex = await pool.sha256Hex(payload);
    expect(hex).toMatch(/^[0-9a-f]{64}$/);
    expect(await pool.decryptFramedFrame({} as never)).toBeNull();
  });

  it("dispatches SHA-256 and Framed AEAD decryption across bounded workers with Transferable buffers", async () => {
    vi.stubGlobal("Worker", FakeCryptoWorker);
    const workers: FakeCryptoWorker[] = [];
    const pool = new CryptoWorkerPool({
      maxWorkers: 2,
      workerFactory: () => {
        const w = new FakeCryptoWorker((req) => {
          if (req.type === "sha256") {
            return {
              id: req.id,
              ok: true,
              hex: `deadbeef-${req.buffer.byteLength}`,
            };
          }
          const out = new Uint8Array([1, 2, 3, 4]).buffer;
          return { id: req.id, ok: true, plaintext: out };
        });
        workers.push(w);
        return w as unknown as Worker;
      },
    });

    expect(pool.isWorkerModeAvailable()).toBe(true);

    const [h1, h2] = await Promise.all([
      pool.sha256Hex(new Uint8Array([10, 20, 30]).buffer),
      pool.sha256Hex(new Uint8Array([1, 2, 3, 4, 5]).buffer),
    ]);

    expect(h1).toBe("deadbeef-3");
    expect(h2).toBe("deadbeef-5");
    expect(workers.length).toBe(2);
    expect(workers[0].transfers[0]).toHaveLength(1);
    expect(workers[0].transfers[0][0]).toBeInstanceOf(ArrayBuffer);

    const plaintext = await pool.decryptFramedFrame({
      fileDek: {} as CryptoKey,
      fileNonce: new Uint8Array(16),
      chunkIndex: 0,
      chunkCount: 1,
      frameIndex: 0,
      frameCount: 1,
      plainLength: 4,
      chunkPlainSize: 4,
      ciphertext: new Uint8Array(20),
    });

    expect(Array.from(plaintext ?? [])).toEqual([1, 2, 3, 4]);

    pool.terminate();
    expect(workers.every((w) => w.terminated)).toBe(true);
  });

  it("propagates worker errors and supports shared singleton lifecycle", async () => {
    vi.stubGlobal("Worker", FakeCryptoWorker);
    const pool = new CryptoWorkerPool({
      maxWorkers: 1,
      workerFactory: () =>
        new FakeCryptoWorker((req) => ({
          id: req.id,
          ok: false,
          error: "GCM auth failed",
        })) as unknown as Worker,
    });

    await expect(pool.sha256Hex(new Uint8Array([1]).buffer)).rejects.toThrow(
      "GCM auth failed",
    );

    const singleton = getCryptoWorkerPool();
    expect(singleton).toBe(getCryptoWorkerPool());
    resetCryptoWorkerPool();
  });

  it("handles worker onerror, postMessage throw, invalid payloads, slot reuse, and init fallback", async () => {
    vi.stubGlobal("Worker", FakeCryptoWorker);

    // 1. Worker factory failure falls back cleanly
    const brokenFactoryPool = new CryptoWorkerPool({
      maxWorkers: 1,
      workerFactory: () => {
        throw new Error("CSP blocked worker");
      },
    });
    await expect(
      brokenFactoryPool.sha256Hex(new Uint8Array([1, 2]).buffer),
    ).rejects.toThrow("Crypto worker pool unavailable");
    expect(brokenFactoryPool.isWorkerModeAvailable()).toBe(false);
    // Subsequent call automatically runs on main-thread fallback
    const fallbackHex = await brokenFactoryPool.sha256Hex(
      new Uint8Array([1, 2]).buffer,
    );
    expect(fallbackHex).toMatch(/^[0-9a-f]{64}$/);

    // 2. Worker emits invalid payload shapes
    const badPayloadPool = new CryptoWorkerPool({
      maxWorkers: 1,
      workerFactory: () =>
        new FakeCryptoWorker((req) => ({
          id: req.id,
          ok: true,
        })) as unknown as Worker,
    });
    await expect(
      badPayloadPool.sha256Hex(new Uint8Array([1]).buffer),
    ).rejects.toThrow("invalid SHA-256 payload");
    await expect(
      badPayloadPool.decryptFramedFrame({
        fileDek: {} as CryptoKey,
        fileNonce: new Uint8Array(16),
        chunkIndex: 0,
        chunkCount: 1,
        frameIndex: 0,
        frameCount: 1,
        plainLength: 1,
        chunkPlainSize: 1,
        ciphertext: new Uint8Array(17),
      }),
    ).rejects.toThrow("invalid plaintext payload");
    badPayloadPool.terminate();

    // 3. Worker onerror rejects in-flight jobs & postMessage throw rejects cleanly
    let activeWorker: FakeCryptoWorker | null = null;
    const crashingPool = new CryptoWorkerPool({
      maxWorkers: 1,
      workerFactory: () => {
        const w = new FakeCryptoWorker((req) => ({ id: req.id, ok: true }));
        w.postMessage = (msg) => {
          if (msg.id === 1) {
            queueMicrotask(() => {
              w.onerror?.({ message: "worker crash" } as ErrorEvent);
            });
          } else {
            throw new Error("detached buffer");
          }
        };
        activeWorker = w;
        return w as unknown as Worker;
      },
    });
    await expect(
      crashingPool.sha256Hex(new Uint8Array([9]).buffer),
    ).rejects.toThrow("worker crash");
    await expect(
      crashingPool.sha256Hex(new Uint8Array([9]).buffer),
    ).rejects.toThrow("detached buffer");
    expect(activeWorker).not.toBeNull();
    crashingPool.terminate();

    // 4. Least-loaded slot selection across capped pool
    const multiPool = new CryptoWorkerPool({
      maxWorkers: 2,
      workerFactory: () =>
        new FakeCryptoWorker((req) => ({
          id: req.id,
          ok: true,
          hex: `ok-${req.id}`,
        })) as unknown as Worker,
    });
    const results = await Promise.all([
      multiPool.sha256Hex(new Uint8Array([1]).buffer),
      multiPool.sha256Hex(new Uint8Array([2]).buffer),
      multiPool.sha256Hex(new Uint8Array([3]).buffer),
    ]);
    expect(results).toEqual(["ok-1", "ok-2", "ok-3"]);
    multiPool.terminate();
  });
});
