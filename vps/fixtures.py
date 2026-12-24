"""Opt-in MariaDB suite. Only inside a new unshared user/network namespace."""
import os, sys, glob, hashlib, subprocess as sp, socket, time, zipfile, tempfile, shutil, re, signal, runpy
from pathlib import Path
from xml.etree import ElementTree as ET
def need(test,msg):
    if not test:raise SystemExit('STOP '+msg)
def pack(repo,out):
    tests=repo/'target/test-classes'
    report=next((repo/'target/surefire-reports').glob('TEST-*Tests.xml'))
    cp=ET.parse(report).find('.//property[@name="java.class.path"]').get('value').split(':')
    cp.append(str(Path.home()/'.m2/repository/org/junit/platform/junit-platform-launcher/1.10.2/junit-platform-launcher-1.10.2.jar'))
    suites=[]
    with zipfile.ZipFile(out,'w',compression=zipfile.ZIP_DEFLATED) as z:
        for path in sorted(tests.rglob('*.class')):
            if not re.search(r'(MariaDbTest|WpFlywayV12DatabaseTest)(\$.*)?\.class$',path.name):continue
            if '$' not in path.name:suites.append(str(path.relative_to(tests).with_suffix('')).replace('/','.'))
            z.write(path,'tests/'+str(path.relative_to(tests)))
        need(len(suites)==9,'suite count')
        z.writestr('suite.txt','\n'.join(suites))
        for file in map(Path,cp):
            if file.suffix=='.jar' and re.match(r'(apiguardian|junit-|opentest4j|assertj-|spring-boot-test|mockito-|byte-buddy-|objenesis-|hamcrest-)',file.name):
                z.write(file,'lib/'+file.name)
def execute(root,a):
    need(os.getuid()==0 and Path('/proc/self/uid_map').read_text().split()[1]!='0','user isolation')
    need([v[1] for v in socket.if_nameindex()]==['lo'],'net isolation')
    need(len(sys.argv)==7,"arguments")
    for f,sha in zip(['app.jar',sys.argv[4]],sys.argv[5:7]):
        need(hashlib.sha256((root/f).read_bytes()).hexdigest()==sha,'fixture hash')
    with tempfile.TemporaryDirectory(prefix='.fixtures-',dir=root) as tmp:
        d=Path(tmp)
        os.chdir(d)
        j=a['unpack_java'](d,Path.home()/'kreul-rehearsal-932008f421a5/image.tar.gz')
        with zipfile.ZipFile(root/'app.jar') as z:
            for n in z.namelist():
                if n.startswith(('BOOT-INF/classes/','BOOT-INF/lib/')):z.extract(n,d)
        (d/'src/main').mkdir(parents=True)
        (d/'src/main/resources').symlink_to(d/'BOOT-INF/classes')
        with zipfile.ZipFile(root/sys.argv[4]) as z:z.extractall(d)
        classes=(d/'suite.txt').read_text().splitlines()
        need(len(classes)==9 and all(re.fullmatch(r'org\.example\.proect\.lavka\.[.A-Za-z0-9]+Test',n) for n in classes),'classes')
        (d/'Runner.java').write_text("""
import org.junit.platform.launcher.core.*;
import org.junit.platform.launcher.listeners.*;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;
class Runner {
    public static void main(String[] args) {
        var request=LauncherDiscoveryRequestBuilder.request();
        for(String c:args)request.selectors(selectClass(c));
        var listener=new SummaryGeneratingListener();
        var trace=new org.junit.platform.launcher.TestExecutionListener(){
            public void executionFinished(org.junit.platform.launcher.TestIdentifier id,org.junit.platform.engine.TestExecutionResult r) {
                if(r.getStatus()==org.junit.platform.engine.TestExecutionResult.Status.ABORTED)
                    System.out.println("ABORT "+id.getDisplayName().replaceAll("[^a-zA-Z0-9_]",""));
            }
        };
        LauncherFactory.create().execute(request.build(),listener,trace);
        var s=listener.getSummary();
        System.out.printf("RESULT found=%d passed=%d failed=%d aborted=%d skipped=%d%n",s.getTestsFoundCount(),s.getTestsSucceededCount(),s.getTotalFailureCount(),s.getTestsAbortedCount(),s.getTestsSkippedCount());
        for(var f:s.getFailures()){
            var e=f.getException();while(e.getCause()!=null)e=e.getCause();
            System.out.println("DETAIL "+String.valueOf(e.getMessage()).replaceAll("[^a-zA-Z0-9_ ]"," ").replaceAll(" +"," ").substring(0,Math.min(350,String.valueOf(e.getMessage()).replaceAll("[^a-zA-Z0-9_ ]"," ").replaceAll(" +"," ").length())));
            System.out.println("CASE "+f.getTestIdentifier().getDisplayName().replaceAll("[^a-zA-Z0-9_]","")+" "+e.getClass().getSimpleName());
        }
        if(s.getTotalFailureCount()!=0||s.getTestsFoundCount()!=44||s.getTestsSucceededCount()!=37||s.getTestsAbortedCount()!=7)System.exit(1);
    }
}
""")
        db=a['setup_db'](d)
        sock=str(d/'ipc/db.sock')
        try:
            for i in range(120):
                if db.poll()!=None:a['fail'](d/'db.log','db start')
                if not a['run'](['mariadb-admin','--no-defaults','--socket='+sock,'-uroot','ping']).returncode:break
                time.sleep(.2)
            else:sys.exit(2)
            sql=''.join('CREATE DATABASE '+dbn+' CHARACTER SET utf8mb4;' for dbn in ('availability_test','reservation_test','full_sync_job_test','profit_history_test','balance_refresh_test'))
            sql+="CREATE OR REPLACE USER 'root'@'127.0.0.1' IDENTIFIED BY '';GRANT ALL ON *.* TO 'root'@'127.0.0.1';"
            need(a['run'](['mariadb','--no-defaults','--socket='+sock,'-uroot'],input=sql.encode()).returncode==0,'disposable schema')
            a['stop'](db)
            db=sp.Popen(['/usr/sbin/mariadbd','--no-defaults','--datadir='+str(d/'data'),'--user=root','--socket='+sock,
                '--pid-file='+str(d/'db.pid'),'--bind-address=127.0.0.1','--port=13370','--skip-name-resolve','--skip-log-bin',
                '--tmpdir='+tmp,'--innodb-flush-log-at-trx-commit=2','--innodb-buffer-pool-size=64M'],stdout=sp.DEVNULL,stderr=sp.STDOUT)
            for i in range(120):
                if db.poll()!=None:sys.exit('db stopped')
                if not a['run'](['mariadb-admin','--no-defaults','--host=127.0.0.1','--port=13370','-uroot','ping']).returncode:break
                time.sleep(.2)
            else:sys.exit('connect timeout')
            args=[j,'-Xmx768m','-XX:+UseG1GC','-Djava.io.tmpdir='+tmp]
            args+=['-D'+prop+'=13370' for prop in ('fullsync.test.mariadb.port','folio.balance.test.mariadb.port','folio.profit.test.mariadb.port','folio.profit.tax.test.port','folio.profit.scope.test.port','wp.v12.test.port')]
            env=dict(HOME=tmp,PATH='/usr/bin:/bin',LANG='C.UTF-8',FOLIO_AVAILABILITY_TEST_PORT='13370',FOLIO_INTERNAL_TEST_PORT='13370',WP_TAX_TEST_PASSWORD='',WP_V12_TEST_PASSWORD='',WP_SCOPE_TEST_PASSWORD='')
            cp=':'.join(['tests','BOOT-INF/classes']+glob.glob('lib/*.jar')+glob.glob('BOOT-INF/lib/*.jar'))
            changes=sorted(glob.glob('updated/*.java'))
            if changes:
                need(len(changes)==2,'test input')
                javac=str(Path(j).with_name('javac'))
                r=sp.run([javac,'-proc:none','-cp',cp,'-d','tests',*changes],capture_output=True,env=env,timeout=50)
                need(r.returncode==0,'test compilation')
                print('recompiled_tests=2',flush=True)
            r=sp.run(args+['-cp',cp,'Runner.java']+classes,capture_output=True,env=env,timeout=180)
            for line in r.stdout.decode(errors='ignore').splitlines():
                if re.fullmatch(r'(CASE |RESULT |ABORT |DETAIL )[a-zA-Z_0-9 =]+',line):print(line,flush=True)
            if r.returncode:
                for e in re.findall(r'(?:Caused by: |Exception in thread "main" )([\w.$]+)',r.stderr.decode(errors='ignore'))[:5]:print(e)
                sys.exit(1)
        finally:
            a['stop'](db)
            os.chdir(root)
    need(not d.exists(),'cleanup')
    print('FIXTURES_OK private_db_removed=yes')
if __name__=='__main__':
    os.umask(0o077)
    if sys.argv[1]=='pack':pack(Path(sys.argv[2]),Path(sys.argv[3]))
    elif sys.argv[1]=='suite':
        signal.signal(signal.SIGTERM,lambda *_:sys.exit(143))
        execute(Path(sys.argv[2]),runpy.run_path(sys.argv[3],run_name='helpers'))
