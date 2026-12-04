"""Preserve FORMA CI while keeping the retired PILOT dispatch closed."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parent.parent


class CiEventBoundariesTests(unittest.TestCase):
    def test_product_workflows_do_not_accept_retired_pilot_dispatch(self):
        for name in ("android.yml", "backend-security.yml"):
            with self.subTest(workflow=name):
                source = (ROOT / ".github/workflows" / name).read_text(encoding="utf-8")
                self.assertIn("  push:\n", source)
                self.assertIn("  pull_request:\n", source)
                self.assertIn("  workflow_dispatch:\n", source)
                self.assertNotIn("  repository_dispatch:\n", source)
                self.assertNotIn("github.event.client_payload.head_sha", source)
                self.assertIn("permissions:\n  contents: read\n", source)

    def test_required_product_jobs_remain(self):
        android = (ROOT / ".github/workflows/android.yml").read_text(encoding="utf-8")
        backend = (ROOT / ".github/workflows/backend-security.yml").read_text(encoding="utf-8")
        for expected in ("  verify:", "  instrumentation:", "api: [26, 30, 34]"):
            self.assertIn(expected, android)
        self.assertIn("  backend-security:", backend)
        self.assertIn("test_auth.py test_api_security.py test_rls.py", backend)


if __name__ == "__main__":
    unittest.main()
