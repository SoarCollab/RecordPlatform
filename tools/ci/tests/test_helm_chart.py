from __future__ import annotations

import unittest
from pathlib import Path


PROJECT_ROOT = Path(__file__).resolve().parents[3]
CHART_DIR = PROJECT_ROOT / "deploy/helm/record-platform"
TEMPLATES_DIR = CHART_DIR / "templates"


class HelmChartContractTest(unittest.TestCase):
    """Validate structure and cloud-native guardrails for the RecordPlatform Helm chart."""

    def test_required_chart_files_and_templates_exist(self) -> None:
        required_files = (
            "Chart.yaml",
            "values.yaml",
            "values-prod.yaml",
            "templates/_helpers.tpl",
            "templates/serviceaccount.yaml",
            "templates/configmap.yaml",
            "templates/external-secret.yaml",
            "templates/pvc-fisco.yaml",
            "templates/deployment-backend.yaml",
            "templates/deployment-storage.yaml",
            "templates/deployment-fisco.yaml",
            "templates/deployment-frontend.yaml",
            "templates/deployment-web-verifier.yaml",
            "templates/service-backend.yaml",
            "templates/service-storage.yaml",
            "templates/service-fisco.yaml",
            "templates/service-frontend.yaml",
            "templates/service-web-verifier.yaml",
            "templates/pdb.yaml",
            "templates/hpa.yaml",
            "templates/ingress.yaml",
            "templates/NOTES.txt",
        )
        for rel_path in required_files:
            with self.subTest(path=rel_path):
                self.assertTrue((CHART_DIR / rel_path).is_file())

    def test_values_enforce_non_root_and_prod_enables_redis_nonce_store(self) -> None:
        values = (CHART_DIR / "values.yaml").read_text(encoding="utf-8")
        prod_values = (CHART_DIR / "values-prod.yaml").read_text(encoding="utf-8")

        self.assertIn("runAsNonRoot: true", values)
        self.assertIn("runAsUser: 10001", values)
        self.assertIn("fsGroup: 10001", values)
        self.assertIn("runAsUser: 101", values)
        self.assertIn("tmpSizeLimit: 10Gi", values)
        self.assertIn("readOnlyRootFilesystem: true", values)
        self.assertIn("allowPrivilegeEscalation: false", values)
        self.assertIn("nonceStoreType: redis", values)
        self.assertIn("enabled: true", prod_values)
        self.assertIn("nonceStoreType: redis", prod_values)

    def test_deployments_define_probes_and_required_prod_runtime_env(self) -> None:
        for deployment_name in (
            "deployment-backend.yaml",
            "deployment-storage.yaml",
            "deployment-fisco.yaml",
        ):
            content = (TEMPLATES_DIR / deployment_name).read_text(encoding="utf-8")
            with self.subTest(template=deployment_name):
                self.assertIn("startupProbe:", content)
                self.assertIn("livenessProbe:", content)
                self.assertIn("readinessProbe:", content)
                self.assertIn("terminationGracePeriodSeconds:", content)
                self.assertIn("checksum/config:", content)

        backend = (TEMPLATES_DIR / "deployment-backend.yaml").read_text(encoding="utf-8")
        fisco = (TEMPLATES_DIR / "deployment-fisco.yaml").read_text(encoding="utf-8")
        configmap = (TEMPLATES_DIR / "configmap.yaml").read_text(encoding="utf-8")
        ext_secret = (TEMPLATES_DIR / "external-secret.yaml").read_text(encoding="utf-8")
        self.assertIn("SSL_ENABLED", backend)
        self.assertIn("SNOWFLAKE_WORKER_ID", backend)
        self.assertIn("type: Recreate", fisco)
        self.assertIn("fisco.persistence.enabled must be true", fisco)
        self.assertIn("LOG_PATH", configmap)
        self.assertIn("SPRING_RABBITMQ_HOST", configmap)
        self.assertIn("S3_ACCESS_KEY", ext_secret)

    def test_test_workflow_validates_helm_chart(self) -> None:
        workflow = (PROJECT_ROOT / ".github/workflows/test.yml").read_text(encoding="utf-8")
        self.assertIn("'deploy/**'", workflow)
        self.assertIn("helm lint deploy/helm/record-platform", workflow)
        self.assertIn("helm template record-platform deploy/helm/record-platform", workflow)


if __name__ == "__main__":
    unittest.main()
