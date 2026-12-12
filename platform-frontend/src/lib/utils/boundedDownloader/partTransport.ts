/**
 * HTTP part transport, retry backoff, one-shot metadata refresh, and plaintext streaming.
 */
import type { FileDownloadMetadataVO, FileDownloadPartVO } from "$api/types";
import { assertSha256, createSha256 } from "../downloadIntegrity";
import type { DownloadMetricsTracker } from "../downloadMetrics";
import type { DownloadSink } from "../downloadSink";
import {
  assertContentLength,
  requireResponseReader,
} from "../downloadStreamReader";
import { validateRefreshedMetadata } from "./manifestValidator";
import {
  DownloadMetadataExpiredError,
  MAX_FETCH_ATTEMPTS,
  MAX_NETWORK_CHUNK_BYTES,
} from "./types";

/**
 * Fetches a presigned URL with bounded transient retries, signaling 401/403 expiry.
 */
export async function fetchDownloadUrl(
  url: string,
  index: number,
  signal: AbortSignal | undefined,
  fetchImpl: typeof fetch,
): Promise<Response> {
  const cancelErrorResponse = async (response: Response): Promise<void> => {
    if (!response.body) return;
    try {
      await response.body.cancel("download request failed");
    } catch {
      // Response body may already be closed by the browser; preserve the original error.
    }
  };

  let lastError: Error | null = null;
  for (let attempt = 1; attempt <= MAX_FETCH_ATTEMPTS; attempt++) {
    if (signal?.aborted) throw new Error("Download cancelled");

    let response: Response;
    try {
      response = await fetchImpl(url, { signal });
    } catch (error) {
      if (signal?.aborted) {
        throw new Error("Download cancelled", { cause: error });
      }
      lastError =
        error instanceof Error ? error : new Error(String(error ?? "网络错误"));
      if (attempt === MAX_FETCH_ATTEMPTS) {
        throw lastError;
      }
      await new Promise((resolve) =>
        setTimeout(resolve, 200 * 2 ** (attempt - 1)),
      );
      continue;
    }

    if (response.status === 401 || response.status === 403) {
      await cancelErrorResponse(response);
      throw new DownloadMetadataExpiredError(response.status, index);
    }
    if (response.ok) return response;

    const error = new Error(`分片 ${index + 1} 下载失败: ${response.status}`);
    if (response.status < 500 || attempt === MAX_FETCH_ATTEMPTS) {
      await cancelErrorResponse(response);
      throw error;
    }
    await cancelErrorResponse(response);
    lastError = error;
    await new Promise((resolve) =>
      setTimeout(resolve, 200 * 2 ** (attempt - 1)),
    );
  }
  throw lastError ?? new Error("分片下载失败");
}

/**
 * Wraps part fetching to allow at most one identity-verified metadata refresh on URL expiration.
 */
export function createRefreshablePartFetcher(params: {
  metadata: FileDownloadMetadataVO;
  parts: FileDownloadPartVO[];
  expectedFileHash?: string;
  signal?: AbortSignal;
  fetchImpl: typeof fetch;
  refreshMetadata?: (
    error: DownloadMetadataExpiredError,
  ) => Promise<FileDownloadMetadataVO>;
}): {
  fetchPart(index: number): Promise<Response>;
} {
  let currentMetadata = params.metadata;
  let currentParts = params.parts;
  let refreshAttempted = false;

  const fetchSinglePart = (part: FileDownloadPartVO): Promise<Response> =>
    fetchDownloadUrl(
      part.downloadUrl,
      part.index,
      params.signal,
      params.fetchImpl,
    );

  return {
    async fetchPart(index: number): Promise<Response> {
      try {
        return await fetchSinglePart(currentParts[index]);
      } catch (error) {
        if (
          !(error instanceof DownloadMetadataExpiredError) ||
          !params.refreshMetadata ||
          refreshAttempted
        ) {
          throw error;
        }
        refreshAttempted = true;
        const refreshed = await params.refreshMetadata(error);
        currentParts = validateRefreshedMetadata(
          currentMetadata,
          refreshed,
          params.expectedFileHash,
        );
        currentMetadata = refreshed;
        return fetchSinglePart(currentParts[index]);
      }
    },
  };
}

/**
 * Streams and verifies an unencrypted NONE part while enforcing bounded buffer backpressure.
 */
export async function downloadPlainPart(params: {
  response: Response;
  part: FileDownloadPartVO;
  sink: DownloadSink;
  metrics: DownloadMetricsTracker;
  signal?: AbortSignal;
}): Promise<void> {
  if (
    params.part.plainSize != null &&
    params.part.plainSize !== params.part.size
  ) {
    throw new Error("未加密分片明文尺寸与对象尺寸不一致");
  }
  assertContentLength(params.response, params.part.size);
  const reader = requireResponseReader(params.response);
  const hash = createSha256();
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
      params.metrics.acquire(value.byteLength);
      try {
        totalBytes += value.byteLength;
        if (totalBytes > params.part.size) {
          throw new Error("未加密分片超过 manifest 声明大小");
        }
        hash.update(value);
        await params.sink.write(value);
        params.metrics.wrote(value.byteLength);
      } finally {
        params.metrics.release(value.byteLength);
      }
    }
  } catch (error) {
    try {
      await reader.cancel(error);
    } catch {
      // Reader already closed; preserve the original error.
    }
    throw error;
  }
  if (totalBytes !== params.part.size) {
    throw new Error("未加密分片长度与 manifest 不一致");
  }
  const digest = hash.digest();
  assertSha256(digest, params.part.cipherHash, "密文分片");
  assertSha256(digest, params.part.plainHash, "明文分片");
  params.metrics.completedPart();
}
