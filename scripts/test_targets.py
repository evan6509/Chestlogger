"""Exercise the real Gradle selector, resource expansion, and release packaging."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
import test_release
import shutil
import verify_mod_jar

ROOT = Path(__file__).resolve().parents[1]


class TargetPinTests(unittest.TestCase):
    def test_exact_build_and_minimum_pins(self):
        targets = json.loads((ROOT / 'targets.json').read_text())
        self.assertEqual(targets, {
            '26.2': dict(loader='0.19.3', fabric_api='0.154.2+26.2', api_min='0.154.2'),
            '26.3': dict(loader='0.19.3', fabric_api='0.165.0+26.3', api_min='0.164.0'),
            '26.4': dict(loader='0.20.1', fabric_api='0.169.4+26.4', api_min='0.169.4'),
            '26.4.1': dict(loader='0.20.1', fabric_api='0.170.1+26.4.1', api_min='0.170.1'),
        })


class TargetTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.temporary = tempfile.TemporaryDirectory(prefix='chestlogger-target-tests-')
        cls.base = Path(os.environ.get('CHESTLOGGER_TEST_WORKSPACES', cls.temporary.name)).resolve()
        for target in verify_mod_jar.TARGETS:
            workspace = cls.base / target
            if not workspace.exists():
                shutil.copytree(ROOT, workspace, ignore=shutil.ignore_patterns('.git', '.gradle', 'build', '__pycache__'))

    @classmethod
    def tearDownClass(cls):
        cls.temporary.cleanup()

    def gradle(self, *args):
        target = next((arg.split('=', 1)[1] for arg in args if arg.startswith('-Pminecraft_target=')), '26.2')
        workspace = self.base / (target if target in verify_mod_jar.TARGETS else '26.2')
        env = dict(os.environ, CHESTLOGGER_VERSION='1.0.0', GRADLE_USER_HOME=str(self.base / f'home-{workspace.name}'))
        return subprocess.run([str(workspace / 'gradlew'), '--no-daemon', '--max-workers=1',
                               '--project-cache-dir', str(self.base / f'cache-{workspace.name}'),
                               '--console=plain', *args], cwd=workspace, env=env, text=True,
                              stdout=subprocess.PIPE, stderr=subprocess.STDOUT)

    def test_selector_and_expanded_metadata(self):
        for target, pins in verify_mod_jar.TARGETS.items():
            result = self.gradle(f'-Pminecraft_target={target}', 'processResources')
            self.assertEqual(result.returncode, 0, result.stdout)
            metadata = json.loads((self.base / target / f'build/{target}/resources/main/fabric.mod.json').read_text())
            self.assertEqual(metadata['depends'], dict(minecraft=target, java='>=25',
                             fabricloader='>=' + pins['loader'], **{'fabric-api': '>=' + pins['api_min']}))
            self.assertEqual(metadata['version'], f'1.0.0+mc{target}')
        result = self.gradle('targetInfo')
        self.assertEqual(result.returncode, 0, result.stdout)
        self.assertIn('target=26.2', result.stdout)

    def test_invalid_target_and_override_rejected(self):
        cases = [
            (['-Pminecraft_target=26.4-rc-1'], 'Unsupported Minecraft target: 26.4-rc-1'),
            (['-Pminecraft_target=26.3', '-Pfabric_version=0.154.2+26.2'], 'instead of overriding fabric_version'),
            (['-Pminecraft_target=26.4', '-Ploader_version=0.19.3'], 'instead of overriding loader_version'),
            (['-Pminecraft_version=26.3'], 'instead of overriding minecraft_version'),
        ]
        for args, message in cases:
            with self.subTest(args=args):
                result = self.gradle(*args, 'help')
                self.assertNotEqual(result.returncode, 0, result.stdout)
                self.assertIn(message, result.stdout)


class ReleaseJarTests(unittest.TestCase):
    def test_release_requires_exact_target_set(self):
        with tempfile.TemporaryDirectory() as folder:
            for target in verify_mod_jar.TARGETS:
                with self.assertRaisesRegex(ValueError, 'exact target set'):
                    verify_mod_jar.verify_all(folder, '1.0.1')
                test_release.JarTests().fixture(folder, target=target)

            builds = verify_mod_jar.verify_all(folder, '1.0.1')
            self.assertEqual([meta['depends']['minecraft'] for _, meta in builds], list(verify_mod_jar.TARGETS))
            with self.assertRaises(ValueError):
                verify_mod_jar.verify(folder, '1.0.1', '26.3')
            (Path(folder) / 'unexpected.jar').write_bytes(b'unexpected')
            with self.assertRaises(ValueError):
                verify_mod_jar.verify_all(folder, '1.0.1')
