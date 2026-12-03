#!/usr/bin/env python3
"""Merge the per-runner, per-format latest*.yml files the Nucleus plugin writes into one feed per platform.

Each input is named <anything>-latest-mac.yml, <anything>-latest.yml or <anything>-latest-linux.yml; the output
is latest-mac.yml, latest.yml and latest-linux.yml in electron-builder's format, listing every file once.
"""
import argparse
import re
import sys
from pathlib import Path

FEEDS = ('latest-mac.yml', 'latest-linux.yml', 'latest.yml')


def parse(text):
    feed = {'files': []}
    entry = None
    for line in text.splitlines():
        if not line.strip():
            continue
        if line.startswith('  - '):
            entry = {}
            feed['files'].append(entry)
            line = '    ' + line[4:]
        if line.startswith('    ') and entry is not None:
            key, _, value = line.strip().partition(': ')
            entry[key] = value
        elif line == 'files:':
            entry = None
        elif not line.startswith(' '):
            key, _, value = line.partition(': ')
            feed[key] = value
            entry = None
    return feed


def kind(entry):
    return 0 if entry['url'].endswith('.zip') else 1


def merge(texts):
    feeds = [parse(t) for t in texts]
    versions = {f['version'] for f in feeds}
    if len(versions) != 1:
        raise ValueError(f'Feeds disagree on the version: {sorted(versions)}')
    files = {}
    for feed in feeds:
        for entry in feed['files']:
            files.setdefault(entry['url'], entry)
    ordered = sorted(files.values(), key=lambda e: (kind(e), e['url']))
    first = ordered[0]
    lines = [f"version: {versions.pop()}", 'files:']
    for entry in ordered:
        keys = ['url', 'sha512', 'size', 'blockMapSize']
        lines.append(f"  - url: {entry['url']}")
        lines += [f'    {k}: {entry[k]}' for k in keys[1:] if k in entry]
    lines += [f"path: {first['url']}", f"sha512: {first['sha512']}", f"releaseDate: {max(f['releaseDate'] for f in feeds)}"]
    return '\n'.join(lines) + '\n'


def main(directory, output):
    groups = {}
    for path in sorted(directory.rglob('*.yml')):
        for name in FEEDS:
            if path.name == name or path.name.endswith('-' + name):
                groups.setdefault(name, []).append(path.read_text())
                break
    if not groups:
        sys.exit(f'No update feeds under {directory}')
    for name, texts in groups.items():
        (output / name).write_text(merge(texts))
        print(f'{name}: {len(texts)} feeds')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('feeds', type=Path)
    parser.add_argument('output', type=Path)
    args = parser.parse_args()
    main(args.feeds, args.output)
