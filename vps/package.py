"""Build a linux/amd64 Docker archive from the verified offline Temurin layers and a fresh Maven JAR."""
from pathlib import Path
import copy, hashlib, io, json, os, re, sys, tarfile, tempfile, zipfile

BASE = 'e8ee30fbb494bb3c8a52ee0c1269bbccf1a2428005ec41d5c5a23faae8034dab'
CONFIG = '932008f421a52a2ebc7f87e8f4ed986ecdad8d0ffd015ec8d3ad10fddf97413e'
FLAGS = '-XX:+UseG1GC -Xms128m -Xmx768m -XX:+ExitOnOutOfMemoryError'
def need(ok, reason):
    if not ok:
        raise SystemExit(reason)
def sha(b):
    return hashlib.sha256(b).hexdigest()
def digest(f):
    return hashlib.file_digest(f, 'sha256').hexdigest()
def put(t, name, data):
    info = tarfile.TarInfo(name)
    info.size = len(data)
    info.mode = 0o644
    t.addfile(info, io.BytesIO(data))
def packaged_layer(app):
    out = io.BytesIO()
    with tarfile.open(fileobj=out, mode='w') as t:
        d = tarfile.TarInfo('app')
        d.type, d.mode = tarfile.DIRTYPE, 0o755
        t.addfile(d)
        put(t, 'app/app.jar', app)
    return out.getvalue()
def inspect_jar(b):
    with zipfile.ZipFile(io.BytesIO(b)) as z:
        names = z.namelist()
        need(len(set(names)) == len(names) and not z.testzip(), 'JAR integrity failure')
        need(not any(re.search(r'(^|/)(\.env|.*\.(pem|key|p12|pfx))$', n, re.I) for n in names), 'Private file in JAR')
        cfg = z.read('BOOT-INF/classes/application.properties').decode()
        for line in cfg.splitlines():
            if line.startswith(('#', '!')) or '=' not in line:
                continue
            k, val = line.split('=', 1)
            if re.search(r'(password|pass|key|token|username|secret)$', k.strip(), re.I):
                need(re.fullmatch(r'\$\{[A-Z_0-9]+:?\}', val.strip()) or not val.strip(), 'Embedded setting: '+k)
        for key in ('MSSQL_USER', 'MSSQL_URL', 'MSSQL_PASS', 'WP_DB_URL', 'WP_DB_USER', 'WP_DB_PASS'):
            need(chr(36)+'{'+key+'}' in cfg, 'External setting missing: '+key)
        return {k:sum(n.startswith(pre) and n.endswith(suf) for n in names) for k,pre,suf in [
            ('application_classes','BOOT-INF/classes/','.class'), ('libraries','BOOT-INF/lib/','.jar'),
            ('sql_migrations','BOOT-INF/classes/db/wp/migration/','.sql')]}
def build(base, jar, dest):
    os.umask(0o077)
    with base.open('rb') as f:
        need(digest(f)==BASE, 'Unexpected offline base')
    app = jar.read_bytes()
    meta = inspect_jar(app)
    tag = 'kreul-vps-full:lab-'+sha(app)[:12]
    dest.mkdir(mode=0o700,parents=True,exist_ok=True)
    with tempfile.TemporaryDirectory(dir=dest) as tmp:
        stage = Path(tmp)/'runtime.tar.gz'
        with tarfile.open(base) as src:
            m, = json.load(src.extractfile('manifest.json'))
            old = src.extractfile(m['Config']).read()
            need(sha(old)==CONFIG, 'Base ID mismatch')
            cfg = json.loads(old)
            layers = cfg['rootfs']['diff_ids']
            need(len(m['Layers'])==len(layers)==8 and cfg['architecture']=='amd64' and cfg['os']=='linux', 'Unexpected platform')
            cfg['history'] = cfg['history'][:-6]
            need(sum(not item.get('empty_layer') for item in cfg['history'])==7,'History mismatch')
            cfg['history'].append({'created_by':'COPY verified Maven package /app/app.jar'})
            cfg.pop('created',None)
            env = cfg['config']['Env']
            need(all(v.split('=')[0] in ('PATH','JAVA_HOME','LANG','LANGUAGE','LC_ALL','JAVA_VERSION','SERVER_PORT') for v in env), 'Unexpected environment')
            cfg['config'] = dict(WorkingDir='/app', User='10001:10001', Entrypoint=['java','-jar','app.jar'],
                Env=env+['JAVA_TOOL_OPTIONS='+FLAGS,'LOG_DIR=/tmp/logs'], ExposedPorts={'8080/tcp':{}},
                Healthcheck={'Test':['CMD-SHELL','wget -qO- http://127.0.0.1:8080/healthz >/dev/null || exit 1'],
                'Interval':30000000000,'Timeout':5000000000,'StartPeriod':60000000000,'Retries':3})
            with tarfile.open(stage, 'w:gz', compresslevel=2) as dst:
                names = []
                for i,n in enumerate(m['Layers']):
                    if i==7:
                        data = packaged_layer(app)
                        layers[i] = 'sha256:'+sha(data)
                    else:
                        data = src.extractfile(n).read()
                    need('sha256:'+sha(data)==layers[i], 'Layer mismatch')
                    names.append('blobs/sha256/'+sha(data))
                    put(dst, names[-1], data)
                    del data
                config = json.dumps(cfg,separators=(',',':'),sort_keys=True).encode()
                cid = sha(config)
                put(dst, cid+'.json', config)
                put(dst, 'manifest.json', json.dumps([dict(Config=cid+'.json', RepoTags=[tag],Layers=names)]).encode())
        with tarfile.open(stage) as src:
            for n,l in zip(names,layers):
                need('sha256:'+digest(src.extractfile(n))==l, 'Re-read layer mismatch')
            need(sha(src.extractfile(cid+'.json').read())==cid,'Config mismatch')
            with tarfile.open(fileobj=io.BytesIO(src.extractfile(names[-1]).read())) as last:
                need(last.getnames()==['app','app/app.jar'] and digest(last.extractfile('app/app.jar'))==sha(app), 'JAR mismatch')
        with stage.open('rb') as f:
            meta.update(image=tag, config=cid, archive=digest(f), jar=sha(app), flags=FLAGS, arch='linux/amd64', layers=layers)
        out = dest/tag.split(':')[1]
        out.mkdir(mode=0o700)
        os.link(stage, out/'runtime.tar.gz')
        (out/'app.jar').write_bytes(app)
        (out/'release.json').write_text(json.dumps(meta,indent=2)+'\n')
        print(tag, meta['application_classes'], meta['libraries'], 'verified')
if __name__=='__main__':
    build(*map(Path,sys.argv[1:]))
