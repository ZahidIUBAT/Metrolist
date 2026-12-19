"""Test platform selection and release verification without hosted runners."""

from contextlib import chdir
import os
from pathlib import Path
import json
import subprocess
import sys
import tempfile
import textwrap
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / ".github/scripts"))
import ci_paths
import release_verification as release


class PathSelectionTest(unittest.TestCase):
    def test_platform_sources_and_workflows_select_their_platform(self):
        for path in ("androidApp/src/Test.kt", "shared/src/androidMain/Test.kt",
                     ".github/workflows/reusable-android-build.yml"):
            with self.subTest(path=path):
                result = ci_paths.classify([path])
                self.assertTrue(result["android"])

    def test_repository_sources_select_only_the_repository_check(self):
        for path in ("docs/checks.md", "scripts/check_translation_mechanics.py", ".githooks/pre-commit"):
            with self.subTest(path=path):
                result = ci_paths.classify([path])
                self.assertTrue(result["repository"])
                self.assertFalse(result["android"])

    def test_shared_sources_cover_android(self):
        for path in ("shared/src/commonMain/Player.kt", "shared/src/commonTest/PlayerTest.kt"):
            with self.subTest(path=path):
                result = ci_paths.classify([path])
                self.assertTrue(result["android"] and result["repository"])
        result = ci_paths.classify(["shared/src/jvmSharedMain/Http.kt"])
        self.assertTrue(result["android"])

    def test_global_inputs_and_unknown_paths_select_every_check(self):
        for path in ("gradlew", "gradlew.bat", "gradle.properties", "gradle/libs.versions.toml", "shared/build.gradle.kts",
                     "buildSrc/src/main/kotlin/Task.kt", ".github/actions/prepare-ci-gradle/action.yml",
                     ".github/workflows/release.yml", "new-module/src/New.kt"):
            with self.subTest(path=path):
                result = ci_paths.classify([path])
                self.assertTrue(all(result[p] for p in ci_paths.PLATFORMS))

    def test_mixed_documentation_and_android_changes_keep_android(self):
        result = ci_paths.classify(["docs/checks.md", "androidApp/src/Player.kt"])
        self.assertTrue(result["android"])
        self.assertTrue(result["repository"])

    def test_diff_failure_runs_every_check(self):
        with tempfile.TemporaryDirectory() as directory:
            output = Path(directory) / "output"
            result = subprocess.run([sys.executable, str(ROOT / ".github/scripts/ci_paths.py"), "--base", "missing"],
                                    capture_output=True, env={**os.environ, "GITHUB_OUTPUT": str(output)})
            self.assertEqual(result.returncode, 0)
            self.assertIn("android=true", output.read_text())
            self.assertIn("repository=true", output.read_text())


class ReleaseGateTest(unittest.TestCase):
    def setUp(self):
        self.sha = "a" * 40
        self.run = dict(id=12, head_sha=self.sha, head_branch="main", event="push", path=".github/workflows/ci.yml",
                        run_number=7, run_attempt=1, status="completed", conclusion="success", html_url="https://github.com/test/run/12")
        self.job = dict(name="Android / APK", conclusion="success", check_run_url="https://api.github.com/repos/test/repo/check-runs/42",
                        steps=[{"name": "Test Android string generation", "conclusion": "success"}])
        self.check = dict(head_sha=self.sha, status="completed", conclusion="success", app={"slug": "github-actions"})

    def api(self, path):
        if "/check-runs/" in path:
            return [self.check]
        if "/jobs?" in path:
            return [{"jobs": [self.job]}]
        return [{"workflow_runs": [self.run]}]

    def verify(self):
        return release.verify_run("test/repo", self.sha, "ci.yml", "Android / APK", self.api)

    def test_accepts_a_successful_trusted_check(self):
        self.assertEqual(self.verify(), self.run["html_url"])

    def test_rejects_wrong_revision_branch_event_and_workflow(self):
        for key, value in (("head_sha", "b" * 40), ("head_branch", "feature"), ("event", "pull_request"),
                           ("path", ".github/workflows/fake.yml"), ("status", "in_progress"), ("conclusion", "failure")):
            with self.subTest(key=key), patch.dict(self.run, {key: value}):
                with self.assertRaises(ValueError):
                    self.verify()

    def test_rejects_skipped_job_even_if_the_workflow_succeeded(self):
        self.job["conclusion"] = "skipped"
        with self.assertRaisesRegex(ValueError, "required job"):
            self.verify()

    def test_rejects_android_without_verification_steps(self):
        self.job["steps"] = []
        with self.assertRaisesRegex(ValueError, "lacks Android verification"):
            self.verify()

    def test_rejects_check_from_another_revision_or_app(self):
        for change in ({"head_sha": "b" * 40}, {"app": {"slug": "fake"}}, {"conclusion": "skipped"}):
            with patch.dict(self.check, change), self.assertRaises(ValueError):
                self.verify()

    def test_latest_run_must_pass_across_all_api_pages(self):
        failed = {**self.run, "run_number": 8, "conclusion": "failure"}
        with self.assertRaisesRegex(ValueError, "latest run"):
            release.verify_run("test/repo", self.sha, "ci.yml", "Android / APK",
                               lambda _: [{"workflow_runs": [self.run]}, {"workflow_runs": [failed]}])

    def test_no_runs_and_api_errors_fail_closed(self):
        with self.assertRaisesRegex(ValueError, "no trusted"):
            release.verify_run("test/repo", self.sha, "ci.yml", "Android / APK", lambda _: [{"workflow_runs": []}])
        with patch.object(subprocess, "run", return_value=subprocess.CompletedProcess([], 1, "", "secret")):
            with self.assertRaisesRegex(ValueError, "permissions"):
                release.api("test/path")

    def test_non_applicable_workflow_can_be_absent_but_cannot_fail(self):
        self.assertIsNone(release.verify_run("test/repo", self.sha, "ci.yml", "Android / APK",
                                            lambda _: [{"workflow_runs": []}], required=False))
        self.job["conclusion"] = "skipped"
        self.assertIsNone(release.verify_run("test/repo", self.sha, "ci.yml", "Android / APK", self.api, required=False))
        self.run["conclusion"] = "failure"
        with self.assertRaises(ValueError):
            release.verify_run("test/repo", self.sha, "ci.yml", "Android / APK", self.api, required=False)

    def test_caches_keep_credentials_out_and_pull_requests_read_only(self):
        text = (ROOT / ".github/workflows/reusable-android-build.yml").read_text()
        self.assertIn("persist-configuration-cache: 'false'", text)
        self.assertIn("cache-read-only: ${{ inputs.cache-read-only }}", text)

    def test_api_retries_transient_errors_and_never_accepts_missing_evidence(self):
        responses = [subprocess.CompletedProcess([], 1, "", "HTTP 429 rate limit"),
                     subprocess.CompletedProcess([], 0, '[{"workflow_runs": []}]', "")]
        with patch.object(subprocess, "run", side_effect=responses) as call, patch.object(release.time, "sleep") as sleep:
            self.assertEqual(release.api("test/path"), [{"workflow_runs": []}])
            self.assertEqual(call.call_count, 2)
            sleep.assert_called_once_with(2)
        with patch.object(subprocess, "run", return_value=responses[0]), patch.object(release.time, "sleep"):
            with self.assertRaisesRegex(release.ApiError, "rate limits"):
                release.api("test/path")
        with patch.object(subprocess, "run", return_value=subprocess.CompletedProcess([], 0, "invalid JSON", "")):
            with self.assertRaises(release.ApiError):
                release.api("test/path")

    def test_workflow_file_pins_survive_display_name_changes(self):
        for workflow, job in release.CHECKS.values():
            self.assertTrue((ROOT / ".github/workflows" / workflow).is_file(), f"Update CHECKS for renamed workflow {workflow}")
        # Workflow display names do not enter the API path or trust check.
        with patch.dict(self.run, {"name": "Renamed Android verification"}):
            self.assertEqual(self.verify(), self.run["html_url"])

    def test_bump_chain_requires_the_source_change_checks(self):
        with tempfile.TemporaryDirectory() as directory:
            def git(*args):
                return subprocess.check_output(["git", "-C", directory, *args], text=True).strip()
            def commit(message):
                git("add", ".")
                git("-c", "user.name=Test", "-c", "user.email=test@example.invalid", "commit", "-qm", message)
                return git("rev-parse", "HEAD")
            git("init", "-q")
            root = Path(directory)
            (root / "gradle.properties").write_text("appVersion=1.0.0\norg.gradle.caching=true\n")
            commit("base")
            (root / "androidApp").mkdir()
            (root / "androidApp/Player.kt").write_text("code")
            source = commit("fix")
            (root / "gradle.properties").write_text("appVersion=1.0.1\norg.gradle.caching=true\n")
            commit("version")
            (root / "docs").mkdir()
            (root / "docs/changelog.md").write_text("release notes")
            head = commit("notes")
            with chdir(directory):
                self.assertEqual(release.source_commit(head), source)
                selector = subprocess.run([sys.executable, str(ROOT / ".github/scripts/ci_paths.py"), "--base", source, "--head", head], capture_output=True, text=True)
                self.assertEqual(selector.returncode, 0)
                self.assertIn("android=false", selector.stdout)
                self.assertIn("repository=false", selector.stdout)
                (root / "gradle.properties").write_text("appVersion=1.0.1\norg.gradle.caching=false\n")
                config = commit("build configuration")
                self.assertFalse(release.metadata_only(head, config))
                self.assertEqual(release.source_commit(config), config)
                git("-c", "user.name=Test", "-c", "user.email=test@example.invalid", "commit", "-q", "--allow-empty", "-m", "empty")
                empty = git("rev-parse", "HEAD")
                self.assertFalse(release.metadata_only(config, empty))
                self.assertEqual(release.source_commit(empty), empty)
                git("reset", "-q", "--hard", config)
                gh = root / "gh"
                gh.write_text(textwrap.dedent(f'''\
                    #!{sys.executable}
                    import json, os, sys
                    path = sys.argv[-1]
                    if os.environ.get('API_ERROR'):
                        sys.exit(1)
                    if '/workflows/' in path:
                        runs = []
                        if 'ci.yml' in path and 'head_sha={source}' in path:
                            runs = [dict(id=12, head_sha='{source}', head_branch='main', event='push',
                                         path='.github/workflows/ci.yml', run_number=7,
                                         status='completed', conclusion='failure' if os.environ.get('CHECK_FAILED') else 'success',
                                         html_url='https://github.com/test/run/12')]
                        print(json.dumps([dict(workflow_runs=runs)]))
                    elif '/jobs?' in path:
                        print(json.dumps([dict(jobs=[dict(name='Android / APK', conclusion='success',
                            check_run_url='https://api.github.com/repos/test/repo/check-runs/42',
                            steps=[dict(name='Test Android string generation', conclusion='success')]),
                            dict(name='Select checks and repository checks', conclusion='success',
                            check_run_url='https://api.github.com/repos/test/repo/check-runs/43')])]))
                    else:
                        print(json.dumps([dict(head_sha='{source}', status='completed', conclusion='success', app=dict(slug='github-actions'))]))
                    '''))
                gh.chmod(0o755)
                for flag in (None, "CHECK_FAILED", "API_ERROR"):
                    env = {**os.environ, "GITHUB_SHA": head, "GITHUB_REPOSITORY": "test/repo", "PATH": f"{root}:{os.environ['PATH']}"}
                    if flag:
                        env[flag] = "1"
                    result = subprocess.run([sys.executable, str(ROOT / ".github/scripts/release_verification.py")], capture_output=True, text=True, env=env)
                    self.assertEqual(result.returncode, 0 if flag is None else 1, result.stderr)
                    self.assertIn(f"reused from {source}" if flag is None else "Release blocked before packaging", result.stdout + result.stderr)

    def test_release_callers_disable_verification_only_behind_gate(self):
        text = (ROOT / ".github/workflows/release.yml").read_text()
        self.assertIn("run: python3 .github/scripts/release_verification.py", text)
        self.assertIn("checks: read", text)
        self.assertEqual(text.count("run-verification: false"), 2)
        self.assertIn("fetch-depth: 0", text)
        android = (ROOT / ".github/workflows/reusable-android-build.yml").read_text()
        self.assertIn("      run-verification:", android)
        self.assertIn("default: true", android.split("run-verification:", 1)[1].split("type:", 1)[0])


if __name__ == "__main__":
    unittest.main()
