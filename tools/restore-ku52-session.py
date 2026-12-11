"""Replace only the existing KU52 worker's private login session, not its config or data."""
import argparse
from contextlib import contextmanager
from datetime import datetime, timezone
import json
import math
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import time
from urllib.parse import urlsplit

ROOT = Path('/etc/yuhetang-ku52-sync')
CONFIG = ROOT / 'config.json'
TIMER = 'yuhetang-ku52-sync.timer'
SERVICE = 'yuhetang-ku52-sync.service'


class RestoreError(RuntimeError):
    pass


def require(condition, message):
    if not condition:
        raise RestoreError(message)


def source_host(value):
    host = str(value).lower().lstrip('.')
    return host == 'ku52.cn' or host.endswith('.ku52.cn')


def validate_session(path, now=None):
    require(path.is_file() and not path.is_symlink(), 'Session must be a regular JSON file, not a symlink.')
    require(0 < path.stat().st_size <= 4_000_000, 'Unexpected session file size.')
    data = path.read_bytes()
    try:
        value = json.loads(data.decode('utf-8-sig'))
    except (ValueError, UnicodeError):
        raise RestoreError('Invalid session JSON.') from None
    require(isinstance(value, dict) and isinstance(value.get('cookies'), list)
            and isinstance(value.get('origins'), list), 'Expected a browser storage-state JSON export.')
    require(bool(value['cookies']), 'Session contains no cookies. Complete the KU52 login first.')
    now = time.time() if now is None else now
    tokens = []
    for cookie in value['cookies']:
        require(isinstance(cookie, dict) and source_host(cookie.get('domain', '')), 'Session includes a non-KU52 cookie.')
        if cookie.get('name') == 'employee-token':
            require(str(cookie.get('domain', '')).lower().lstrip('.') in ('ku52.cn', 'www.ku52.cn'),
                    'Login cookie is not scoped to the KU52 worker host.')
            token = cookie.get('value')
            require(isinstance(token, str) and token.strip(), 'KU52 login cookie is empty.')
            expiry = cookie.get('expires', -1)
            require(isinstance(expiry, (int, float)) and not isinstance(expiry, bool)
                    and math.isfinite(expiry), 'Invalid KU52 login cookie expiry.')
            require(expiry <= 0 or expiry > now, 'KU52 login cookie has expired. Log in again and export a new file.')
            tokens.append(token)
    require(bool(tokens), 'No employee-token cookie found. Complete the KU52 login first.')
    require(len(set(tokens)) == 1, 'Conflicting KU52 login cookies. Export a fresh isolated login session.')
    for origin in value['origins']:
        require(isinstance(origin, dict), 'Invalid browser origin.')
        parsed = urlsplit(str(origin.get('origin', '')))
        require(parsed.scheme == 'https' and source_host(parsed.hostname or '')
                and parsed.port in (None, 443) and not parsed.username and not parsed.password,
                'Session includes a non-KU52 browser origin.')
    return data


def destination(config_path=CONFIG, root=ROOT):
    require(config_path.is_file() and not config_path.is_symlink(), 'Existing worker config was not found.')
    try:
        config = json.loads(config_path.read_text(encoding='utf-8-sig'))
        path = Path(config['state'])
    except (ValueError, KeyError, TypeError):
        raise RestoreError('Existing worker config does not contain a valid session path.') from None
    if not path.is_absolute():
        path = config_path.parent / path
    require(path.resolve().is_relative_to(root.resolve()) and not path.is_symlink(),
            'Configured session path leaves the private worker directory. No changes made.')
    require(path.parent.is_dir() and (not path.exists() or path.is_file()), 'Configured session path is not a file.')
    return path


def atomic_write(path, data):
    fd, temporary = tempfile.mkstemp(prefix='.session-restore-', dir=path.parent)
    try:
        with os.fdopen(fd, 'wb') as stream:
            stream.write(data)
            stream.flush()
            os.fsync(stream.fileno())
        os.chmod(temporary, 0o600)
        os.replace(temporary, path)
    finally:
        Path(temporary).unlink(missing_ok=True)


def replace_session(target, data, root=ROOT):
    backup = None
    if target.exists():
        backups = root / 'session-backups'
        backups.mkdir(mode=0o700, exist_ok=True)
        require(not backups.is_symlink(), 'Session backup directory must not be a symlink.')
        os.chmod(backups, 0o700)
        stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
        backup = backups / ('browser-state-' + stamp + '.json')
        shutil.copyfile(target, backup)
        os.chmod(backup, 0o600)
    atomic_write(target, data)
    return backup


def systemctl(*args, required=True):
    result = subprocess.run(['systemctl', *args], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    if required:
        require(result.returncode == 0, 'systemctl ' + ' '.join(args) + ' failed. Check the named unit.')
    return result.returncode == 0


@contextmanager
def worker_lock(config_path):
    import fcntl
    with config_path.with_suffix('.lock').open('a+b') as stream:
        try:
            fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError:
            raise RestoreError('Another sync or session replacement is running. No session was changed.') from None
        yield


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--session', type=Path, required=True)
    parser.add_argument('--check-only', action='store_true', help='Validate the file format only; no remote authorization test')
    args = parser.parse_args()
    data = validate_session(args.session)
    print('FILE_OK: source-only session and unexpired login-cookie metadata; remote validity is not yet proven.', flush=True)
    if args.check_only:
        return
    require(hasattr(os, 'geteuid') and os.geteuid() == 0, 'Run with sudo on the existing Ubuntu worker.')
    target = destination()
    require(args.session.resolve() != target.resolve(), 'Use the newly uploaded file, not the installed session.')
    require(systemctl('cat', TIMER, required=False) and systemctl('cat', SERVICE, required=False),
            'Existing sync units were not found. No changes made.')
    timer_was_active = systemctl('is-active', '--quiet', TIMER, required=False)
    systemctl('stop', TIMER)
    try:
        systemctl('stop', SERVICE)
        with worker_lock(CONFIG):
            backup = replace_session(target, data)
        print('SESSION_REPLACED: private file only. Config, schedule, balances and customer data unchanged.', flush=True)
        if backup:
            print('BACKUP=' + str(backup), flush=True)
    except BaseException:
        if timer_was_active:
            systemctl('start', TIMER, required=False)
        raise
    # Schedule processing is asynchronous; do not make the administrator wait for the full backlog.
    systemctl('enable', '--now', TIMER)
    systemctl('start', '--no-block', SERVICE)
    print('WORKER_STARTED: open one customer and click retry once, then confirm a new source-data time.', flush=True)
    print('Authorization is confirmed only by a fresh SYNC state=READY (or authenticated NO_MATCH), not this file replacement.', flush=True)


if __name__ == '__main__':
    try:
        main()
    except RestoreError as error:
        print('STOP: ' + str(error), flush=True)
        raise SystemExit(1) from None
    except Exception as error:
        # Never print exception values that could contain the private session.
        print('STOP: ' + type(error).__name__ + '; session replacement was not confirmed.', flush=True)
        raise SystemExit(1) from None
