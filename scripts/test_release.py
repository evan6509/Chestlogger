"""Release regression tests; GitHub mutations are simulated, never performed."""

import contextlib
import io
import json
import os
from pathlib import Path
from struct import pack
import subprocess
import tempfile
import unittest
from unittest.mock import patch
from zipfile import ZipFile

import publish_release
from server_asset import FILENAME
from release_version import parse_version, select_version
from verify_mod_jar import TARGETS, verify


COMMIT = "a" * 40
OTHER_COMMIT = "b" * 40


def release(tag, target=OTHER_COMMIT, draft=False, prerelease=False):
    return dict(tag_name=tag, target_commitish=target, draft=draft, prerelease=prerelease,
                html_url="https://example.invalid/release", assets=[])


class VersionTests(unittest.TestCase):
    def test_first_release_and_patch_increment(self):
        self.assertEqual(select_version([], COMMIT, {}, "1.0.0"), "1.0.0")
        self.assertEqual(select_version([release("v1.0.0")], COMMIT, {}, "1.0.0"), "1.0.1")

    def test_highest_version_not_api_order(self):
        releases = [release("v1.0.3"), release("v1.0.1"), release("v1.0.2")]
        self.assertEqual(select_version(releases, COMMIT, {}, "1.0.0"), "1.0.4")

    def test_higher_configured_version(self):
        self.assertEqual(select_version([release("v1.0.3")], COMMIT, {}, "2.0.0"), "2.0.0")

    def test_rerun_uses_tag_commit_not_mutable_branch(self):
        releases = [release("v1.0.0", "main"), release("v1.0.1")]
        self.assertEqual(select_version(releases, COMMIT, {"v1.0.0": COMMIT}, "1.0.0"), "1.0.0")
        self.assertEqual(select_version(releases, COMMIT, {}, "1.0.0"), "1.0.2")

    def test_draft_retry_and_reserved_versions(self):
        self.assertEqual(select_version([release("v1.0.0", COMMIT, draft=True)], COMMIT, {}, "1.0.0"), "1.0.0")
        self.assertEqual(select_version([release("v1.0.0", draft=True)], COMMIT, {}, "1.0.0"), "1.0.1")
        self.assertEqual(select_version([], COMMIT, {"v1.0.4": OTHER_COMMIT}, "1.0.0"), "1.0.5")

    def test_prereleases_and_unrelated_tags(self):
        releases = [release("v2.0.0-beta.1", prerelease=True), release("old-release"),
                    release("v2.0.0", prerelease=True)]
        self.assertEqual(select_version(releases, COMMIT, {}, "1.0.0"), "1.0.0")
        # A real tag still reserves its name even if its release is marked prerelease.
        self.assertEqual(select_version(releases, COMMIT, {"v2.0.0": OTHER_COMMIT}, "1.0.0"), "2.0.1")

    def test_wrong_tag_overrides_release_target(self):
        self.assertEqual(select_version([release("v1.0.0", COMMIT)], COMMIT,
                                        {"v1.0.0": OTHER_COMMIT}, "1.0.0"), "1.0.1")

    def test_invalid_versions(self):
        for value in ["1.0", "v1.0.0", "1.0.0-beta", "01.0.0", "1.0.0\n", "", "../1.0.0"]:
            with self.subTest(value=value), self.assertRaises(ValueError):
                parse_version(value)


PROJECT = Path(__file__).resolve().parents[1]
COMMAND = "com/chestlogger/mixin/StorageCommandMixin"
OPERATION = "Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;"
INSTANCE = f"(Lcom/mojang/brigadier/ParseResults;Ljava/lang/String;{OPERATION})V"
STATIC = ("(Lnet/minecraft/commands/CommandSourceStack;Lnet/minecraft/commands/ParseBox$Result;"
          f"Ljava/lang/String;{OPERATION})V")


def class_file(name, methods=(), references=(), *, superclass="java/lang/Object"):
    """Small Java 25 class files with no-op void methods. No compiler or game required."""
    pool = []

    def utf8(value):
        raw = value.encode()
        pool.append(pack(">BH", 1, len(raw)) + raw)
        return len(pool)

    def class_ref(value):
        index = utf8(value)
        pool.append(pack(">BH", 7, index))
        return len(pool)

    this_class = class_ref(name)
    parent = class_ref(superclass)
    for ref in references:
        class_ref(ref)
    # Both descriptors occur in the pool, independent of the declared handler.
    utf8(INSTANCE)
    utf8(STATIC)
    body = pack(">6H", 0x21, this_class, parent, 0, 0, len(methods))
    for method, descriptor, flags in methods:
        body += pack(">4H", flags, utf8(method), utf8(descriptor), 1)
        code = pack(">HHIBHH", 0, 5, 1, 0xb1, 0, 0)  # return
        body += pack(">HI", utf8("Code"), len(code)) + code
    header = pack(">IHHH", 0xcafebabe, 0, 69, len(pool) + 1)
    return header + b"".join(pool) + body + pack(">H", 0)


@contextlib.contextmanager
def edit_jar(path):
    with ZipFile(path) as archive:
        files = {name: archive.read(name) for name in archive.namelist()}
    yield files
    with ZipFile(path, "w") as archive:
        for name, contents in files.items():
            archive.writestr(name, contents)


class JarTests(unittest.TestCase):
    def setUp(self):
        environment = patch.dict(os.environ, CHESTLOGGER_TARGET="26.2")
        environment.start()
        self.addCleanup(environment.stop)

    def fixture(self, folder, embedded=None, include_tests=False, target="26.2", version="1.0.1"):
        jar = Path(folder) / f"chestlogger-csv-{version}+mc{target}.jar"
        resources = PROJECT / "src/main/resources"
        metadata = json.loads((resources / "fabric.mod.json").read_text())
        metadata.update(version=embedded or f"{version}+mc{target}",
                        depends={"minecraft": target, "fabricloader": ">=" + TARGETS[target]["loader"],
                                 "fabric-api": ">=" + TARGETS[target]["api_min"], "java": ">=25"})
        sources = PROJECT / "src/main/java"
        classes = {p.relative_to(sources).with_suffix("").as_posix() for p in sources.rglob("*.java")}
        scope = "com/chestlogger/StorageAudit$Scope"
        classes.update([COMMAND, scope])
        handler = ("chestlogger$command", INSTANCE, 0x02)
        with ZipFile(jar, "w") as archive:
            archive.writestr("fabric.mod.json", json.dumps(metadata))
            for config in metadata["mixins"]:
                archive.writestr(config, (resources / config).read_bytes())
            for name in sorted(classes):
                methods = []
                if name == COMMAND:
                    methods.append(handler)
                elif name == "com/chestlogger/ChestLoggerCsv":
                    methods.append(("onInitialize", "()V", 0x01))
                refs = [scope] if name == "com/chestlogger/StorageAudit" else []
                archive.writestr(name + ".class", class_file(name, methods, refs))
            for name in ["LICENSE", "NOTICE"]:
                archive.writestr(name, b"test fixture")
            if include_tests:
                archive.writestr("com/chestlogger/csv/CsvTests.class", b"test fixture")
        return jar

    def test_installable_jar_and_sources_exclusion(self):
        with tempfile.TemporaryDirectory() as folder:
            jar = self.fixture(folder)
            (Path(folder) / "chestlogger-csv-1.0.1+mc26.2-sources.jar").write_bytes(b"sources fixture")
            self.assertEqual(verify(folder, "1.0.1")[0], jar)

    def test_wrong_embedded_version_and_accidental_tests(self):
        with tempfile.TemporaryDirectory() as folder:
            self.fixture(folder, embedded="1.0.0+mc26.2")
            with self.assertRaisesRegex(ValueError, "embedded version"):
                verify(folder, "1.0.1")
            self.fixture(folder, include_tests=True)
            with self.assertRaisesRegex(ValueError, "Test classes"):
                verify(folder, "1.0.1")

    def test_wrong_game_and_constraints_rejected(self):
        for dependency, value in [("minecraft", "26.3"), ("fabric-api", ">=0.154.2+26.2"),
                                  ("fabricloader", ">=0.1"), ("java", ">=21")]:
            with self.subTest(dependency=dependency), tempfile.TemporaryDirectory() as folder:
                jar = self.fixture(folder)
                with edit_jar(jar) as files:
                    metadata = json.loads(files["fabric.mod.json"])
                    metadata["depends"][dependency] = value
                    files["fabric.mod.json"] = json.dumps(metadata)
                with self.assertRaises(ValueError):
                    verify(folder, "1.0.1")

    def test_required_fabric_declarations(self):
        for field in ("schemaVersion", "environment", "entrypoints", "mixins"):
            with self.subTest(field=field), tempfile.TemporaryDirectory() as folder:
                with edit_jar(self.fixture(folder)) as files:
                    metadata = json.loads(files["fabric.mod.json"])
                    del metadata[field]
                    files["fabric.mod.json"] = json.dumps(metadata)
                with self.assertRaisesRegex(ValueError, field):
                    verify(folder, "1.0.1")

    def test_wrong_environment_or_schema(self):
        for field, value in (("environment", "client"), ("schemaVersion", 2),
                             ("schemaVersion", True), ("schemaVersion", 1.0)):
            with self.subTest(field=field, value=value), tempfile.TemporaryDirectory() as folder:
                with edit_jar(self.fixture(folder)) as files:
                    metadata = json.loads(files["fabric.mod.json"])
                    metadata[field] = value
                    files["fabric.mod.json"] = json.dumps(metadata)
                with self.assertRaisesRegex(ValueError, field):
                    verify(folder, "1.0.1")

    def test_helper_requires_non_preview_java_25_bytecode(self):
        helper = "com/chestlogger/csv/CsvCell.class"
        for major, minor in ((70, 0), (69, 65535), (69, 1), (68, 0)):
            with self.subTest(major=major, minor=minor), tempfile.TemporaryDirectory() as folder:
                with edit_jar(self.fixture(folder)) as files:
                    data = files[helper]
                    files[helper] = data[:4] + pack(">HH", minor, major) + data[8:]
                with self.assertRaisesRegex(ValueError, "Java 25 class version"):
                    verify(folder, "1.0.1")

    def test_missing_classes_including_nested_helpers(self):
        for name in ("ChestLoggerCsv", "StorageAudit", "StorageAudit$Scope", "csv/CsvCell",
                     "mixin/ContainerMenuMixin", "mixin/StorageCommandMixin"):
            with self.subTest(name=name), tempfile.TemporaryDirectory() as folder:
                with edit_jar(self.fixture(folder)) as files:
                    del files[f"com/chestlogger/{name}.class"]
                with self.assertRaisesRegex(ValueError, "Missing release files"):
                    verify(folder, "1.0.1")

    def test_removed_mixin_and_edited_config_do_not_agree_with_source(self):
        with tempfile.TemporaryDirectory() as folder:
            with edit_jar(self.fixture(folder)) as files:
                config = "chestlogger-csv.mixins.json"
                mixins = json.loads(files[config])
                mixins["mixins"].remove("ContainerMenuMixin")
                files[config] = json.dumps(mixins)
                del files["com/chestlogger/mixin/ContainerMenuMixin.class"]
            with self.assertRaisesRegex(ValueError, "mixin configuration"):
                verify(folder, "1.0.1")

    def test_handler_must_be_declared_with_correct_descriptor_and_static_flag(self):
        for target in TARGETS:
            modern = target in ("26.4", "26.4.1")
            correct = STATIC if modern else INSTANCE
            wrong = INSTANCE if modern else STATIC
            flags = 0x0a if modern else 0x02
            for method in (("unrelated", correct, flags), ("chestlogger$command", wrong, flags),
                           ("chestlogger$command", correct, flags ^ 0x08),
                           ("chestlogger$command", wrong, flags ^ 0x08)):
                with self.subTest(target=target, method=method), tempfile.TemporaryDirectory() as folder:
                    with edit_jar(self.fixture(folder, target=target)) as files:
                        files[COMMAND + ".class"] = class_file(COMMAND, [method])
                    with self.assertRaisesRegex(ValueError, "StorageCommandMixin handler"):
                        verify(folder, "1.0.1", target)

    def test_malformed_replaced_or_uninitialized_class(self):
        name = "com/chestlogger/ChestLoggerCsv"
        for data in (class_file(name)[:-1], class_file("wrong/Class"), class_file(name)):
            with tempfile.TemporaryDirectory() as folder:
                with edit_jar(self.fixture(folder)) as files:
                    files[name + ".class"] = data
                with self.assertRaises(ValueError):
                    verify(folder, "1.0.1")

    def test_missing_or_multiple_installable_jars(self):
        with tempfile.TemporaryDirectory() as folder:
            with self.assertRaises(ValueError):
                verify(folder, "1.0.1")
            jar = self.fixture(folder)
            (Path(folder) / "unexpected.jar").write_bytes(jar.read_bytes())
            with self.assertRaises(ValueError):
                verify(folder, "1.0.1")


def server_fixture(path, version="1.0.0"):
    descriptor = PROJECT / "server-plugin/src/main/resources/plugin.yml"
    with ZipFile(path, "w") as jar:
        jar.writestr("plugin.yml", descriptor.read_text().replace("${version}", f"{version}+{COMMIT}"))
        main = "com/chestlogger/plugin/ChestLogger"
        jar.writestr(main + ".class", class_file(main, [("onEnable", "()V", 0x01)],
                                                superclass="org/bukkit/plugin/java/JavaPlugin"))
        nested = "com/chestlogger/plugin/Changes$Pending"
        for helper in ("plugin/AuditListener", "plugin/AuditLog", "plugin/Changes", "plugin/Changes$Pending",
                       "plugin/Platform", "plugin/PaperPlatform", "plugin/Storage",
                       "csv/CsvCell", "csv/CsvFile", "csv/InventoryDiff"):
            name = "com/chestlogger/" + helper
            jar.writestr(name + ".class", class_file(name, references=[nested] if helper == "plugin/Changes" else []))


class PublicationTests(unittest.TestCase):
    def run_publication(self, folder, existing=None, corrupt=None, api_failure=False, releases=(),
                        version="1.0.0", extra_download=False, plugin=False):
        directory = Path(folder)
        jars = {target: JarTests().fixture(folder, target=target, version=version) for target in TARGETS}
        if plugin:
            jars["server"] = directory / FILENAME
            server_fixture(jars["server"], version)
        calls = []

        def fake_gh(*args):
            calls.append(args)
            if args[0] == "api" and "releases?" in args[1]:
                if api_failure:
                    raise subprocess.CalledProcessError(1, ["gh", *args])
                return json.dumps([([existing] if existing else []) + list(releases)])
            if args[0] == "api" and "generate-notes" in args[3]:
                return json.dumps(dict(body="## What's Changed\n- Test change in #1"))
            if args[:2] == ("release", "download"):
                downloaded = Path(args[args.index("--dir") + 1])
                for asset in [*jars.values(), directory / "CHANGELOG.md", directory / "SHA256SUMS"]:
                    (downloaded / asset.name).write_bytes(asset.read_bytes())
                if extra_download:
                    (downloaded / "unrelated.jar").write_bytes(b"external addition")
                if corrupt == "extra":
                    (downloaded / "stale.jar").write_bytes(b"old")
                elif corrupt:
                    (downloaded / jars[corrupt].name).write_bytes(b"corrupted download")
            if args[:2] == ("release", "view"):
                return json.dumps(dict(url="https://example.invalid/release"))
            return ""

        env = dict(CHESTLOGGER_VERSION=version, RELEASE_TAG=f"v{version}", INCLUDE_SERVER_PLUGIN=str(plugin).lower(),
                   GITHUB_REPOSITORY="example/chestlogger", GITHUB_SHA=COMMIT)
        with patch.dict(os.environ, env, clear=True), patch("sys.argv", ["publish_release.py", folder]), \
                patch.object(publish_release, "commit_notes", return_value="- Direct commit change"), \
                patch.object(publish_release, "tag_commit", return_value=COMMIT if existing and not existing["draft"] else None), \
                patch.object(publish_release, "gh", side_effect=fake_gh), contextlib.redirect_stdout(io.StringIO()):
            try:
                publish_release.main()
            finally:
                self.calls = calls
        return calls

    def test_draft_download_verification_then_publication(self):
        with tempfile.TemporaryDirectory() as folder:
            calls = self.run_publication(folder)
            creation = next(call for call in calls if call[:2] == ("release", "create"))
            self.assertIn(str(Path(folder) / "chestlogger-csv-1.0.0+mc26.3.jar"), creation)
            self.assertIn("mc26.3.jar", (Path(folder) / "SHA256SUMS").read_text())
            self.assertIn("0.164.0", (Path(folder) / "CHANGELOG.md").read_text())
            self.assertIn("--draft", creation)
            self.assertIn(COMMIT, creation)
            download = next(i for i, call in enumerate(calls) if call[:2] == ("release", "download"))
            publish = next(i for i, call in enumerate(calls) if "--draft=false" in call)
            self.assertLess(download, publish)
            self.assertIn("--latest", calls[publish])
            self.assertIn("Test change in #1", (Path(folder) / "CHANGELOG.md").read_text())
            self.assertIn("Direct commit change", (Path(folder) / "CHANGELOG.md").read_text())
            self.assertIn("SHA256SUMS", " ".join(creation))

    def test_stale_assets_block_draft_and_published_retries(self):
        with tempfile.TemporaryDirectory() as folder:
            for draft in (True, False):
                existing = release("v1.0.0", COMMIT, draft=draft)
                existing["assets"] = [dict(name="stale.jar", state="uploaded")]
                with self.assertRaisesRegex(ValueError, "stale.jar"):
                    self.run_publication(folder, existing=existing)
                self.assertFalse(any(call[0] == "release" for call in self.calls))
            with self.assertRaisesRegex(ValueError, "stale.jar"):
                self.run_publication(folder, corrupt="extra")
            self.assertFalse(any("--draft=false" in call for call in self.calls))

    def test_corrupt_download_is_not_published(self):
        with tempfile.TemporaryDirectory() as folder:
            with self.assertRaisesRegex(ValueError, "differs from the build"):
                self.run_publication(folder, corrupt="26.2")
            self.assertFalse(any("--draft=false" in call for call in self.calls))

    def test_corrupt_second_target_is_not_published(self):
        with tempfile.TemporaryDirectory() as folder:
            with self.assertRaisesRegex(ValueError, "differs from the build"):
                self.run_publication(folder, corrupt="26.3")
            self.assertFalse(any("--draft=false" in call for call in self.calls))

    def test_missing_target_stops_before_any_github_call(self):
        with tempfile.TemporaryDirectory() as folder:
            JarTests().fixture(folder)
            env = dict(CHESTLOGGER_VERSION="1.0.1", RELEASE_TAG="v1.0.1",
                       GITHUB_REPOSITORY="example/chestlogger", GITHUB_SHA=COMMIT)
            with patch.dict(os.environ, env), patch("sys.argv", ["publish_release.py", folder]), \
                    patch.object(publish_release, "gh") as github:
                with self.assertRaisesRegex(ValueError, "exact target pair"):
                    publish_release.main()
                github.assert_not_called()

    def test_api_failure_is_not_treated_as_missing_release(self):
        with tempfile.TemporaryDirectory() as folder:
            with self.assertRaises(subprocess.CalledProcessError):
                self.run_publication(folder, api_failure=True)
            self.assertFalse(any(call[0] == "release" for call in self.calls))

    def test_retry_resumes_only_a_matching_draft(self):
        with tempfile.TemporaryDirectory() as folder:
            draft = release("v1.0.0", COMMIT, draft=True)
            draft["assets"] = [dict(name="SHA256SUMS", state="uploaded")]
            calls = self.run_publication(folder, existing=draft)
            self.assertFalse(any(call[:2] == ("release", "create") for call in calls))
            self.assertTrue(any(call[:2] == ("release", "upload") for call in calls))
            self.assertTrue(any("--draft=false" in call for call in calls))

    def test_retry_recognizes_the_server_asset_only_for_combined_releases(self):
        existing = release("v1.0.0", COMMIT, draft=True)
        existing["assets"] = [dict(name=FILENAME, state="uploaded")]
        with tempfile.TemporaryDirectory() as folder:
            with self.assertRaisesRegex(ValueError, "Unexpected draft assets"):
                self.run_publication(folder, existing=existing)
            self.assertFalse(any(call[0] == "release" for call in self.calls))
            calls = self.run_publication(folder, existing=existing, plugin=True)
            upload = next(call for call in calls if call[:2] == ("release", "upload"))
            self.assertIn(str(Path(folder) / FILENAME), upload)
            self.assertIn(FILENAME, (Path(folder) / "SHA256SUMS").read_text())
            self.assertTrue(any("--draft=false" in call for call in calls))

    def test_unexpected_draft_assets_stop_before_any_mutation(self):
        for state in ("uploaded", "starter"):
            existing = release("v1.0.0", COMMIT, draft=True)
            existing["assets"] = [dict(name="CHANGELOG.md", state="uploaded"),
                                  dict(name="unrelated.jar", state=state)]
            with self.subTest(state=state), tempfile.TemporaryDirectory() as folder:
                with self.assertRaisesRegex(ValueError, "Unexpected draft assets.*unrelated.jar"):
                    self.run_publication(folder, existing=existing)
                self.assertEqual(len(self.calls), 1)
                self.assertEqual(self.calls[0][0], "api")
                self.assertIn("releases?", self.calls[0][1])

    def test_newly_added_download_is_not_published(self):
        with tempfile.TemporaryDirectory() as folder:
            with self.assertRaisesRegex(ValueError, "downloaded.*unrelated.jar"):
                self.run_publication(folder, extra_download=True)
            self.assertFalse(any("--draft=false" in call or "delete" in call for call in self.calls))

    def test_older_draft_retry_does_not_replace_newer_latest_release(self):
        existing = release("v1.0.0", COMMIT, draft=True)
        newer = release("v1.0.1")
        self.assertEqual(select_version([existing, newer], COMMIT, {}, "1.0.0"), "1.0.0")
        with tempfile.TemporaryDirectory() as folder:
            calls = self.run_publication(folder, existing=existing, releases=[newer])
            publication = next(call for call in calls if "--draft=false" in call)
            self.assertIn("--latest=false", publication)

    def test_unpublished_and_prerelease_versions_do_not_block_latest(self):
        releases = [release("v1.0.1", draft=True), release("v2.0.0", prerelease=True),
                    release("v3.0.0-beta.1", prerelease=True), release("nightly")]
        with tempfile.TemporaryDirectory() as folder:
            calls = self.run_publication(folder, releases=releases)
            publication = next(call for call in calls if "--draft=false" in call)
            self.assertIn("--latest", publication)

    def test_latest_uses_numeric_version_order(self):
        for version, other_version, flag in [("1.0.9", "1.0.10", "--latest=false"),
                                             ("1.0.10", "1.0.9", "--latest")]:
            with self.subTest(version=version), tempfile.TemporaryDirectory() as folder:
                calls = self.run_publication(folder, releases=[release(f"v{other_version}")], version=version)
                publication = next(call for call in calls if "--draft=false" in call)
                self.assertIn(flag, publication)

    def test_published_rerun_does_not_modify_assets(self):
        existing = release("v1.0.0", COMMIT)
        existing["assets"] = [dict(name=name, state="uploaded") for name in
                              ["chestlogger-csv-1.0.0+mc26.2.jar", "chestlogger-csv-1.0.0+mc26.3.jar", "CHANGELOG.md", "SHA256SUMS"]]
        with tempfile.TemporaryDirectory() as folder:
            calls = self.run_publication(folder, existing=existing, releases=[release("v1.0.1")])
            self.assertFalse(any(call[0] == "release" for call in calls))

    def test_conflicting_tag_or_mutable_draft_target_is_rejected(self):
        with self.assertRaises(ValueError):
            publish_release.validate_target(release("v1.0.0", COMMIT), OTHER_COMMIT, COMMIT)
        with self.assertRaises(ValueError):
            publish_release.validate_target(release("v1.0.0", "main", draft=True), None, COMMIT)

    def test_commit_notes_include_direct_changes_and_use_release_range(self):
        output = COMMIT + "\0Fix [CSV] logging\n" + OTHER_COMMIT + "\0Handle commas\n"
        with patch.object(publish_release.subprocess, "check_output", return_value=output) as log:
            notes = publish_release.commit_notes("v1.0.0", COMMIT, "example/chestlogger")
            self.assertIn("refs/tags/v1.0.0.." + COMMIT, log.call_args.args[0])
            self.assertIn("Fix \\[CSV\\] logging", notes)
            self.assertIn("Handle commas", notes)
            self.assertIn("/commit/" + OTHER_COMMIT, notes)
            publish_release.commit_notes(None, COMMIT, "example/chestlogger")
            self.assertEqual(log.call_args.args[0][-1], COMMIT)


if __name__ == "__main__":
    unittest.main()
