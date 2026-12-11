"""Package verified About API and admin with the existing backup/activation flows."""
import argparse
import hashlib
import io
import json
from pathlib import Path
import re
import subprocess
import sys
import tarfile
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
ADMIN = ROOT.parent / 'yuhetang-miniprogram-admin'


def sha(data):
    return hashlib.sha256(data).hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--release-id', required=True)
    release = parser.parse_args().release_id
    assert re.fullmatch(r'\d{8}-\d{6}', release)
    title = 'yuhetang-about-content-' + release
    target = ROOT / 'releases' / (title + '.tar.gz')
    assert not target.exists(), 'Release artifacts are immutable'
    suite = ET.parse(ROOT / 'target-api/surefire-reports/TEST-com.yuwatang.reservation.AboutContentIntegrationTest.xml').getroot()
    assert int(suite.attrib['tests']) >= 11 and all(int(suite.attrib.get(k, 0)) == 0 for k in ('failures', 'errors', 'skipped'))
    index = ADMIN / 'dist/index.html'
    assert index.stat().st_mtime >= max(p.stat().st_mtime for p in (ADMIN / 'src').rglob('*') if p.is_file()), 'Rebuild admin first'
    payload = {}
    for name in ('about-content', 'asset-images'):
        report = ADMIN / f'backups/{name}/result.json'
        data = json.loads(report.read_bytes())
        assert data['status'] == 'passed' and not data['errors'] and not data['unknown']
        assert data.get('liveApisUsed') is False and data['builtIndexSha256'] == sha(index.read_bytes())
        assert report.stat().st_mtime >= index.stat().st_mtime
        payload[title + '.' + name + '.json'] = report.read_bytes()
    for script in ('package-java.py', 'package-java-activation.py'):
        subprocess.run([sys.executable, '-B', '-X', 'utf8', str(ROOT / 'tools' / script), '--release-id', release], cwd=ROOT, check=True)
    subprocess.run([sys.executable, '-B', '-X', 'utf8', str(ADMIN / 'tools/package-release.py'), '--release-id', release], cwd=ADMIN, check=True)
    for name in (f'yuhetang-java-docker-{release}.tar.gz', f'yuhetang-java-docker-{release}.tar.gz.sha256', f'yuhetang-activate-{release.split("-")[1]}.sh', f'yuhetang-activate-{release.split("-")[1]}.sh.sha256'):
        payload[name] = (ROOT / 'releases' / name).read_bytes()
    admin_zip = ADMIN / 'releases' / f'yuhetang-admin-{release}.zip'
    payload[admin_zip.name] = admin_zip.read_bytes()
    payload[admin_zip.name + '.sha256'] = Path(str(admin_zip) + '.sha256').read_bytes()
    publisher = (ADMIN / 'tools/publish-admin-20261109-141610.py').read_text(encoding='utf-8').replace('20261109-141610', release)
    publisher, count = re.subn(r"ARCHIVE_SHA256 = '[a-f0-9]{64}'", f"ARCHIVE_SHA256 = '{sha(admin_zip.read_bytes())}'", publisher)
    assert count == 1
    compile(publisher, 'publish-admin.py', 'exec')
    publish_name = f'yuhetang-publish-admin-{release}.py'
    payload[publish_name] = publisher.encode('utf-8')
    java_validation = json.loads((ROOT / 'releases' / f'yuhetang-java-docker-{release}.validation.json').read_bytes())
    payload[title + '.validation.json'] = (json.dumps({
        'release': release, 'backend': java_validation, 'adminIndexSha256': sha(index.read_bytes()),
        'newDatabaseMigration': False, 'automaticDataImport': False, 'existingContentAutoChanged': False,
        'workerUpdated': False, 'realCredentialsIncluded': False, 'cloudDeployment': 'not performed',
        'miniProgramUpdateRequiredForIndependentCover': True,
    }, ensure_ascii=False, indent=2) + '\n').encode('utf-8')
    commands = f'''\n## 服务器安装命令\n\n先把本压缩包及 `.sha256` 文件上传至 `/home/ubuntu/`，再执行：

```bash
cd /home/ubuntu &&
sha256sum --check {target.name}.sha256 &&
tar -xzf {target.name} &&
sha256sum --check {title}.SHA256SUMS &&
sudo bash ./yuhetang-activate-{release.split('-')[1]}.sh &&
sudo python3 -B ./{publish_name}
```

Java 与管理后台分别备份、校验、切换；某一步失败就停止。它们不是跨组件的单一原子事务。Java 失败时不发布前端；前端失败时保留已更新且兼容旧客户端的 Java，前端由原发布脚本恢复。
不重置数据库、导入业务数据、替换酷鼠授权或修改其定时任务。若服务器漏装更早的结构迁移，只执行现有 Flyway 待执行迁移，不重新初始化。
服务器成功后还需要上传配套小程序，旧小程序不读取独立封面。这里的服务器包不包含小程序，不会向微信提交审核。
'''
    payload[title + '.README.md'] = (ADMIN / 'docs/关于裕和堂独立封面.md').read_bytes() + commands.encode('utf-8')
    payload[title + '.SHA256SUMS'] = ''.join(sha(data) + '  ' + name + '\n' for name, data in sorted(payload.items())).encode('ascii')
    with tarfile.open(target, 'x:gz', compresslevel=6) as archive:
        for name, data in sorted(payload.items()):
            entry = tarfile.TarInfo(name)
            entry.size, entry.mode = len(data), 0o644
            archive.addfile(entry, io.BytesIO(data))
    with tarfile.open(target, 'r:gz') as archive:
        assert set(archive.getnames()) == set(payload)
        for name, data in payload.items():
            assert archive.extractfile(name).read() == data
    Path(str(target) + '.sha256').write_text(sha(target.read_bytes()) + '  ' + target.name + '\n', encoding='ascii', newline='\n')
    (ROOT / 'releases' / (title + '.README.md')).write_bytes(payload[title + '.README.md'])
    print(target)
    print(commands)


if __name__ == '__main__':
    main()
