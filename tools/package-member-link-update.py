"""Bundle the verified Java release and existing activation flow into one upload.

Only the existing Java container is replaced. No admin UI, member data, secrets,
worker configuration or mini-program artifact is included.
"""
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


def digest(data):
    return hashlib.sha256(data).hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--release-id', required=True)
    args = parser.parse_args()
    release = args.release_id
    if not re.fullmatch(r'\d{8}-\d{6}', release):
        parser.error('release-id must be YYYYMMDD-HHMMSS')
    title = 'yuhetang-member-link-update-' + release
    folder = ROOT / 'releases' / title
    archive = folder.with_suffix('.tar.gz')
    sidecar = Path(str(archive) + '.sha256')
    if any(path.exists() for path in (folder, archive, sidecar)):
        parser.error('Release artifacts are immutable; choose a new release-id')
    report = ROOT / 'target-api/surefire-reports/TEST-com.yuwatang.reservation.MemberMatchingIntegrationTest.xml'
    suite = ET.parse(report).getroot()
    if int(suite.attrib['tests']) < 30 or any(int(suite.attrib.get(key, 0)) for key in ('failures', 'errors', 'skipped')):
        parser.error('Run the complete API verification including member import regressions first')
    for script in ('package-java.py', 'package-java-activation.py'):
        subprocess.run([sys.executable, '-B', '-X', 'utf8', str(ROOT / 'tools' / script), '--release-id', release], cwd=ROOT, check=True)
    names = [f'yuhetang-java-docker-{release}.tar.gz', f'yuhetang-java-docker-{release}.tar.gz.sha256',
             f'yuhetang-activate-{release.split("-")[1]}.sh', f'yuhetang-activate-{release.split("-")[1]}.sh.sha256']
    payload = {name: (ROOT / 'releases' / name).read_bytes() for name in names}
    with tarfile.open(fileobj=io.BytesIO(payload[names[0]]), mode='r:gz') as component:
        validation = json.load(component.extractfile(f'yuhetang-java-docker-{release}/validation.json'))
    validation.update({'uploadBundle': title, 'adminUpdated': False, 'workerUpdated': False,
                       'automaticDataImport': False, 'newMigrationRequired': False,
                       'miniProgramUploadRequired': False, 'cloudDeployment': 'not performed'})
    payload[title + '.validation.json'] = (json.dumps(validation, ensure_ascii=False, indent=2) + '\n').encode('utf-8')
    payload[title + '.README.md'] = (ROOT / 'docs/先授权后导入会员关联.md').read_bytes()
    manifest = title + '.SHA256SUMS'
    payload[manifest] = ''.join(digest(data) + '  ' + name + '\n' for name, data in sorted(payload.items())).encode('utf-8')
    folder.mkdir(parents=True)
    for name, data in payload.items():
        (folder / name).write_bytes(data)
    with tarfile.open(archive, 'w:gz') as bundle:
        for name, data in sorted(payload.items()):
            info = tarfile.TarInfo(name)
            info.size = len(data)
            info.mode = 0o644
            bundle.addfile(info, io.BytesIO(data))
    # Verify the finished upload, including every nested payload checksum.
    with tarfile.open(archive, 'r:gz') as bundle:
        assert set(bundle.getnames()) == set(payload)
        for name, data in payload.items():
            assert bundle.extractfile(name).read() == data, name
    sidecar.write_text(digest(archive.read_bytes()) + '  ' + archive.name + '\n', encoding='ascii', newline='\n')
    print(archive)
    print(sidecar)
    print('cd /home/ubuntu &&')
    print(f'sha256sum --check {sidecar.name} &&')
    print(f'tar -xzf {archive.name} &&')
    print(f'sha256sum --check {manifest} &&')
    print(f'sudo bash ./yuhetang-activate-{release.split("-")[1]}.sh')


if __name__ == '__main__':
    main()
