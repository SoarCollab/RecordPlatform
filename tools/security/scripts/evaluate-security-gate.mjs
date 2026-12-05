#!/usr/bin/env node

import fs from "node:fs/promises";
import path from "node:path";

const VALID_MODES = new Set(["enforce", "observe"]);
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
 * Validate unified policy exceptions and split into active vs invalid/expired records.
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
 * Extract normalized findings from Semgrep JSON.
 */
export function extractSemgrepFindings(payload) {
  const results = Array.isArray(payload?.results) ? payload.results : [];
  return results.map((item) => ({
    scanner: "semgrep",
    ruleId: String(item?.check_id || "unknown"),
    target: String(item?.path || "unknown"),
    severity: normalizeSeverity(item?.extra?.severity ?? item?.severity),
    message: String(item?.extra?.message || item?.message || "").split("\n")[0].slice(0, 180),
  }));
}

/**
 * Extract normalized findings from Trivy filesystem JSON.
 */
export function extractTrivyFindings(payload) {
  const groups = Array.isArray(payload?.Results) ? payload.Results : [];
  const findings = [];
  for (const group of groups) {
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
  }
  return findings;
}

/**
 * Extract normalized findings from Slither JSON output.
 */
export function extractSlitherFindings(payload) {
  let detectors = [];
  if (Array.isArray(payload)) {
    detectors = payload;
  } else if (Array.isArray(payload?.results?.detectors)) {
    detectors = payload.results.detectors;
  } else if (Array.isArray(payload?.detectors)) {
    detectors = payload.detectors;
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
 * Match a finding against an active exception entry.
 */
function findMatchingException(finding, activeExceptions) {
  return activeExceptions.find((ex) => {
    if (ex.scanner !== finding.scanner) {
      return false;
    }
    if (ex.ruleId !== "*" && ex.ruleId !== finding.ruleId) {
      return false;
    }
    return ex.target === "*" || finding.target === ex.target || finding.target.startsWith(`${ex.target}:`);
  }) || null;
}

/**
 * Evaluate findings against the unified gate policy.
 *
 * @param {object} params Policy, scanner payloads, missing-file errors, mode, and timestamp
 */
export function evaluateGate({ policy, findings, scannerErrors, modeOverride, now }) {
  const mode = modeOverride || String(policy?.mode || "enforce").trim().toLowerCase();
  if (!VALID_MODES.has(mode)) {
    throw new Error(`Invalid gate mode: ${mode}`);
  }

  const blockingSeverities = policy?.blockingSeverities || {};
  const { active: activeExceptions, invalidOrExpired } = validateExceptions(policy?.exceptions, now);

  const blockingViolations = [];
  const exemptedFindings = [];

  for (const finding of findings) {
    const thresholdList = Array.isArray(blockingSeverities[finding.scanner])
      ? blockingSeverities[finding.scanner].map((s) => String(s).toUpperCase())
      : [];
    if (!thresholdList.includes(finding.severity)) {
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
  if (scannerErrors.length > 0) {
    failedReasons.push(...scannerErrors);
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
      scannerErrors: scannerErrors.length,
    },
    blockingViolations,
    exemptedFindings,
    invalidOrExpiredExceptions: invalidOrExpired,
    scannerErrors,
  };
}

/**
 * Render evaluation result as concise Markdown for GitHub Step Summary.
 */
export function renderMarkdown(result) {
  const lines = [
    "# P6 Unified Security Gate Report",
    "",
    `- Evaluated At (UTC): \`${result.evaluatedAt}\``,
    `- Mode: \`${result.mode}\``,
    `- Verdict: **${result.passed ? "PASS" : "FAIL"}**`,
    `- Scanned Findings: ${result.totals.scannedFindings}`,
    `- Blocking Violations: ${result.totals.blockingViolations}`,
    `- Active Exempted Findings: ${result.totals.exemptedFindings}`,
    `- Invalid/Expired Exceptions: ${result.totals.invalidOrExpiredExceptions}`,
    "",
  ];

  if (result.scannerErrors.length > 0) {
    lines.push("## Scanner Errors", "");
    for (const err of result.scannerErrors) {
      lines.push(`- ${err}`);
    }
    lines.push("");
  }

  if (result.invalidOrExpiredExceptions.length > 0) {
    lines.push("## Invalid or Expired Policy Exceptions (Fail Closed)", "");
    for (const ex of result.invalidOrExpiredExceptions) {
      lines.push(`- \`${ex.id}\` (${ex.scanner} / ${ex.ruleId}): ${ex.issue} (expiresAt=${ex.expiresAt})`);
    }
    lines.push("");
  }

  if (result.blockingViolations.length > 0) {
    lines.push("## Unexempted Blocking Findings", "");
    lines.push("| Scanner | Severity | Rule | Target | Message |");
    lines.push("|---|---|---|---|---|");
    for (const v of result.blockingViolations) {
      lines.push(`| ${v.scanner} | ${v.severity} | \`${v.ruleId}\` | \`${v.target}\` | ${v.message.replace(/\|/g, "\\|")} |`);
    }
    lines.push("");
  }

  return `${lines.join("\n")}\n`;
}

async function readJsonRequired(filePath, label, errors) {
  const resolved = path.resolve(filePath);
  try {
    const raw = await fs.readFile(resolved, "utf8");
    return JSON.parse(raw);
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

  if (options.semgrepPath) {
    const payload = await readJsonRequired(options.semgrepPath, "Semgrep JSON", scannerErrors);
    if (payload) {
      findings.push(...extractSemgrepFindings(payload));
    }
  }
  if (options.trivyPath) {
    const payload = await readJsonRequired(options.trivyPath, "Trivy JSON", scannerErrors);
    if (payload) {
      findings.push(...extractTrivyFindings(payload));
    }
  }
  if (options.slitherPath) {
    const payload = await readJsonRequired(options.slitherPath, "Slither JSON", scannerErrors);
    if (payload) {
      findings.push(...extractSlitherFindings(payload));
    }
  }

  if (!options.semgrepPath && !options.trivyPath && !options.slitherPath) {
    scannerErrors.push("No scanner report input specified");
  }

  const result = evaluateGate({
    policy,
    findings,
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

const isCli = import.meta.url === `file://${path.resolve(process.argv[1] || "")}`;
if (isCli) {
  main().catch((err) => {
    process.stderr.write(`[evaluate-security-gate] failed: ${err.message}\n`);
    process.exit(1);
  });
}
