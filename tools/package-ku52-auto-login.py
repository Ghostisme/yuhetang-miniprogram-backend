"""Build an offline code-only release after isolated tests and browser verification."""
from datetime import datetime, timezone, timedelta
import hashlib
import json
from pathlib import Path
import re
import subprocess
import sys
import tarfile

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / 'deploy/ku52-sync'
ADMIN = ROOT.parent / 'yuhetang-miniprogram-admin'
RUNTIME = ROOT.parent / 'ku52-member-exporter/.venv/Scripts/python.exe'
FILES = ('worker.py', 'session_auth.py', 'authctl.py', 'install-auto-login.py')


def digest(data):
    return hashlib.sha256(data).hexdigest()


def main():
    original = {name: (SOURCE/name).read_bytes() for name in FILES}
    reports = []
    for path in (ROOT/'tools/test_ku52_auto_login.py', ROOT/'tools/test_ku52_sync_worker.py',
                 ROOT/'tools/test_restore_ku52_session.py', ADMIN/'tools/test_daily_sync_update.py'):
        result = subprocess.run([sys.executable, '-B', '-X', 'utf8', str(path)],
                                cwd=path.parent.parent, text=True, capture_output=True)
        output = result.stdout + result.stderr
        if result.returncode:
            raise RuntimeError(output)
        reports.append({'test':path.name, 'passed':True, 'output':output})
    result = subprocess.run([str(RUNTIME), '-B', '-X', 'utf8', str(ROOT/'tools/verify_ku52_auto_login_browser.py')],
                            cwd=ROOT, text=True, capture_output=True)
    if result.returncode:
        raise RuntimeError(result.stdout + result.stderr)
    browser = json.loads((ROOT/'work/ku52-auto-login/browser-report.json').read_text(encoding='utf-8'))
    assert browser['passed'] and not browser['liveKu52LoginVerified']
    assert all((SOURCE/name).read_bytes() == data for name, data in original.items()), 'Source changed during tests'
    stamp = datetime.now(timezone(timedelta(hours=8))).strftime('%Y%m%d-%H%M%S')
    title = 'yuhetang-ku52-auto-login-' + stamp
    build = ROOT/'backups'/title
    build.mkdir(parents=True)
    for name, data in original.items():
        compile(data, name, 'exec')
        (build/name).write_bytes(data.replace(b'\r\n',b'\n'))
    verify = {'schema':1, 'builtAt':datetime.now(timezone.utc).isoformat(),
              'unitTests':reports, 'browser':browser,
              'scope':'KU52 worker code only; no Java, UI, SQL, private config, session or credentials bundled'}
    (build/'verification.json').write_text(json.dumps(verify, ensure_ascii=False, indent=2),encoding='utf-8')
    readme = f'''# 酷鼠服务器自动续登 {stamp}

本包只更新会员同步程序，保留所有业务数据、Java、管理后台、小程序、门店映射和每日计划。
使用现有服务器浏览器，不下载依赖，不需要常开个人电脑。正式登录需在服务器第一次配置正常登录账号。

## 上传并安装
只需上传同名 `.tar.gz` 与 `.tar.gz.sha256` 两个文件到 `/home/ubuntu`。
```bash
cd /home/ubuntu
sha256sum --check {title}.tar.gz.sha256
tar -xzf {title}.tar.gz
cd /home/ubuntu/{title}
sudo python3 -B ./install-auto-login.py --check
sudo python3 -B ./install-auto-login.py
```
每步成功后再执行下一步。未知 worker 版本或浏览器未安装时检查会中止，勿跳过检查强行覆盖。

## 一次配置账号（不要发到聊天）
```bash
sudo /opt/yuhetang-ku52-sync/.venv/bin/python -B /opt/yuhetang-ku52-sync/authctl.py configure
sudo systemctl enable --now yuhetang-ku52-sync.timer
sudo systemctl start --no-block yuhetang-ku52-sync.service
```
按提示隐藏输入酷鼠账号、密码和再次确认密码。保存至 `auto-login.json`（权限0600），不是小程序账号、也不是服务器登录密码。
普通登录失效时，系统自动重新登录并重试同一客户；浏览器用完即关。不要求本地电脑常开。
若 `configure` 返回2，表示此次自动登录没有完成，账号配置已保留。继续查看下面状态，不要连续输入密码重试。

## 检查实际结果
```bash
sudo /opt/yuhetang-ku52-sync/.venv/bin/python -B /opt/yuhetang-ku52-sync/authctl.py status
sudo journalctl -u yuhetang-ku52-sync.service -n 40 --no-pager
```
`SESSION_SAVED` 仅代表 Cookie 保存，`AUTH state=READY reason=SOURCE_QUERY_VERIFIED` 才代表源查询通过。
同一日志中 `SYNC state=READY cards=... orders=...` 表示该会员同步成功；`NO_MATCH` 仅代表这次查询未匹配。
网络错误 `RETRY_WAIT` 自动按5/15/60分钟退避；验证码/设备审批/密码或流程异常 `ACTION_REQUIRED` 暂停密码重试。
需要正常人工确认的场景不可由重启跳过；确认处理后可执行一次：
```bash
sudo /opt/yuhetang-ku52-sync/.venv/bin/python -B /opt/yuhetang-ku52-sync/authctl.py retry
```
如果同步正在大量排队，恢复授权不代表16415个客户立刻全部完成；已有成功快照继续可查。

## 回滚
安装输出 `BACKUP=/var/backups/yuhetang-ku52-sync/auto-login-...`。将下面占位换成该次实际目录：
```bash
sudo python3 -B ./install-auto-login.py --rollback /var/backups/yuhetang-ku52-sync/auto-login-实际备份目录
```
仅恢复代码，不触碰客户数据、私有账号和旧会话。

## 验证边界
附 `verification.json`：单元回归与合成站点上的真实无头浏览器验证已通过；未使用客户真实账号、未登录线上服务器。
因此不声称已恢复线上授权。是否需要设备审批须服务器首次运行确认。
'''
    (build/'README.md').write_text(readme,encoding='utf-8')
    manifest={'schema':1,'title':title,'files':{path.name:digest(path.read_bytes()) for path in sorted(build.iterdir())}}
    (build/'release.json').write_text(json.dumps(manifest,ensure_ascii=False,indent=2),encoding='utf-8')
    sys.path.insert(0,str(SOURCE))
    import importlib.util
    spec=importlib.util.spec_from_file_location('installer',SOURCE/'install-auto-login.py')
    installer=importlib.util.module_from_spec(spec);spec.loader.exec_module(installer)
    installer.verify_package(build)
    release=ROOT/'releases';release.mkdir(exist_ok=True)
    archive=release/(title+'.tar.gz')
    with tarfile.open(archive,'w:gz') as tar:
        for path in sorted(build.iterdir()):
            info=tar.gettarinfo(str(path),arcname=title+'/'+path.name)
            info.uid=info.gid=0;info.uname=info.gname='';info.mode=0o600
            with path.open('rb') as stream:
                tar.addfile(info,stream)
    hash_=digest(archive.read_bytes())
    (release/(archive.name+'.sha256')).write_text(hash_+'  '+archive.name+'\n',encoding='utf-8')
    (release/(title+'.README.md')).write_text(readme,encoding='utf-8')
    # Verify the archive's exact allowlist, hashes and unmodified payloads too.
    with tarfile.open(archive,'r:gz') as tar:
        assert len(tar.getmembers())==len(manifest['files'])+1
        for member in tar.getmembers():
            assert member.isfile() and member.name.startswith(title+'/')
            name=Path(member.name).name
            data=tar.extractfile(member).read()
            if name!='release.json': assert digest(data)==manifest['files'][name]
    print(json.dumps({'archive':str(archive),'sha256':hash_,'bytes':archive.stat().st_size,
                      'unitSuites':len(reports),'browser':'local intercepted success; no real source login'},ensure_ascii=False,indent=2))


if __name__=='__main__':main()
