"""Install only the new-member additions onto the exact running Java release.

Reuses the tested Java activation/rollback flow and existing source login worker.
Never changes database credentials, the old daily schedule, gateway or other databases.
"""
import argparse
from datetime import datetime,timezone
import gzip
import hashlib
import json
import os
from pathlib import Path,PurePosixPath
import re
import shlex
import shutil
import subprocess
import time
from urllib.request import build_opener,ProxyHandler,Request
import zipfile

SOURCE=Path(__file__).resolve().parent
PRIVATE=Path('/etc/yuhetang-ku52-sync')
INSTALLED=Path('/opt/yuhetang-ku52-sync')
ENV=Path('/etc/yuwatang-reservation.docker.env')
CONTAINER='yuhetang-java-api'

def digest(data):return hashlib.sha256(data).hexdigest()
def read(argv,**kwargs):return subprocess.check_output(argv,text=True,timeout=30,**kwargs).strip()
def browser_environment(value):
    environment={}
    for item in shlex.split(value):
        key,separator,path=item.partition('=')
        if separator and key=='PLAYWRIGHT_BROWSERS_PATH':
            if not PurePosixPath(path).is_absolute() or any(ord(char)<32 for char in path):raise ValueError('BROWSER_PATH_INVALID')
            environment[key]=path
    return environment

def service_unit(template,environment):
    path=environment.get('PLAYWRIGHT_BROWSERS_PATH')
    if not path:return template
    escaped=path.replace('\\','\\\\').replace('"','\\"').replace('%','%%')
    if template.count('[Service]\n')!=1:raise ValueError('SERVICE_TEMPLATE_INVALID')
    return template.replace('[Service]\n','[Service]\nEnvironment="PLAYWRIGHT_BROWSERS_PATH='+escaped+'"\n',1)

def dockerfile(image):
    if not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9._:/@-]{0,255}',image):raise ValueError('BASELINE_IMAGE_INVALID')
    # The production base runs as uid 10001; the private host JAR is mode 0600.
    return 'FROM '+image+'\nCOPY --chmod=0444 reservation.jar /app/reservation.jar\n'

def browser_check(environment):
    code="from playwright.sync_api import sync_playwright\nwith sync_playwright() as p:\n b=p.chromium.launch(headless=True)\n b.close()\n print('BROWSER_SMOKE_OK')\n"
    result=subprocess.run([str(INSTALLED/'.venv/bin/python'),'-B','-c',code],env=dict(os.environ,**environment),capture_output=True,text=True,timeout=90)
    if result.returncode or 'BROWSER_SMOKE_OK' not in result.stdout:raise ValueError('EXISTING_BROWSER_CANNOT_START')
def verify_package(root):
    manifest=json.loads((root/'release.json').read_text(encoding='utf-8'))
    if not re.fullmatch(r'\d{8}-\d{6}',manifest['releaseId']):raise ValueError('RELEASE_ID_INVALID')
    for name,sha in manifest['files'].items():
        relative=Path(name)
        if relative.is_absolute() or '..' in relative.parts or (root/relative).is_symlink():raise ValueError('PACKAGE_PATH_INVALID')
        if digest((root/relative).read_bytes())!=sha:raise ValueError('PACKAGE_HASH_MISMATCH')
    return manifest

def atomic(path,data):
    temporary=path.with_name('.'+path.name+'.new')
    if temporary.exists() or temporary.is_symlink():raise ValueError('TEMPORARY_PATH_EXISTS')
    descriptor=os.open(temporary,os.O_CREAT|os.O_EXCL|os.O_WRONLY,0o600)
    with os.fdopen(descriptor,'wb') as f:f.write(data);f.flush();os.fsync(f.fileno())
    os.replace(temporary,path)

def preflight(manifest):
    if not hasattr(os,'geteuid') or os.geteuid()!=0:raise ValueError('ROOT_REQUIRED')
    for path in (PRIVATE,INSTALLED,ENV,PRIVATE/'config.json'):
        if path.is_symlink() or not path.exists():raise ValueError('EXISTING_INSTALL_REQUIRED')
    current=json.loads(read(['docker','inspect',CONTAINER]))[0]
    if not current['State']['Running'] or current['HostConfig']['NetworkMode']!='host':raise ValueError('EXISTING_JAVA_NOT_RUNNING')
    env=dict(v.split('=',1) for v in current['Config']['Env'] if '=' in v)
    if not env.get('DB_URL','').startswith('jdbc:mariadb://127.0.0.1:3307/yuwatang_reservation?'):raise ValueError('DATABASE_TARGET_MISMATCH')
    if env.get('MEMBER_DATA_SOURCE')!='KU52':raise ValueError('KU52_SOURCE_MODE_REQUIRED')
    config=json.loads((PRIVATE/'config.json').read_text(encoding='utf-8-sig'))
    if config.get('token')!=env.get('KU52_SYNC_TOKEN') or len(config.get('token',''))<32:raise ValueError('EXISTING_SYNC_KEY_MISMATCH')
    if config.get('api') not in ('http://127.0.0.1:8790','http://localhost:8790'):raise ValueError('LOOPBACK_API_REQUIRED')
    for line in ENV.read_text(encoding='utf-8-sig').splitlines():
        if not line or line.startswith('#'):continue
        key,sep,value=line.partition('=')
        if sep and env.get(key)!=value:raise ValueError('RUNNING_ENV_DIFFERS_FROM_ENV_FILE:'+key)
    jar=read(['docker','exec',CONTAINER,'sha256sum','/app/reservation.jar']).split()[0]
    receipt=PRIVATE/'member-discovery-release.json'
    already=False
    if receipt.is_file():
        old=json.loads(receipt.read_text());already=old.get('releaseId')==manifest['releaseId'] and old.get('jarSha256')==jar
    if not already and (jar!=manifest['baselineJarSha256'] or current['Config']['Image']!=manifest['baselineImage']):raise ValueError('RUNNING_RELEASE_CHANGED')
    for name,sha in manifest['existingWorkerHashes'].items():
        if digest((INSTALLED/name).read_bytes())!=sha:raise ValueError('EXISTING_WORKER_VERSION_CHANGED')
    response=build_opener(ProxyHandler({})).open('http://127.0.0.1:8790/api/health',timeout=5)
    if json.load(response).get('database')!='connected':raise ValueError('DATABASE_HEALTH_REQUIRED')
    browser_env=browser_environment(read(['systemctl','show','yuhetang-ku52-sync.service','-p','Environment','--value']))
    browser_check(browser_env)
    return current,env,already,browser_env

def patch_jar(baseline,target,manifest):
    if digest(baseline.read_bytes())!=manifest['baselineJarSha256']:raise ValueError('BASELINE_JAR_HASH_MISMATCH')
    additions=manifest['addedEntries']
    with zipfile.ZipFile(baseline) as original,zipfile.ZipFile(target,'w') as out:
        if any(name in original.namelist() for name in additions):raise ValueError('PATCH_WOULD_OVERWRITE_EXISTING_CLASS')
        for info in original.infolist():out.writestr(info,original.read(info.filename))
        for name,filename in additions.items():
            if not name.startswith('BOOT-INF/classes/') or '..' in Path(name).parts:raise ValueError('PATCH_ENTRY_INVALID')
            info=zipfile.ZipInfo(name,(2026,12,11,0,0,0));info.compress_type=zipfile.ZIP_DEFLATED
            out.writestr(info,(SOURCE/filename).read_bytes())
    with zipfile.ZipFile(baseline) as original,zipfile.ZipFile(target) as patched:
        assert set(patched.namelist())==set(original.namelist())|set(additions)
        for name in original.namelist():
            if original.read(name)!=patched.read(name):raise ValueError('UNRELATED_JAR_ENTRY_CHANGED')
    os.chmod(target,0o600)

def backup_database(folder,env):
    destination=folder/'yuwatang_reservation.sql.gz'
    command=['docker','exec','-e','MYSQL_PWD','yuwatang-mysql-isolated','mysqldump','--user='+env['DB_USERNAME'],
             '--single-transaction','--skip-lock-tables','--no-tablespaces','--set-gtid-purged=OFF','--hex-blob','yuwatang_reservation']
    with (folder/'dump-stderr.log').open('wb') as errors:
        process=subprocess.Popen(command,env=dict(os.environ,MYSQL_PWD=env['DB_PASSWORD']),stdout=subprocess.PIPE,stderr=errors)
        with gzip.open(destination,'wb') as out:shutil.copyfileobj(process.stdout,out)
        if process.wait(timeout=120):raise ValueError('DATABASE_BACKUP_FAILED')
    os.chmod(destination,0o600)
    with gzip.open(destination,'rb') as f:
        if len(f.read(4096))<100:raise ValueError('DATABASE_BACKUP_EMPTY')

def timer_active():return subprocess.run(['systemctl','is-active','--quiet','yuhetang-ku52-sync.timer']).returncode==0
def install(manifest):
    current,env,already,browser_env=preflight(manifest)
    if already:
        print(json.dumps({'state':'ALREADY_INSTALLED','releaseId':manifest['releaseId']}));return
    stamp=manifest['releaseId'];folder=Path('/var/backups/yuhetang-ku52-sync')/('discovery-'+stamp)
    if folder.exists():raise ValueError('INSTALL_BACKUP_EXISTS_INSPECT_PREVIOUS_ATTEMPT')
    folder.mkdir(mode=0o700,parents=True);os.chmod(folder,0o700)
    shutil.copy2(ENV,folder/'reservation-env.original');os.chmod(folder/'reservation-env.original',0o600)
    for name in ('config.json','member-discovery.json'):
        if (PRIVATE/name).is_file():shutil.copy2(PRIVATE/name,folder/(name+'.original'))
    backup_database(folder,env)
    baseline=folder/'production-baseline.jar'
    subprocess.run(['docker','cp',CONTAINER+':/app/reservation.jar',str(baseline)],check=True,capture_output=True);os.chmod(baseline,0o600)
    context=Path('/root/yuhetang-upload')/('yuhetang-java-docker-'+stamp)
    context.mkdir(mode=0o700,parents=True,exist_ok=False)
    patch_jar(baseline,context/'reservation.jar',manifest)
    (context/'Dockerfile').write_text(dockerfile(manifest['baselineImage']),encoding='utf-8')
    shutil.copy2(SOURCE/'run.sh',context/'run.sh')
    checks=''.join(digest(p.read_bytes())+'  '+p.name+'\n' for p in sorted(context.iterdir()))
    (context/'SHA256SUMS').write_text(checks,encoding='ascii')
    jarsha=digest((context/'reservation.jar').read_bytes())
    script=(SOURCE/'activate-template.sh').read_text(encoding='utf-8')
    substitutions={'YHT_RELEASE':stamp,'YHT_JAR_SHA':jarsha,'YHT_MANIFEST_SHA':digest(checks.encode()),'YHT_ARCHIVE_SHA':'prepared-context-no-archive','YHT_LOCK':'/run/lock/yuhetang-activate-discovery.lock'}
    for key,value in substitutions.items():script=re.sub(r'^'+key+r'=.*$',key+'='+value,script,flags=re.M)
    activation=folder/'activate.sh';activation.write_text(script,encoding='utf-8');os.chmod(activation,0o600)
    previous=timer_active()
    try:
        subprocess.run(['systemctl','stop','yuhetang-ku52-sync.timer'],check=True)
        # Let a previously claimed financial snapshot finish; never kill an active customer read.
        deadline=time.monotonic()+660
        while read(['systemctl','show','yuhetang-ku52-sync.service','--property=ActiveState','--value']) in ('active','activating','deactivating'):
            if time.monotonic()>deadline:raise ValueError('EXISTING_BATCH_DID_NOT_FINISH')
            time.sleep(2)
        with (folder/'activation.log').open('wb') as log:
            subprocess.run(['bash',str(activation)],stdout=log,stderr=subprocess.STDOUT,check=True,timeout=300)
        # The tested activation retains the previous Java container for automatic failure rollback.
        for name in ('member_discovery.py',):shutil.copy2(SOURCE/name,INSTALLED/name);os.chmod(INSTALLED/name,0o600)
        settings=PRIVATE/'member-discovery.json'
        if not settings.exists():atomic(settings,(json.dumps({'since':manifest['since'],'timezone':'Asia/Shanghai','dailyTime':'00:00','overlapDays':2},indent=2)+'\n').encode())
        for name in ('yuhetang-ku52-discovery.service','yuhetang-ku52-discovery.timer'):
            content=(SOURCE/name).read_text(encoding='utf-8')
            if name.endswith('.service'):content=service_unit(content,browser_env)
            destination=Path('/etc/systemd/system')/name
            destination.write_text(content,encoding='utf-8');os.chmod(destination,0o644)
        subprocess.run(['systemctl','daemon-reload'],check=True)
        with (folder/'seed.log').open('wb') as log:
            subprocess.run([str(INSTALLED/'.venv/bin/python'),'-B',str(INSTALLED/'member_discovery.py'),'--config',str(PRIVATE/'config.json'),'--settings',str(settings),'--seed',str(SOURCE/'history.json.gz')],stdout=log,stderr=subprocess.STDOUT,check=True,timeout=60)
        atomic(PRIVATE/'member-discovery-release.json',(json.dumps({'releaseId':stamp,'jarSha256':jarsha,'baselineJarSha256':manifest['baselineJarSha256'],'backup':str(folder),'installedAt':datetime.now(timezone.utc).isoformat()},indent=2)+'\n').encode())
        subprocess.run(['systemctl','enable','--now','yuhetang-ku52-discovery.timer'],check=True,capture_output=True)
        subprocess.run(['systemctl','start','--no-block','yuhetang-ku52-discovery.service'],check=True)
        print(json.dumps({'state':'INSTALLED','releaseId':stamp,'backup':str(folder),'dailyTime':'00:00 Asia/Shanghai','since':manifest['since'],'oldDailyTimeUnchanged':env.get('KU52_SYNC_DAILY_TIME','03:00'),'backfill':'STARTED','baselineFilesModified':0,'javaFilesAdded':len(manifest['addedEntries'])}))
    finally:
        if previous:subprocess.run(['systemctl','start','yuhetang-ku52-sync.timer'],check=True)

def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--check',action='store_true');a=p.parse_args()
    try:
        manifest=verify_package(SOURCE)
        if a.check:
            _,_,already,_=preflight(manifest);print(json.dumps({'state':'CHECK_PASSED','alreadyInstalled':already,'releaseId':manifest['releaseId'],'database':'yuwatang_reservation','changesMade':False}));return
        import fcntl
        with open('/run/lock/yuhetang-ku52-discovery-install.lock','a+b') as lock:
            fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB);os.umask(0o077);install(manifest)
    except Exception as e:
        reason=str(e) if isinstance(e,ValueError) else type(e).__name__
        print('INSTALL_STOP reason='+reason);raise SystemExit(1) from None
if __name__=='__main__':main()
