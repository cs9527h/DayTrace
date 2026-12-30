"""Fresh, disposable CI emulator only. Never run against a personal phone."""
import os
import pathlib
import re
import subprocess
import time
import xml.etree.ElementTree as ET

out = pathlib.Path('evidence')
out.mkdir()
apk = 'dist/DayTrace-v0.1.0.apk'
app = 'io.daytrace.app'


def adb(*args):
    return subprocess.check_output(['adb', *args], timeout=45)


def shot(name):
    data = adb('exec-out', 'screencap', '-p')
    assert data.startswith(b'\x89PNG')
    (out / (name + '.png')).write_bytes(data)


def find(label):
    for _ in range(4):
        xml = adb('exec-out', 'uiautomator', 'dump', '/dev/tty')
        if b'<hierarchy' not in xml or b'</hierarchy>' not in xml:
            time.sleep(.4)
            continue
        tree = ET.fromstring(xml[xml.index(b'<hierarchy'):xml.index(b'</hierarchy>')+12])
        for node in tree.iter('node'):
            if label in (node.get('content-desc'), node.get('text')):
                a, b, c, d = map(int, re.findall(r'\d+', node.get('bounds')))
                return (str((a+c)//2), str((b+d)//2))
        time.sleep(.4)
    raise RuntimeError('Expected visible control or synthetic record: ' + label)


def tap(point):
    adb('shell', 'input', 'tap', *point)


def launch():
    print(adb('shell', 'am', 'start', '-W', '-n', app+'/.MainActivity').decode())
    time.sleep(2)


def run():
    if os.getenv('GITHUB_ACTIONS') != 'true' or adb('shell','getprop','ro.kernel.qemu').strip() != b'1':
        raise RuntimeError('Requires an isolated CI emulator')
    if app.encode() in adb('shell','pm','list','packages',app):
        raise RuntimeError('Expected a fresh emulator')
    adb('shell','settings','put','secure','show_ime_with_hard_keyboard','1')
    adb('shell','wm','size','720x1440')
    adb('shell','wm','density','320')
    adb('install', apk)
    launch()
    shot('month')
    tap(find('时间轴'))
    add = find('新建日记')
    shot('timeline')
    adb('shell','dumpsys','gfxinfo',app,'reset')
    movie = str((out/'quick.webm').resolve())
    print(adb('emu','screenrecord','start','--size','540x1080','--fps','24','--bit-rate','3000000',
              '--time-limit','100',movie).decode())
    try:
        time.sleep(1)
        # Locate send above the real IME. Reuse geometry for the second entry.
        tap(add)
        time.sleep(1.4)
        shot('ime')
        adb('shell','input','text','Rain')
        time.sleep(.5)
        shot('write')
        send = find('保存')
        tap(send)
        time.sleep(1.5)
        tap(add)
        time.sleep(1.2)
        adb('shell','input','text','Tea')
        time.sleep(.55)
        tap(send)
        time.sleep(1.7)
        shot('saved')
        find('Rain')
        find('Tea')
    finally:
        print(adb('emu','screenrecord','stop').decode())
        time.sleep(1)
        shot('end')
        (out/'frames.txt').write_bytes(adb('shell','dumpsys','gfxinfo',app))
    if pathlib.Path(movie).stat().st_size < 1024:
        raise RuntimeError('No capture')
    adb('install','-r',apk)
    launch()
    tap(find('时间轴'))
    find('Rain')
    find('Tea')
    shot('after-install')


if __name__ == '__main__':
    run()
