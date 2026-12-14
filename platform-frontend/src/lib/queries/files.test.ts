import { describe, it, expect, vi, beforeEach } from "vitest";
import { createAppQueryClient, resolveAppQueryClient } from "./client";
import {
  adminFilesListQueryOptions,
  fileQueryKeys,
  filesListQueryOptions,
  invalidateFileQueries,
} from "./files";
import * as filesApi from "$api/endpoints/files";
import * as adminApi from "$api/endpoints/admin";

vi.mock("$api/endpoints/files", () => ({
  getFiles: vi.fn(),
}));

vi.mock("$api/endpoints/admin", () => ({
  getAllFiles: vi.fn(),
}));

describe("TanStack Query file queries", () => {
  beforeEach(() => {
    vi.clearAllMocks();
  });

  it("caches and deduplicates user file list queries and invalidates on mutation", async () => {
    const queryClient = createAppQueryClient();
    const page1 = {
      records: [],
      total: 0,
      size: 10,
      current: 1,
      pages: 0,
    };
    vi.mocked(filesApi.getFiles).mockResolvedValue(page1);

    const opts = filesListQueryOptions({ pageNum: 1, pageSize: 10 });
    expect(opts.queryKey).toEqual(
      fileQueryKeys.list({ pageNum: 1, pageSize: 10 }),
    );

    const first = await queryClient.fetchQuery(opts);
    const second = await queryClient.fetchQuery(opts);
    expect(first).toEqual(page1);
    expect(second).toEqual(page1);
    expect(filesApi.getFiles).toHaveBeenCalledTimes(1);

    await invalidateFileQueries(queryClient);
    await queryClient.fetchQuery(opts);
    expect(filesApi.getFiles).toHaveBeenCalledTimes(2);
  });

  it("fetches admin file governance lists through query options and resolves fallback client", async () => {
    const queryClient = createAppQueryClient();
    const adminPage = {
      records: [],
      total: 0,
      size: 20,
      current: 1,
      pages: 0,
    };
    vi.mocked(adminApi.getAllFiles).mockResolvedValue(adminPage);

    const result = await queryClient.fetchQuery(
      adminFilesListQueryOptions({ pageNum: 1, pageSize: 20 }),
    );
    expect(result).toEqual(adminPage);
    expect(adminApi.getAllFiles).toHaveBeenCalledOnce();
    expect(resolveAppQueryClient()).toBeDefined();
  });
});
