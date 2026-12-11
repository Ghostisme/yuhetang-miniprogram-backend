"""Verify full-release worker installation and rollback without accessing production."""
from contextlib import ExitStack
import importlib.util
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

SOURCE = Path(__file__).resolve().parents[1] / 'deploy/ku52-sync'
SPEC = importlib.util.spec_from_file_location('full_discovery_install', SOURCE / 'install-discovery-worker.py')
INSTALL = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(INSTALL)
SINCE = '2026-11-10T00:00:00+08:00'


class WorkerInstallTests(unittest.TestCase):
    def test_preflight_resolves_production_external_stores_file(self):
        worker_spec = importlib.util.spec_from_file_location('worker', SOURCE / 'worker.py')
        worker = importlib.util.module_from_spec(worker_spec)
        worker_spec.loader.exec_module(worker)
        with tempfile.TemporaryDirectory() as directory, ExitStack() as stack:
            root = Path(directory)
            private, installed = root / 'private', root / 'worker'
            private.mkdir(); installed.mkdir()
            mapping = {s: {'storeId': 'new-' + s} for s in INSTALL.SHOPS}
            (private / 'stores.json').write_text(json.dumps({'stores': mapping}))
            (private / 'config.json').write_text(json.dumps({'state': 'session.json', 'storesFile': 'stores.json'}))
            stack.enter_context(patch.object(INSTALL.BASE, 'PRIVATE', private))
            stack.enter_context(patch.object(INSTALL.BASE, 'INSTALLED', installed))
            stack.enter_context(patch.object(INSTALL.BASE, 'preflight', return_value=({}, {}, False, {})))
            stack.enter_context(patch.dict(sys.modules, {'worker': worker}))
            stack.enter_context(patch.object(sys, 'path', list(sys.path)))
            api = stack.enter_context(patch.object(worker, 'api', return_value={}))
            before = (private / 'config.json').read_bytes()
            self.assertEqual(INSTALL.preflight({'since': SINCE}), (False, {}))
            resolved, endpoint, payload = api.call_args.args
            self.assertEqual(resolved['stores'], mapping)
            self.assertEqual(endpoint, 'discovery/status')
            self.assertEqual(payload, {})
            self.assertEqual((private / 'config.json').read_bytes(), before)

    def test_configuration_requires_all_nine_stores_and_exact_midnight_baseline(self):
        config = {'stores': {s: {'storeId': 'new-' + s} for s in INSTALL.SHOPS}}
        settings = dict(since=SINCE, timezone='Asia/Shanghai', dailyTime='00:00', overlapDays=2)
        INSTALL.configuration(config, settings, SINCE)
        with self.assertRaisesRegex(ValueError, 'NINE_STORE'):
            INSTALL.configuration({'stores': {'1030': {'storeId': 'new'}}}, settings, SINCE)
        with self.assertRaisesRegex(ValueError, 'SETTINGS_DIFFER'):
            INSTALL.configuration(config, {**settings, 'dailyTime': '03:00'}, SINCE)
        with self.assertRaisesRegex(ValueError, 'SETTINGS_DIFFER'):
            INSTALL.configuration(config, {**settings, 'since': '2026-11-24T00:00:00+08:00'}, SINCE)

    def scenario(self, fail=False):
        with tempfile.TemporaryDirectory() as directory, ExitStack() as stack:
            root = Path(directory)
            private, installed, units, backups = [root / n for n in ('private', 'worker', 'units', 'backups')]
            for path in (private, installed, units): path.mkdir()
            (private / 'config.json').write_text('{"token":"preserve-existing"}')
            (installed / 'worker.py').write_text('existing financial worker')
            calls = []
            def command(argv, **kwargs):
                calls.append(argv)
                if fail and '--seed' in argv:
                    raise subprocess.CalledProcessError(1, argv)
                return subprocess.CompletedProcess(argv, 0, '', '')
            for name, value in (('PRIVATE', private), ('INSTALLED', installed)):
                stack.enter_context(patch.object(INSTALL.BASE, name, value))
            for name, value in (('SYSTEMD', units), ('BACKUPS', backups)):
                stack.enter_context(patch.object(INSTALL, name, value))
            stack.enter_context(patch.object(INSTALL, 'preflight', return_value=(False, {})))
            stack.enter_context(patch.object(INSTALL.BASE, 'timer_active', return_value=True))
            stack.enter_context(patch.object(INSTALL.BASE, 'read', return_value='inactive'))
            stack.enter_context(patch.object(INSTALL.subprocess, 'run', side_effect=command))
            manifest = dict(releaseId='20261211-230000', since=SINCE, baselineJarSha256='a'*64,
                            baselineImage='yuhetang-java-api:20261211-230000')
            if fail:
                with self.assertRaises(subprocess.CalledProcessError): INSTALL.apply(manifest)
                self.assertFalse((installed / 'member_discovery.py').exists())
                self.assertFalse((private / 'member-discovery.json').exists())
                self.assertFalse((private / 'member-discovery-release.json').exists())
                self.assertFalse(any(units.iterdir()))
            else:
                INSTALL.apply(manifest)
                self.assertEqual((installed / 'member_discovery.py').read_bytes(), (SOURCE / 'member_discovery.py').read_bytes())
                settings = json.loads((private / 'member-discovery.json').read_text())
                self.assertEqual(settings['since'], SINCE)
                self.assertEqual(settings['dailyTime'], '00:00')
                self.assertIn(['systemctl', 'start', '--no-block', INSTALL.UNITS[0]], calls)
            self.assertEqual((installed / 'worker.py').read_text(), 'existing financial worker')
            self.assertEqual((private / 'config.json').read_text(), '{"token":"preserve-existing"}')
            self.assertEqual(calls[-1], ['systemctl', 'start', 'yuhetang-ku52-sync.timer'])
            self.assertFalse(any(argv[0] == 'docker' for argv in calls))
            self.assertFalse(any('stop' in argv and 'yuhetang-ku52-sync.service' in argv for argv in calls))

    def test_install_preserves_java_financial_worker_and_existing_timer(self):
        self.scenario()

    def test_failed_seed_restores_installation_files_and_resumes_existing_timer(self):
        self.scenario(fail=True)


if __name__ == '__main__':
    unittest.main()
