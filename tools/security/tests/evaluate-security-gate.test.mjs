import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs/promises";
import path from "node:path";

import {
  escapeMarkdownCell,
  evaluateGate,
  extractSemgrepFindings,
  extractSlitherFindings,
  extractTrivyFindings,
  normalizeSeverity,
  parseArgs,
  renderMarkdown,
} from "../scripts/evaluate-security-gate.mjs";

const NOW = new Date("2026-12-05T12:00:00Z");

async function loadCheckedInPolicy() {
  const policyPath = path.resolve("tools/security/security-gate-policy.json");
  return JSON.parse(await fs.readFile(policyPath, "utf8"));
}

test("checked-in policy passes when only medium/informational findings are present", async () => {
  const policy = await loadCheckedInPolicy();
  const findings = [
    ...extractSemgrepFindings({
      results: [{ check_id: "rule.med", path: "src/App.java", extra: { severity: "WARNING" } }],
      errors: [],
    }),
    ...extractSlitherFindings({
      results: {
        detectors: [
          {
            check: "solc-version",
            impact: "Medium",
            description: "old pragma",
            elements: [{ source_mapping: { filename_relative: "Storage.sol" } }],
          },
        ],
      },
    }),
  ];

  const result = evaluateGate({
    policy,
    findings,
    activeScanners: ["semgrep", "slither"],
    scannerErrors: [],
    modeOverride: "",
    now: NOW,
  });
  assert.equal(result.passed, true);
  assert.equal(result.totals.blockingViolations, 0);
});

test("fails closed on CRITICAL Slither and Trivy findings even if only HIGH threshold is listed", async () => {
  const highOnlyPolicy = {
    schemaVersion: "1.0.0",
    mode: "enforce",
    blockingSeverities: {
      semgrep: ["HIGH"],
      trivy: ["HIGH"],
      slither: ["HIGH"],
    },
    exceptions: [],
  };
  const findings = [
    ...extractTrivyFindings({
      Results: [
        {
          Target: "pom.xml",
          Vulnerabilities: [{ VulnerabilityID: "CVE-2026-0001", PkgName: "foo", Severity: "CRITICAL", Title: "a\\b|c" }],
        },
      ],
    }),
    ...extractSlitherFindings({
      results: {
        detectors: [
          {
            check: "reentrancy-eth",
            impact: "Critical",
            description: "critical reentrancy",
            elements: [{ source_mapping: { filename_relative: "Sharing.sol" } }],
          },
        ],
      },
    }),
  ];

  const result = evaluateGate({
    policy: highOnlyPolicy,
    findings,
    activeScanners: ["trivy", "slither"],
    scannerErrors: [],
    modeOverride: "",
    now: NOW,
  });
  assert.equal(result.passed, false);
  assert.equal(result.totals.blockingViolations, 2);
  const md = renderMarkdown(result);
  assert.match(md, /Verdict: \*\*FAIL\*\*/);
  assert.match(md, /a\\\\b\\\|c/);
  assert.equal(escapeMarkdownCell("a\\|b"), "a\\\\\\|b");
});

test("allows active time-bounded exception, rejects expired or wildcard ruleId exceptions", async () => {
  const policy = await loadCheckedInPolicy();
  const withActive = {
    ...policy,
    exceptions: [
      {
        id: "EX-001",
        scanner: "trivy",
        ruleId: "CVE-2026-9999",
        target: "pom.xml",
        reason: "Upstream patch pending",
        owner: "security-team",
        expiresAt: "2026-12-10T00:00:00Z",
      },
    ],
  };

  const findings = extractTrivyFindings({
    Results: [
      {
        Target: "pom.xml",
        Vulnerabilities: [{ VulnerabilityID: "CVE-2026-9999", PkgName: "lib", Severity: "HIGH", Title: "issue" }],
      },
    ],
  });

  const activeResult = evaluateGate({
    policy: withActive,
    findings,
    activeScanners: ["trivy"],
    scannerErrors: [],
    modeOverride: "",
    now: NOW,
  });
  assert.equal(activeResult.passed, true);
  assert.equal(activeResult.totals.exemptedFindings, 1);

  const expiredResult = evaluateGate({
    policy: withActive,
    findings,
    activeScanners: ["trivy"],
    scannerErrors: [],
    modeOverride: "",
    now: new Date("2026-12-11T00:00:00Z"),
  });
  assert.equal(expiredResult.passed, false);
  assert.equal(expiredResult.totals.invalidOrExpiredExceptions, 1);
  assert.equal(expiredResult.totals.blockingViolations, 1);

  const wildcardPolicy = {
    ...policy,
    exceptions: [
      {
        id: "EX-WILD",
        scanner: "trivy",
        ruleId: "*",
        target: "*",
        reason: "broad",
        owner: "sec",
        expiresAt: "2026-12-10T00:00:00Z",
      },
    ],
  };
  const wildcardResult = evaluateGate({
    policy: wildcardPolicy,
    findings,
    activeScanners: ["trivy"],
    scannerErrors: [],
    modeOverride: "",
    now: NOW,
  });
  assert.equal(wildcardResult.passed, false);
  assert.equal(wildcardResult.totals.invalidOrExpiredExceptions, 1);
  assert.equal(wildcardResult.totals.blockingViolations, 1);
});

test("accepts zero-finding Slither and Trivy payloads while rejecting scan errors and malformed payloads", async () => {
  assert.deepEqual(extractSlitherFindings({ success: true, error: null, results: {} }), []);
  assert.throws(
    () => extractSlitherFindings({ success: false, error: "solc failed", results: {} }),
    /scan error/i,
  );
  assert.deepEqual(extractTrivyFindings({ SchemaVersion: 2 }), []);

  const policy = await loadCheckedInPolicy();
  const unknownAndSecrets = extractTrivyFindings({
    Results: [
      {
        Target: "Dockerfile",
        Vulnerabilities: [{ VulnerabilityID: "CVE-UNKNOWN", PkgName: "pkg", Severity: "UNKNOWN", Title: "unknown sev" }],
        Secrets: [{ RuleID: "aws-secret", Severity: "HIGH", Title: "leaked secret" }],
        Misconfigurations: [{ ID: "AVD-DS-0001", Severity: "CRITICAL", Title: "root user" }],
      },
    ],
  });
  const failClosedResult = evaluateGate({
    policy,
    findings: unknownAndSecrets,
    activeScanners: ["trivy"],
    scannerErrors: [],
    modeOverride: "",
    now: NOW,
  });
  assert.equal(failClosedResult.passed, false);
  assert.equal(failClosedResult.totals.blockingViolations, 3);
  assert.throws(() => extractSemgrepFindings({ results: [], errors: [{ message: "parse err" }] }), /scan error/i);
  assert.throws(() => extractTrivyFindings({}), /Results/);
  assert.throws(() => extractSlitherFindings({}), /detectors/);
  assert.throws(() => parseArgs(["--unknown"]), /Unknown/);
  assert.equal(normalizeSeverity("ERROR"), "HIGH");
  assert.equal(normalizeSeverity("unexpected"), "UNKNOWN");

  const missingScannerPolicy = { ...policy, blockingSeverities: {} };
  const result = evaluateGate({
    policy: missingScannerPolicy,
    findings: [],
    activeScanners: ["semgrep"],
    scannerErrors: ["Semgrep JSON missing"],
    modeOverride: "",
    now: NOW,
  });
  assert.equal(result.passed, false);
  assert.equal(result.totals.scannerErrors, 2);

  const observeOverride = evaluateGate({
    policy: missingScannerPolicy,
    findings: [],
    activeScanners: ["semgrep"],
    scannerErrors: ["Semgrep JSON missing"],
    modeOverride: "observe",
    now: NOW,
  });
  assert.equal(observeOverride.passed, true);
  assert.match(renderMarkdown(observeOverride), /OBSERVE \(NON-BLOCKING VIOLATIONS PRESENT\)/);
});
