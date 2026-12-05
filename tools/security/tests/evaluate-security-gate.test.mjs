import test from "node:test";
import assert from "node:assert/strict";

import {
  evaluateGate,
  extractSemgrepFindings,
  extractSlitherFindings,
  extractTrivyFindings,
  renderMarkdown,
} from "../scripts/evaluate-security-gate.mjs";

const POLICY = {
  schemaVersion: "1.0.0",
  mode: "enforce",
  blockingSeverities: {
    semgrep: ["CRITICAL", "HIGH"],
    trivy: ["CRITICAL", "HIGH"],
    slither: ["HIGH"],
  },
  exceptions: [],
};

const NOW = new Date("2026-12-05T12:00:00Z");

test("passes when only informational/medium findings are present", () => {
  const findings = [
    ...extractSemgrepFindings({
      results: [{ check_id: "rule.med", path: "src/App.java", extra: { severity: "WARNING" } }],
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

  const result = evaluateGate({ policy: POLICY, findings, scannerErrors: [], modeOverride: "", now: NOW });
  assert.equal(result.passed, true);
  assert.equal(result.totals.blockingViolations, 0);
});

test("fails closed on unexempted HIGH/CRITICAL findings across scanners", () => {
  const findings = [
    ...extractTrivyFindings({
      Results: [
        {
          Target: "pom.xml",
          Vulnerabilities: [{ VulnerabilityID: "CVE-2026-0001", PkgName: "foo", Severity: "CRITICAL", Title: "rce" }],
        },
      ],
    }),
    ...extractSlitherFindings({
      results: {
        detectors: [
          {
            check: "reentrancy-eth",
            impact: "High",
            description: "reentrancy",
            elements: [{ source_mapping: { filename_relative: "Sharing.sol" } }],
          },
        ],
      },
    }),
  ];

  const result = evaluateGate({ policy: POLICY, findings, scannerErrors: [], modeOverride: "", now: NOW });
  assert.equal(result.passed, false);
  assert.equal(result.totals.blockingViolations, 2);
  assert.match(renderMarkdown(result), /Verdict: \*\*FAIL\*\*/);
});

test("allows active time-bounded exception and fails closed once expired", () => {
  const policyWithException = {
    ...POLICY,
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
    policy: policyWithException,
    findings,
    scannerErrors: [],
    modeOverride: "",
    now: new Date("2026-12-05T12:00:00Z"),
  });
  assert.equal(activeResult.passed, true);
  assert.equal(activeResult.totals.exemptedFindings, 1);

  const expiredResult = evaluateGate({
    policy: policyWithException,
    findings,
    scannerErrors: [],
    modeOverride: "",
    now: new Date("2026-12-11T00:00:00Z"),
  });
  assert.equal(expiredResult.passed, false);
  assert.equal(expiredResult.totals.invalidOrExpiredExceptions, 1);
  assert.equal(expiredResult.totals.blockingViolations, 1);
});

test("fails closed on malformed exception or missing scanner input in enforce mode", () => {
  const malformedPolicy = {
    ...POLICY,
    exceptions: [{ id: "EX-BAD", scanner: "semgrep", ruleId: "r1" }],
  };
  const result = evaluateGate({
    policy: malformedPolicy,
    findings: [],
    scannerErrors: ["Semgrep JSON missing"],
    modeOverride: "",
    now: NOW,
  });
  assert.equal(result.passed, false);
  assert.equal(result.totals.invalidOrExpiredExceptions, 1);
  assert.equal(result.totals.scannerErrors, 1);

  const observeOverride = evaluateGate({
    policy: malformedPolicy,
    findings: [],
    scannerErrors: ["Semgrep JSON missing"],
    modeOverride: "observe",
    now: NOW,
  });
  assert.equal(observeOverride.passed, true);
});
