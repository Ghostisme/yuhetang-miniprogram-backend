"""Offline installer guards; uses temporary files, no system changes or network."""
import importlib.util
import json
from pathlib import Path
import stat
import tempfile
import unittest
import zipfile

SPEC = importlib.util.spec_from_file_location('offline_install', Path(__file__).resolve().parents[1] / 'deploy/ku52-sync/install-offline.py')
M = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(M)


class OfflineInstallerTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)

    def archive(self, name, mode=stat.S_IFREG | 0o644):
        p = self.root / 'browser.zip'
        with zipfile.ZipFile(p, 'w') as z:
            info = zipfile.ZipInfo(name)
            info.create_system = 3
            info.external_attr = mode << 16
            z.writestr(info, b'fixture')
        return p

    def test_valid_browser_extraction_and_completion_marker(self):
        p = self.archive('chrome-headless-shell-linux64/chrome-headless-shell', stat.S_IFREG | 0o755)
        target = self.root / 'installed'
        M.extract_zip(p, target)
        self.assertEqual((target / 'chrome-headless-shell-linux64/chrome-headless-shell').read_bytes(), b'fixture')
        self.assertTrue((target / 'INSTALLATION_COMPLETE').is_file())

    def test_rejects_escape_without_creating_target(self):
        p = self.archive('../outside')
        target = self.root / 'installed'
        with self.assertRaises(RuntimeError):
            M.extract_zip(p, target)
        self.assertFalse(target.exists())
        self.assertFalse((self.root / 'outside').exists())

    def test_rejects_absolute_windows_and_parent_paths(self):
        for name in ('/root/file', 'C:/file', 'a/../../file', 'a\\..\\file', '.', ''):
            with self.subTest(name=name), self.assertRaises(RuntimeError):
                M.member_path(name)

    def test_rejects_zip_symlink(self):
        p = self.archive('browser', stat.S_IFLNK | 0o777)
        with self.assertRaises(RuntimeError):
            M.inspect_zip(p)

    def bundle(self):
        names = ['install-offline.py', 'install.sh', 'README.md',
                 'chrome-headless-shell-linux64.zip', 'ffmpeg-linux.zip',
                 'yuhetang-ku52-sync.service', 'yuhetang-ku52-sync.timer', 'validation.json']
        files = {}
        for name in names:
            p = self.root / name
            p.write_text(name, encoding='utf-8')
            files[name] = {'bytes': p.stat().st_size, 'sha256': M.digest(p)}
        manifest = {'versions': M.EXPECTED, 'platform': 'linux-x64', 'files': files}
        (self.root / 'manifest.json').write_text(json.dumps(manifest), encoding='utf-8')
        return manifest

    def test_rejects_modified_file(self):
        self.bundle()
        (self.root / 'install.sh').write_text('modified', encoding='utf-8')
        with self.assertRaisesRegex(RuntimeError, 'Checksum mismatch'):
            M.verify_bundle(self.root)

    def test_rejects_different_runtime_manifest(self):
        manifest = self.bundle()
        manifest['versions'] = dict(M.EXPECTED, playwright='1.64.0')
        (self.root / 'manifest.json').write_text(json.dumps(manifest), encoding='utf-8')
        with self.assertRaisesRegex(RuntimeError, 'version or platform'):
            M.verify_bundle(self.root)

    def test_accepts_complete_verified_bundle(self):
        self.bundle()
        self.assertEqual(M.verify_bundle(self.root)['platform'], 'linux-x64')

    def test_corrupt_zip_is_rejected(self):
        p = self.root / 'corrupt.zip'
        p.write_bytes(b'not a zip')
        with self.assertRaises(zipfile.BadZipFile):
            M.inspect_zip(p)


if __name__ == '__main__':
    unittest.main()
