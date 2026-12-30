"""Matched UI and gfxinfo evidence on a fresh CI emulator. No personal device input."""
import contextlib
import os
import re
import subprocess
import time
import xml.etree.ElementTree as ET
from pathlib import Path

APP = 'io.daytrace.app'
OUT = Path('evidence')
OUT.mkdir(exist_ok=True)


def adb(*args):
    return subprocess.check_output(['adb', *map(str, args)], timeout=50)


def shell(*args):
    return adb('shell', *args).decode().strip()


def shot(name):
    data = adb('exec-out', 'screencap', '-p')
    assert data.startswith(b'\x89PNG')
    (OUT / (name+'.png')).write_bytes(data)


def point(label, attempts=3):
    for _ in range(attempts):
        xml = adb('exec-out', 'uiautomator', 'dump', '/dev/tty')
        if b'<hierarchy' in xml and b'</hierarchy>' in xml:
            tree = ET.fromstring(xml[xml.index(b'<hierarchy'):xml.index(b'</hierarchy>')+12])
            for node in tree.iter('node'):
                if label in (node.get('text'), node.get('content-desc')):
                    x1, y1, x2, y2 = map(int, re.findall(r'\d+', node.get('bounds')))
                    if x2 > x1 and y2 > y1:
                        return (x1+x2)//2, (y1+y2)//2
        time.sleep(.35)
    if attempts > 1:
        raise RuntimeError('Missing control or synthetic record: '+label)


def tap(target, delay=.65):
    if isinstance(target, str):
        target = point(target)
    shell('input', 'tap', *target)
    time.sleep(delay)


def back():
    shell('input', 'keyevent', 'BACK')
    time.sleep(.65)


def swipe(x1, y1, x2, y2, duration=350):
    shell('input', 'swipe', x1, y1, x2, y2, duration)
    time.sleep(.8)


def launch():
    log = shell('am', 'start', '-W', '-n', APP+'/.MainActivity')
    assert 'Status: ok' in log
    time.sleep(1.25)
    return log


def menu(title):
    tap('更多')
    tap(title)


@contextlib.contextmanager
def record(name):
    target = (OUT / (name+'.webm')).resolve()
    adb('emu', 'screenrecord', 'start', '--size', '540x1080', '--fps', 24,
        '--bit-rate', 2700000, '--time-limit', 140, target)
    time.sleep(.6)
    try:
        yield
    finally:
        adb('emu', 'screenrecord', 'stop')
        time.sleep(.5)
    assert target.stat().st_size > 2048


def measure():
    """No movie, screenshot, tree dump or compilation during each frame sample."""
    for i in range(3):
        shell('am', 'force-stop', APP)
        cold = launch()
        point('时间轴')
        shell('input', 'keyevent', 'HOME')
        time.sleep(.75)
        warm = launch()
        (OUT/f'launch-{i}.txt').write_text(cold+'\n'+warm+'\n')
    calendar, timeline, add = map(point, ('日历', '时间轴', '新建日记'))
    tap(timeline)
    tap(add, 1.3)
    point('日记正文')
    tap((350, 145), 1.1)
    point('新建日记')
    for i in range(3):
        for label in ['compose', 'tabs', 'reading']:
            shell('dumpsys', 'gfxinfo', APP, 'reset')
            for _ in range(3):
                if label == 'compose':
                    tap(add, 1.15)
                    tap((350, 145), 1.05)
                elif label == 'tabs':
                    tap(calendar)
                    tap(timeline)
                else:
                    swipe(510, 1080, 510, 450, 420)
                    swipe(510, 450, 510, 1080, 420)
            stats = shell('dumpsys', 'gfxinfo', APP, 'framestats')
            (OUT / f'{label}-{i}.txt').write_text(stats)
            print(label, i, ' '.join(stats.splitlines()[6:12]), flush=True)
            point('新建日记')
            if label == 'reading':
                tap(timeline)
    (OUT/'memory.txt').write_text(shell('dumpsys', 'meminfo', APP))


def import_sample():
    menu('设置')
    shot('settings')
    swipe(540, 1110, 540, 410, 610)
    point('预览与合并备份')
    shot('backups')
    tap('预览与合并备份')
    name = 'DayTrace-sample.zip'
    if point(name, 1) is None:
        drawer = point('Show roots', 1) or point('Open navigation drawer', 1) or (51, 110)
        tap(drawer)
        tap('Downloads')
    tap(name)
    point('合并')
    shot('merge')
    tap('合并')
    tap(point('确定', attempts=6))
    tap('返回')
    point('时间轴')
    time.sleep(.6)
    shot('calendar')


def tour():
    tap('时间轴')
    point('风停了。')
    shot('timeline')
    text, image, calendar, timeline = map(point, ('风停了。', '照片', '日历', '时间轴'))
    with record('browse'):
        tap(calendar)
        swipe(645, 740, 95, 740)
        swipe(95, 740, 645, 740)
        tap(timeline)
        tap(text)
        shot('detail')
        back()
        tap(image)
        shot('photo')
        for _ in range(2):
            shell('input', 'tap', 400, 720)
        time.sleep(.85)
        shot('double-tap')
        back()
    point('时间轴')
    for name, control in [('favorites', '收藏'), ('review', '回顾'), ('trash', '回收站')]:
        menu(control)
        shot(name)
        back()
    menu('设置')
    tap('主题')
    point('深色')
    shot('theme')
    tap('深色')
    shot('settings-dark')
    tap('返回')
    tap('日历')
    shot('night')
    menu('设置')
    tap('主题')
    tap('浅色')
    tap('字号')
    shot('type')
    tap('取消')
    tap('返回')
    tap('时间轴')
    tap('搜索')
    point('输入关键词，或选择日期与标签')
    shot('search')
    tap('返回')
    tap('时间轴')
    add = point('新建日记')
    with record('writing'):
        tap(add, 1.5)
        shot('keyboard')
        shell('input', 'text', 'Cloud')
        send = point('保存')
        shot('entry')
        tap(send, 1.65)
        tap(add, 1.5)
        shell('input', 'text', 'Rain')
        time.sleep(.75)
        tap(send, 1.7)
    point('Rain')
    point('Cloud')
    shot('saved')


def main():
    global OUT
    if os.getenv('GITHUB_ACTIONS') != 'true' or shell('getprop', 'ro.kernel.qemu') != '1':
        raise RuntimeError('Requires a disposable CI emulator')
    if APP in shell('pm', 'list', 'packages', APP):
        raise RuntimeError('Expected a fresh install')
    shell('wm', 'size',  '720x1440')
    shell('wm', 'density', 320)
    shell('settings', 'put', 'secure', 'show_ime_with_hard_keyboard', 1)
    for flag in ('window_animation_scale', 'transition_animation_scale', 'animator_duration_scale'):
        assert shell('settings', 'get', 'global', flag) in ('1', '1.0', 'null')
    adb('push', 'DayTrace-sample.zip', '/sdcard/Download/')
    shell('am', 'broadcast', '-a', 'android.intent.action.MEDIA_SCANNER_SCAN_FILE', '-d',
          'file:///sdcard/Download/DayTrace-sample.zip')
    failures = []
    for side in ('before', 'after'):
        OUT = Path('evidence') / side
        OUT.mkdir()
        adb('install', '-r', side+'.apk')
        # Only this temporary debug-signed app, previously required to be absent.
        if side == 'after':
            assert shell('pm', 'clear', APP) == 'Success'
        try:
            launch()
            point('时间轴')
            shot('empty')
            import_sample()
            measure()
            tour()
        except (RuntimeError, subprocess.SubprocessError, AssertionError) as error:
            print(side, str(error), flush=True)
            failures.append(side)
            shot('failure')
            # Only synthetic data ever exist on this isolated emulator.
            (OUT/'failure.xml').write_bytes(adb('exec-out', 'uiautomator', 'dump', '/dev/tty'))
            shell('input', 'keyevent', 'HOME')
    if failures:
        raise RuntimeError('Incomplete journeys: '+str(failures))


if __name__ == '__main__':
    main()
