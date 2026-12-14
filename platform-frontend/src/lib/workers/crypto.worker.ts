/**
 * Dedicated Web Worker offloading SHA-256 chunk hashing and Framed AEAD v2 decryption
 * off the main UI thread using Transferable ArrayBuffers.
 */
import { sha256 as nobleSha256 } from "@noble/hashes/sha2.js";

const FRAMED_AEAD_FORMAT_VERSION = 2;
const ALGORITHM_ID_AES_256_GCM = 1;
const FRAMED_AEAD_TAG_BYTES = 16;
const KEY_INFO_PREFIX = new TextEncoder().encode(
  "cn.flying.framed-aead.v2/key",
);
const NONCE_INFO_PREFIX = new TextEncoder().encode(
  "cn.flying.framed-aead.v2/nonce",
);
const AAD_PREFIX = new TextEncoder().encode("cn.flying.framed-aead.aad.v2");

export type CryptoWorkerRequest =
  | {
      id: number;
      type: "sha256";
      buffer: ArrayBuffer;
    }
  | {
      id: number;
      type: "decryptFramedFrame";
      fileDek: CryptoKey;
      fileNonce: ArrayBuffer;
      chunkIndex: number;
      chunkCount: number;
      frameIndex: number;
      frameCount: number;
      plainLength: number;
      chunkPlainSize: number;
      ciphertext: ArrayBuffer;
    };

export type CryptoWorkerResponse =
  | {
      id: number;
      ok: true;
      hex?: string;
      plaintext?: ArrayBuffer;
    }
  | {
      id: number;
      ok: false;
      error: string;
    };

function bytesToHex(bytes: Uint8Array): string {
  let out = "";
  for (let i = 0; i < bytes.byteLength; i++) {
    out += bytes[i].toString(16).padStart(2, "0");
  }
  return out;
}

function writeUint32(bytes: Uint8Array, offset: number, value: number): void {
  new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength).setUint32(
    offset,
    value,
    false,
  );
}

function buildFrameInfo(
  prefix: Uint8Array,
  chunkIndex: number,
  frameIndex: number,
): Uint8Array {
  const info = new Uint8Array(prefix.byteLength + 8);
  info.set(prefix, 0);
  writeUint32(info, prefix.byteLength, chunkIndex);
  writeUint32(info, prefix.byteLength + 4, frameIndex);
  return info;
}

function buildFramedAad(params: {
  fileNonce: Uint8Array;
  chunkIndex: number;
  chunkCount: number;
  frameIndex: number;
  frameCount: number;
  plainLength: number;
  chunkPlainSize: number;
}): Uint8Array {
  const aad = new Uint8Array(AAD_PREFIX.byteLength + 2 + 16 + 24);
  let offset = 0;
  aad.set(AAD_PREFIX, offset);
  offset += AAD_PREFIX.byteLength;
  aad[offset++] = FRAMED_AEAD_FORMAT_VERSION;
  aad[offset++] = ALGORITHM_ID_AES_256_GCM;
  aad.set(params.fileNonce, offset);
  offset += 16;
  writeUint32(aad, offset, params.chunkIndex);
  writeUint32(aad, offset + 4, params.chunkCount);
  writeUint32(aad, offset + 8, params.frameIndex);
  writeUint32(aad, offset + 12, params.frameCount);
  writeUint32(aad, offset + 16, params.plainLength);
  writeUint32(aad, offset + 20, params.chunkPlainSize);
  return aad;
}

async function computeSha256Hex(buffer: ArrayBuffer): Promise<string> {
  if (globalThis.crypto?.subtle) {
    const digest = await globalThis.crypto.subtle.digest("SHA-256", buffer);
    return bytesToHex(new Uint8Array(digest));
  }
  return bytesToHex(nobleSha256(new Uint8Array(buffer)));
}

async function decryptFrameInWorker(
  request: Extract<CryptoWorkerRequest, { type: "decryptFramedFrame" }>,
): Promise<ArrayBuffer> {
  const fileNonce = new Uint8Array(request.fileNonce);
  const keyInfo = buildFrameInfo(
    KEY_INFO_PREFIX,
    request.chunkIndex,
    request.frameIndex,
  );
  const nonceInfo = buildFrameInfo(
    NONCE_INFO_PREFIX,
    request.chunkIndex,
    request.frameIndex,
  );
  let nonceBytes: Uint8Array | null = null;
  try {
    const key = await globalThis.crypto.subtle.deriveKey(
      {
        name: "HKDF",
        hash: "SHA-256",
        salt: fileNonce as unknown as BufferSource,
        info: keyInfo as unknown as BufferSource,
      },
      request.fileDek,
      { name: "AES-GCM", length: 256 },
      false,
      ["decrypt"],
    );
    const nonceBits = await globalThis.crypto.subtle.deriveBits(
      {
        name: "HKDF",
        hash: "SHA-256",
        salt: fileNonce as unknown as BufferSource,
        info: nonceInfo as unknown as BufferSource,
      },
      request.fileDek,
      96,
    );
    nonceBytes = new Uint8Array(nonceBits);
    const aad = buildFramedAad({
      fileNonce,
      chunkIndex: request.chunkIndex,
      chunkCount: request.chunkCount,
      frameIndex: request.frameIndex,
      frameCount: request.frameCount,
      plainLength: request.plainLength,
      chunkPlainSize: request.chunkPlainSize,
    });
    return await globalThis.crypto.subtle.decrypt(
      {
        name: "AES-GCM",
        iv: nonceBytes as unknown as BufferSource,
        additionalData: aad as unknown as BufferSource,
        tagLength: FRAMED_AEAD_TAG_BYTES * 8,
      },
      key,
      request.ciphertext,
    );
  } finally {
    keyInfo.fill(0);
    nonceInfo.fill(0);
    nonceBytes?.fill(0);
  }
}

const workerScope = self as unknown as {
  onmessage: ((event: MessageEvent<CryptoWorkerRequest>) => void) | null;
  postMessage: (
    message: CryptoWorkerResponse,
    transfer?: Transferable[],
  ) => void;
};

workerScope.onmessage = async (event: MessageEvent<CryptoWorkerRequest>) => {
  const message = event.data;
  try {
    if (message.type === "sha256") {
      const hex = await computeSha256Hex(message.buffer);
      workerScope.postMessage({ id: message.id, ok: true, hex });
      return;
    }

    if (message.type === "decryptFramedFrame") {
      const plaintext = await decryptFrameInWorker(message);
      workerScope.postMessage({ id: message.id, ok: true, plaintext }, [
        plaintext,
      ]);
      return;
    }

    workerScope.postMessage({
      id: (message as { id: number }).id,
      ok: false,
      error: "Unsupported crypto worker operation",
    });
  } catch (error) {
    workerScope.postMessage({
      id: message.id,
      ok: false,
      error: error instanceof Error ? error.message : String(error),
    });
  }
};
