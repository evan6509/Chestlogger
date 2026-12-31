"""CI must require both builds and continuity before release."""
from pathlib import Path
import unittest


class WorkflowTests(unittest.TestCase):
    def test_matrix_and_release_gate(self):
        workflow = Path('.github/workflows/release.yml').read_text()
        self.assertIn("minecraft: ['26.2', '26.3']", workflow)
        self.assertIn('needs: [version, build, continuity, server_plugin]', workflow)
        plugin = workflow.split('  server_plugin:', 1)[1].split('  release:', 1)[0]
        self.assertIn('needs.version.outputs.version', plugin)
        self.assertIn('build testPlatforms', plugin)
        self.assertIn('server_assets("release-files")', plugin)
        self.assertIn('verify_csv_continuity.py', workflow)
        self.assertIn('verify_mod_jar.py --pair release', workflow)
        self.assertIn('--max-workers=1', workflow)
        self.assertIn('chestlogger-csv-${{ matrix.minecraft }}', workflow)
