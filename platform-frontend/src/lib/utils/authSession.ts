import { browser } from "$app/environment";
import type { AuthScope } from "$api/types/auth";

export const TOKEN_KEY = "auth_token";
export const TOKEN_EXPIRE_KEY = "auth_token_expire";
export const REMEMBER_ME_KEY = "auth_remember_me";
export const SCOPE_KEY = "auth_scope";

interface MemoryCredential {
  token: string;
  expire: string;
  scope: AuthScope | null;
}

let memoryCredential: MemoryCredential | null = null;

/** Store the short-lived access token in module memory only (never in localStorage). */
export function setMemoryCredential(
  token: string,
  expire: string,
  scope: AuthScope | null,
): void {
  memoryCredential = { token, expire, scope };
}

/** Clear the in-memory access token credential. */
export function clearMemoryCredential(): void {
  memoryCredential = null;
}

/** Read unexpired in-memory credential without mutating storage. */
export function getMemoryCredential(): MemoryCredential | null {
  if (!memoryCredential) return null;
  const expiresAt = Date.parse(memoryCredential.expire);
  if (!Number.isFinite(expiresAt) || expiresAt <= Date.now()) {
    return null;
  }
  return memoryCredential;
}

/** Returns true when a memory credential exists even if already expired (for cleanup). */
export function hasRawMemoryCredential(): boolean {
  return memoryCredential !== null;
}

/** Choose a destination without validating or initializing a protected session. */
export function landingForScope(
  scope: AuthScope | null,
): "/platform" | "/dashboard" {
  return scope === "platform" ? "/platform" : "/dashboard";
}

/** Read unexpired credential metadata without notifying listeners or changing storage. */
function getStoredCredential(): {
  token: string;
  scope: AuthScope | null;
} | null {
  if (!browser) return null;

  const activeMemory = getMemoryCredential();
  if (activeMemory) {
    return {
      token: activeMemory.token,
      scope: activeMemory.scope,
    };
  }

  const storage = localStorage.getItem(TOKEN_KEY)
    ? localStorage
    : sessionStorage;
  const token = storage.getItem(TOKEN_KEY);
  const expire = storage.getItem(TOKEN_EXPIRE_KEY);
  const expiresAt = expire ? Date.parse(expire) : NaN;
  if (!token || !Number.isFinite(expiresAt) || expiresAt <= Date.now()) {
    return null;
  }

  const scope = storage.getItem(SCOPE_KEY);
  return {
    token,
    scope: scope === "tenant" || scope === "platform" ? scope : null,
  };
}

/** Read an unexpired token safely inside reactive identity getters. */
export function getStoredToken(): string | null {
  return getStoredCredential()?.token ?? null;
}

/** Read an unexpired credential's routing hint without changing browser storage. */
export function getStoredScopeHint(): AuthScope | null {
  return getStoredCredential()?.scope ?? null;
}

/**
 * Read a non-sensitive scope hint persisted for HttpOnly cookie silent refresh after reload.
 * Returns null if legacy TOKEN_KEY is present (handled by legacy token path) or no hint exists.
 */
export function getPersistedRefreshScopeHint(): AuthScope | null {
  if (!browser) return null;
  if (localStorage.getItem(TOKEN_KEY) || sessionStorage.getItem(TOKEN_KEY)) {
    return null;
  }
  const scope =
    localStorage.getItem(SCOPE_KEY) ?? sessionStorage.getItem(SCOPE_KEY);
  return scope === "tenant" || scope === "platform" ? scope : null;
}
