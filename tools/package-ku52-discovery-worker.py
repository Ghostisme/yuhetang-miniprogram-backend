"""Package only the discovery worker for an exact, separately verified full Java release."""
import argparse
import gzip
import hashlib
import io
import json
from pathlib import Path
import re
import subprocess
import tarfile

ROOT = Path(__file__).resolve().parents[1]


def sha(data):
    return hashlib.sha256(data).hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--release-id', required=True)
    parser.add_argument('--java-validation', type=Path, required=True)
    parser.add_argument('--server-baseline', type=Path, required=True)
    parser.add_argument('--history', type=Path, required=True)
    parser.add_argument('--history-validation', type=Path, required=True)
    args = parser.parse_args()
    assert re.fullmatch(r'\d{8}-\d{6}', args.release_id)
    java = json.loads(args.java_validation.read_bytes())
    baseline = json.loads(args.server_baseline.read_bytes())
    history = json.loads(args.history_validation.read_bytes())
    assert not java['sourceWorkingTreeDirty'] and java['backendTests']['tests'] >= 100
    assert not any(java['backendTests'][k] for k in ('failures', 'errors', 'skipped'))
    assert sha(args.history.read_bytes()) == history['sha256']
    assert history['advancesWatermark'] is False and history['includesNamesPhonesBalancesCredentials'] is False
    seed = json.loads(gzip.decompress(args.history.read_bytes()))
    assert seed['schema'] == 2 and seed['before'] == history['since']
    commit = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=ROOT, text=True).strip()
    assert not subprocess.check_output(['git', 'status', '--porcelain'], cwd=ROOT, text=True).strip()
    # A Python installer fix may follow an already deployed, tested Java build.
    # Pin that exact JAR and reject packaging if its Java sources have drifted.
    subprocess.run(['git', 'merge-base', '--is-ancestor', java['sourceCommit'], commit], cwd=ROOT, check=True)
    subprocess.run(['git', 'diff', '--quiet', java['sourceCommit'], '--', 'src', 'pom.xml', '.mvn'], cwd=ROOT, check=True)
    source = ROOT / 'deploy/ku52-sync'
    files = {n: (source / n).read_bytes().replace(b'\r\n', b'\n') for n in
             ('install-discovery.py', 'install-discovery-worker.py', 'member_discovery.py',
              'yuhetang-ku52-discovery.service', 'yuhetang-ku52-discovery.timer')}
    files['history.json.gz'] = args.history.read_bytes()
    manifest = dict(releaseId=args.release_id, mode='full-release-worker', since=history['since'],
                    baselineImage='yuhetang-java-api:' + java['releaseId'],
                    baselineJarSha256=java['backendJarSha256'], sourceCommit=commit,
                    backendSourceCommit=java['sourceCommit'],
                    existingWorkerHashes={k: baseline['workerHashes'][k] for k in ('worker.py', 'session_auth.py')},
                    files={n: sha(v) for n, v in files.items()})
    files['release.json'] = (json.dumps(manifest, indent=2) + '\n').encode()
    files['SHA256SUMS'] = ''.join(sha(v) + '  ' + n + '\n' for n, v in sorted(files.items())).encode()
    title = 'yuhetang-ku52-discovery-worker-' + args.release_id
    target = ROOT / 'releases' / (title + '.tar.gz')
    assert not target.exists(), 'Immutable release exists'
    with tarfile.open(target, 'x:gz') as archive:
        for name, data in sorted(files.items()):
            entry = tarfile.TarInfo(title + '/' + name)
            entry.size, entry.mode = len(data), 0o600
            archive.addfile(entry, io.BytesIO(data))
    Path(str(target) + '.sha256').write_text(sha(target.read_bytes()) + '  ' + target.name + '\n', encoding='ascii')
    print(json.dumps(dict(archive=str(target), sha256=sha(target.read_bytes()), since=history['since'],
                          historicalMembers=history['cachedPreBaselineMembers']), ensure_ascii=False))


if __name__ == '__main__':
    main()
