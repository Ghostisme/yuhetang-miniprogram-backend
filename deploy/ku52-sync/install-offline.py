"""Install the version-matched Linux browser bundle without network downloads."""
import argparse
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import platform
import shutil
import stat
import subprocess
import sys
import tempfile
import zipfile

PACKAGE = Path(__file__).resolve().parent
APP = Path('/opt/yuhetang-ku52-sync')
PYTHON = APP / '.venv/bin/python'
CACHE = APP / 'browsers'
UNITS = Path('/etc/systemd/system')
BACKUPS = Path('/var/backups/yuhetang-ku52-sync')
EXPECTED = {'playwright': '1.65.2', 'chromium-headless-shell': '1255', 'ffmpeg': '1013'}


def require(value, message):
    if not value:
        raise RuntimeError(message)


def digest(path):
    result = hashlib.sha256()
    with path.open('rb') as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b''):
            result.update(block)
    return result.hexdigest()


def member_path(name):
    path = PurePosixPath(name)
    require(bool(name) and bool(path.parts) and '\\' not in name and not path.is_absolute()
            and all(part not in ('.', '..') and ':' not in part for part in path.parts),
            'Invalid bundle path')
    return path


def verify_bundle(folder):
    manifest = json.loads((folder / 'manifest.json').read_text(encoding='utf-8'))
    require(manifest['versions'] == EXPECTED and manifest['platform'] == 'linux-x64',
            'Offline bundle version or platform mismatch')
    require(set(manifest['files']) == {'install-offline.py', 'install.sh', 'README.md',
            'chrome-headless-shell-linux64.zip', 'ffmpeg-linux.zip',
            'yuhetang-ku52-sync.service', 'yuhetang-ku52-sync.timer', 'validation.json'}, 'Unexpected bundle file list')
    for name, info in manifest['files'].items():
        path = folder.joinpath(*member_path(name).parts)
        require(path.is_file() and not path.is_symlink(), 'Missing bundle file: ' + name)
        require(path.stat().st_size == info['bytes'] and digest(path) == info['sha256'],
                'Checksum mismatch: ' + name)
    return manifest


def inspect_zip(path):
    with zipfile.ZipFile(path) as archive:
        seen = set()
        total = 0
        for item in archive.infolist():
            relative = member_path(item.filename)
            name = relative.as_posix()
            require(name not in seen, 'Duplicate ZIP member')
            seen.add(name)
            mode = item.external_attr >> 16
            require(not stat.S_ISLNK(mode) and (not stat.S_IFMT(mode) or
                    stat.S_ISREG(mode) or stat.S_ISDIR(mode)), 'Special file in ZIP')
            require(not item.flag_bits & 1, 'Encrypted ZIP member')
            total += item.file_size
        require(total < 1024 * 1024 * 1024, 'ZIP expanded size exceeds limit')
        require(archive.testzip() is None, 'ZIP integrity check failed')
        return total


def extract_zip(path, destination):
    inspect_zip(path)
    destination.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(path) as archive:
        for item in archive.infolist():
            target = destination.joinpath(*member_path(item.filename).parts)
            require(target.resolve().is_relative_to(destination.resolve()), 'ZIP path escapes target')
            if item.is_dir():
                target.mkdir(parents=True, exist_ok=True)
                continue
            target.parent.mkdir(parents=True, exist_ok=True)
            with archive.open(item) as source, target.open('xb') as stream:
                shutil.copyfileobj(source, stream)
            executable = bool((item.external_attr >> 16) & 0o111)
            target.chmod(0o755 if executable else 0o644)
    (destination / 'INSTALLATION_COMPLETE').touch()


def command(args, *, timeout=60, env=None, capture=False):
    result = subprocess.run(args, timeout=timeout, env=env, text=True,
                            stdout=subprocess.PIPE if capture else None,
                            stderr=subprocess.PIPE if capture else None)
    if result.returncode:
        # Only fixed local runtime checks use captured output; no member/session reads.
        details = ((result.stderr or '') + (result.stdout or ''))[-2200:] if capture else ''
        raise RuntimeError('Local command failed: ' + str(args[0]) + '\n' + details)
    return result.stdout if capture else ''


def installed_versions():
    probe = """import importlib.metadata,json,pathlib,playwright
p=pathlib.Path(playwright.__file__).parent/'driver/package/browsers.json'
v={b['name']:b['revision'] for b in json.loads(p.read_text())['browsers']}
print(json.dumps({'playwright':importlib.metadata.version('playwright'),
 'chromium-headless-shell':v['chromium-headless-shell'],'ffmpeg':v['ffmpeg']}))
"""
    return json.loads(command([str(PYTHON), '-B', '-c', probe], timeout=20, capture=True))


def smoke(cache):
    script = """import sys
sys.path.insert(0,'/opt/yuhetang-ku52-sync')
import ku52_export,openpyxl
from playwright.sync_api import sync_playwright
with sync_playwright() as p:
    browser=p.chromium.launch(headless=True)
    try:
        page=browser.new_page()
        page.route('**/*',lambda route:route.abort())
        page.set_content('<title>YU Health offline check</title><p>browser ready</p>')
        assert page.title()=='YU Health offline check'
        assert page.locator('p').inner_text()=='browser ready'
        print('BROWSER_SMOKE_OK')
    finally:
        browser.close()
"""
    env = dict(os.environ, PLAYWRIGHT_BROWSERS_PATH=str(cache))
    output = command([str(PYTHON), '-B', '-c', script], env=env, timeout=60, capture=True)
    require('BROWSER_SMOKE_OK' in output, 'Browser launch check did not complete')


def unit_exists(name):
    result = command(['systemctl', 'show', name, '-p', 'LoadState', '--value'],
                     timeout=15, capture=True)
    return result.strip() != 'not-found'


def atomic_file(path, data, mode=0o644):
    descriptor, temporary = tempfile.mkstemp(prefix='.' + path.name + '-', dir=path.parent)
    try:
        with os.fdopen(descriptor, 'wb') as stream:
            stream.write(data)
            stream.flush()
            os.fsync(stream.fileno())
        os.chmod(temporary, mode)
        os.replace(temporary, path)
    finally:
        Path(temporary).unlink(missing_ok=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--check', action='store_true', help='Verify package and runtime versions only')
    args = parser.parse_args()
    print('[1/4] Verify local package and installed runtime.', flush=True)
    manifest = verify_bundle(PACKAGE)
    require(platform.system() == 'Linux' and platform.machine() in ('x86_64', 'amd64'),
            'This bundle requires Linux x86_64')
    require(os.geteuid() == 0, 'Run with sudo')
    for path in (PYTHON, APP / 'worker.py', APP / 'ku52_export.py', APP / 'ku52_data.py',
                 APP / 'stores.json', Path('/etc/yuhetang-ku52-sync/config.json'),
                 Path('/etc/yuhetang-ku52-sync/browser-state.json')):
        require(path.is_file(), 'Prior installation/configuration is incomplete: ' + str(path))
    require(installed_versions() == EXPECTED,
            'Installed Playwright differs from 1.65.2; no changes made')
    for item in manifest['browsers']:
        inspect_zip(PACKAGE / item['file'])
    if args.check:
        print('CHECK PASSED: offline files and Playwright version match; browser launch not yet tested.')
        return

    print('[2/4] Extract locally and launch a browser without network access.', flush=True)
    require(shutil.disk_usage(APP).free > 800 * 1024 * 1024, 'Need at least 800 MiB free on /opt')
    stage = Path(tempfile.mkdtemp(prefix='.offline-browser-', dir=APP))
    for item in manifest['browsers']:
        extract_zip(PACKAGE / item['file'], stage / item['directory'])
    smoke(stage)

    print('[3/4] Install browser and register only the member sync service.', flush=True)
    for name in ('yuhetang-ku52-sync.timer', 'yuhetang-ku52-sync.service'):
        if unit_exists(name):
            command(['systemctl', 'stop', name], timeout=60)
    stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
    backup = BACKUPS / ('offline-browser-' + stamp)
    backup.mkdir(parents=True, mode=0o700)
    if CACHE.exists():
        require(CACHE.is_dir() and not CACHE.is_symlink(), 'Unexpected browser cache path')
        CACHE.rename(APP / ('browsers-before-' + stamp))
    stage.rename(CACHE)
    for name in ('yuhetang-ku52-sync.service', 'yuhetang-ku52-sync.timer'):
        target = UNITS / name
        require(not target.is_symlink(), 'Unexpected service symlink: ' + name)
        if target.exists():
            shutil.copy2(target, backup / name)
        atomic_file(target, (PACKAGE / name).read_bytes())
    command(['systemctl', 'daemon-reload'])
    print('[4/4] Verify installed browser and service configuration.', flush=True)
    smoke(CACHE)
    settings = command(['systemctl', 'show', 'yuhetang-ku52-sync.service',
                        '-p', 'Environment', '--value'], capture=True)
    require('PLAYWRIGHT_BROWSERS_PATH=' + str(CACHE) in settings, 'Browser path missing from service')
    print('SUCCESS: OFFLINE BROWSER INSTALLED; BROWSER_SMOKE_OK', flush=True)
    print('Playwright=1.65.2 Chromium=159.0.8154.6 revision=1255 linux-x64')
    print('No downloads performed. Timer is stopped; run one sync and verify before enabling it.')
    print('Existing unit backup: ' + str(backup))


if __name__ == '__main__':
    try:
        main()
    except (RuntimeError, OSError, ValueError, KeyError, subprocess.TimeoutExpired) as error:
        print('STOP: ' + str(error), file=sys.stderr)
        raise SystemExit(1) from None
