import contextlib
import importlib.util
import io
import json
from pathlib import Path
import tempfile
import time
import unittest
from unittest.mock import patch

spec = importlib.util.spec_from_file_location('restore_session', Path(__file__).with_name('restore-ku52-session.py'))
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)


def fixture(**cookie):
    return {'cookies': [dict(name='employee-token', value='fixture-not-a-real-login',
                             domain='.ku52.cn', path='/', expires=time.time() + 600, **cookie)],
            'origins': [{'origin': 'https://www.ku52.cn', 'localStorage': []}]}


class RestoreSessionTests(unittest.TestCase):
    def validate(self, value):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / 'session.json'
            path.write_text(json.dumps(value), encoding='utf-8')
            return module.validate_session(path)

    def test_valid_session_without_leaking_token(self):
        data = self.validate(fixture())
        self.assertIn(b'employee-token', data)

    def test_expired_cookie_rejected(self):
        value = fixture()
        value['cookies'][0]['expires'] = 1
        with self.assertRaisesRegex(module.RestoreError, 'expired'):
            self.validate(value)

    def test_foreign_domain_or_origin_rejected(self):
        for item in ('cookies', 'origins'):
            value = fixture()
            if item == 'cookies':
                value[item][0]['domain'] = 'evilku52.cn'
            else:
                value[item][0]['origin'] = 'https://ku52.cn.evil.invalid'
            with self.assertRaisesRegex(module.RestoreError, 'non-KU52'):
                self.validate(value)

    def test_missing_or_conflicting_token_rejected(self):
        value = fixture()
        value['cookies'][0]['name'] = 'unrelated-cookie'
        with self.assertRaisesRegex(module.RestoreError, 'No employee-token'):
            self.validate(value)
        value = fixture()
        value['cookies'].append({**value['cookies'][0], 'value': 'different-fixture'})
        with self.assertRaisesRegex(module.RestoreError, 'Conflicting'):
            self.validate(value)

    def test_backup_and_config_preserved(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            target = root / 'browser-state.json'
            target.write_bytes(b'old-session')
            config = root / 'config.json'
            original = json.dumps({'state': str(target), 'api': 'http://127.0.0.1:8790', 'token': 'fixture-internal'}).encode()
            config.write_bytes(original)
            self.assertEqual(module.destination(config, root), target)
            backup = module.replace_session(target, b'new-session', root)
            self.assertEqual(target.read_bytes(), b'new-session')
            self.assertEqual(backup.read_bytes(), b'old-session')
            self.assertEqual(config.read_bytes(), original)

    def test_unsafe_destination_rejected(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            config = root / 'config.json'
            config.write_text(json.dumps({'state': '../outside.json'}))
            with self.assertRaisesRegex(module.RestoreError, 'leaves'):
                module.destination(config, root)

    def test_write_failure_keeps_old_session(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            target = root / 'browser-state.json'
            target.write_bytes(b'old-session')
            with patch.object(module.os, 'replace', side_effect=OSError('synthetic')):
                with self.assertRaises(OSError):
                    module.replace_session(target, b'new-session', root)
            self.assertEqual(target.read_bytes(), b'old-session')
            self.assertFalse(list(root.glob('.session-restore-*')))

    def test_check_only_never_starts_worker_or_prints_credentials(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / 'new.json'
            path.write_text(json.dumps(fixture()))
            output = io.StringIO()
            with patch('sys.argv', ['restore', '--session', str(path), '--check-only']), patch.object(module, 'systemctl') as ctl, contextlib.redirect_stdout(output):
                module.main()
            ctl.assert_not_called()
            self.assertNotIn('fixture-not-a-real-login', output.getvalue())
            self.assertIn('remote validity is not yet proven', output.getvalue())


if __name__ == '__main__':
    unittest.main()
