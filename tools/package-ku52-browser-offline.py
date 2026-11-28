"""Package verified Linux browser downloads for the existing Ku52 sync install."""
from datetime import datetime, timezone
import hashlib
import importlib.util
import io
import json
from pathlib import Path
import struct
import subprocess
import sys
import tarfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
ARTIFACTS = ROOT / 'work/ku52-browser-offline-1.65.2'
SOURCE = ROOT / 'deploy/ku52-sync'
TITLE = 'yuhetang-ku52-browser-offline-1.65.2-linux-x64'
EXPECTED = {
    'chrome-headless-shell-linux64.zip': '77a6442fd3c8acd3bef9e1067fc26f5ef464277d22f0e8cb58dc3e4077a3e458',
    'ffmpeg-linux.zip': 'ee986434d158f74fb5d9c5ff1092026ceedb63f324fe90b5be89460926b7b679',
}
URLS = {
    'chrome-headless-shell-linux64.zip': 'https://cdn.playwright.dev/builds/cft/159.0.8154.6/linux64/chrome-headless-shell-linux64.zip',
    'ffmpeg-linux.zip': 'https://cdn.playwright.dev/dbazure/download/playwright/builds/ffmpeg/1013/ffmpeg-linux.zip',
}


def sha(data):
    return hashlib.sha256(data).hexdigest()


def encoded(value):
    return (json.dumps(value, ensure_ascii=False, indent=2) + '\n').encode('utf-8')


def main():
    package = ROOT / 'releases' / TITLE
    archive = ROOT / 'releases' / (TITLE + '.tar.gz')
    if package.exists() or archive.exists():
        raise SystemExit('Immutable offline package already exists')
    wheel = ARTIFACTS / 'playwright-1.65.2-py3-none-manylinux1_x86_64.whl'
    with zipfile.ZipFile(wheel) as z:
        browsers = json.loads(z.read('playwright/driver/package/browsers.json'))['browsers']
    revisions = {row['name']: row['revision'] for row in browsers}
    assert revisions['chromium-headless-shell'] == '1255' and revisions['ffmpeg'] == '1013'
    spec = importlib.util.spec_from_file_location('offline_package_installer', SOURCE / 'install-offline.py')
    installer = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(installer)
    payload = {}
    checked_binaries = []
    for name, expected in EXPECTED.items():
        data = (ARTIFACTS / name).read_bytes()
        assert sha(data) == expected, 'Downloaded archive checksum mismatch'
        installer.inspect_zip(ARTIFACTS / name)
        executable = 'chrome-headless-shell-linux64/chrome-headless-shell' if name.startswith('chrome') else 'ffmpeg-linux'
        with zipfile.ZipFile(io.BytesIO(data)) as z:
            info = z.getinfo(executable)
            with z.open(info) as binary:
                header = binary.read(64)
            assert header[:4] == b'\x7fELF' and header[4:6] == b'\x02\x01'
            assert struct.unpack_from('<H', header, 18)[0] == 62, 'Expected Linux x86_64 binary'
            assert (info.external_attr >> 16) & 0o111, 'Executable permissions missing'
            checked_binaries.append({'file': executable, 'format': 'ELF64 little-endian x86_64',
                                     'archiveSha256': expected, 'source': URLS[name]})
        payload[name] = data
    test = subprocess.run([sys.executable, '-B', '-X', 'utf8', str(ROOT / 'tools/test_ku52_browser_offline.py')],
                          capture_output=True, text=True, encoding='utf-8')
    assert test.returncode == 0, test.stdout + test.stderr
    payload['install-offline.py'] = (SOURCE / 'install-offline.py').read_bytes().replace(b'\r\n', b'\n')
    payload['install.sh'] = b'''#!/usr/bin/env bash
set -euo pipefail
YHT_OFFLINE_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
exec python3 -B "$YHT_OFFLINE_DIR/install-offline.py" "$@"
'''
    service = (SOURCE / 'yuhetang-ku52-sync.service').read_text(encoding='utf-8')
    needle = 'WorkingDirectory=/opt/yuhetang-ku52-sync\n'
    assert service.count(needle) == 1
    service = service.replace(needle, needle + 'Environment="PLAYWRIGHT_BROWSERS_PATH=/opt/yuhetang-ku52-sync/browsers"\n')
    payload['yuhetang-ku52-sync.service'] = service.encode('utf-8')
    payload['yuhetang-ku52-sync.timer'] = (SOURCE / 'yuhetang-ku52-sync.timer').read_bytes().replace(b'\r\n', b'\n')
    payload['validation.json'] = encoded({'generatedAt': datetime.now(timezone.utc).isoformat(),
        'binaryChecks': checked_binaries, 'packageInstallerTests': test.stdout + test.stderr,
        'linuxRuntimeExecutedLocally': False, 'sourceDataReadByInstaller': False,
        'serverSmokeTestRequired': True, 'includesCredentials': False,
        'playwrightWheelSha256': installer.digest(wheel)})
    payload['README.md'] = '''# 酷鼠同步浏览器离线补充包

适用当前安装：Ubuntu Linux x86_64，Python 虚拟环境已装 Playwright 1.65.2，Ubuntu 图形/字体等系统依赖已安装。
包含 Chromium Headless Shell 159.0.8154.6（revision 1255）和 FFmpeg 1013。仅用于服务器无界面同步。
不包含 Windows 浏览器、Python 虚拟环境、登录会话、任何会员数据或数据库更新。

## 操作

如果原终端仍停在 Downloading Chrome for Testing，按 Ctrl+C 停止下载。已完成的系统依赖和 Python 包保留。
把整个 tar.gz 文件上传到 /home/ubuntu，按聊天提供的 SHA256 校验，解压后执行：

```bash
sudo bash /home/ubuntu/yuhetang-ku52-browser-offline-1.65.2-linux-x64/install.sh
```

此命令不运行 apt、pip 或 Playwright 下载。检查版本/压缩包后解压到专用目录，实际启动浏览器加载本地测试页面；
通过后注册会员同步的 service/timer。已有浏览器和单元文件会保留备份。不会启动定时器，不修改 Java、数据库或登录会话。
若提示依赖缺失或版本不符，停下处理具体原因，不要重新运行原网络安装入口。

成功输出：SUCCESS: OFFLINE BROWSER INSTALLED; BROWSER_SMOKE_OK

随后在管理后台打开有手机号的客户余额页，点击更新酷鼠数据，再执行：

```bash
sudo systemctl start yuhetang-ku52-sync.service
sudo journalctl -u yuhetang-ku52-sync.service -n 30 --no-pager
```

确认 SYNC state=READY 且余额、卡号匹配后启用周期任务：

```bash
sudo systemctl enable --now yuhetang-ku52-sync.timer
sudo systemctl list-timers --all yuhetang-ku52-sync.timer
```

IDLE 仅表示无到期任务，不表示读取成功。LOGIN_REQUIRED 表示酷鼠会话需要更新。
客户端电脑不需要常开酷鼠；服务器需保持运行和联网。

## 验证范围

本机核对官方浏览器包 CRC、SHA256、Linux x86_64 ELF 格式及 ZIP 权限；离线安装器防路径越界、损坏包、
版本不符等 8 项测试通过。本机 Windows 没有执行 Linux 浏览器；服务器安装时必须通过真实启动测试。
''' .encode('utf-8')
    manifest = {'schemaVersion': 1, 'platform': 'linux-x64', 'versions': installer.EXPECTED,
        'browsers': [
            {'file': 'chrome-headless-shell-linux64.zip', 'directory': 'chromium_headless_shell-1255'},
            {'file': 'ffmpeg-linux.zip', 'directory': 'ffmpeg-1013'}],
        'files': {name: {'bytes': len(data), 'sha256': sha(data)} for name, data in sorted(payload.items())}}
    payload['manifest.json'] = encoded(manifest)
    payload['SHA256SUMS'] = ''.join(sha(data) + '  ' + name + '\n' for name, data in sorted(payload.items())).encode('ascii')
    package.mkdir(parents=True)
    for name, data in payload.items():
        (package / name).write_bytes(data)
    installer.verify_bundle(package)
    now = int(datetime.now(timezone.utc).timestamp())
    with tarfile.open(archive, 'x:gz', compresslevel=1) as tar:
        for name, data in sorted(payload.items()):
            entry = tarfile.TarInfo(TITLE + '/' + name)
            entry.size = len(data)
            entry.mode = 0o755 if name.endswith('.sh') else 0o644
            entry.mtime = now
            tar.addfile(entry, io.BytesIO(data))
    with tarfile.open(archive, 'r:gz') as tar:
        assert len(tar.getmembers()) == len(payload)
        for entry in tar:
            assert entry.isfile() and entry.name.startswith(TITLE + '/')
            assert tar.extractfile(entry).read() == payload[entry.name[len(TITLE) + 1:]]
    checksum = installer.digest(archive)
    Path(str(archive) + '.sha256').write_text(checksum + '  ' + archive.name + '\n', encoding='ascii')
    archive.with_name(TITLE + '.README.md').write_bytes(payload['README.md'])
    print(json.dumps({'status': 'verified', 'archive': str(archive), 'bytes': archive.stat().st_size,
                      'sha256': checksum, 'files': len(payload), 'tests': 8,
                      'linuxRuntimeExecutedLocally': False}, ensure_ascii=False, indent=2))


if __name__ == '__main__':
    main()
