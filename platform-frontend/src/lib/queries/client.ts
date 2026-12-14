import { QueryClient, getQueryClientContext } from "@tanstack/svelte-query";

/**
 * Creates a configured TanStack QueryClient for Svelte 5 with bounded stale times
 * and predictable retry behavior.
 */
export function createAppQueryClient(): QueryClient {
  return new QueryClient({
    defaultOptions: {
      queries: {
        staleTime: 30_000,
        gcTime: 5 * 60_000,
        retry: false,
        refetchOnWindowFocus: false,
      },
      mutations: {
        retry: false,
      },
    },
  });
}

export const appQueryClient = createAppQueryClient();

/**
 * Resolves the nearest Svelte context QueryClient, falling back to the shared singleton
 * when components are rendered standalone in unit tests.
 */
export function resolveAppQueryClient(): QueryClient {
  try {
    return getQueryClientContext();
  } catch {
    return appQueryClient;
  }
}
