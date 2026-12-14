/**
 * Bounded downloader orchestrator supporting NONE, LEGACY_V1, and FRAMED_V2 manifests.
 */
import type { ChunkManifestEncryption } from "$api/types";
import {
  DownloadMetricsTracker,
  type DownloadStreamMetrics,
} from "./downloadMetrics";
import {
  downloadFramedPart,
  importFramedFileDek,
  validateFramedEncryption,
} from "./framedAead";
import {
  downloadLegacyFile,
  executeLegacyFallbackDownload,
} from "./boundedDownloader/legacyDownload";
import {
  resolveDownloadFormat,
  validateCanonicalManifest,
  validateParts,
} from "./boundedDownloader/manifestValidator";
import {
  createRefreshablePartFetcher,
  downloadPlainPart,
} from "./boundedDownloader/partTransport";
import {
  DownloadMetadataExpiredError,
  LEGACY_MAX_CIPHER_PART_BYTES,
  MAX_PARTS_PER_FILE,
  throwIfDownloadCancelled,
  type BoundedDownloadOptions,
  type DownloadFormat,
  type LegacyFallbackDownloadOptions,
} from "./boundedDownloader/types";

export {
  DownloadMetadataExpiredError,
  LEGACY_MAX_CIPHER_PART_BYTES,
  MAX_PARTS_PER_FILE,
  executeLegacyFallbackDownload,
  resolveDownloadFormat,
  type BoundedDownloadOptions,
  type DownloadFormat,
  type LegacyFallbackDownloadOptions,
};

/**
 * Executes a bounded download against a verified manifest; closes the sink only after all parts verify.
 */
export async function executeBoundedDownload(
  options: BoundedDownloadOptions,
): Promise<DownloadStreamMetrics> {
  const metrics = options.metrics ?? new DownloadMetricsTracker();
  const fetchImpl = options.fetchImpl ?? fetch;
  let transientInitialKey: string | null | undefined =
    options.initialKey ?? options.metadata.initialKey;

  try {
    const parts = validateParts(options.metadata);
    const format = resolveDownloadFormat(options.metadata);
    // Verify v2 suite, frame, and nonce contract before requesting any presigned object URLs.
    if (format === "FRAMED_V2") {
      if (!options.metadata.encryption) {
        throw new Error("framed AEAD 文件缺少加密描述");
      }
      validateFramedEncryption(options.metadata.encryption);
    }
    validateCanonicalManifest(
      options.metadata,
      parts,
      format,
      options.expectedFileHash,
    );
    const partFetcher = createRefreshablePartFetcher({
      metadata: options.metadata,
      parts,
      expectedFileHash: options.expectedFileHash,
      signal: options.signal,
      fetchImpl,
      refreshMetadata: options.refreshMetadata,
    });
    if (format === "NONE") {
      const totalCipherSize = parts.reduce((sum, part) => sum + part.size, 0);
      if (totalCipherSize !== options.metadata.fileSize) {
        throw new Error("未加密分片总长度与文件大小不一致");
      }
      for (let index = 0; index < parts.length; index++) {
        const part = parts[index];
        const response = await partFetcher.fetchPart(index);
        await downloadPlainPart({
          response,
          part,
          sink: options.sink,
          metrics,
          signal: options.signal,
        });
        options.onPartComplete?.(index + 1, parts.length);
      }
    } else if (format === "FRAMED_V2") {
      // validateFramedEncryption above proves every required v2 descriptor field.
      const encryption = options.metadata.encryption as ChunkManifestEncryption;
      if (!transientInitialKey) {
        throw new Error("framed AEAD 文件缺少 file DEK");
      }
      const totalPlainSize = parts.reduce(
        (sum, part) => sum + (part.plainSize ?? -1),
        0,
      );
      if (totalPlainSize !== options.metadata.fileSize) {
        throw new Error("framed AEAD 明文总长度与文件大小不一致");
      }
      const fileDek = await importFramedFileDek(transientInitialKey);
      transientInitialKey = null;
      options.initialKey = null;
      for (let index = 0; index < parts.length; index++) {
        const part = parts[index];
        const response = await partFetcher.fetchPart(index);
        await downloadFramedPart({
          response,
          part,
          partCount: parts.length,
          encryption,
          fileDek,
          sink: options.sink,
          metrics,
          signal: options.signal,
        });
        options.onPartComplete?.(index + 1, parts.length);
      }
    } else {
      if (!transientInitialKey) {
        throw new Error("历史加密文件缺少 initialKey");
      }
      await downloadLegacyFile({
        metadata: options.metadata,
        initialKey: transientInitialKey,
        parts,
        sink: options.sink,
        metrics,
        signal: options.signal,
        fetchPart: partFetcher.fetchPart,
        onPartComplete: options.onPartComplete,
      });
    }

    const snapshot = metrics.snapshot();
    if (snapshot.currentBufferedBytes !== 0) {
      throw new Error(
        `下载缓冲区未释放: ${snapshot.currentBufferedBytes} bytes`,
      );
    }
    if (snapshot.bytesWritten !== options.metadata.fileSize) {
      throw new Error(
        `下载明文总长度不一致: 期望 ${options.metadata.fileSize}，实际 ${snapshot.bytesWritten}`,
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
    options.metadata.initialKey = undefined;
  }
}
