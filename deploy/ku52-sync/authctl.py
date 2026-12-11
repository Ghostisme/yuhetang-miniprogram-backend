"""Manage private server-side KU52 auto sign-in; never change business configuration."""
import argparse
import asyncio
from contextlib import contextmanager
import getpass
import json
import os
from pathlib import Path
import shlex
import subprocess

from session_auth import SessionAuth, AuthFailure, atomic_write

SERVICE = 'yuhetang-ku52-sync.service'
TIMER = 'yuhetang-ku52-sync.timer'
DEFAULT_CONFIG = Path('/etc/yuhetang-ku52-sync/config.json')


def systemctl(*args, check=True):
    result = subprocess.run(['systemctl', *args], capture_output=True, text=True, timeout=120)
    if check and result.returncode:
        raise AuthFailure('SYSTEMD_COMMAND_FAILED')
    return result


def browser_environment():
    result = systemctl('show', SERVICE, '-p', 'Environment', '--value', check=False)
    for item in shlex.split(result.stdout):
        if item.startswith('PLAYWRIGHT_BROWSERS_PATH='):
            os.environ['PLAYWRIGHT_BROWSERS_PATH'] = item.split('=', 1)[1]


def auth_for(config_path):
    if config_path.is_symlink() or not config_path.is_file():
        raise AuthFailure('WORKER_CONFIG_MISSING')
    config = json.loads(config_path.read_text(encoding='utf-8-sig'))
    path = Path(config['state'])
    if not path.is_absolute():
        path = config_path.parent / path
    if path.is_symlink() or path.parent.resolve() != config_path.parent.resolve():
        raise AuthFailure('SESSION_OUTSIDE_PRIVATE_DIRECTORY')
    return SessionAuth({'state': str(path)})


@contextmanager
def paused_worker(config_path):
    """Don't race a scheduled worker or restore-session; preserve timer enablement."""
    import fcntl
    active = systemctl('is-active', '--quiet', TIMER, check=False).returncode == 0
    if active:
        systemctl('stop', TIMER)
    stream = None
    try:
        systemctl('stop', SERVICE)
        stream = config_path.with_suffix('.lock').open('a+b')
        fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)
        yield
    finally:
        if stream:
            stream.close()
        if active:
            systemctl('start', TIMER)
            systemctl('start', '--no-block', SERVICE)


async def browser_check():
    from playwright.async_api import async_playwright
    async with async_playwright() as p:
        browser = await p.chromium.launch(headless=True)
        try:
            page = await browser.new_page()
            await page.route('**/*', lambda route: route.abort())
            await page.set_content('<title>YU Health</title><p>browser ready</p>')
            if await page.locator('p').inner_text() != 'browser ready':
                raise AuthFailure('BROWSER_CHECK_FAILED')
        finally:
            await browser.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=('configure', 'status', 'retry', 'check'))
    parser.add_argument('--config', type=Path, default=DEFAULT_CONFIG)
    args = parser.parse_args()
    if os.name != 'posix' or os.geteuid() != 0:
        raise AuthFailure('RUN_WITH_SUDO_ON_SERVER')
    config_path = args.config.absolute()
    auth = auth_for(config_path)
    if args.action == 'status':
        print(json.dumps(auth.public_status(), ensure_ascii=False, indent=2))
        return 0
    browser_environment()
    if args.action == 'check':
        asyncio.run(browser_check())
        print('BROWSER_SMOKE_OK (local launch only; not source authorization proof)')
        return 0
    if args.action == 'configure':
        # Obtain credentials before stopping the running timer or writing files.
        username = getpass.getpass('酷鼠登录账号（不回显）: ').strip()
        password = getpass.getpass('酷鼠登录密码（不回显）: ')
        confirm = getpass.getpass('再次输入密码（不回显）: ')
        if not username or not password or password != confirm or len(username) > 256 or len(password) > 1024:
            raise AuthFailure('CREDENTIALS_EMPTY_OR_CONFIRM_MISMATCH')
        asyncio.run(browser_check())
        with paused_worker(config_path):
            # An earlier rejected account can be retried only on this explicit operation.
            if auth.status_file.is_symlink():
                raise AuthFailure('PRIVATE_PATH_INVALID')
            atomic_write(auth.credentials, {'schema': 1, 'enabled': True, 'username': username, 'password': password})
            atomic_write(auth.status_file, {})
            success = asyncio.run(auth.recover(force=True))
    else:
        with paused_worker(config_path):
            success = asyncio.run(auth.recover(force=True))
    print(json.dumps(auth.public_status(), ensure_ascii=False, indent=2))
    print('SESSION_SAVED; wait for AUTH state=READY and SYNC state=READY/NO_MATCH to confirm source access.'
          if success else 'LOGIN_NOT_RESTORED; inspect state/reason above. Do not repeatedly submit passwords.')
    return 0 if success else 2


if __name__ == '__main__':
    try:
        raise SystemExit(main())
    except (EOFError, KeyboardInterrupt):
        print('CANCELLED (no credentials printed)')
        raise SystemExit(1) from None
    except AuthFailure as exc:
        print('STOP code=' + str(exc))
        raise SystemExit(1) from None
    except Exception as exc:
        print('STOP type=' + type(exc).__name__)
        raise SystemExit(1) from None
