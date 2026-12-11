"""Offline, source-hash-guarded update for the existing KU52 worker only."""
import argparse
from contextlib import contextmanager
from datetime import datetime
import hashlib
import json
import os
from pathlib import Path
import shlex
import shutil
import subprocess
import tempfile

APP = Path('/opt/yuhetang-ku52-sync')
CONFIG = Path('/etc/yuhetang-ku52-sync/config.json')
BACKUPS = Path('/var/backups/yuhetang-ku52-sync')
PACKAGE = Path(__file__).resolve().parent
OLD_WORKER = '3ecaf02c933c36b6555c056e400caa8f448f1270a6c6630d7cd814d7ae8b4a2b'
FILES = ('worker.py', 'session_auth.py', 'authctl.py')
SERVICE = 'yuhetang-ku52-sync.service'
TIMER = 'yuhetang-ku52-sync.timer'


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def command(*args, check=True, timeout=120):
    result = subprocess.run(args, text=True, capture_output=True, timeout=timeout)
    require(not check or result.returncode == 0, 'Command failed: ' + args[0])
    return result


def verify_package(root):
    manifest = json.loads((root / 'release.json').read_text(encoding='utf-8'))
    expected = {*FILES, 'install-auto-login.py', 'README.md', 'verification.json'}
    require(set(manifest['files']) == expected, 'Unexpected package file list')
    for name, digest in manifest['files'].items():
        path = root / name
        require(path.is_file() and not path.is_symlink() and sha(path) == digest, 'Package checksum mismatch: ' + name)
        if name.endswith('.py'):
            compile(path.read_bytes(), name, 'exec')
    return manifest


def verify_install(app, config, manifest):
    require(app.is_dir() and not app.is_symlink(), 'Existing worker installation missing')
    require(config.is_file() and not config.is_symlink(), 'Existing worker config missing')
    current = app / 'worker.py'
    require(current.is_file() and not current.is_symlink(), 'Existing worker missing')
    require(sha(current) in (OLD_WORKER, manifest['files']['worker.py']),
            'Worker version differs; update stopped without changes. Current worker SHA256=' + sha(current))
    settings = json.loads(config.read_text(encoding='utf-8-sig'))
    session = Path(settings['state'])
    if not session.is_absolute():
        session = config.parent / session
    require(session.parent.resolve() == config.parent.resolve() and not session.is_symlink(),
            'Session path is outside the existing private config directory')
    for name in FILES:
        require(not (app / name).is_symlink(), 'Unexpected worker symlink')
    require((app / '.venv/bin/python').is_file(), 'Existing Python runtime missing')


def browser_check():
    env = os.environ.copy()
    result = command('systemctl', 'show', SERVICE, '-p', 'Environment', '--value')
    for item in shlex.split(result.stdout):
        if item.startswith('PLAYWRIGHT_BROWSERS_PATH='):
            env['PLAYWRIGHT_BROWSERS_PATH'] = item.split('=', 1)[1]
    # Use the installed runtime, with no source requests and no downloads.
    code = "from playwright.sync_api import sync_playwright\nwith sync_playwright() as p:\n b=p.chromium.launch(headless=True)\n b.close()\n print('BROWSER_SMOKE_OK')\n"
    probe = subprocess.run([str(APP / '.venv/bin/python'), '-B', '-c', code], env=env,
                           capture_output=True, text=True, timeout=90)
    require(probe.returncode == 0 and 'BROWSER_SMOKE_OK' in probe.stdout,
            'Existing browser cannot start. No files changed; install/repair the offline browser runtime first.')


def atomic_file(path, data):
    fd, temp = tempfile.mkstemp(prefix='.' + path.name + '-', dir=path.parent)
    try:
        with os.fdopen(fd, 'wb') as stream:
            stream.write(data)
            stream.flush()
            os.fsync(stream.fileno())
        os.chmod(temp, 0o600)
        os.replace(temp, path)
    finally:
        Path(temp).unlink(missing_ok=True)


def install_files(app, package, backups):
    backups.mkdir(parents=True, exist_ok=True, mode=0o700)
    require(not backups.is_symlink(), 'Unexpected backup symlink')
    backup = backups / ('auto-login-' + datetime.now().strftime('%Y%m%d-%H%M%S-%f'))
    backup.mkdir(mode=0o700)
    existing = []
    for name in FILES:
        current = app / name
        if current.exists():
            atomic_file(backup / name, current.read_bytes())
            existing.append(name)
    atomic_file(backup / 'restore.json', json.dumps({'existing': existing}).encode())
    try:
        for name in FILES:
            atomic_file(app / name, (package / name).read_bytes())
    except BaseException:
        restore_files(app, backup)
        raise
    return backup


def restore_files(app, backup):
    record = json.loads((backup / 'restore.json').read_text(encoding='utf-8'))
    require(set(record['existing']).issubset(FILES), 'Invalid backup file list')
    for name in FILES:
        require(not (app / name).is_symlink(), 'Unexpected target symlink')
        if name in record['existing']:
            require((backup / name).is_file() and not (backup / name).is_symlink(), 'Incomplete backup')
    for name in FILES:
        if name in record['existing']:
            atomic_file(app / name, (backup / name).read_bytes())
        else:
            (app / name).unlink(missing_ok=True)


@contextmanager
def stopped_worker():
    import fcntl
    active = command('systemctl', 'is-active', '--quiet', TIMER, check=False).returncode == 0
    if active:
        command('systemctl', 'stop', TIMER)
    stream = None
    try:
        command('systemctl', 'stop', SERVICE)
        stream = CONFIG.with_suffix('.lock').open('a+b')
        fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)
        yield
    finally:
        if stream:
            stream.close()
        if active:
            command('systemctl', 'start', TIMER)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--check', action='store_true')
    parser.add_argument('--rollback', type=Path)
    args = parser.parse_args()
    require(os.name == 'posix' and os.geteuid() == 0, 'Run with sudo on the existing Linux server')
    manifest = verify_package(PACKAGE)
    verify_install(APP, CONFIG, manifest)
    if args.rollback:
        backup = args.rollback.absolute()
        require(backup.parent.resolve() == BACKUPS.resolve() and not backup.is_symlink(), 'Invalid backup directory')
        with stopped_worker():
            restore_files(APP, backup)
        print('ROLLED_BACK worker code only; configuration and all business data preserved.')
        return
    browser_check()
    if args.check:
        print('CHECK_OK: package, worker baseline and existing browser; no files changed.')
        return
    with stopped_worker():
        backup = install_files(APP, PACKAGE, BACKUPS)
    print('INSTALLED: server auto-login worker. BACKUP=' + str(backup))
    print('Next: sudo /opt/yuhetang-ku52-sync/.venv/bin/python -B /opt/yuhetang-ku52-sync/authctl.py configure')
    print('No Java/admin/mini-program update, database initialization, browser download or credential import performed.')


if __name__ == '__main__':
    try:
        main()
    except Exception as exc:
        # All RuntimeErrors above are fixed text / code hashes, never private file data.
        print('STOP: ' + str(exc) if isinstance(exc, RuntimeError) else 'STOP type=' + type(exc).__name__)
        raise SystemExit(1) from None
