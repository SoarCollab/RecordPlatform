/**
 * Legacy v1 ring-key-chain and manifest-less fallback download paths.
 */
import type { FileDownloadMetadataVO, FileDownloadPartVO } from "$api/types";
import { decryptChunk } from "../crypto";
import { assertSha256, createSha256 } from "../downloadIntegrity";
import {
  DownloadMetricsTracker,
  type DownloadStreamMetrics,
} from "../downloadMetrics";
import type { DownloadSink } from "../downloadSink";
import {
  assertContentLength,
  requireResponseReader,
} from "../downloadStreamReader";
import { fetchDownloadUrl } from "./partTransport";
import {
  LEGACY_MAX_CIPHER_PART_BYTES,
  MAX_NETWORK_CHUNK_BYTES,
  MAX_PARTS_PER_FILE,
  throwIfDownloadCancelled,
  type LegacyFallbackDownloadOptions,
} from "./types";

async function readLegacyCipherResponse(params: {
  response: Response;
  signal?: AbortSignal;
  metrics: DownloadMetricsTracker;
}): Promise<Uint8Array> {
  const rawLength = params.response.headers.get("content-length");
  const declaredLength = rawLength == null ? null : Number(rawLength);
  if (
    declaredLength != null &&
    (!Number.isSafeInteger(declaredLength) ||
      declaredLength < 0 ||
      declaredLength > LEGACY_MAX_CIPHER_PART_BYTES)
  ) {
    throw new Error("历史加密分片超过兼容读取上限");
  }

  const reader = requireResponseReader(params.response);
  const chunks: Uint8Array[] = [];
  let totalBytes = 0;
  let result: Uint8Array | null = null;
  try {
    while (true) {
      if (params.signal?.aborted) throw new Error("Download cancelled");
      const { done, value } = await reader.read();
      if (done) break;
      if (!value || value.byteLength === 0) continue;
      if (value.byteLength > MAX_NETWORK_CHUNK_BYTES) {
        throw new Error("网络读取块超过有界下载上限");
      }
      totalBytes += value.byteLength;
      if (totalBytes > LEGACY_MAX_CIPHER_PART_BYTES) {
        throw new Error("历史加密分片超过兼容读取上限");
      }
      if (declaredLength != null && totalBytes > declaredLength) {
        throw new Error("历史加密分片超过响应声明大小");
      }
      params.metrics.acquire(value.byteLength);
      chunks.push(value);
    }
    if (declaredLength != null && totalBytes !== declaredLength) {
      throw new Error("历史加密分片长度与响应声明不一致");
    }
    result = new Uint8Array(totalBytes);
    params.metrics.acquire(result.byteLength);
    let offset = 0;
    for (const chunk of chunks) {
      result.set(chunk, offset);
      offset += chunk.byteLength;
      params.metrics.release(chunk.byteLength);
    }
    chunks.length = 0;
    return result;
  } catch (error) {
    if (result) {
      params.metrics.release(result.byteLength);
    }
    for (const chunk of chunks) {
      params.metrics.release(chunk.byteLength);
    }
    chunks.length = 0;
    try {
      await reader.cancel(error);
    } catch {
      // Ignore cancel errors when reader is already finalized.
    }
    throw error;
  }
}

async function streamLegacyPlainResponse(params: {
  response: Response;
  remainingBytes: number;
  sink: DownloadSink;
  metrics: DownloadMetricsTracker;
  signal?: AbortSignal;
}): Promise<number> {
  const rawLength = params.response.headers.get("content-length");
  const declaredLength = rawLength == null ? null : Number(rawLength);
  if (
    declaredLength != null &&
    (!Number.isSafeInteger(declaredLength) ||
      declaredLength < 0 ||
      declaredLength > params.remainingBytes)
  ) {
    throw new Error("历史明文分片超过文件声明大小");
  }
  const reader = requireResponseReader(params.response);
  let totalBytes = 0;
  try {
    while (true) {
      if (params.signal?.aborted) throw new Error("Download cancelled");
      const { done, value } = await reader.read();
      if (done) break;
      if (!value || value.byteLength === 0) continue;
      if (value.byteLength > MAX_NETWORK_CHUNK_BYTES) {
        throw new Error("网络读取块超过有界下载上限");
      }
      totalBytes += value.byteLength;
      if (totalBytes > params.remainingBytes) {
        throw new Error("历史明文分片超过文件声明大小");
      }
      params.metrics.acquire(value.byteLength);
      try {
        await params.sink.write(value);
        params.metrics.wrote(value.byteLength);
      } finally {
        params.metrics.release(value.byteLength);
      }
    }
    if (declaredLength != null && totalBytes !== declaredLength) {
      throw new Error("历史明文分片长度与响应声明不一致");
    }
    return totalBytes;
  } catch (error) {
    try {
      await reader.cancel(error);
    } catch {
      // Ignore cancel errors when reader is already finalized.
    }
    throw error;
  }
}

async function downloadLegacyCipherPart(params: {
  response: Response;
  part: FileDownloadPartVO;
  metrics: DownloadMetricsTracker;
  signal?: AbortSignal;
}): Promise<Uint8Array> {
  if (params.part.size > LEGACY_MAX_CIPHER_PART_BYTES) {
    throw new Error("历史加密分片超过兼容读取上限");
  }
  assertContentLength(params.response, params.part.size);
  const reader = requireResponseReader(params.response);
  const data = new Uint8Array(params.part.size);
  params.metrics.acquire(data.byteLength);
  const hash = createSha256();
  let offset = 0;
  try {
    while (true) {
      if (params.signal?.aborted) throw new Error("Download cancelled");
      const { done, value } = await reader.read();
      if (done) break;
      if (!value || value.byteLength === 0) continue;
      if (value.byteLength > MAX_NETWORK_CHUNK_BYTES) {
        throw new Error("网络读取块超过有界下载上限");
      }
      params.metrics.acquire(value.byteLength);
      try {
        const end = offset + value.byteLength;
        if (end > data.byteLength) {
          throw new Error("历史加密分片超过 manifest 声明大小");
        }
        data.set(value, offset);
        hash.update(value);
        offset = end;
      } finally {
        params.metrics.release(value.byteLength);
      }
    }
    if (offset !== data.byteLength) {
      throw new Error("历史加密分片长度与 manifest 不一致");
    }
    assertSha256(hash.digest(), params.part.cipherHash, "历史密文分片");
    return data;
  } catch (error) {
    params.metrics.release(data.byteLength);
    try {
      await reader.cancel(error);
    } catch {
      // Ignore cancel errors when reader is already finalized.
    }
    throw error;
  }
}

async function writeLegacyPlaintext(params: {
  plaintext: Uint8Array;
  embeddedHash: string | null;
  part: FileDownloadPartVO;
  position: number;
  expectedPlainSize: number;
  sink: DownloadSink;
  metrics: DownloadMetricsTracker;
}): Promise<void> {
  params.metrics.acquire(params.plaintext.byteLength);
  try {
    if (params.plaintext.byteLength !== params.expectedPlainSize) {
      throw new Error("历史加密分片明文长度不一致");
    }
    const hash = createSha256();
    hash.update(params.plaintext);
    const digest = hash.digest();
    assertSha256(digest, params.part.plainHash, "历史明文分片");
    if (params.embeddedHash) {
      assertSha256(digest, params.embeddedHash, "历史内嵌明文分片");
    }
    await params.sink.writeAt(params.position, params.plaintext);
    params.metrics.wrote(params.plaintext.byteLength);
    params.metrics.completedPart();
  } finally {
    params.metrics.release(params.plaintext.byteLength);
  }
}

function resolveLegacyPlainRange(
  metadata: FileDownloadMetadataVO,
  part: FileDownloadPartVO,
): { position: number; size: number } {
  const position = part.index * metadata.chunkSize;
  const inferredSize = Math.min(
    metadata.chunkSize,
    metadata.fileSize - position,
  );
  const size = part.plainSize ?? inferredSize;
  const end = position + size;
  if (
    !Number.isSafeInteger(position) ||
    position < 0 ||
    !Number.isSafeInteger(size) ||
    size <= 0 ||
    !Number.isSafeInteger(end) ||
    end > metadata.fileSize
  ) {
    throw new Error("历史加密分片明文范围无效");
  }
  return { position, size };
}

function validateLegacyPlainRanges(
  metadata: FileDownloadMetadataVO,
  parts: FileDownloadPartVO[],
): Array<{ position: number; size: number }> {
  if (
    !Number.isSafeInteger(metadata.chunkSize) ||
    metadata.chunkSize <= 0 ||
    !Number.isSafeInteger(metadata.fileSize) ||
    metadata.fileSize <= 0
  ) {
    throw new Error("历史加密文件范围合同无效");
  }

  const ranges: Array<{ position: number; size: number }> = [];
  let nextPosition = 0;
  for (const part of parts) {
    const range = resolveLegacyPlainRange(metadata, part);
    const expectedSize = Math.min(
      metadata.chunkSize,
      metadata.fileSize - range.position,
    );
    if (
      range.position !== nextPosition ||
      range.size !== expectedSize ||
      !Number.isSafeInteger(nextPosition + range.size)
    ) {
      throw new Error("历史加密分片明文范围不连续或尺寸不一致");
    }
    nextPosition += range.size;
    ranges.push(range);
  }

  if (nextPosition !== metadata.fileSize) {
    throw new Error("历史加密分片明文范围未覆盖完整文件");
  }
  return ranges;
}

/**
 * Downloads and decrypts a manifest-backed legacy v1 ring-key-chain file.
 */
export async function downloadLegacyFile(params: {
  metadata: FileDownloadMetadataVO;
  initialKey: string;
  parts: FileDownloadPartVO[];
  sink: DownloadSink;
  metrics: DownloadMetricsTracker;
  signal?: AbortSignal;
  fetchPart: (index: number) => Promise<Response>;
  onPartComplete?: (completed: number, total: number) => void;
}): Promise<void> {
  if (!params.sink.supportsRandomAccess && params.metadata.fileSize > 0) {
    throw new Error("历史加密下载需要支持随机写入的临时文件");
  }
  for (const part of params.parts) {
    if (part.size > LEGACY_MAX_CIPHER_PART_BYTES) {
      throw new Error("历史加密分片超过兼容读取上限");
    }
  }
  // Validate contiguous plaintext ranges before downloading to reject sparse or overlapping output early.
  const plainRanges = validateLegacyPlainRanges(params.metadata, params.parts);

  let completed = 0;
  const lastPart = params.parts.at(-1)!;
  const lastResponse = await params.fetchPart(lastPart.index);
  const lastCipher = await downloadLegacyCipherPart({
    response: lastResponse,
    part: lastPart,
    metrics: params.metrics,
    signal: params.signal,
  });
  let firstKey: string;
  try {
    const result = await decryptChunk(lastCipher, params.initialKey);
    const range = plainRanges.at(-1)!;
    await writeLegacyPlaintext({
      plaintext: result.plaintext,
      embeddedHash: result.hash,
      part: lastPart,
      position: range.position,
      expectedPlainSize: range.size,
      sink: params.sink,
      metrics: params.metrics,
    });
    if (params.parts.length > 1 && !result.nextKey) {
      throw new Error("历史最后分片缺少首分片密钥");
    }
    firstKey = result.nextKey ?? params.initialKey;
  } finally {
    params.metrics.release(lastCipher.byteLength);
  }
  completed++;
  params.onPartComplete?.(completed, params.parts.length);

  let currentKey = firstKey;
  for (let index = 0; index < params.parts.length - 1; index++) {
    const part = params.parts[index];
    const response = await params.fetchPart(part.index);
    const ciphertext = await downloadLegacyCipherPart({
      response,
      part,
      metrics: params.metrics,
      signal: params.signal,
    });
    try {
      const result = await decryptChunk(ciphertext, currentKey);
      const range = plainRanges[index];
      await writeLegacyPlaintext({
        plaintext: result.plaintext,
        embeddedHash: result.hash,
        part,
        position: range.position,
        expectedPlainSize: range.size,
        sink: params.sink,
        metrics: params.metrics,
      });
      if (index < params.parts.length - 2 && !result.nextKey) {
        throw new Error(`历史分片 ${index} 缺少下一分片密钥`);
      }
      currentKey = result.nextKey ?? currentKey;
    } finally {
      params.metrics.release(ciphertext.byteLength);
    }
    completed++;
    params.onPartComplete?.(completed, params.parts.length);
  }
}

async function writeLegacyPlaintextWithoutManifest(params: {
  plaintext: Uint8Array;
  embeddedHash: string | null;
  position: number;
  sink: DownloadSink;
  metrics: DownloadMetricsTracker;
}): Promise<void> {
  if (!Number.isSafeInteger(params.position) || params.position < 0) {
    throw new Error("历史加密分片写入偏移无效");
  }
  params.metrics.acquire(params.plaintext.byteLength);
  try {
    if (params.embeddedHash) {
      const digest = createSha256();
      digest.update(params.plaintext);
      assertSha256(digest.digest(), params.embeddedHash, "历史内嵌明文分片");
    }
    await params.sink.writeAt(params.position, params.plaintext);
    params.metrics.wrote(params.plaintext.byteLength);
  } finally {
    params.metrics.release(params.plaintext.byteLength);
  }
}

/**
 * Executes a bounded legacy download without manifest metadata using ordered URLs or v1 ring-key-chain.
 */
export async function executeLegacyFallbackDownload(
  options: LegacyFallbackDownloadOptions,
): Promise<DownloadStreamMetrics> {
  const metrics = options.metrics ?? new DownloadMetricsTracker();
  const fetchImpl = options.fetchImpl ?? fetch;

  try {
    if (
      !Number.isSafeInteger(options.fileSize) ||
      options.fileSize < 0 ||
      !Number.isSafeInteger(options.totalChunks) ||
      options.totalChunks < 0 ||
      options.totalChunks > MAX_PARTS_PER_FILE ||
      options.urls.length !== options.totalChunks
    ) {
      throw new Error("历史下载参数中的文件大小或分片数量无效");
    }
    if (options.totalChunks === 0 && options.fileSize !== 0) {
      throw new Error("历史下载缺少分片 URL");
    }
    if (options.totalChunks === 0) {
      throwIfDownloadCancelled(options.signal);
      await options.sink.close();
      return metrics.snapshot();
    }
    if (!options.encrypted) {
      let written = 0;
      for (let index = 0; index < options.urls.length; index++) {
        const response = await fetchDownloadUrl(
          options.urls[index],
          index,
          options.signal,
          fetchImpl,
        );
        const partBytes = await streamLegacyPlainResponse({
          response,
          remainingBytes: options.fileSize - written,
          sink: options.sink,
          metrics,
          signal: options.signal,
        });
        if (partBytes === 0 && options.fileSize > 0) {
          throw new Error("历史明文分片为空");
        }
        written += partBytes;
        metrics.completedPart();
        options.onPartComplete?.(index + 1, options.totalChunks);
      }
      if (written !== options.fileSize) {
        throw new Error(
          `历史明文总长度不一致: 期望 ${options.fileSize}，实际 ${written}`,
        );
      }
    } else {
      if (!options.initialKey) {
        throw new Error("历史加密文件缺少 initialKey");
      }
      if (!options.sink.supportsRandomAccess && options.fileSize > 0) {
        throw new Error("历史加密下载需要支持随机写入的临时文件");
      }

      const lastIndex = options.totalChunks - 1;
      const lastResponse = await fetchDownloadUrl(
        options.urls[lastIndex],
        lastIndex,
        options.signal,
        fetchImpl,
      );
      const lastCipher = await readLegacyCipherResponse({
        response: lastResponse,
        signal: options.signal,
        metrics,
      });
      let lastPlainLength = 0;
      let currentKey = options.initialKey;
      try {
        const result = await decryptChunk(lastCipher, options.initialKey);
        lastPlainLength = result.plaintext.byteLength;
        const lastPosition = options.fileSize - lastPlainLength;
        if (lastPosition < 0) {
          throw new Error("历史最后分片明文超过文件声明大小");
        }
        await writeLegacyPlaintextWithoutManifest({
          plaintext: result.plaintext,
          embeddedHash: result.hash,
          position: lastPosition,
          sink: options.sink,
          metrics,
        });
        if (options.totalChunks > 1 && !result.nextKey) {
          throw new Error("历史最后分片缺少首分片密钥");
        }
        currentKey = result.nextKey ?? currentKey;
      } finally {
        metrics.release(lastCipher.byteLength);
      }
      metrics.completedPart();
      options.onPartComplete?.(1, options.totalChunks);

      let position = 0;
      for (let index = 0; index < lastIndex; index++) {
        const response = await fetchDownloadUrl(
          options.urls[index],
          index,
          options.signal,
          fetchImpl,
        );
        const ciphertext = await readLegacyCipherResponse({
          response,
          signal: options.signal,
          metrics,
        });
        try {
          const result = await decryptChunk(ciphertext, currentKey);
          const nextPosition = position + result.plaintext.byteLength;
          if (nextPosition > options.fileSize - lastPlainLength) {
            throw new Error("历史加密分片明文超过文件声明范围");
          }
          await writeLegacyPlaintextWithoutManifest({
            plaintext: result.plaintext,
            embeddedHash: result.hash,
            position,
            sink: options.sink,
            metrics,
          });
          position = nextPosition;
          if (index < lastIndex - 1 && !result.nextKey) {
            throw new Error(`历史分片 ${index} 缺少下一分片密钥`);
          }
          currentKey = result.nextKey ?? currentKey;
        } finally {
          metrics.release(ciphertext.byteLength);
        }
        metrics.completedPart();
        options.onPartComplete?.(index + 2, options.totalChunks);
      }
      if (position + lastPlainLength !== options.fileSize) {
        throw new Error(
          `历史加密明文总长度不一致: 期望 ${options.fileSize}，实际 ${position + lastPlainLength}`,
        );
      }
    }

    const snapshot = metrics.snapshot();
    if (snapshot.currentBufferedBytes !== 0) {
      throw new Error(
        `历史下载缓冲区未释放: ${snapshot.currentBufferedBytes} bytes`,
      );
    }
    if (snapshot.bytesWritten !== options.fileSize) {
      throw new Error(
        `历史下载写入长度不一致: 期望 ${options.fileSize}，实际 ${snapshot.bytesWritten}`,
      );
    }
    throwIfDownloadCancelled(options.signal);
    await options.sink.close();
    return metrics.snapshot();
  } catch (error) {
    try {
      await options.sink.abort(error);
    } catch {
      // Preserve original error if sink abort fails.
    }
    throw error;
  } finally {
    options.initialKey = null;
  }
}
