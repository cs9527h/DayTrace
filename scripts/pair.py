"""Two disposable AVDs. The host relays the recovery key only in memory."""
import os, re, secrets, subprocess, time, urllib.request
from pathlib import Path

assert os.environ.get("GITHUB_ACTIONS") == "true"
app = 'io.daytrace.app.debug'
out = Path('paired-evidence')
out.mkdir()
password = secrets.token_urlsafe(28).encode()
container = 'daytrace-pair'
subprocess.run(['docker','run','--rm','-d','--name',container,'--read-only','--tmpfs','/tmp',
                '--memory','256m','--cpus','0.5','-e','DAYTRACE_ADMIN_USERNAME=pairadmin',
                '-e','DAYTRACE_ADMIN_PASSWORD','-p','127.0.0.1:18787:8787','daytrace:pair'],
               env=dict(os.environ, DAYTRACE_ADMIN_PASSWORD=password.decode()),check=True)

def health():
    for attempt in range(60):
        try:
            with urllib.request.urlopen("http://127.0.0.1:18787/healthz", timeout=2) as response:
                if response.status == 200:
                    return
        except OSError:
            time.sleep(1)
    raise RuntimeError("Unhealthy server")

def adb(phone, *args, data=None):
    return subprocess.check_output(['adb','-s','emulator-'+phone,*args], input=data, timeout=120)

def send(phone, data):
    adb(phone,'shell','-T',f'run-as {app} sh -c "mkdir -p files && cat > files/handoff"',data=data)

current = ['boot']
def step(phone, stage):
    current[0] = f'{phone} {stage}'
    begin = time.monotonic()
    result = adb(phone,'shell','am','instrument','-w','-e','class',
                 'io.daytrace.app.PairedSyncTest','-e','stage',stage,
                 app+'.test/androidx.test.runner.AndroidJUnitRunner').decode()
    if 'OK (1 test)' not in result:
        # Never upload arbitrary app logs or exception text containing credentials.
        diag = re.findall(r'[\w.]+(?:Exception|Error)\b|[A-Za-z]+\.kt:\d+',result)[:24]
        print(phone, stage, diag, flush=True)
        # 注解只含阶段与异常类/行号（已脱敏），方便定位失败阶段。
        print(f"::error title=pair {phone} {stage}::{' '.join(diag)}", flush=True)
        raise RuntimeError("Paired test failed")
    proof = adb(phone,'exec-out','run-as',app,'cat','files/proof').decode()
    assert re.fullmatch('[0-9a-f]{64}( [0-9a-f]{64}){2}',proof)
    identity, state, image = proof.split()
    with (out/'results.tsv').open('a') as f:
        print(phone, stage, round(time.monotonic()-begin, 2), identity, state, image, sep='\t', file=f)
    print(phone,stage,'verified',flush=True)
    return identity, state, image

def equal(one, two):
    current[0] = 'equal ' + current[0]
    assert one[0] != two[0] and one[1:] == two[1:], 'Device identity or database mismatch'

def snap(phone,label):
    current[0] = f'snap {phone} {label}'
    adb(phone,'shell','am','start','-W','-n',app+'/io.daytrace.app.MainActivity')
    time.sleep(2)
    # Keep shell diagnostics out of the PNG stream on old emulators.
    remote = '/data/local/tmp/daytrace-' + label + '.png'
    image = out / (phone + '-' + label + '.png')
    try:
        # 模拟器首帧偶发截到不完整 PNG：重试几次再判定失败。
        for attempt in range(4):
            adb(phone, 'shell', 'screencap', '-p', remote)
            adb(phone, 'pull', remote, str(image))
            data = image.read_bytes()
            if data.startswith(b'\x89PNG\r\n\x1a\n') and data.endswith(b'IEND\xaeB`\x82'):
                break
            time.sleep(2)
        else:
            print(f"::error title=pair snap diag::len={len(data)} head={data[:16].hex()} tail={data[-16:].hex()}", flush=True)
            raise AssertionError('Invalid display capture')
    finally:
        adb(phone, 'shell', 'rm', '-f', remote)
    adb(phone,'shell','am','force-stop',app)

a,b='5554','5556'
import sys, traceback
def _hook(exc_type, exc, tb):
    frames = [f"{f.filename.split('/')[-1]}:{f.lineno}" for f in traceback.extract_tb(tb)]
    print(f"::error title=pair failed at {current[0]}::{exc_type.__name__} {' '.join(frames[-6:])}", flush=True)
    sys.__excepthook__(exc_type, exc, tb)
sys.excepthook = _hook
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
