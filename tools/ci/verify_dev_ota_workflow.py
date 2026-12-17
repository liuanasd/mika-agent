"""C01-1 static gate: dev-ota workflow must split build/publish with a serial
concurrency lock, an 8g Kotlin daemon heap, warm build caches and build timing.

Run via: bash MIKA_V4.4/08_TEST_CASES/TEST_RUNNER_GUARDS.sh py tools/ci verify_dev_ota_workflow 2
"""
import pathlib
import unittest

import yaml

# Resolve from this file so the guard (which cds into tools/ci) still finds the workflow.
WF = pathlib.Path(__file__).resolve().parents[2] / ".github" / "workflows" / "dev-ota.yml"


class TestDevOtaWorkflowSplit(unittest.TestCase):
    def setUp(self):
        self.raw = WF.read_text(encoding="utf-8")
        self.doc = yaml.safe_load(self.raw)

    def test_concurrency_and_split_jobs(self):
        self.assertIn("concurrency", self.doc)
        self.assertFalse(self.doc["concurrency"]["cancel-in-progress"])
        jobs = self.doc["jobs"]
        self.assertIn("build_dev_apk", jobs)
        self.assertIn("publish_dev_ota", jobs)
        self.assertEqual(jobs["publish_dev_ota"]["needs"], "build_dev_apk")

    def test_kotlin_heap_8g_and_cache(self):
        self.assertIn("-Xmx8g", self.raw)
        self.assertIn("--build-cache", self.raw)
        self.assertIn("build_seconds", self.raw)

    def test_rolling_gradle_outputs_are_saved_before_signing(self):
        steps = self.doc["jobs"]["build_dev_apk"]["steps"]
        restore, save = (next(s for s in steps if s.get("uses") == f"actions/cache/{m}@v4")
                         for m in ("restore", "save"))
        self.assertEqual(restore["with"]["path"], "~/.gradle/caches/build-cache-1")
        self.assertEqual(save["with"]["path"], restore["with"]["path"])
        self.assertIn("github.sha", restore["with"]["key"])
        self.assertIn("steps.ver.outputs.code", restore["with"]["key"])
        self.assertNotIn("hashFiles", restore["with"]["key"])
        self.assertNotIn("github.sha", restore["with"]["restore-keys"])
        self.assertEqual(save["with"]["key"], "${{ steps.gradle_compile_cache.outputs.cache-primary-key }}")
        self.assertIn("cache-hit != 'true'", save["if"])
        compile_step = next(s for s in steps if s.get("id") == "compile")
        signing = next(s for s in steps if "KEYSTORE_B64" in s.get("env", {}))
        self.assertIn(":app:compileDebugKotlin", compile_step["run"])
        self.assertNotIn("assemble", compile_step["run"])
        self.assertNotIn("signing.", compile_step["run"])
        self.assertTrue(steps.index(restore) < steps.index(compile_step) < steps.index(save) < steps.index(signing))
        for step in steps:
            if step.get("uses", "").startswith("actions/cache@"):
                paths = step["with"]["path"].splitlines()
                for p in paths:
                    self.assertIn(p.strip(), ("/usr/local/lib/android/sdk", "~/.gradle/caches/modules-2",
                                              "~/.gradle/wrapper", "app/.cxx", "core/.cxx"))
        setup = next(s for s in steps if s.get("uses") == "gradle/actions/setup-gradle@v6")
        self.assertEqual(setup["with"]["cache-provider"], "external")

    def test_full_source_stamp_is_built_and_read_from_the_apk(self):
        steps = self.doc["jobs"]["build_dev_apk"]["steps"]
        stamp = next(s for s in steps if s.get("name", "").startswith("Stamp the exact source "))
        self.assertIn('test "$(git rev-parse --verify HEAD)" = "$GITHUB_SHA"', stamp["run"])
        self.assertIn('test -z "$(git status --porcelain)"', stamp["run"])
        self.assertIn('app/src/debug/assets/mika-build/git_sha.txt', stamp["run"])
        assemble = next(s for s in steps if s.get("id") == "build")
        verify = next(s for s in steps if s.get("id") == "pkg")
        self.assertIn('unzip -p "dist/${NAME}" assets/mika-build/git_sha.txt', verify["run"])
        self.assertIn('= "$GITHUB_SHA"', verify["run"])
        self.assertTrue(steps.index(stamp) < steps.index(assemble) < steps.index(verify))


    def test_public_build_does_not_inject_private_endpoints_or_touch_production(self):
        jobs = self.doc["jobs"]
        steps = jobs["verify_relay_first"]["steps"]
        preflight = next(s for s in steps if s.get("name", "").startswith("Require explicit Dev"))
        first_ssh = next(s for s in steps if s.get("name", "").startswith("Configure pinned deployment"))
        live = next(s for s in steps if s.get("name", "").startswith("Verify the deployed compatible"))
        for step in (preflight, first_ssh, live):
            self.assertIn("inputs.publish", step["if"])
        self.assertLess(steps.index(preflight), steps.index(first_ssh))
        self.assertIn('"$REPO_VISIBILITY" != private', preflight["run"])
        self.assertIn("github.event.repository.visibility == 'private'", jobs["publish_dev_ota"]["if"])
        for step in (s for s in jobs["build_dev_apk"]["steps"] if s.get("id") in ("compile", "build")):
            for key in ("MIKA_CLOUD_API_ORIGIN", "MIKA_CLOUD_DIRECT_ORIGIN",
                        "MIKA_MCP_RELAY_ORIGIN", "MIKA_VPS_UPDATE_BASE"):
                value = step["env"][key]
                self.assertIn("github.event.repository.visibility == 'private' && inputs.publish", value)
                self.assertIn("secrets." + key, value)
            self.assertIn("CACHE_FLAG=--no-build-cache", step["run"])
        release = WF.with_name("release-apk.yml").read_text(encoding="utf-8")
        self.assertNotIn("MIKA_VPS_UPDATE_BASE", release)


if __name__ == "__main__":
    unittest.main()
