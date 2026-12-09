import importlib.util
import io
import os
import json
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

spec = importlib.util.spec_from_file_location(
    "release_cohort", Path(__file__).resolve().parents[1] / "scripts" / "release_cohort.py"
)
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)


class ReleaseCohortTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        original = Path.cwd()
        os.chdir(self.directory.name)
        self.addCleanup(os.chdir, original)
        for args in [("init", "-q"), ("config", "user.name", "Test"), ("config", "user.email", "test@example.test")]:
            subprocess.run(["git", *args], check=True)
        Path("source.txt").write_text("original")
        subprocess.run(["git", "add", "source.txt"], check=True)
        subprocess.run(["git", "commit", "-qm", "Source"], check=True)
        self.source = module.run("git", "rev-parse", "HEAD").stdout.strip()

    def test_same_dev_cohort_has_unique_pypi_and_maven_versions(self):
        tag = "v1.6.0-dev.20261021.123456Z"
        self.assertEqual(module.package_version(tag, "python", "main"), "1.6.0.dev20261021123456")
        self.assertEqual(module.package_version(tag, "java", "main"), tag[1:].replace("-dev.", "-alpha."))
        self.assertEqual(module.package_version(tag, "go", "main"), tag[1:])

    def test_channel_branch_and_version_validation(self):
        for tag, ref in [
            ("v1.6.0", "main"),
            ("v1.6.0-dev.20261021.123456Z", "release/1.5"),
            ("v1.6.0-dev.20261021.123456Z", "feat-sdk"),
            ("v1.6.0", "release/1.5"),
            ("v1.6.0-dev", "main"),
            ("v01.6.0", "release/01.6"),
            ("v1.6.0;echo bad", "release/1.6"),
        ]:
            with self.subTest(tag=tag, ref=ref), self.assertRaises(ValueError):
                module.package_version(tag, "go", ref)
        self.assertEqual(module.package_version("v1.6.0", "java", "release/1.6"), "1.6.0")
        self.assertEqual(
            module.package_version("v1.6.0-dev.20261021.123456Z", "java", "release/1.6"),
            "1.6.0-alpha.20261021.123456Z",
        )

    def test_release_workflow_runs_its_own_release_script(self):
        # The source being released must not supply the script that decides whether and where it is released.
        workflow = (Path(__file__).resolve().parents[1] / ".github" / "workflows" / "release.yaml").read_text()
        calls = [
            line for line in workflow.splitlines()
            if "python" in line and "release_cohort.py" in line and "unittest" not in line
        ]
        self.assertTrue(calls)
        for line in calls:
            self.assertIn('"$RELEASE_TOOLS/release_cohort.py"', line)

    def test_source_must_be_on_the_dispatched_branch(self):
        module.run("git", "update-ref", "refs/remotes/origin/main", self.source)
        module.check_on_branch(self.source, "main")
        module.run("git", "checkout", "-qb", "unreviewed")
        Path("source.txt").write_text("changed")
        module.run("git", "commit", "-qam", "Unreviewed")
        unreviewed = module.run("git", "rev-parse", "HEAD").stdout.strip()
        with self.assertRaisesRegex(ValueError, "is not on main"):
            module.check_on_branch(unreviewed, "main")
        with self.assertRaisesRegex(ValueError, "is not on release/1.7"):
            module.check_on_branch(self.source, "release/1.7")
        # The branch moving on after dispatch doesn't admit a commit that wasn't on the dispatched revision.
        module.run("git", "update-ref", "refs/remotes/origin/main", unreviewed)
        module.check_on_branch(self.source, "main", dispatched=self.source)
        with self.assertRaisesRegex(ValueError, "is not on main"):
            module.check_on_branch(unreviewed, "main", dispatched=self.source)

    def test_existing_tag_can_be_resumed_but_never_repointed(self):
        self.assertFalse(module.check_tag("v1.6.0", self.source))
        module.run("git", "tag", "v1.6.0")
        self.assertTrue(module.check_tag("v1.6.0", self.source))
        with self.assertRaises(ValueError):
            module.check_tag("v1.6.0", "b" * 40)
        with patch.object(module, "run", wraps=module.run) as run:
            module.tag_source("v1.6.0", self.source)
            self.assertFalse(any(call.args[0] == "gh" for call in run.call_args_list))

    def test_publisher_stamps_working_metadata_without_a_version_commit(self):
        Path("pom.xml").write_text("<project>\n    <version>1.6.0-SNAPSHOT</version>\n</project>\n")
        Path("pyproject.toml").write_text('[project]\nversion = "1.6.0.dev0"\n')
        module.stamp("1.6.0-dev.20261021.123456Z", "java")
        module.stamp("1.6.0.dev20261021123456", "python")
        self.assertIn("1.6.0-dev.20261021.123456Z", Path("pom.xml").read_text())
        self.assertIn("1.6.0.dev20261021123456", Path("pyproject.toml").read_text())
        self.assertEqual(module.run("git", "rev-parse", "HEAD").stdout.strip(), self.source)

    def test_github_release_uses_only_the_verified_source_tag(self):
        workflow = (Path(__file__).resolve().parents[1] / ".github/workflows/release.yaml").read_text()
        block = workflow.split("      - name: Create or resume GitHub release", 1)[1].split("        run: |\n", 1)[1]
        command = "\n".join(line[10:] for line in block.splitlines())
        remote = Path(self.directory.name) / "remote.git"
        module.run("git", "init", "--bare", "-q", str(remote))
        module.run("git", "remote", "add", "origin", str(remote))
        tag = "v1.6.0-dev.20261021.123456Z"
        module.run("git", "tag", "-a", "-m", "Release", tag)
        module.run("git", "push", "-q", "origin", "refs/tags/" + tag)
        binary = Path(self.directory.name) / "bin"
        binary.mkdir()
        executable = binary / "gh"
        executable.write_text(
            "#!/usr/bin/env python3\n"
            "import json, os, pathlib, sys\n"
            "args = sys.argv[1:]\n"
            "if args[:2] == ['release', 'view']: sys.exit(0 if os.environ.get('EXISTING_RELEASE') else 1)\n"
            "assert args[:2] == ['release', 'create']\n"
            "pathlib.Path('github-release-args.json').write_text(json.dumps(args))\n"
        )
        executable.chmod(0o755)
        env = dict(os.environ, PATH=str(binary) + os.pathsep + os.environ["PATH"],
                   RELEASE_VERSION=tag, SOURCE_SHA=self.source, MARK_PRERELEASE="false")
        subprocess.run(["bash", "-e", "-o", "pipefail", "-c", command], env=env, check=True,
                       capture_output=True, text=True)
        args = json.loads(Path("github-release-args.json").read_text())
        self.assertIn("--verify-tag", args)
        self.assertIn("--prerelease", args)
        self.assertNotIn("--target", args)
        Path("github-release-args.json").unlink()
        env["EXISTING_RELEASE"] = "true"
        subprocess.run(["bash", "-e", "-o", "pipefail", "-c", command], env=env, check=True,
                       capture_output=True, text=True)
        self.assertFalse(Path("github-release-args.json").exists())
        env["SOURCE_SHA"] = "b" * 40
        result = subprocess.run(["bash", "-e", "-o", "pipefail", "-c", command], env=env,
                                capture_output=True, text=True)
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse(Path("github-release-args.json").exists())

    def test_registry_version_cannot_be_claimed_without_source_tag(self):
        with patch.object(module, "urlopen", side_effect=lambda *_args, **_kwargs: io.BytesIO(b"{}")):
            with self.assertRaises(ValueError):
                module.already_published("v1.6.0", "1.6.0", "python", self.source)
            module.run("git", "tag", "v1.6.0")
            self.assertTrue(module.already_published("v1.6.0", "1.6.0", "python", self.source))

    def test_registry_urls_check_the_requested_maven_repository(self):
        prefix = "io/vertesia/vertesia-client/1.7.0/vertesia-client-1.7.0"
        files = [".pom", ".pom.asc", ".jar.asc", "-sources.jar.asc", "-javadoc.jar.asc"]
        self.assertEqual(module.registry_urls("1.7.0", "java"), [f"{module.MAVEN_CENTRAL}/{prefix}{f}" for f in files])
        self.assertEqual(
            module.registry_urls("1.7.0", "java", "https://example.test/maven-releases/"),
            [f"https://example.test/maven-releases/{prefix}{f}" for f in files],
        )
        with self.assertRaises(ValueError):
            module.registry_urls("1.7.0", "python", "https://example.test/maven-releases")

    def test_partly_published_maven_version_fails_the_check(self):
        def partial(url, **_kwargs):
            if url.endswith("-javadoc.jar.asc"):
                raise module.HTTPError(url, 404, "Not Found", {}, None)
            return io.BytesIO(b"")

        module.run("git", "tag", "v1.7.0")
        with patch.object(module, "urlopen", side_effect=partial):
            with self.assertRaisesRegex(ValueError, "only partly published"):
                module.already_published("v1.7.0", "1.7.0", "java", self.source)

    def test_unpublished_maven_version_is_not_claimed(self):
        def missing(url, **_kwargs):
            raise module.HTTPError(url, 404, "Not Found", {}, None)

        with patch.object(module, "urlopen", side_effect=missing):
            self.assertFalse(module.already_published("v1.7.0", "1.7.0", "java", self.source))


if __name__ == "__main__":
    unittest.main()
