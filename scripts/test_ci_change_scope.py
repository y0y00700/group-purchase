import importlib.util
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


SCRIPT = Path(__file__).resolve().with_name("ci-change-scope.py")
spec = importlib.util.spec_from_file_location("ci_change_scope", SCRIPT)
ci = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ci)


class CheckSelectionTests(unittest.TestCase):
    def test_selects_only_the_relevant_default_checks(self):
        cases = [
            (["README.md", "Docs/diagrams/current.svg", "Docs/diagrams/current.mmd", "Docs/ci.md"],
             (False, False, False, "docs-only")),
            (["frontend/src/App.tsx", "frontend/e2e/flow.spec.ts", "frontend/package-lock.json",
              "frontend/.nvmrc", "frontend/vite.config.ts", "Docs/ci.md"],
             (True, False, False, "frontend-only")),
            (["services/member-service/src/test/MemberTest.java", "infrastructure/api-gateway/src/main/resources/config.yml",
              "services/payment-service/build.gradle", "settings.gradle", "gradlew.bat", "gradle/wrapper/gradle-wrapper.jar"],
             (False, True, False, "backend-only")),
            (["frontend/index.html", "build.gradle"], (True, True, False, "frontend-and-backend")),
            (["compose.yml", "frontend/src/App.tsx"], (True, True, True, "compose-changed")),
            (["infrastructure/verification/compose-020.yml"], (True, True, True, "compose-changed")),
            (["infrastructure/pg-mock/compose-verification.yml"], (True, True, True, "compose-changed")),
            ([], (True, True, True, "empty-diff")),
        ]
        for paths, expected in cases:
            with self.subTest(paths=paths):
                self.assertEqual(expected, ci.select_checks(paths))

    def test_common_and_unclassified_paths_select_both_checks(self):
        for path in (
            ".github/workflows/ci.yml", "config-repo/member-service.yml", "scripts/check-system.py",
            "services/member-service/Dockerfile", "frontend/src/Dockerfile.dev", "frontend/.dockerignore",
            "frontend/nginx.conf", ".env.example", "Docs/archive.zip", "frontend/unknown.config.js",
            "infrastructure/observability/prometheus.yml",
        ):
            with self.subTest(path=path):
                self.assertEqual((True, True, False, "shared-or-unclassified"), ci.select_checks([path]))


class GitDiffTests(unittest.TestCase):
    def setUp(self):
        directory = self.enterContext(tempfile.TemporaryDirectory())
        self.root = Path(directory)
        self.git("init", "--initial-branch=main")
        self.git("config", "user.email", "ci-scope@example.test")
        self.git("config", "user.name", "CI scope test")
        self.git("config", "core.autocrlf", "false")
        self.git("config", "commit.gpgsign", "false")
        self.write("README.md", "# test repository\n")
        self.write("frontend/src/before.ts", "export const value = 1;\n")
        self.base = self.commit()

    def git(self, *args):
        return subprocess.check_output(["git", *args], cwd=self.root).decode("utf-8").strip()

    def write(self, path, content):
        file = self.root / path
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_text(content, encoding="utf-8", newline="\n")

    def commit(self):
        self.git("add", "-A")
        self.git("commit", "--quiet", "--allow-empty", "-m", "test change")
        return self.git("rev-parse", "HEAD")

    def classify(self, base, head):
        output = self.root / ".git" / "github-output"
        result = subprocess.run(
            [sys.executable, str(SCRIPT), "--base", base, "--head", head],
            cwd=self.root, env={**os.environ, "GITHUB_OUTPUT": str(output)},
            capture_output=True, text=True, encoding="utf-8",
        )
        selection = dict(line.split("=", 1) for line in output.read_text(encoding="utf-8").splitlines())
        return result, selection

    def test_compares_from_merge_base_and_keeps_non_ascii_paths(self):
        self.git("branch", "topic")
        self.write("config-repo/main.yml", "main-only: true\n")
        new_base = self.commit()
        self.git("switch", "topic")
        self.write("Docs/검사 안내.md", "# 문서\n")
        head = self.commit()
        result, selection = self.classify(new_base, head)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertEqual({"frontend": "false", "backend": "false", "compose": "false", "reason": "docs-only"}, selection)

    def test_rename_out_of_frontend_uses_the_old_and_new_paths(self):
        target = self.root / "Docs" / "moved.md"
        target.parent.mkdir()
        self.git("mv", "frontend/src/before.ts", "Docs/moved.md")
        result, selection = self.classify(self.base, self.commit())
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertEqual("frontend-only", selection["reason"])

    def test_rename_between_products_selects_both(self):
        target = self.root / "services/example/src/moved.ts"
        target.parent.mkdir(parents=True)
        self.git("mv", "frontend/src/before.ts", "services/example/src/moved.ts")
        result, selection = self.classify(self.base, self.commit())
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertEqual("frontend-and-backend", selection["reason"])

    def test_docs_whitespace_error_fails_the_scope_job(self):
        self.write("README.md", "# trailing whitespace \n")
        result, selection = self.classify(self.base, self.commit())
        self.assertNotEqual(0, result.returncode)
        self.assertIn("trailing whitespace", result.stdout)
        self.assertEqual("docs-only", selection["reason"])

    def test_unavailable_comparison_and_empty_diff_select_all_default_checks(self):
        for base, reason in (("0" * 40, "comparison-unavailable"), ("", "comparison-unavailable"),
                             (self.base, "empty-diff")):
            with self.subTest(reason=reason, base=base):
                output = self.root / ".git" / "github-output"
                output.unlink(missing_ok=True)
                result, selection = self.classify(base, self.base)
                self.assertEqual(0, result.returncode, result.stdout + result.stderr)
                self.assertEqual({"frontend": "true", "backend": "true", "compose": "true", "reason": reason}, selection)
