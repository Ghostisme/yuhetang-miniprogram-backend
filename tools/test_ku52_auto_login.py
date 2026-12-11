"""No real credentials, KU52 traffic, database or customer messages in these tests."""
import asyncio
from contextlib import redirect_stdout
import hashlib
import importlib.util
import io
import json
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import AsyncMock, patch

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / 'deploy/ku52-sync'
sys.path.insert(0, str(SOURCE))
import session_auth as A
import worker as W

SPEC = importlib.util.spec_from_file_location('install_auto_login', SOURCE / 'install-auto-login.py')
INSTALL = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(INSTALL)


def session(token='fixture-only-token'):
    return {'cookies': [{'name': 'employee-token', 'value': token, 'domain': '.ku52.cn',
                         'path': '/', 'expires': -1, 'httpOnly': False, 'secure': True, 'sameSite': 'Lax'}], 'origins': []}


class AuthTests(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)
        self.manager = A.SessionAuth({'state': str(self.root / 'state.json')})
        A.atomic_write(self.manager.session, session())
        A.atomic_write(self.manager.credentials, {'enabled': True, 'username': 'fixture-user', 'password': 'fixture-secret'})

    def tearDown(self):
        self.temp.cleanup()

    async def test_normal_expiry_relogs_once_and_only_query_confirms_ready(self):
        with patch.object(A, 'browser_login', new=AsyncMock(return_value=session('replacement'))) as login:
            self.assertTrue(await self.manager.recover())
        login.assert_awaited_once()
        self.assertEqual(self.manager.public_status()['state'], 'SESSION_SAVED')
        self.assertEqual(json.loads(self.manager.session.read_bytes()), session('replacement'))
        self.manager.confirm_success()
        self.assertEqual(self.manager.public_status()['state'], 'READY')
        self.assertIn('lastSuccessAt', self.manager.public_status())

    async def test_challenge_blocks_new_worker_processes_without_more_passwords(self):
        before = self.manager.session.read_bytes()
        with patch.object(A, 'browser_login', new=AsyncMock(side_effect=A.AuthFailure('CHALLENGE_REQUIRED'))) as login:
            self.assertFalse(await self.manager.recover())
            for _ in range(4):
                manager = A.SessionAuth({'state': str(self.manager.session)})
                self.assertTrue(manager.blocked())
                self.assertFalse(await manager.recover())
        self.assertEqual(login.await_count, 1)
        self.assertEqual(self.manager.session.read_bytes(), before)
        self.assertEqual(self.manager.public_status()['reason'], 'CHALLENGE_REQUIRED')

    async def test_network_failure_has_exponential_bounded_cooldown(self):
        with patch.object(A, 'browser_login', new=AsyncMock(side_effect=A.AuthFailure('LOGIN_NETWORK_ERROR'))) as login:
            self.assertFalse(await self.manager.recover())
            self.assertTrue(self.manager.blocked())
            self.assertFalse(await self.manager.recover())
            self.assertEqual(login.await_count, 1)
            self.assertEqual(self.manager.public_status()['failures'], 1)
            self.assertIn('nextAttemptAt', self.manager.public_status())

    async def test_expired_cooldown_allows_one_new_attempt(self):
        self.manager.save_status('RETRY_WAIT', 'LOGIN_NETWORK_ERROR', failures=1, nextAttemptEpoch=1)
        with patch.object(A, 'browser_login', new=AsyncMock(return_value=session())) as login:
            self.assertTrue(await self.manager.recover())
        login.assert_awaited_once()

    async def test_new_local_session_automatically_clears_global_block(self):
        self.manager.save_status('ACTION_REQUIRED', 'CHALLENGE_REQUIRED')
        A.atomic_write(self.manager.session, session('manually-renewed'))
        self.assertFalse(self.manager.blocked())
        self.assertEqual(self.manager.public_status()['state'], 'PENDING_CHECK')

    async def test_explicit_retry_can_retry_rejected_credentials(self):
        self.manager.save_status('ACTION_REQUIRED', 'LOGIN_NOT_COMPLETED')
        with patch.object(A, 'browser_login', new=AsyncMock(return_value=session())):
            self.assertTrue(await self.manager.recover(force=True))

    async def test_disabled_by_default_no_browser(self):
        self.manager.credentials.unlink()
        self.assertFalse(self.manager.configured())
        with patch.object(A, 'browser_login', new=AsyncMock()) as login:
            self.assertFalse(await self.manager.recover())
        login.assert_not_awaited()

    async def test_password_rejection_does_not_replace_previous_session(self):
        before = self.manager.session.read_bytes()
        with patch.object(A, 'browser_login', new=AsyncMock(side_effect=A.AuthFailure('LOGIN_NOT_COMPLETED'))):
            self.assertFalse(await self.manager.recover())
        self.assertEqual(before, self.manager.session.read_bytes())
        self.assertEqual(self.manager.public_status()['state'], 'ACTION_REQUIRED')

    async def test_auth_logs_and_public_status_never_include_private_data(self):
        output = io.StringIO()
        with redirect_stdout(output), patch.object(A, 'browser_login', new=AsyncMock(return_value=session())):
            await self.manager.recover()
            self.manager.confirm_success()
        text = output.getvalue() + json.dumps(self.manager.public_status())
        for forbidden in ('fixture-secret', 'fixture-user', 'fixture-only-token', 'fingerprint', 'password', 'cookies'):
            self.assertNotIn(forbidden, text)

    async def test_unexpected_browser_exception_is_redacted_and_pauses(self):
        with patch.object(A, 'browser_login', new=AsyncMock(side_effect=ValueError('fixture-secret'))):
            self.assertFalse(await self.manager.recover())
        self.assertEqual(self.manager.public_status()['reason'], 'LOGIN_NOT_COMPLETED')

    async def test_interrupted_login_cannot_submit_password_again_immediately(self):
        self.manager.save_status('ATTEMPTING', 'NORMAL_LOGIN')
        with patch.object(A, 'browser_login', new=AsyncMock()) as login:
            self.assertFalse(await self.manager.recover())
        login.assert_not_awaited()

    async def test_invalid_new_session_never_overwrites_previous(self):
        before = self.manager.session.read_bytes()
        with patch.object(A, 'browser_login', new=AsyncMock(return_value={'cookies': [], 'origins': []})):
            self.assertFalse(await self.manager.recover())
        self.assertEqual(before, self.manager.session.read_bytes())

    async def test_atomic_write_failure_preserves_existing_json(self):
        before = self.manager.session.read_bytes()
        with patch.object(A.os, 'replace', side_effect=OSError('fixture')):
            with self.assertRaises(OSError):
                A.atomic_write(self.manager.session, session('replacement'))
        self.assertEqual(before, self.manager.session.read_bytes())

    async def test_insecure_credentials_cannot_be_used(self):
        if os.name == 'nt':
            self.skipTest('POSIX mode enforcement runs on Linux')
        self.manager.credentials.chmod(0o644)
        with patch.object(A, 'browser_login', new=AsyncMock()) as login:
            with self.assertRaises(A.AuthFailure):
                await self.manager.recover()
        login.assert_not_awaited()


class SessionValidationTests(unittest.TestCase):
    def test_cookie_scope_and_token_validation(self):
        good = session()
        good['cookies'].append({'name': 'foreign-secret', 'value': 'x', 'domain': 'evil.invalid'})
        self.assertEqual(len(A.normalized_session(good)['cookies']), 1)
        for token in ('', 'spaces inside', '\n', '你好'):
            with self.subTest(token=token), self.assertRaises(A.AuthFailure):
                A.normalized_session(session(token))
        for expires in (0, 1, float('nan'), 'forever', True):
            value = session(); value['cookies'][0]['expires'] = expires
            with self.subTest(expires=expires), self.assertRaises(A.AuthFailure):
                A.normalized_session(value)

    def test_only_normal_https_source_locations_are_accepted(self):
        self.assertTrue(A.trusted_url('https://www.ku52.cn/v2/login2.html'))
        self.assertTrue(A.trusted_url('https://cdn.ku52.cn/a.js'))
        for url in ('https://ku52.cn.evil.invalid', 'http://ku52.cn', 'https://evil@ku52.cn',
                    'https://ku52.cn:444', 'file:///tmp/x', 'https://ku52.cn:bad'):
            self.assertFalse(A.trusted_url(url))


class WorkerRecoveryTests(unittest.IsolatedAsyncioTestCase):
    async def execute(self, values, auth, contexts=2):
        results = []
        jobs = [{'customerProfileId': 'fixture-a', 'leaseToken': 'lease', 'phone': '13900006101'}, {}]
        def api(config, endpoint, body):
            if endpoint == 'claim':
                return {'job': jobs.pop(0)}
            results.append(body)
            return {'state': body['state']}
        instances = [AsyncMock() for _ in range(contexts)]
        for instance in instances:
            instance.__aenter__.return_value = instance
        with patch.object(A, 'SessionAuth', return_value=auth), \
             patch.object(W, 'api', side_effect=api), \
             patch.object(W, 'MemberQuery', side_effect=instances) as constructor, \
             patch.object(W, 'collect', new=AsyncMock(side_effect=values)) as collect:
            await W.run({'state': 'fixture-state.json'}, 2)
        return results, instances, constructor, collect

    def auth(self):
        auth = unittest.mock.Mock()
        auth.configured.return_value = True
        auth.blocked.return_value = False
        auth.recover = AsyncMock(return_value=True)
        return auth

    async def test_expiry_retries_same_leased_customer_after_login(self):
        auth = self.auth()
        results, contexts, _, collect = await self.execute([W.NeedsLogin(), {'state': 'READY'}], auth)
        self.assertEqual([r['state'] for r in results], ['READY'])
        self.assertEqual(collect.await_count, 2)
        self.assertEqual({c.args[1] for c in collect.call_args_list}, {'13900006101'})
        auth.recover.assert_awaited_once(); auth.confirm_success.assert_called_once()
        contexts[0].__aexit__.assert_awaited_once(); contexts[1].__aexit__.assert_awaited_once()

    async def test_challenge_keeps_job_login_required_without_hanging(self):
        auth = self.auth(); auth.recover.return_value = False
        results, _, _, _ = await self.execute([W.NeedsLogin()], auth)
        self.assertEqual(results[0]['state'], 'LOGIN_REQUIRED')
        auth.confirm_success.assert_not_called()

    async def test_global_pause_does_not_query_source(self):
        auth = self.auth(); auth.blocked.return_value = True; auth.recover.return_value = False
        results, _, constructor, collect = await self.execute([], auth)
        self.assertEqual(results[0]['state'], 'LOGIN_REQUIRED')
        constructor.assert_not_called(); collect.assert_not_awaited()

    async def test_rejected_new_session_does_not_login_forever(self):
        auth = self.auth()
        results, _, _, _ = await self.execute([W.NeedsLogin(), W.NeedsLogin()], auth)
        self.assertEqual(results[0]['state'], 'LOGIN_REQUIRED')
        auth.recover.assert_awaited_once(); auth.reject_new_session.assert_called_once()

    async def test_source_failure_after_login_not_misreported_as_success(self):
        auth = self.auth()
        results, _, _, _ = await self.execute([W.NeedsLogin(), W.AccessStopped()], auth)
        self.assertEqual(results[0]['state'], 'ERROR')
        auth.confirm_success.assert_not_called()


class InstallTests(unittest.TestCase):
    def test_unknown_worker_baseline_is_rejected_before_changes(self):
        with tempfile.TemporaryDirectory() as temporary:
            root=Path(temporary);app=root/'app';app.mkdir();config=root/'config.json'
            (app/'worker.py').write_bytes(b'unrelated-newer-worker')
            config.write_text(json.dumps({'state':str(root/'state.json')}))
            with self.assertRaisesRegex(RuntimeError, 'version differs'):
                INSTALL.verify_install(app, config, {'files':{'worker.py':'newhash'}})
            self.assertEqual((app/'worker.py').read_bytes(), b'unrelated-newer-worker')

    def test_install_only_changes_worker_code_and_rolls_back(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary); app = root/'app'; package=root/'pkg'
            app.mkdir();package.mkdir()
            (app/'worker.py').write_bytes(b'old worker')
            (app/'stores.json').write_bytes(b'keep stores')
            for name in INSTALL.FILES:
                (package/name).write_bytes(b'new ' + name.encode())
            backup = INSTALL.install_files(app, package, root/'backups')
            self.assertEqual((app/'worker.py').read_bytes(), b'new worker.py')
            self.assertEqual((app/'stores.json').read_bytes(), b'keep stores')
            INSTALL.restore_files(app, backup)
            self.assertEqual((app/'worker.py').read_bytes(), b'old worker')
            self.assertFalse((app/'session_auth.py').exists())

    def test_failed_install_restores_worker(self):
        with tempfile.TemporaryDirectory() as temporary:
            root=Path(temporary);app=root/'app';package=root/'pkg';app.mkdir();package.mkdir()
            (app/'worker.py').write_bytes(b'old')
            (package/'worker.py').write_bytes(b'new')
            with self.assertRaises(FileNotFoundError):
                INSTALL.install_files(app, package, root/'backups')
            self.assertEqual((app/'worker.py').read_bytes(), b'old')


if __name__ == '__main__':
    unittest.main(verbosity=2)
