import importlib.util
import tempfile
import unittest
from pathlib import Path

spec = importlib.util.spec_from_file_location('feeds', 'scripts/merge-update-feeds.py')
feeds = importlib.util.module_from_spec(spec)
spec.loader.exec_module(feeds)


def feed(version, url, date='2026-12-03T10:00:00.000Z'):
    return f"version: {version}\nfiles:\n  - url: {url}\n    sha512: h-{url}\n    size: 10\n    blockMapSize: 2\npath: {url}\nsha512: h-{url}\nreleaseDate: '{date}'\n"


class MergeUpdateFeedsTest(unittest.TestCase):
    def test_mac_lists_the_zip_before_the_dmg(self):
        merged = feeds.parse(feeds.merge([feed('1.2.0', 'K-macos-arm64.dmg'), feed('1.2.0', 'K-macos-arm64.zip')]))
        self.assertEqual([f['url'] for f in merged['files']], ['K-macos-arm64.zip', 'K-macos-arm64.dmg'])
        self.assertEqual(merged['path'], 'K-macos-arm64.zip')
        self.assertEqual(merged['files'][0]['blockMapSize'], '2')

    def test_linux_architectures_share_one_feed(self):
        merged = feeds.parse(feeds.merge([feed('1.2.0', 'K-linux-x64.deb'), feed('1.2.0', 'K-linux-arm64.deb'), feed('1.2.0', 'K-linux-x64.deb')]))
        self.assertEqual(sorted(f['url'] for f in merged['files']), ['K-linux-arm64.deb', 'K-linux-x64.deb'])

    def test_versions_must_agree(self):
        with self.assertRaises(ValueError):
            feeds.merge([feed('1.2.0', 'a.deb'), feed('1.3.0', 'b.deb')])

    def test_writes_one_file_per_platform(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            (root / 'in').mkdir()
            (root / 'out').mkdir()
            (root / 'in' / 'dmg-latest-mac.yml').write_text(feed('1.2.0', 'K.dmg'))
            (root / 'in' / 'zip-latest-mac.yml').write_text(feed('1.2.0', 'K.zip'))
            (root / 'in' / 'nsis-latest.yml').write_text(feed('1.2.0', 'K.exe'))
            feeds.main(root / 'in', root / 'out')
            self.assertEqual(sorted(p.name for p in (root / 'out').iterdir()), ['latest-mac.yml', 'latest.yml'])


if __name__ == '__main__':
    unittest.main()
