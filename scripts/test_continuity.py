"""Continuity orchestration must actually alternate compiled target writers."""
import tempfile
import unittest
from unittest.mock import patch
from pathlib import Path


class ContinuityTests(unittest.TestCase):
    def test_alternates_target_processes(self):
        from verify_csv_continuity import run_writers
        with tempfile.TemporaryDirectory() as folder, patch('subprocess.run') as run, \
                patch('verify_csv_continuity.validate_step', return_value=b'validated'):
            builds = [Path('/tmp') / game for game in ('26.2', '26.3', '26.4', '26.4.1')]
            run_writers(builds, Path(folder))
            commands = [call.args[0] for call in run.call_args_list]
            expected = ['26.2', '26.3', '26.4', '26.4.1', '26.4', '26.3', '26.2']
            self.assertEqual([cmd[-1] for cmd in commands], expected)
            for command, game in zip(commands, expected):
                self.assertIn(f'/tmp/{game}/classes/java/main', command[2])
                self.assertIn(f'/tmp/{game}/classes/java/test', command[2])
            self.assertTrue(all(call.kwargs['check'] for call in run.call_args_list))
