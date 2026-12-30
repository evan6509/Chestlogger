"""Continuity orchestration must actually alternate compiled target writers."""
import csv
import io
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from verify_csv_continuity import run_writers, validate_step


class ContinuityTests(unittest.TestCase):
    def test_alternates_target_processes(self):
        with tempfile.TemporaryDirectory() as folder, patch('subprocess.run') as run, \
                patch('verify_csv_continuity.validate_step', return_value=b'validated') as validate:
            builds = [Path('/tmp') / game for game in ('26.2', '26.3', '26.4', '26.4.1')]
            run_writers(builds, Path(folder))
            commands = [call.args[0] for call in run.call_args_list]
            expected = ['26.2', '26.3', '26.4', '26.4.1', '26.4', '26.3', '26.2']
            self.assertEqual([cmd[-1] for cmd in commands], expected)
            for command, game in zip(commands, expected):
                self.assertIn(f'/tmp/{game}/classes/java/main', command[2])
                self.assertIn(f'/tmp/{game}/classes/java/test', command[2])
            self.assertTrue(all(call.kwargs['check'] for call in run.call_args_list))
            self.assertEqual([call.args[2] for call in validate.call_args_list],
                             [expected[:i + 1] for i in range(len(expected))])


class CsvValidationTests(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.path = Path(folder.name) / 'chestlog.csv'
        self.header = ('event_id,timestamp,date,time,timezone,dimension,container,x,y,z,player,player_uuid,'
                       'action,item_id,item_name,quantity,quantity_delta,item_data,related_x,related_y,'
                       'related_z,entity_uuid,related_entity_uuid,storage_owner_uuid').split(',')
        self.rows = []
        for event, target in [('first', '26.2'), ('second', '26.3')]:
            for world, action, delta in [('overworld', 'HOPPER_REMOVE', -3), ('the_nether', 'HOPPER_ADD', 3)]:
                self.rows.append([event, '', '', '', '', f'minecraft:{world}', 'minecraft:hopper',
                                  '', '', '', '', '', action, 'minecraft:diamond', f'Diamonds, "日本語"\r\n{target}',
                                  3, delta, '{"id":"minecraft:diamond","count":1}', '', '', '', '', '', ''])

    def encode(self, count=4):
        output = io.StringIO(newline='')
        csv.writer(output).writerows([self.header, *self.rows[:count]])
        return output.getvalue().encode('utf-8-sig')

    def validate(self, data, previous=b''):
        self.path.write_bytes(data)
        return validate_step(self.path, previous, ['26.2', '26.3'])

    def test_escaped_fields_and_unchanged_prefix(self):
        self.assertEqual(self.validate(self.encode(), self.encode(2)), self.encode())
        with self.assertRaisesRegex(ValueError, 'Historical'):
            self.validate(self.encode(), self.encode(2).replace(b'first', b'other'))

    def test_exact_header_and_record_boundaries(self):
        data = self.encode()
        for invalid in (data.replace(b'x,y,z', b'y,x,z'), data.replace(b'timezone', b'zone'),
                        data[3:], data + b'\r\n', data[:-2], self.encode(3), data.replace(b'\r\n', b'\n', 1),
                        data.replace(b'first', b'fir"st'),
                        data.replace(b'""', b'"', 1)):
            with self.subTest(invalid=invalid[:80]), self.assertRaises(ValueError):
                self.validate(invalid)

    def test_requires_unique_matching_nonblank_event_ids(self):
        data = self.encode()
        for invalid in (data.replace(b'second', b''), data.replace(b'second', b'  '),
                        data.replace(b'second', b'first'), data.replace(b'second', b'other', 1)):
            with self.assertRaisesRegex(ValueError, 'event ID'):
                self.validate(invalid)

    def test_rejects_balanced_but_incorrect_transfers(self):
        for column, wrong in [(5, 'minecraft:overworld'), (6, 'minecraft:chest'), (12, 'HOPPER_REMOVE'),
                              (13, 'minecraft:emerald'), (14, 'Diamonds, "日本語"\r\n26.2'),
                              (14, 'Diamonds, "日本語"\n26.3'), (15, 4), (17, '{}'), (23, 'unexpected')]:
            with self.subTest(column=column, value=wrong), self.assertRaises(ValueError):
                original = self.rows[-1][column]
                self.rows[-1][column] = wrong
                invalid = self.encode()
                self.rows[-1][column] = original
                self.validate(invalid)
        for removed, added in ((0, 0), (3, -3), (-4, 4)):
            self.rows[-2][16], self.rows[-1][16] = removed, added
            with self.assertRaises(ValueError):
                self.validate(self.encode())
