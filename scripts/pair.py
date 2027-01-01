"""Two disposable AVDs. The host relays the recovery key only in memory."""
import os, re, secrets, subprocess, time, urllib.request
from pathlib import Path

assert os.environ.get("GITHUB_ACTIONS") == "true"
app = 'io.daytrace.app.debug'
out = Path('paired-evidence')
out.mkdir(exist_ok=True)
access = secrets.token_hex(10)
secret_key = secrets.token_hex(20)
password = (access+"\n"+secret_key).encode()
container = 'daytrace-pair'
subprocess.run(['docker','run','-d','--name',container,'-p','127.0.0.1:18787:9000',
                '-e','MINIO_ROOT_USER','-e','MINIO_ROOT_PASSWORD',
                'docker.io/pgsty/silo:RELEASE.2026-12-26T00-00-00Z','server','/data'],
               env=dict(os.environ, MINIO_ROOT_USER=access, MINIO_ROOT_PASSWORD=secret_key),check=True)

def health():
    for _ in range(60):
        try:
            with urllib.request.urlopen("http://127.0.0.1:18787/minio/health/ready", timeout=2) as response:
                if response.status == 200:
                    return
        except OSError:
            time.sleep(1)
    raise RuntimeError("S3 readiness failed")

def adb(phone, *args, data=None):
    return subprocess.check_output(['adb','-s','emulator-'+phone,*args], input=data, timeout=120)

def send(phone, data):
    adb(phone,'shell','-T',f'run-as {app} sh -c "mkdir -p files && cat > files/handoff"',data=data)

def step(phone, stage):
    begin = time.monotonic()
    result = adb(phone,'shell','am','instrument','-w','-e','class',
                 'io.daytrace.app.PairedSyncTest','-e','stage',stage,
                 app+'.test/androidx.test.runner.AndroidJUnitRunner').decode()
    if 'OK (1 test)' not in result:
        # Never upload arbitrary app logs or exception text containing credentials.
        print(phone, stage, re.findall(r'[\w.]+(?:Exception|Error)\b|[A-Za-z]+\.kt:\d+',result)[:24], flush=True)
        raise RuntimeError("Paired test failed")
    proof = adb(phone,'exec-out','run-as',app,'cat','files/proof').decode()
    assert re.fullmatch('[0-9a-f]{64}( [0-9a-f]{64}){2}',proof)
    identity, state, image = proof.split()
    with (out/'results.tsv').open('a') as f:
        print(phone, stage, round(time.monotonic()-begin, 2), identity, state, image, sep='\t', file=f)
    print(phone,stage,'verified',flush=True)
    return identity, state, image

def equal(one, two):
    assert one[0] != two[0] and one[1:] == two[1:], 'Device identity or database mismatch'

def snap(phone,label):
    adb(phone,'shell','am','start','-W','-n',app+'/io.daytrace.app.MainActivity')
    time.sleep(2)
    target = out / (phone+'-'+label+'.png')
    # API 26 graphics warnings can precede the PNG on stdout. Transfer a file
    # through the binary sync protocol and require a complete container.
    remote = '/data/local/tmp/daytrace-' + label + '.png'
    for attempt in range(3):
        try:
            adb(phone,'shell','screencap','-p',remote)
            adb(phone,'pull',remote,str(target))
            data=target.read_bytes()
            if data.startswith(b'\x89PNG\r\n\x1a\n') and data.endswith(b'IEND\xaeB`\x82'):
                break
        except subprocess.CalledProcessError:
            pass
        finally:
            adb(phone,'shell','rm','-f',remote)
        time.sleep(1)
    else:
        raise RuntimeError("No complete screenshot on Android " + phone)
    adb(phone,'shell','am','force-stop',app)

a,b='5554','5556'
health()
for phone,version in ((a,'26'),(b,'36')):
    for _ in range(180):
        if adb(phone,'shell','getprop','sys.boot_completed').strip()==b'1':
            break
        time.sleep(2)
    assert adb(phone,'shell','getprop','ro.build.version.sdk').strip().decode()==version
    adb(phone,'shell','input','keyevent','KEYCODE_WAKEUP')
    adb(phone,'shell','wm','dismiss-keyguard')
    adb(phone,'reverse','tcp:18787','tcp:18787')
    for path in ('debug/app-debug.apk','androidTest/debug/app-debug-androidTest.apk'):
        adb(phone,'install','-t','app/build/outputs/apk/'+path)
import tempfile
with tempfile.TemporaryDirectory() as tmp:
    try:
        subprocess.run(['python3','tools/ci_protocol_tests.py','s3','--endpoint','http://127.0.0.1:18787',
            '--access-key',access,'--secret-key',secret_key,'--bucket','daytrace-ci',
            '--junit',tmp+'/checks.xml','--capabilities',tmp+'/caps.json','--wait-seconds','90'],check=True)
    except subprocess.CalledProcessError:
        raise RuntimeError("S3 protocol gate failed") from None
for phone,phase in ((a,"push"),(b,"pull-edit"),(a,"verify")):
    send(phone,password)
    result=adb(phone,'shell','am','instrument','-w','-e','class',
               'io.daytrace.app.DualDeviceSyncInstrumentedTest','-e','daytrace.phase',phase,
               app+'.test/androidx.test.runner.AndroidJUnitRunner').decode()
    if 'OK (1 test)' not in result:
        print(phone,phase,re.findall(r'[\w.]+(?:Exception|Error)\b|[A-Za-z]+\.kt:\d+',result)[:24])
        raise RuntimeError("Dual test failed")
    print(phone,phase,"verified",flush=True)
dav=subprocess.run(["bash","scripts/run-dav.sh"], check=False)
send(a,password)
created=step(a,'create')
secret=adb(a,'exec-out','run-as',app,'cat','files/handoff')
adb(a,'shell','run-as',app,'rm','files/handoff')
send(b,password+b'\n'+secret)
del secret,password
equal(created,step(b,'join'))
snap(a,'created')
snap(b,'joined')
equal(step(b,'edit'),step(a,'pull'))
for phone,variant in ((a,'left'),(b,'right')):
    adb(phone,'reverse','--remove','tcp:18787')
    step(phone,variant)
    adb(phone,'shell','am','force-stop',app)
    adb(phone,'reverse','tcp:18787','tcp:18787')
step(a,'push')
equal(step(b,'resolve'),step(a,'resolved'))
equal(step(a,'trash'),step(b,'deleted'))
subprocess.run(['docker','restart',container],check=True)
health()
equal(step(b,'restore'),step(a,'restored'))
equal(step(a,'rotate'),step(b,'adopt'))
step(b,'revoke')
equal(step(a,'disable'),step(b,'disable'))

dav.check_returncode()
