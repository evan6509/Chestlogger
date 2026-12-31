"""Exercise the combined release independently of game and Gradle caches."""
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parent))
from server_asset import FILENAME, server_assets
from test_release import class_file, edit_jar, server_fixture


class ServerAssetTests(unittest.TestCase):
    @patch.dict(os.environ, INCLUDE_SERVER_PLUGIN="true", CHESTLOGGER_VERSION="1.2.3", GITHUB_SHA="a" * 40)
    def test_combined_release_requires_the_correct_plugin(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / FILENAME
            with self.assertRaises(ValueError):
                server_assets(folder)
            server_fixture(path, "1.2.3")
            self.assertEqual(server_assets(folder), [path])
            for mismatch in [dict(CHESTLOGGER_VERSION="1.2.4"), dict(GITHUB_SHA="b" * 40)]:
                with patch.dict(os.environ, mismatch), self.assertRaisesRegex(ValueError, "version or revision"):
                    server_assets(folder)

    @patch.dict(os.environ, INCLUDE_SERVER_PLUGIN="true", CHESTLOGGER_VERSION="1.0.0", GITHUB_SHA="a" * 40)
    def test_rejects_wrong_descriptor_even_with_matching_class(self):
        for original in ("ChestLoggerCSV", "com.chestlogger.plugin.ChestLogger"):
            with self.subTest(original=original), tempfile.TemporaryDirectory() as folder:
                path = Path(folder) / FILENAME
                server_fixture(path)
                with edit_jar(path) as files:
                    files["plugin.yml"] = files["plugin.yml"].decode().replace(original, "example.Plugin")
                    files["example/Plugin.class"] = class_file("example/Plugin")
                with self.assertRaisesRegex(ValueError, "descriptor"):
                    server_assets(folder)

    @patch.dict(os.environ, INCLUDE_SERVER_PLUGIN="true", CHESTLOGGER_VERSION="1.0.0", GITHUB_SHA="a" * 40)
    def test_requires_real_entrypoint_and_helpers(self):
        for name in ("plugin/ChestLogger", "plugin/AuditListener", "plugin/PaperPlatform",
                     "plugin/Changes$Pending", "csv/CsvFile"):
            for replacement in (None, b"fixture", class_file("wrong/Class")):
                with self.subTest(name=name, replacement=replacement), tempfile.TemporaryDirectory() as folder:
                    path = Path(folder) / FILENAME
                    server_fixture(path)
                    with edit_jar(path) as files:
                        filename = f"com/chestlogger/{name}.class"
                        if replacement is None:
                            del files[filename]
                        else:
                            files[filename] = replacement
                    with self.assertRaises(ValueError):
                        server_assets(folder)

    @patch.dict(os.environ, INCLUDE_SERVER_PLUGIN="true", CHESTLOGGER_VERSION="1.0.0", GITHUB_SHA="a" * 40)
    def test_requires_java_plugin_with_enable_method(self):
        main = "com/chestlogger/plugin/ChestLogger"
        parent = "org/bukkit/plugin/java/JavaPlugin"
        for data in (class_file(main, [("onEnable", "()V", 0x01)]), class_file(main, superclass=parent),
                     class_file(main, [("onEnable", "()V", 0x09)], superclass=parent)):
            with tempfile.TemporaryDirectory() as folder:
                path = Path(folder) / FILENAME
                server_fixture(path)
                with edit_jar(path) as files:
                    files[main + ".class"] = data
                with self.assertRaises(ValueError):
                    server_assets(folder)

    @patch.dict(os.environ, INCLUDE_SERVER_PLUGIN="false")
    def test_fabric_only_validation_remains_available(self):
        with tempfile.TemporaryDirectory() as folder:
            self.assertEqual(server_assets(folder), [])
