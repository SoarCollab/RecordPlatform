import {
  baseLocale,
  getLocale,
  isLocale,
  locales,
  setLocale as setParaglideLocale,
  type Locale,
} from "$lib/paraglide/runtime";
import * as messages from "$lib/paraglide/messages";

let activeLocale = $state<Locale>(getLocale());

/**
 * Switches the active application locale without triggering a full-page reload
 * and notifies Svelte 5 reactive consumers.
 */
export function switchLocale(next: string): Locale {
  const resolved: Locale = isLocale(next) ? next : baseLocale;
  setParaglideLocale(resolved, { reload: false });
  activeLocale = resolved;
  if (typeof document !== "undefined") {
    document.documentElement.lang = resolved;
  }
  return resolved;
}

/** Toggles between Simplified Chinese ("zh") and English ("en"). */
export function toggleLocale(): Locale {
  return switchLocale(activeLocale === "zh" ? "en" : "zh");
}

/** Reactive Svelte 5 rune accessor for current locale and Paraglide message catalog. */
export function useLocale() {
  return {
    get current(): Locale {
      return activeLocale;
    },
    get available(): readonly Locale[] {
      return locales;
    },
    switchLocale,
    toggleLocale,
    messages,
  };
}

export { messages as m, locales, baseLocale, type Locale };
