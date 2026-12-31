#!/usr/bin/env python3
"""Run independently compiled CSV writers in forward and reverse order without a game world."""
from codecs import BOM_UTF8
import csv
import io
import os
from pathlib import Path
import subprocess
import sys
import tempfile


# Independent contract for the production CSV and the CsvContinuityWriter fixture.
HEADER = (
    'event_id,timestamp,date,time,timezone,dimension,container,x,y,z,player,player_uuid,'
    'action,item_id,item_name,quantity,quantity_delta,item_data,related_x,related_y,related_z,'
    'entity_uuid,related_entity_uuid,storage_owner_uuid'
).split(',')


def run_writers(builds, folder):
    if len(builds) < 2:
        raise ValueError('Provide build directories for at least two Minecraft versions')
    previous = b''
    round_trip = [*builds, *reversed(builds[:-1])]
    targets = [build.name for build in round_trip]
    for index, build in enumerate(round_trip, 1):
        classpath = os.pathsep.join(str(build / 'classes/java' / kind) for kind in ('main', 'test'))
        subprocess.run(['java', '-cp', classpath, 'com.chestlogger.csv.CsvContinuityWriter',
                        str(folder), build.name], check=True)
        previous = validate_step(folder / 'ChestLog/chestlog.csv', previous, targets[:index])

    return previous


def validate_step(path, previous, targets):
    """Each writer in targets must have appended exactly one distinct transfer."""
    current = path.read_bytes()
    if not current.startswith(previous):
        raise ValueError('Historical CSV bytes changed')
    if not current.startswith(BOM_UTF8) or current.count(BOM_UTF8) != 1:
        raise ValueError('CSV must start with exactly one BOM')
    reader = csv.reader(io.StringIO(current.decode('utf-8-sig'), newline=''), strict=True)
    try:
        if next(reader, None) != HEADER:
            raise ValueError('CSV header/schema changed')
        rows = list(reader)
    except csv.Error as error:
        raise ValueError(f'Malformed CSV: {error}') from error
    if len(rows) != 2 * len(targets) or any(len(row) != len(HEADER) for row in rows):
        raise ValueError('CSV record count or schema changed')

    # Even strict readers accept bare quotes in unquoted fields and mixed record endings.
    canonical = io.StringIO(newline='')
    csv.writer(canonical).writerows([HEADER, *rows])
    if canonical.getvalue().encode('utf-8-sig') != current:
        raise ValueError('CSV escaping or CRLF record boundaries changed')

    seen = set()
    for index, target in enumerate(targets):
        removed, added = rows[2 * index:2 * index + 2]
        event = removed[0]
        if not event.strip() or event in seen or added[0] != event:
            raise ValueError(f'Expected one unique event ID for transfer {index + 1}')
        seen.add(event)
        for row, dimension, action, delta in (
                (removed, 'minecraft:overworld', 'HOPPER_REMOVE', '-3'),
                (added, 'minecraft:the_nether', 'HOPPER_ADD', '3')):
            expected = dict.fromkeys(HEADER, '')
            expected.update(event_id=event, dimension=dimension, container='minecraft:hopper',
                            action=action, item_id='minecraft:diamond', quantity='3', quantity_delta=delta,
                            item_name=f'Diamonds, "日本語"\r\n{target}',
                            item_data='{"id":"minecraft:diamond","count":1}')
            for field, value in zip(HEADER, row):
                if value != expected[field]:
                    raise ValueError(f'Unexpected {field} for {target} {action} in transfer {index + 1}')
    return current


def main():
    with tempfile.TemporaryDirectory(prefix='chestlogger-continuity-') as folder:
        builds = [Path(arg) for arg in sys.argv[1:]]
        result = run_writers(builds, Path(folder))
        if not result:
            raise ValueError('Writers did not produce CSV output')
    print('CSV continuity passed across', ', '.join(build.name for build in builds), 'and back')


if __name__ == '__main__':
    main()
