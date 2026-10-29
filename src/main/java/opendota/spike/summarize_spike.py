#!/usr/bin/env python3
"""Profile actual spike CSVs; extract requested windows and bit lifetimes. No game-name rules."""
import argparse
import collections
import csv
import json
import pathlib

p = argparse.ArgumentParser()
p.add_argument('directory', type=pathlib.Path)
p.add_argument('--windows', nargs='*', default=[] , help='start-end in seconds')
args = p.parse_args()
directory = args.directory
with (directory / 'state-changes.csv').open() as f:
    reader = csv.DictReader(f)
    fields = reader.fieldnames
    rows = list(reader)

def write_csv(path, fieldnames, records):
    with path.open('w') as f:
        w = csv.DictWriter(f, fieldnames=fieldnames)
        w.writeheader()
        w.writerows(records)

def format_time(seconds):
    sign = '-' if seconds < 0 else ''
    millis = round(abs(seconds) * 1000)
    return f'{sign}{millis // 60000:02d}:{millis // 1000 % 60:02d}.{millis % 1000:03d}'

def bitmask(text):
    return sum(1 << int(x) for x in text.split('|') if x)

previous = {}
active = {}
intervals = []
bad = []
monotonic = []
bit_counts = collections.Counter()
last_time = float('-inf')
for row in rows:
    t = float(row['game_seconds'])
    handle = row['handle']
    old = previous.get(handle, 0)
    mask = int(row['mask_hex'], 16)
    added, removed = bitmask(row['added_bits']), bitmask(row['removed_bits'])
    if added & removed or added != mask & ~old or removed != old & ~mask:
        bad.append(row)
    if t < last_time:
        monotonic.append(row)
    last_time = t
    previous[handle] = mask
    for bit in row['removed_bits'].split('|'):
        if not bit:
            continue
        before = active.pop((handle, bit), None)
        if before:
            intervals.append({**before, 'end_seconds': t, 'end': row['time'],
                              'duration_seconds': round(t - before['start_seconds'], 6), 'right_censored': False})
    for bit, name in zip(row['added_bits'].split('|'), row['added_names'].split('|')):
        if not bit:
            continue
        bit_counts[f'{bit}:{name}'] += 1
        active[(handle, bit)] = dict(player=row['player'], hero=row['hero'], handle=handle, bit=bit, name=name,
                                    start_seconds=t, start=row['time'], left_censored=row['kind'] == 'initial')
for before in active.values():
    intervals.append({**before, 'end_seconds': '', 'end': '', 'duration_seconds': '', 'right_censored': True})
interval_fields = ['player', 'hero', 'handle', 'bit', 'name', 'start_seconds', 'start', 'end_seconds', 'end',
                   'duration_seconds', 'left_censored', 'right_censored']
write_csv(directory / 'state-intervals.csv', interval_fields, intervals)

for specification in args.windows:
    start, end = map(float, specification.split('-'))
    selected = [r for r in rows if start <= float(r['game_seconds']) < end]
    suffix = f'{int(start)}-{int(end)}'
    write_csv(directory / f'window-{suffix}.csv', fields, selected)
    baselines = {}
    for row in rows:
        if float(row['game_seconds']) >= start:
            break
        baselines[row['player']] = row
    write_csv(directory / f'window-{suffix}-carry-in.csv', fields, baselines.values())
    overlaps = [r for r in intervals if r['start_seconds'] < end and
                (r['right_censored'] or r['end_seconds'] > start)]
    write_csv(directory / f'window-{suffix}-intervals.csv', interval_fields, overlaps)

profile = dict(rows=len(rows), initial=sum(r['kind'] == 'initial' for r in rows),
               changes=sum(r['kind'] == 'change' for r in rows),
               active_changes=sum(r['kind'] == 'change' and r['game_state'] == '5' for r in rows),
               unique_players=len({r['player'] for r in rows}), unique_handles=len(previous),
               properties=sorted({r['property'] for r in rows}),
               mask_reconstruction_errors=len(bad), non_monotonic_events=len(monotonic),
               unknown_name_rows=sum('UNKNOWN_BIT_' in r['added_names'] + r['removed_names'] for r in rows),
               added_bit_events=sum(bit_counts.values()), removed_bit_events=sum(len(r['removed_bits'].split('|'))
                              for r in rows if r['removed_bits']),
               bit_counts=dict(sorted(bit_counts.items())),
               first_time=rows[0]['time'] if rows else None, last_time=rows[-1]['time'] if rows else None)
(directory / 'profile.json').write_text(json.dumps(profile, ensure_ascii=False, indent=2) + '\n')
print(json.dumps({k:v for k,v in profile.items() if k != 'bit_counts'}, ensure_ascii=False))
