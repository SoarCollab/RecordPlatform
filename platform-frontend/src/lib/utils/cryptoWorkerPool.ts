import { sha256 as nobleSha256 } from "@noble/hashes/sha2.js";
import type {
  CryptoWorkerRequest,
  CryptoWorkerResponse,
} from "$lib/workers/crypto.worker";
import { bytesToHex } from "./downloadIntegrity";

export interface FramedDecryptWorkerParams {
  fileDek: CryptoKey;
  fileNonce: Uint8Array;
  chunkIndex: number;
  chunkCount: number;
  frameIndex: number;
  frameCount: number;
  plainLength: number;
  chunkPlainSize: number;
  ciphertext: Uint8Array;
}

export interface CryptoWorkerPoolOptions {
  maxWorkers?: number;
  workerFactory?: () => Worker;
  disableWorkers?: boolean;
}

interface PendingJob {
  resolve: (response: Extract<CryptoWorkerResponse, { ok: true }>) => void;
  reject: (reason: Error) => void;
}

interface WorkerSlot {
  worker: Worker;
  inFlight: number;
  pending: Map<number, PendingJob>;
}

const MAX_DEFAULT_WORKERS = 4;

/**
 * Copies a Uint8Array slice into an owned ArrayBuffer safe for Transferable ownership transfer.
 */
function toOwnedArrayBuffer(bytes: Uint8Array): ArrayBuffer {
  const copy = new Uint8Array(bytes.byteLength);
  copy.set(bytes);
  return copy.buffer;
}

/**
 * Computes SHA-256 hex digest directly on the current thread (used as fallback when Web Workers are unavailable).
 */
async function sha256MainThread(buffer: ArrayBuffer): Promise<string> {
  if (globalThis.crypto?.subtle) {
    const digest = await globalThis.crypto.subtle.digest("SHA-256", buffer);
    return bytesToHex(new Uint8Array(digest));
  }
  return bytesToHex(nobleSha256(new Uint8Array(buffer)));
}

/**
 * Bounded Web Worker pool offloading SHA-256 chunk hashing and Framed AEAD v2 frame decryption
 * with Transferable ArrayBuffers and automatic main-thread fallback.
 */
export class CryptoWorkerPool {
  private readonly maxWorkers: number;
  private readonly workerFactory: () => Worker;
  private readonly disableWorkers: boolean;
  private readonly slots: WorkerSlot[] = [];
  private nextRequestId = 1;
  private workerInitFailed = false;

  constructor(options: CryptoWorkerPoolOptions = {}) {
    const hwConcurrency =
      typeof navigator !== "undefined" && navigator.hardwareConcurrency
        ? navigator.hardwareConcurrency
        : 2;
    this.maxWorkers = Math.max(
      1,
      Math.min(MAX_DEFAULT_WORKERS, options.maxWorkers ?? hwConcurrency),
    );
    this.disableWorkers = options.disableWorkers ?? false;
    this.workerFactory =
      options.workerFactory ??
      (() =>
        new Worker(new URL("../workers/crypto.worker.ts", import.meta.url), {
          type: "module",
        }));
  }

  /** Returns whether this pool can dispatch tasks to dedicated Web Workers. */
  isWorkerModeAvailable(): boolean {
    if (this.disableWorkers || this.workerInitFailed) {
      return false;
    }
    return typeof Worker !== "undefined";
  }

  /**
   * Computes lowercase SHA-256 hex digest for an ArrayBuffer using a worker when available.
   */
  async sha256Hex(buffer: ArrayBuffer): Promise<string> {
    if (!this.isWorkerModeAvailable()) {
      return sha256MainThread(buffer);
    }

    const owned = buffer.slice(0);
    const id = this.nextRequestId++;
    const response = await this.dispatch(
      { id, type: "sha256", buffer: owned },
      [owned],
    );
    if (typeof response.hex !== "string") {
      throw new Error("Crypto worker returned invalid SHA-256 payload");
    }
    return response.hex;
  }

  /**
   * Decrypts a single Framed AEAD v2 frame inside a dedicated Web Worker using Transferable buffers.
   * Returns null if worker execution is unavailable so callers can transparently fall back.
   */
  async decryptFramedFrame(
    params: FramedDecryptWorkerParams,
  ): Promise<Uint8Array | null> {
    if (!this.isWorkerModeAvailable()) {
      return null;
    }

    const fileNonceBuffer = toOwnedArrayBuffer(params.fileNonce);
    const ciphertextBuffer = toOwnedArrayBuffer(params.ciphertext);
    const id = this.nextRequestId++;
    const response = await this.dispatch(
      {
        id,
        type: "decryptFramedFrame",
        fileDek: params.fileDek,
        fileNonce: fileNonceBuffer,
        chunkIndex: params.chunkIndex,
        chunkCount: params.chunkCount,
        frameIndex: params.frameIndex,
        frameCount: params.frameCount,
        plainLength: params.plainLength,
        chunkPlainSize: params.chunkPlainSize,
        ciphertext: ciphertextBuffer,
      },
      [fileNonceBuffer, ciphertextBuffer],
    );

    if (!(response.plaintext instanceof ArrayBuffer)) {
      throw new Error("Crypto worker returned invalid plaintext payload");
    }
    return new Uint8Array(response.plaintext);
  }

  /** Terminates all active workers and rejects any in-flight tasks. */
  terminate(): void {
    for (const slot of this.slots) {
      for (const job of slot.pending.values()) {
        job.reject(new Error("CryptoWorkerPool terminated"));
      }
      slot.pending.clear();
      slot.worker.terminate();
    }
    this.slots.length = 0;
  }

  private pickSlot(): WorkerSlot | null {
    if (this.slots.length < this.maxWorkers) {
      const idleSlot = this.slots.find((slot) => slot.inFlight === 0);
      if (idleSlot) {
        return idleSlot;
      }
      const created = this.spawnSlot();
      if (created) {
        return created;
      }
    }

    if (this.slots.length === 0) {
      return null;
    }

    let chosen = this.slots[0];
    for (let i = 1; i < this.slots.length; i++) {
      if (this.slots[i].inFlight < chosen.inFlight) {
        chosen = this.slots[i];
      }
    }
    return chosen;
  }

  private spawnSlot(): WorkerSlot | null {
    try {
      const worker = this.workerFactory();
      const slot: WorkerSlot = {
        worker,
        inFlight: 0,
        pending: new Map(),
      };
      worker.onmessage = (event: MessageEvent<CryptoWorkerResponse>) => {
        const payload = event.data;
        const job = slot.pending.get(payload.id);
        if (!job) return;
        slot.pending.delete(payload.id);
        slot.inFlight = Math.max(0, slot.inFlight - 1);
        if (payload.ok) {
          job.resolve(payload);
        } else {
          job.reject(new Error(payload.error || "Crypto worker failure"));
        }
      };
      worker.onerror = (event: ErrorEvent) => {
        const err = new Error(event.message || "Crypto worker crashed");
        for (const job of slot.pending.values()) {
          job.reject(err);
        }
        slot.pending.clear();
        slot.inFlight = 0;
      };
      this.slots.push(slot);
      return slot;
    } catch {
      this.workerInitFailed = true;
      return null;
    }
  }

  private dispatch(
    request: CryptoWorkerRequest,
    transfer: Transferable[],
  ): Promise<Extract<CryptoWorkerResponse, { ok: true }>> {
    const slot = this.pickSlot();
    if (!slot) {
      return Promise.reject(new Error("Crypto worker pool unavailable"));
    }

    return new Promise((resolve, reject) => {
      slot.inFlight += 1;
      slot.pending.set(request.id, { resolve, reject });
      try {
        slot.worker.postMessage(request, transfer);
      } catch (error) {
        slot.pending.delete(request.id);
        slot.inFlight = Math.max(0, slot.inFlight - 1);
        reject(error instanceof Error ? error : new Error(String(error)));
      }
    });
  }
}

let sharedPool: CryptoWorkerPool | null = null;

/** Returns the lazily instantiated shared CryptoWorkerPool singleton. */
export function getCryptoWorkerPool(): CryptoWorkerPool {
  if (!sharedPool) {
    sharedPool = new CryptoWorkerPool();
  }
  return sharedPool;
}

/** Replaces or resets the shared CryptoWorkerPool (for tests and cleanup). */
export function resetCryptoWorkerPool(): void {
  if (sharedPool) {
    sharedPool.terminate();
    sharedPool = null;
  }
}
