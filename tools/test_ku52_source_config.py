"""Offline configuration tests. No production paths, credentials, or source requests."""
import contextlib
import importlib.util
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

SPEC = importlib.util.spec_from_file_location('source_config', Path(__file__).resolve().parents[1] / 'deploy/ku52-sync/configure.py')
C = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(C)


class SourceConfigurationTests(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)
        self.env = self.root / 'fixture.env'
        self.original = 'DB_PASSWORD=fixture-not-a-real-secret\nMEMBER_DATA_SOURCE=LOCAL\nKU52_SYNC_TOKEN=' + 'a' * 40 + '\n'
        self.env.write_text(self.original, encoding='utf-8')

    def run_config(self, *args):
        output = io.StringIO()
        with patch.object(C, 'ENV', self.env), patch.object(C, 'ROOT', self.root / 'private'), patch.object(C.os, 'geteuid', lambda: 0, create=True), patch('sys.argv', ['configure.py', *map(str, args)]), contextlib.redirect_stdout(output):
            C.main()
        return output.getvalue()

    def test_selects_source_preserves_credentials_and_backs_up_original(self):
        output = self.run_config()
        text = self.env.read_text(encoding='utf-8')
        self.assertEqual(text.count('MEMBER_DATA_SOURCE='), 1)
        self.assertIn('MEMBER_DATA_SOURCE=KU52\n', text)
        self.assertIn('KU52_SYNC_TOKEN=' + 'a' * 40, text)
        self.assertIn('DB_PASSWORD=fixture-not-a-real-secret', text)
        backup, = (self.root / 'private').glob('reservation-env-before-*')
        self.assertEqual(backup.read_text(encoding='utf-8'), self.original)
        self.assertNotIn('fixture-not-a-real-secret', output)
        self.assertNotIn('a' * 40, output)

    def test_source_only_session_is_preserved_and_rerun_does_not_duplicate_keys(self):
        source = self.root / 'browser-state.json'
        source.write_text(json.dumps({'cookies': [{'domain': '.ku52.cn', 'value': 'fixture-cookie'}], 'origins': [{'origin': 'https://www.ku52.cn'}]}), encoding='utf-8')
        self.run_config('--session', source)
        self.run_config()
        self.assertEqual((self.root / 'private/browser-state.json').read_bytes(), source.read_bytes())
        self.assertEqual(self.env.read_text(encoding='utf-8').count('MEMBER_DATA_SOURCE='), 1)

    def test_other_website_session_is_rejected_before_config_changes(self):
        source = self.root / 'unrelated.json'
        source.write_text(json.dumps({'cookies': [{'domain': 'other.example'}], 'origins': []}), encoding='utf-8')
        with self.assertRaises(SystemExit):
            self.run_config('--session', source)
        self.assertEqual(self.env.read_text(encoding='utf-8'), self.original)
        self.assertFalse((self.root / 'private').exists())

    def test_upgrade_replaces_legacy_interval_with_daily_time_without_replacing_session(self):
        self.env.write_text(self.original + 'KU52_SYNC_INTERVAL_SECONDS=300\n', encoding='utf-8')
        private = self.root / 'private'; private.mkdir()
        session = private / 'browser-state.json'; session.write_text('existing-session-kept', encoding='utf-8')
        output = self.run_config('--interval-seconds', '300')
        text = self.env.read_text(encoding='utf-8')
        self.assertNotIn('KU52_SYNC_INTERVAL_SECONDS', text)
        self.assertIn('KU52_SYNC_DAILY_TIME=03:00\n', text)
        self.assertIn('KU52_SYNC_RETRY_SECONDS=300\n', text)
        self.assertEqual(session.read_text(encoding='utf-8'), 'existing-session-kept')
        self.assertIn('No page visit required', output)

    def test_invalid_daily_time_is_rejected_before_any_configuration_changes(self):
        for value in ('25:00', '3:00', '03:60', '03:00:00'):
            with self.subTest(value=value), self.assertRaises(SystemExit):
                self.run_config('--daily-time', value)
        self.assertEqual(self.env.read_text(encoding='utf-8'), self.original)


if __name__ == '__main__':
    unittest.main(verbosity=2)
