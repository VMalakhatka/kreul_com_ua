"""Run as the unprivileged stage user. No customer data, no production secrets."""
import contextlib, hashlib, io, json, os, re, secrets, shutil, signal, socket, subprocess as sp
import sys, tarfile, tempfile, time, urllib.request, concurrent.futures
from pathlib import Path
os.umask(0o077)
def emit(msg):
    print(msg,flush=True)
def require(cond,msg):
    if not cond:
        raise SystemExit('STOP '+msg)
def run(args,**kw):
    return sp.run(args,capture_output=True,timeout=kw.pop('timeout',50),**kw)
def digest(f):
    return hashlib.file_digest(f,'sha256').hexdigest()
def fail(log, step):
    s=log.read_text(errors='ignore') if log.exists() else ''
    codes = re.findall(r'(?:Caused by: |^)([\w.$]+(?:Exception|Error))',s,re.M)
    patterns = ['Permission denied','Operation not permitted','Access denied','unknown variable','Unable to open',
                'Missing','No such file','Could not resolve placeholder','OutOfMemory','Connection refused','Unable to connect',
                'Could not connect','UnsatisfiedLinkError','Unsupported','Unknown column','Address already in use',
                'No space left','Read-only file system','not found','Unable to start','already exists','Flyway','timeout']
    emit('reason='+','.join(codes[-4:]+[p for p in patterns if p.lower() in s.lower()]))
    missing=re.findall(r"Could not resolve placeholder '([A-Za-z_0-9.]+)'",s)
    if missing:emit('configuration_missing='+missing[-1])
    require(False,step)
def unpack_java(d,base):
    with base.open('rb') as f:
        require(digest(f)=='e8ee30fbb494bb3c8a52ee0c1269bbccf1a2428005ec41d5c5a23faae8034dab','base hash')
    with tarfile.open(base) as archive:
        m,=json.load(archive.extractfile('manifest.json'))
        with tarfile.open(fileobj=archive.extractfile(m['Layers'][2]),mode='r|*') as tar:
            for e in tar:
                if e.name.startswith('opt/java/openjdk/') and (e.isfile() or e.isdir()):
                    tar.extract(e,d,filter='data')
    j=d/'opt/java/openjdk/bin/java'
    require(j.is_file(),'JDK missing')
    return str(j)
def setup_db(d):
    sock=str(d/'ipc/db.sock')
    (d/'ipc').mkdir()
    log=d/'db.log'
    with log.open('wb') as out:
        init=sp.run(['mariadb-install-db','--no-defaults','--datadir='+str(d/'data'),'--auth-root-authentication-method=normal','--skip-test-db','--skip-name-resolve'],stdout=out,stderr=sp.STDOUT,timeout=60)
        if init.returncode:fail(log,'init')
        args=['/usr/sbin/mariadbd','--no-defaults','--datadir='+str(d/'data'),'--socket='+sock,'--pid-file='+str(d/'db.pid'),
              '--skip-networking','--skip-log-bin','--innodb-buffer-pool-size=64M','--tmpdir='+str(d),'--innodb-flush-log-at-trx-commit=2']
        if os.getuid()==0:args.append('--user=root')
        return sp.Popen(args,stdout=out,stderr=sp.STDOUT)
def lab(d,java,jar,image):
    sock=str(d/'ipc/db.sock')
    def sql(q):
        p=run(['mariadb','--no-defaults','--socket='+sock,'--user=root','-BN'],input=q.encode())
        require(not p.returncode,'isolated SQL')
        return p.stdout.decode().strip()
    db=setup_db(d)
    try:
        for i in range(120):
            if db.poll() is not None:fail(d/'db.log','db start')
            if not run(['mariadb-admin','--no-defaults','--socket='+sock,'-uroot','ping']).returncode:break
            time.sleep(.2)
        else:fail(d/'db.log','db timeout')
        sql("CREATE DATABASE kreul_lab CHARACTER SET utf8mb4;CREATE USER 'lab'@'localhost' IDENTIFIED BY 'fixture';GRANT ALL ON kreul_lab.* TO 'lab'@'localhost';CREATE TABLE kreul_lab.wp_posts (ID bigint PRIMARY KEY)")
        emit('private_db=OK tcp=off wp_posts=empty')
        url='http://127.0.0.1:1'
        env={k:'fixture' for k in ('WP_DB_USER WP_DB_PASS API_USER API_PASS MSSQL_USER MSSQL_PASS WOO_KEY WOO_SECRET OVH_ACCESS_KEY OVH_SECRET_KEY LAVKA_TOKEN LAVKA_FULL_SYNC_TOKEN').split()}
        env.update(WP_DB_USER='lab',WP_DB_URL='jdbc:mariadb://localhost/kreul_lab?localSocket='+('/db/db.sock' if image else sock),
                  MSSQL_URL='jdbc:jtds:sqlserver://127.0.0.1:1;databaseName=Offline',WOO_BASE_URL=url,WOO_LAVKA_URL=url,API_BASE_URL=url,OVH_S3_ENDPOINT=url,
                  LAVKA_FOLIO_BALANCE_SNAPSHOT_SCHEDULED_ENABLED='false',LAVKA_FOLIO_BALANCE_SNAPSHOT_RECOVERY_ENABLED='false',
                  LOG_DIR=('/tmp/logs' if image else str(d/'logs')),SERVER_PORT='8080',SERVER_ADDRESS='127.0.0.1')
        flags='-XX:+UseG1GC -Xms128m -Xmx768m -XX:+ExitOnOutOfMemoryError'
        docker=['/usr/bin/sudo','-n','/usr/bin/docker','--host','unix:///var/run/docker.sock']
        for n in (1,2):
            logfile=d/('app%d.log'%n)
            if image:
                name='kreul-lab-'+secrets.token_hex(8)
                args=docker+['run','--rm','--pull=never','--network=none','--read-only','--tmpfs','/tmp:rw,exec,nosuid,nodev,size=192m,mode=1777',
                    '--user',str(os.getuid())+':'+str(os.getgid()),'--cap-drop=ALL','--security-opt=no-new-privileges',
                    '--memory=1536m','--cpus=4','--pids-limit=256','--no-healthcheck','--log-driver=none','--name',name,
                    '--mount','type=bind,src='+str(d/'ipc')+',dst=/db,readonly',
                    '--mount','type=bind,src='+str(jar)+',dst=/app/app.jar,readonly','--entrypoint','java']
                for k,v in env.items():args+=['-e',k+'='+v]
                args+=[image,*flags.split(),'-Xlog:gc=info','-jar','/app/app.jar']
                procenv=None
            else:
                args=[java,*flags.split(),'-Xlog:gc=info','-Djava.io.tmpdir='+str(d),'-jar',str(jar)]
                procenv={**env,'HOME':str(d),'PATH':'/usr/bin:/bin','LANG':'C.UTF-8'}
            def health(_=None):
                try:
                    if image:
                        data=run(docker+['exec',name,'wget','-qO-','http://127.0.0.1:8080/healthz'],timeout=5).stdout
                    else:
                        with urllib.request.urlopen('http://127.0.0.1:8080/healthz',timeout=2) as r:data=r.read(128)
                    return json.loads(data)['status']=='UP'
                except Exception:return False
            t=time.monotonic()
            with logfile.open('wb') as log:
                proc=sp.Popen(args,stdout=log,stderr=sp.STDOUT,env=procenv)
                try:
                    while time.monotonic()-t<90:
                        if proc.poll() is not None:fail(logfile,'app start')
                        if health():break
                        time.sleep(1)
                    else:fail(logfile,'health')
                    seconds=round(time.monotonic()-t,1)
                    s=logfile.read_text(errors='ignore')
                    require('Using G1' in s,'GC')
                    count=sql("select count(*) from kreul_lab.flyway_schema_history where success=1 and version+0>=1")
                    require(count=='20' and sql("select count(*) from kreul_lab.flyway_schema_history where success=0")=='0','migrations_'+count)
                    require(sql('select count(*) from kreul_lab.lavka_full_sync_job')=='0','jobs')
                    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
                        ok=sum(pool.map(health,range(8)))
                    emit(f'start={n} seconds={seconds} gc=G1 migrations={count} jobs=0 parallel_health={ok}/8')
                    require(ok==8,'health overlap')
                finally:
                    if image and proc.poll() is None:run(docker+['stop','-t','10',name],timeout=25)
                    stop(proc)
    finally:
        stop(db)
def stop(p):
    if p.poll() is not None:return
    p.terminate()
    try:p.wait(timeout=15)
    except sp.TimeoutExpired:p.kill();p.wait()
def main():
    mode,location,sha=sys.argv[1:4]
    require(mode in ('native','docker'),'mode')
    root=Path(location).resolve()
    jar=root/'app.jar'
    with jar.open('rb') as f:require(digest(f)==sha,'app hash')
    if mode=='native':
        require(os.getuid()==0 and Path('/proc/self/uid_map').read_text().split()[1]!='0','user isolation')
        require([v[1] for v in socket.if_nameindex()]==['lo'],'net isolation')
    else:
        require(os.getuid()!=0 and re.fullmatch('sha256:[0-9a-f]{64}',sys.argv[4]),'Docker ID')
    base=Path.home()/'kreul-rehearsal-932008f421a5/image.tar.gz'
    with tempfile.TemporaryDirectory(prefix='.lab-',dir=root) as tmp:
        d=Path(tmp)
        os.chdir(d)
        try:
            java=unpack_java(d,base) if mode=='native' else None
            emit('mode='+mode+' isolation=loopback jar='+sha[:12])
            lab(d,java,jar,sys.argv[4] if mode=='docker' else None)
        finally:os.chdir(root)
    require(not d.exists(),'cleanup')
    emit('LAB_OK private_db_removed=yes')
if __name__=='__main__':
    signal.signal(signal.SIGTERM,lambda *_:sys.exit(143))
    main()
