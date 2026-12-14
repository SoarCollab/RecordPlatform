import { describe, it, expect, beforeEach } from "vitest";
import { m, switchLocale, toggleLocale, useLocale } from "./locale.svelte";

describe("Paraglide compile-time i18n", () => {
  beforeEach(() => {
    localStorage.clear();
    switchLocale("zh");
  });

  it("renders typed Simplified Chinese messages by default", () => {
    const locale = useLocale();
    expect(locale.current).toBe("zh");
    expect(locale.available).toEqual(["zh", "en"]);
    expect(m.app_name()).toBe("RecordPlatform");
    expect(m.files_heading()).toBe("文件管理");
    expect(m.auth_session_cookie_badge()).toBe("HttpOnly 轮换会话保护");
  });

  it("switches to English and falls back safely on unsupported locale codes", () => {
    const locale = useLocale();
    const next = toggleLocale();
    expect(next).toBe("en");
    expect(locale.current).toBe("en");
    expect(m.files_heading()).toBe("File Attestation Vault");
    expect(m.auth_session_cookie_badge()).toBe("HttpOnly Rotating Session");

    const fallback = switchLocale("xx-INVALID");
    expect(fallback).toBe("zh");
    expect(m.files_heading()).toBe("文件管理");
  });
});
