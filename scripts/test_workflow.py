"""CI must require all builds and continuity before release."""
from pathlib import Path
import unittest

from verify_mod_jar import TARGETS


class WorkflowTests(unittest.TestCase):
    def test_matrix_and_release_gate(self):
        workflow = Path('.github/workflows/release.yml').read_text()
        self.assertIn(f"minecraft: {list(TARGETS)}", workflow)
        self.assertIn(f"for target in {' '.join(TARGETS)}; do", workflow)
        self.assertIn('needs: [version, build, continuity]', workflow)
        self.assertIn('verify_csv_continuity.py "${builds[@]}"', workflow)
        self.assertIn('verify_mod_jar.py --all release', workflow)
        self.assertIn('--max-workers=1', workflow)
        self.assertIn('chestlogger-csv-${{ matrix.minecraft }}', workflow)
