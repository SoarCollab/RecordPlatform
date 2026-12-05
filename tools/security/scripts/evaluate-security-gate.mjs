#!/usr/bin/env node

import fs from "node:fs/promises";
import path from "node:path";
import { pathToFileURL } from "node:url";

const VALID_MODES = new Set(["enforce", "observe"]);
const SEVERITY_RANK = new Map([
  ["CRITICAL", 4],
  ["HIGH", 3],
  ["MEDIUM", 2],
  ["LOW", 1],
  ["INFO", 0],
]);
const SEVERITY_MAP = new Map([
  ["CRITICAL", "CRITICAL"],
  ["HIGH", "HIGH"],
  ["ERROR", "HIGH"],
  ["MEDIUM", "MEDIUM"],
  ["WARNING", "MEDIUM"],
  ["WARN", "MEDIUM"],
  ["LOW", "LOW"],
  ["NOTICE", "LOW"],
  ["INFO", "INFO"],
  ["INFORMATIONAL", "INFO"],
  ["OPTIMIZATION", "LOW"],
]);

/**
 * Parse CLI flags for the unified P6 security gate evaluator.
 *
 * @param {string[]} argv Raw CLI arguments
 */
export function parseArgs(argv) {
  const options = {
    policyPath: "tools/security/security-gate-policy.json",
    semgrepPath: "",
    trivyPath: "",
    slitherPath: "",
    modeOverride: "",
    nowIso: "",
    outputMarkdownPath: "",
    outputJsonPath: "",
  };

  for (let i = 0; i < argv.length; i += 1) {
    const token = argv[i];
    const nextValue = argv[i + 1];
    if (token === "--policy" && nextValue) {
      options.policyPath = nextValue;
      i += 1;
    } else if (token === "--semgrep" && nextValue) {
      options.semgrepPath = nextValue;
      i += 1;
    } else if (token === "--trivy" && nextValue) {
      options.trivyPath = nextValue;
      i += 1;
    } else if (token === "--slither" && nextValue) {
      options.slitherPath = nextValue;
      i += 1;
    } else if (token === "--mode" && nextValue) {
      options.modeOverride = nextValue.trim().toLowerCase();
      i += 1;
    } else if (token === "--now" && nextValue) {
      options.nowIso = nextValue;
      i += 1;
    } else if (token === "--output-md" && nextValue) {
      options.outputMarkdownPath = nextValue;
      i += 1;
    } else if (token === "--output-json" && nextValue) {
      options.outputJsonPath = nextValue;
      i += 1;
    } else {
      throw new Error(`Unknown or incomplete argument: ${token}`);
    }
  }
  return options;
}

/**
 * Normalize scanner-specific severity strings to CRITICAL/HIGH/MEDIUM/LOW/INFO/UNKNOWN.
 *
 * @param {unknown} rawSeverity Scanner severity token
 * @returns {string} Canonical severity
 */
export function normalizeSeverity(rawSeverity) {
  const key = String(rawSeverity || "").trim().toUpperCase();
  return SEVERITY_MAP.get(key) || "UNKNOWN";
}

/**
 * Escape backslashes before pipe characters so Markdown table cells stay well-formed.
 *
 * @param {unknown} value Cell text
 * @returns {string} Escaped cell text
 */
export function escapeMarkdownCell(value) {
  return String(value ?? "")
    .replace(/\\/g, "\\\\")
    .replace(/\|/g, "\\|");
}

/**
 * Validate unified policy exceptions and split into active vs invalid/expired records.
 * Wildcard ruleId (`*`) is rejected so exceptions always scope to a concrete rule.
 *
 * @param {Array<any>} exceptions Policy exception entries
 * @param {Date} now Evaluation timestamp
 */
export function validateExceptions(exceptions, now) {
  const active = [];
  const invalidOrExpired = [];
  const list = Array.isArray(exceptions) ? exceptions : [];

  for (const item of list) {
    const id = String(item?.id || "").trim();
    const scanner = String(item?.scanner || "").trim().toLowerCase();
    const ruleId = String(item?.ruleId || "").trim();
    const target = String(item?.target || "").trim();
    const reason = String(item?.reason || "").trim();
    const owner = String(item?.owner || "").trim();
    const expiresAtRaw = String(item?.expiresAt || "").trim();

    if (!id || !scanner || !ruleId || !target || !reason || !owner || !expiresAtRaw) {
      invalidOrExpired.push({
        id: id || "<missing-id>",
        scanner,
        ruleId,
        target,
        expiresAt: expiresAtRaw,
        issue: "malformed_exception_missing_required_fields",
      });
      continue;
    }

    if (ruleId === "*") {
      invalidOrExpired.push({
        id,
        scanner,
        ruleId,
        target,
        expiresAt: expiresAtRaw,
        issue: "wildcard_ruleId_forbidden",
      });
      continue;
    }

    const expiresAtMs = Date.parse(expiresAtRaw);
    if (!Number.isFinite(expiresAtMs)) {
      invalidOrExpired.push({
        id,
        scanner,
        ruleId,
        target,
        expiresAt: expiresAtRaw,
        issue: "malformed_exception_invalid_expiresAt",
      });
      continue;
    }

    if (expiresAtMs <= now.getTime()) {
      invalidOrExpired.push({
        id,
        scanner,
        ruleId,
        target,
        expiresAt: expiresAtRaw,
        issue: "expired_exception",
      });
      continue;
    }

    active.push({
      id,
      scanner,
      ruleId,
      target,
      reason,
      owner,
      expiresAt: expiresAtRaw,
    });
  }

  return { active, invalidOrExpired };
}

/**
 * Extract normalized findings from Semgrep JSON and fail closed on execution errors or malformed payloads.
 */
export function extractSemgrepFindings(payload) {
  if (!payload || typeof payload !== "object" || !Array.isArray(payload.results)) {
    throw new Error("Malformed Semgrep JSON: expected object with results array");
  }
  if (Array.isArray(payload.errors) && payload.errors.length > 0) {
    throw new Error(`Semgrep reported ${payload.errors.length} scan error(s)`);
  }
  return payload.results.map((item) => ({
    scanner: "semgrep",
    ruleId: String(item?.check_id || "unknown"),
    target: String(item?.path || "unknown"),
    severity: normalizeSeverity(item?.extra?.severity ?? item?.severity),
    message: String(item?.extra?.message || item?.message || "").split("\n")[0].slice(0, 180),
  }));
}

/**
 * Extract normalized findings from Trivy filesystem JSON and fail closed on malformed payloads.
 */
export function extractTrivyFindings(payload) {
  if (!payload || typeof payload !== "object" || Array.isArray(payload)) {
    throw new Error("Malformed Trivy JSON: expected object with Results array");
  }
  if (!Array.isArray(payload.Results)) {
    if (typeof payload.SchemaVersion === "number" && (payload.Results === undefined || payload.Results === null)) {
      return [];
    }
    throw new Error("Malformed Trivy JSON: expected object with Results array");
  }
  const findings = [];
  for (const group of payload.Results) {
    const target = String(group?.Target || "unknown");
    const vulns = Array.isArray(group?.Vulnerabilities) ? group.Vulnerabilities : [];
    for (const vuln of vulns) {
      findings.push({
        scanner: "trivy",
        ruleId: String(vuln?.VulnerabilityID || "unknown"),
        target: vuln?.PkgName ? `${target}:${vuln.PkgName}` : target,
        severity: normalizeSeverity(vuln?.Severity),
        message: String(vuln?.Title || vuln?.Description || "").split("\n")[0].slice(0, 180),
      });
    }
    const secrets = Array.isArray(group?.Secrets) ? group.Secrets : [];
    for (const secret of secrets) {
      findings.push({
        scanner: "trivy",
        ruleId: String(secret?.RuleID || "secret"),
        target,
        severity: normalizeSeverity(secret?.Severity || "HIGH"),
        message: String(secret?.Title || secret?.Match || "").split("\n")[0].slice(0, 180),
      });
    }
    const misconfigs = Array.isArray(group?.Misconfigurations) ? group.Misconfigurations : [];
    for (const misconfig of misconfigs) {
      findings.push({
        scanner: "trivy",
        ruleId: String(misconfig?.ID || "misconfig"),
        target,
        severity: normalizeSeverity(misconfig?.Severity),
        message: String(misconfig?.Title || misconfig?.Message || "").split("\n")[0].slice(0, 180),
      });
    }
  }
  return findings;
}

/**
 * Extract normalized findings from Slither JSON output and fail closed on execution errors or malformed payloads.
 */
export function extractSlitherFindings(payload) {
  if (payload && typeof payload === "object" && !Array.isArray(payload)) {
    const hasError = payload.error !== undefined && payload.error !== null && String(payload.error).trim() !== "";
    if (payload.success === false || hasError) {
      throw new Error(`Slither reported scan error: ${hasError ? payload.error : "success=false"}`);
    }
  }

  let detectors = null;
  if (Array.isArray(payload)) {
    detectors = payload;
  } else if (payload && typeof payload === "object") {
    if (Array.isArray(payload?.results?.detectors)) {
      detectors = payload.results.detectors;
    } else if (Array.isArray(payload?.detectors)) {
      detectors = payload.detectors;
    } else if (
      payload.success === true
      && payload.results
      && typeof payload.results === "object"
      && !Array.isArray(payload.results)
      && payload.results.detectors === undefined
    ) {
      detectors = [];
    }
  }
  if (!Array.isArray(detectors)) {
    throw new Error("Malformed Slither JSON: expected detectors array or successful empty results");
  }

  return detectors.map((detector) => {
    let target = "contracts";
    const elements = Array.isArray(detector?.elements) ? detector.elements : [];
    for (const el of elements) {
      const mapping = el?.source_mapping;
      const filename = mapping?.filename_relative || mapping?.filename_short || mapping?.filename_absolute;
      if (filename) {
        target = String(filename);
        break;
      }
    }
    return {
      scanner: "slither",
      ruleId: String(detector?.check || "unknown"),
      target,
      severity: normalizeSeverity(detector?.impact),
      message: String(detector?.description || "").trim().split("\n")[0].slice(0, 180),
    };
  });
}

/**
 * Resolve minimum blocking severity rank per scanner from policy (case-insensitive keys).
 */
function resolveMinimumBlockingRank(policy, activeScanners) {
  const rawThresholds = policy?.blockingSeverities;
  const normalizedMap = new Map();
  if (rawThresholds && typeof rawThresholds === "object") {
    for (const [key, val] of Object.entries(rawThresholds)) {
      normalizedMap.set(key.trim().toLowerCase(), val);
    }
  }

  const ranks = new Map();
  const policyErrors = [];
  for (const scanner of activeScanners) {
    const list = normalizedMap.get(scanner);
    if (!Array.isArray(list) || list.length === 0) {
      policyErrors.push(`Missing blockingSeverities policy configuration for scanner '${scanner}'`);
      continue;
    }
    const minRank = list
      .map((s) => SEVERITY_RANK.get(String(s).trim().toUpperCase()))
      .filter((r) => r !== undefined)
      .reduce((acc, r) => Math.min(acc, r), Infinity);
    if (!Number.isFinite(minRank)) {
      policyErrors.push(`Invalid blockingSeverities entries for scanner '${scanner}'`);
      continue;
    }
    ranks.set(scanner, minRank);
  }
  return { ranks, policyErrors };
}

/**
 * Match a finding against an active exception entry.
 */
function findMatchingException(finding, activeExceptions) {
  return activeExceptions.find((ex) => {
    if (ex.scanner !== finding.scanner) {
      return false;
    }
    if (ex.ruleId !== finding.ruleId) {
      return false;
    }
    return ex.target === "*" || finding.target === ex.target || finding.target.startsWith(`${ex.target}:`);
  }) || null;
}

/**
 * Evaluate findings against the unified gate policy.
 *
 * @param {object} params Policy, findings, activeScanners, scannerErrors, modeOverride, and now
 */
export function evaluateGate({ policy, findings, activeScanners = [], scannerErrors = [], modeOverride, now }) {
  const mode = modeOverride || String(policy?.mode || "enforce").trim().toLowerCase();
  if (!VALID_MODES.has(mode)) {
    throw new Error(`Invalid gate mode: ${mode}`);
  }

  const scannersToCheck = activeScanners.length > 0
    ? [...new Set(activeScanners.map((s) => s.trim().toLowerCase()))]
    : [...new Set(findings.map((f) => f.scanner))];

  const { ranks, policyErrors } = resolveMinimumBlockingRank(policy, scannersToCheck);
  const combinedErrors = [...scannerErrors, ...policyErrors];
  const { active: activeExceptions, invalidOrExpired } = validateExceptions(policy?.exceptions, now);

  const blockingViolations = [];
  const exemptedFindings = [];

  for (const finding of findings) {
    const minRank = ranks.get(finding.scanner);
    const findingRank = SEVERITY_RANK.get(finding.severity);
    // Fail closed when severity is UNKNOWN for an active scanner instead of silently skipping it.
    if (minRank === undefined || (findingRank !== undefined && findingRank < minRank)) {
      continue;
    }
    const matched = findMatchingException(finding, activeExceptions);
    if (matched) {
      exemptedFindings.push({ ...finding, exceptionId: matched.id, expiresAt: matched.expiresAt });
    } else {
      blockingViolations.push(finding);
    }
  }

  const failedReasons = [];
  if (combinedErrors.length > 0) {
    failedReasons.push(...combinedErrors);
  }
  if (invalidOrExpired.length > 0) {
    failedReasons.push(`${invalidOrExpired.length} invalid or expired exception(s) in policy`);
  }
  if (blockingViolations.length > 0) {
    failedReasons.push(`${blockingViolations.length} unexempted blocking finding(s)`);
  }

  const passed = mode === "observe" ? true : failedReasons.length === 0;
  return {
    evaluatedAt: now.toISOString(),
    mode,
    passed,
    failedReasons,
    totals: {
      scannedFindings: findings.length,
      blockingViolations: blockingViolations.length,
      exemptedFindings: exemptedFindings.length,
      invalidOrExpiredExceptions: invalidOrExpired.length,
      scannerErrors: combinedErrors.length,
    },
    blockingViolations,
    exemptedFindings,
    invalidOrExpiredExceptions: invalidOrExpired,
    scannerErrors: combinedErrors,
  };
}

/**
 * Render evaluation result as concise Markdown for GitHub Step Summary.
 */
export function renderMarkdown(result) {
  let verdict = result.passed ? "PASS" : "FAIL";
  if (result.mode === "observe" && result.failedReasons.length > 0) {
    verdict = "OBSERVE (NON-BLOCKING VIOLATIONS PRESENT)";
  }

  const lines = [
    "# P6 Unified Security Gate Report",
    "",
    `- Evaluated At (UTC): \`${result.evaluatedAt}\``,
    `- Mode: \`${result.mode}\``,
    `- Verdict: **${verdict}**`,
    `- Scanned Findings: ${result.totals.scannedFindings}`,
    `- Blocking Violations: ${result.totals.blockingViolations}`,
    `- Active Exempted Findings: ${result.totals.exemptedFindings}`,
    `- Invalid/Expired Exceptions: ${result.totals.invalidOrExpiredExceptions}`,
    "",
  ];

  if (result.scannerErrors.length > 0) {
    lines.push("## Scanner or Policy Errors", "");
    for (const err of result.scannerErrors) {
      lines.push(`- ${escapeMarkdownCell(err)}`);
    }
    lines.push("");
  }

  if (result.invalidOrExpiredExceptions.length > 0) {
    lines.push("## Invalid or Expired Policy Exceptions (Fail Closed)", "");
    for (const ex of result.invalidOrExpiredExceptions) {
      lines.push(`- \`${escapeMarkdownCell(ex.id)}\` (${escapeMarkdownCell(ex.scanner)} / ${escapeMarkdownCell(ex.ruleId)}): ${escapeMarkdownCell(ex.issue)} (expiresAt=${escapeMarkdownCell(ex.expiresAt)})`);
    }
    lines.push("");
  }

  if (result.blockingViolations.length > 0) {
    lines.push("## Unexempted Blocking Findings", "");
    lines.push("| Scanner | Severity | Rule | Target | Message |");
    lines.push("|---|---|---|---|---|");
    for (const v of result.blockingViolations) {
      lines.push(`| ${escapeMarkdownCell(v.scanner)} | ${escapeMarkdownCell(v.severity)} | \`${escapeMarkdownCell(v.ruleId)}\` | \`${escapeMarkdownCell(v.target)}\` | ${escapeMarkdownCell(v.message)} |`);
    }
    lines.push("");
  }

  return `${lines.join("\n")}\n`;
}

async function readJsonRequired(filePath, label, errors) {
  const resolved = path.resolve(filePath);
  try {
    const raw = await fs.readFile(resolved, "utf8");
    const parsed = JSON.parse(raw);
    if (parsed === null || typeof parsed !== "object") {
      errors.push(`${label} must contain a JSON object or array: ${resolved}`);
      return null;
    }
    return parsed;
  } catch (err) {
    errors.push(`${label} missing or unreadable: ${resolved} (${err.message})`);
    return null;
  }
}

async function writeTextFile(filePath, content) {
  const resolved = path.resolve(filePath);
  await fs.mkdir(path.dirname(resolved), { recursive: true });
  await fs.writeFile(resolved, content, "utf8");
}

async function main() {
  const options = parseArgs(process.argv.slice(2));
  const now = options.nowIso ? new Date(options.nowIso) : new Date();
  if (!Number.isFinite(now.getTime())) {
    throw new Error(`Invalid --now timestamp: ${options.nowIso}`);
  }

  const policyRaw = await fs.readFile(path.resolve(options.policyPath), "utf8");
  const policy = JSON.parse(policyRaw);

  const scannerErrors = [];
  const findings = [];
  const activeScanners = [];

  if (options.semgrepPath) {
    activeScanners.push("semgrep");
    const payload = await readJsonRequired(options.semgrepPath, "Semgrep JSON", scannerErrors);
    if (payload) {
      try {
        findings.push(...extractSemgrepFindings(payload));
      } catch (err) {
        scannerErrors.push(err.message);
      }
    }
  }
  if (options.trivyPath) {
    activeScanners.push("trivy");
    const payload = await readJsonRequired(options.trivyPath, "Trivy JSON", scannerErrors);
    if (payload) {
      try {
        findings.push(...extractTrivyFindings(payload));
      } catch (err) {
        scannerErrors.push(err.message);
      }
    }
  }
  if (options.slitherPath) {
    activeScanners.push("slither");
    const payload = await readJsonRequired(options.slitherPath, "Slither JSON", scannerErrors);
    if (payload) {
      try {
        findings.push(...extractSlitherFindings(payload));
      } catch (err) {
        scannerErrors.push(err.message);
      }
    }
  }

  if (activeScanners.length === 0) {
    scannerErrors.push("No scanner report input specified");
  }

  const result = evaluateGate({
    policy,
    findings,
    activeScanners,
    scannerErrors,
    modeOverride: options.modeOverride,
    now,
  });

  const markdown = renderMarkdown(result);
  process.stdout.write(markdown);

  if (options.outputMarkdownPath) {
    await writeTextFile(options.outputMarkdownPath, markdown);
  }
  if (options.outputJsonPath) {
    await writeTextFile(options.outputJsonPath, `${JSON.stringify(result, null, 2)}\n`);
  }

  if (!result.passed) {
    process.exitCode = 1;
  }
}

const isCli = process.argv[1]
  ? import.meta.url === pathToFileURL(path.resolve(process.argv[1])).href
  : false;
if (isCli) {
  main().catch((err) => {
    process.stderr.write(`[evaluate-security-gate] failed: ${err.message}\n`);
    process.exit(1);
  });
}
