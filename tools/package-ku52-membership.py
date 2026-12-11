"""Package Java-only KU52 membership reconciliation using the existing activation flow."""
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

ROOT = Path(__file__).resolve().parent.parent


def sha(data):
    return hashlib.sha256(data).hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--release-id', required=True)
    release = parser.parse_args().release_id
    if not re.fullmatch(r'\d{8}-\d{6}', release):
        parser.error('release-id must be YYYYMMDD-HHMMSS')
    title = 'yuhetang-ku52-membership-' + release
    folder = ROOT / 'releases' / title
    archive = folder.with_suffix('.tar.gz')
    sidecar = Path(str(archive) + '.sha256')
    if any(path.exists() for path in (folder, archive, sidecar)):
        parser.error('Release artifacts are immutable; choose a new release-id')
    suites = {}
    for name, minimum in (('Ku52MembershipIntegrationTest', 21), ('MemberMatchingIntegrationTest', 30)):
        suite = ET.parse(ROOT / f'target-api/surefire-reports/TEST-com.yuwatang.reservation.{name}.xml').getroot()
        counts = {key: int(suite.attrib.get(key, 0)) for key in ('tests', 'failures', 'errors', 'skipped')}
        if counts['tests'] < minimum or any(counts[key] for key in ('failures', 'errors', 'skipped')):
            parser.error(f'Run complete API verification first: {name} {counts}')
        suites[name] = counts
    for script in ('package-java.py', 'package-java-activation.py'):
        subprocess.run([sys.executable, '-B', '-X', 'utf8', str(ROOT / 'tools' / script), '--release-id', release], cwd=ROOT, check=True)
    activate = f'yuhetang-activate-{release.split("-")[1]}.sh'
    names = [f'yuhetang-java-docker-{release}.tar.gz', f'yuhetang-java-docker-{release}.tar.gz.sha256', activate, activate + '.sha256']
    payload = {name: (ROOT / 'releases' / name).read_bytes() for name in names}
    with tarfile.open(fileobj=io.BytesIO(payload[names[0]]), mode='r:gz') as component:
        validation = json.load(component.extractfile(f'yuhetang-java-docker-{release}/validation.json'))
    validation.update({'uploadBundle': title, 'adminUpdated': False, 'workerUpdated': False,
                       'automaticDataImport': False, 'existingMembershipFlagReconciliation': True,
                       'newMigrationRequired': False, 'miniProgramUploadRequired': False,
                       'membershipRegressionTests': suites, 'cloudDeployment': 'not performed'})
    validation['membershipSourceHashes'] = {
        str(path.relative_to(ROOT)).replace('\\', '/'): sha(path.read_bytes())
        for path in [ROOT / f'src/main/java/com/yuwatang/reservation/{name}.java'
                     for name in ('Ku52MemberSync', 'CustomerProfiles', 'MemberWallets')]
    }
    payload[title + '.validation.json'] = (json.dumps(validation, ensure_ascii=False, indent=2) + '\n').encode('utf-8')
    commands = (f'\n## 本包安装命令\n\n```bash\ncd /home/ubuntu &&\n'
                f'sha256sum --check {sidecar.name} &&\n'
                f'tar -xzf {archive.name} &&\n'
                f'sha256sum --check {title}.SHA256SUMS &&\n'
                f'sudo bash ./{activate}\n```\n')
    payload[title + '.README.md'] = (ROOT / 'docs/酷鼠会员身份自动校正.md').read_bytes() + commands.encode('utf-8')
    payload[title + '.SHA256SUMS'] = ''.join(sha(data) + '  ' + name + '\n' for name, data in sorted(payload.items())).encode('ascii')
    folder.mkdir(parents=True)
    for name, data in payload.items():
        (folder / name).write_bytes(data)
    with tarfile.open(archive, 'w:gz') as bundle:
        for name, data in sorted(payload.items()):
            info = tarfile.TarInfo(name)
            info.size, info.mode = len(data), 0o644
            bundle.addfile(info, io.BytesIO(data))
    with tarfile.open(archive, 'r:gz') as bundle:
        assert set(bundle.getnames()) == set(payload)
        for name, data in payload.items():
            assert bundle.extractfile(name).read() == data, name
    sidecar.write_text(sha(archive.read_bytes()) + '  ' + archive.name + '\n', encoding='ascii', newline='\n')
    (ROOT / 'releases' / (title + '.README.md')).write_bytes(payload[title + '.README.md'])
    print(archive)
    print(sidecar)
    print(commands)


if __name__ == '__main__':
    main()
