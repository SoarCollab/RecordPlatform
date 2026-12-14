import { queryOptions, type QueryClient } from "@tanstack/svelte-query";
import { getFiles } from "$api/endpoints/files";
import { getAllFiles } from "$api/endpoints/admin";

export type FileListParams = NonNullable<Parameters<typeof getFiles>[0]>;
export type AdminFileQueryParams = NonNullable<
  Parameters<typeof getAllFiles>[0]
>;

/**
 * Hierarchical TanStack Query key factory for user and admin file views.
 */
export const fileQueryKeys = {
  all: ["files"] as const,
  lists: () => [...fileQueryKeys.all, "list"] as const,
  list: (params: FileListParams) => [...fileQueryKeys.lists(), params] as const,
  adminLists: () => [...fileQueryKeys.all, "admin-list"] as const,
  adminList: (params: AdminFileQueryParams) =>
    [...fileQueryKeys.adminLists(), params] as const,
};

/** Builds typed query options for paginated user files. */
export function filesListQueryOptions(
  params: FileListParams,
  options?: { staleTime?: number },
) {
  return queryOptions({
    queryKey: fileQueryKeys.list(params),
    queryFn: () => getFiles(params),
    staleTime: options?.staleTime ?? 15_000,
  });
}

/** Builds typed query options for paginated admin file governance lists. */
export function adminFilesListQueryOptions(
  params: AdminFileQueryParams,
  options?: { staleTime?: number },
) {
  return queryOptions({
    queryKey: fileQueryKeys.adminList(params),
    queryFn: () => getAllFiles(params),
    staleTime: options?.staleTime ?? 15_000,
  });
}

/** Invalidates all cached user and admin file queries after mutations. */
export async function invalidateFileQueries(
  queryClient: QueryClient,
): Promise<void> {
  await queryClient.invalidateQueries({ queryKey: fileQueryKeys.all });
}
