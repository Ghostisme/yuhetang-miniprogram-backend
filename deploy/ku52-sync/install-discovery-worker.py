"""Install the midnight worker after a verified full Java release; never patch its JAR."""
import argparse
from datetime import datetime, timezone
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import time

ROOT = Path(__file__).resolve().parent
SPEC = importlib.util.spec_from_file_location('discovery_install_helpers', ROOT / 'install-discovery.py')
BASE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(BASE)
SHOPS = {'1030', '1031', '1032', '1411', '1577', '2524', '3938', '4506', '4545'}
UNITS = ('yuhetang-ku52-discovery.service', 'yuhetang-ku52-discovery.timer')
SYSTEMD = Path('/etc/systemd/system')
BACKUPS = Path('/var/backups/yuhetang-ku52-sync')


def require(condition, code):
    if not condition:
        raise ValueError(code)


def verify(root):
    manifest = BASE.verify_package(root)
    required = {'install-discovery.py', 'install-discovery-worker.py', 'member_discovery.py',
                'history.json.gz', *UNITS}
    require(required <= manifest['files'].keys(), 'WORKER_PACKAGE_INCOMPLETE')
    require(manifest.get('mode') == 'full-release-worker', 'WORKER_ONLY_PACKAGE_REQUIRED')
    return manifest


def configuration(config, settings, since):
    require(set(str(k) for k, v in config['stores'].items() if v.get('storeId')) == SHOPS,
            'NINE_STORE_MAPPING_REQUIRED')
    require(settings.get('since') == since and settings.get('timezone') == 'Asia/Shanghai'
            and settings.get('dailyTime') == '00:00' and 1 <= settings.get('overlapDays', 2) <= 7,
            'DISCOVERY_SETTINGS_DIFFER_FROM_RELEASE')
    value = datetime.fromisoformat(since)
    require(value.tzinfo is not None, 'SINCE_OFFSET_REQUIRED')


def preflight(manifest):
    current, env, already, browser_env = BASE.preflight(manifest)
    import sys
    sys.path.insert(0, str(BASE.INSTALLED))
    from worker import api, load_config
    # Production stores are held in storesFile; use the same resolver as the
    # running worker instead of expecting an embedded stores mapping.
    config = load_config(BASE.PRIVATE / 'config.json')
    settings = BASE.PRIVATE / 'member-discovery.json'
    desired = dict(since=manifest['since'], timezone='Asia/Shanghai', dailyTime='00:00', overlapDays=2)
    configuration(config, json.loads(settings.read_text()) if settings.exists() else desired, manifest['since'])
    # An authenticated read proves the full JAR has both V22 and the matching API.
    api(config, 'discovery/status', {})
    if already:
        for name in ('member_discovery.py',):
            require((BASE.INSTALLED / name).is_file() and BASE.digest((BASE.INSTALLED / name).read_bytes())
                    == manifest['files'][name], 'INSTALLED_WORKER_CHANGED')
    else:
        for path in (BASE.INSTALLED / 'member_discovery.py', *(SYSTEMD / n for n in UNITS)):
            require(not path.exists() and not path.is_symlink(), 'EXISTING_DISCOVERY_INSTALL_REQUIRES_REVIEW')
    return already, browser_env


def apply(manifest):
    already, browser_env = preflight(manifest)
    if already:
        require(BASE.read(['systemctl', 'is-enabled', UNITS[1]]) == 'enabled', 'INSTALLED_TIMER_DISABLED')
        require(BASE.read(['systemctl', 'is-active', UNITS[1]]) == 'active', 'INSTALLED_TIMER_INACTIVE')
        print(json.dumps(dict(state='ALREADY_INSTALLED', releaseId=manifest['releaseId'])))
        return
    folder = BACKUPS / ('full-worker-' + manifest['releaseId'])
    require(not folder.exists(), 'WORKER_BACKUP_EXISTS_INSPECT_PREVIOUS_ATTEMPT')
    folder.mkdir(mode=0o700, parents=True)
    os.chmod(folder, 0o700)
    settings = BASE.PRIVATE / 'member-discovery.json'
    receipt = BASE.PRIVATE / 'member-discovery-release.json'
    destinations = {BASE.INSTALLED / 'member_discovery.py': (ROOT / 'member_discovery.py').read_bytes()}
    for name in UNITS:
        content = (ROOT / name).read_text(encoding='utf-8')
        if name.endswith('.service'):
            content = BASE.service_unit(content, browser_env)
        destinations[SYSTEMD / name] = content.encode()
    if not settings.exists():
        destinations[settings] = (json.dumps(dict(since=manifest['since'], timezone='Asia/Shanghai',
                                                dailyTime='00:00', overlapDays=2), indent=2) + '\n').encode()
    record = dict(releaseId=manifest['releaseId'], jarSha256=manifest['baselineJarSha256'],
                  image=manifest['baselineImage'], backup=str(folder), mode='full-release-worker',
                  installedAt=datetime.now(timezone.utc).isoformat())
    destinations[receipt] = (json.dumps(record, indent=2) + '\n').encode()
    before = {}
    for i, path in enumerate(destinations):
        require(not path.is_symlink(), 'INSTALL_DESTINATION_SYMLINK')
        before[path] = path.read_bytes() if path.exists() else None
        if before[path] is not None:
            BASE.atomic(folder / (str(i) + '.original'), before[path])
    previous = BASE.timer_active()
    changed = []
    try:
        subprocess.run(['systemctl', 'stop', 'yuhetang-ku52-sync.timer'], check=True)
        deadline = time.monotonic() + 660
        while BASE.read(['systemctl', 'show', 'yuhetang-ku52-sync.service', '-p', 'ActiveState', '--value']) in ('active', 'activating', 'deactivating'):
            require(time.monotonic() < deadline, 'EXISTING_BATCH_DID_NOT_FINISH')
            time.sleep(2)
        for path, data in destinations.items():
            BASE.atomic(path, data)
            changed.append(path)
            if path.parent == SYSTEMD:
                os.chmod(path, 0o644)
        subprocess.run(['systemctl', 'daemon-reload'], check=True)
        with (folder / 'seed.log').open('wb') as log:
            os.chmod(folder / 'seed.log', 0o600)
            subprocess.run([str(BASE.INSTALLED / '.venv/bin/python'), '-B',
                            str(BASE.INSTALLED / 'member_discovery.py'), '--config', str(BASE.PRIVATE / 'config.json'),
                            '--settings', str(settings), '--seed', str(ROOT / 'history.json.gz')],
                           stdout=log, stderr=subprocess.STDOUT, check=True, timeout=90)
        subprocess.run(['systemd-analyze', 'verify', *(str(SYSTEMD / n) for n in UNITS)],
                       check=True, capture_output=True, timeout=30)
        subprocess.run(['systemctl', 'enable', '--now', UNITS[1]], check=True, capture_output=True)
        subprocess.run(['systemctl', 'start', '--no-block', UNITS[0]], check=True)
        print(json.dumps(dict(state='INSTALLED', releaseId=manifest['releaseId'], backup=str(folder),
                              schedule='00:00 Asia/Shanghai', since=manifest['since'], backfill='STARTED',
                              jarModified=False, existingWorkerModified=False)))
    except BaseException:
        subprocess.run(['systemctl', 'disable', '--now', UNITS[1]], capture_output=True)
        # Only local installation files are rolled back. Financial data and checkpoints stay intact.
        for path in reversed(changed):
            if before[path] is None:
                path.unlink(missing_ok=True)
            else:
                BASE.atomic(path, before[path])
        subprocess.run(['systemctl', 'daemon-reload'], check=True)
        raise
    finally:
        if previous:
            subprocess.run(['systemctl', 'start', 'yuhetang-ku52-sync.timer'], check=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--check', action='store_true')
    args = parser.parse_args()
    try:
        manifest = verify(ROOT)
        if args.check:
            already, _ = preflight(manifest)
            print(json.dumps(dict(state='CHECK_PASSED', alreadyInstalled=already, changesMade=False)))
        else:
            apply(manifest)
    except Exception as exc:
        parser.exit(1, 'WORKER_INSTALL_STOP: ' + type(exc).__name__ + ':' + str(exc) + '\n')


if __name__ == '__main__':
    main()
