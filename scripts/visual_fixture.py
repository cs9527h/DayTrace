"""Create an isolated, deterministic diary sample. Reads no input files or device data."""
import datetime as dt
import hashlib
import json
import math
import random
import struct
import uuid
import zipfile
import zlib
from pathlib import Path


def landscape(n, w, h):
    """Original miniature landscapes. The wide and portrait crops exercise image layout."""
    palettes = [
        ('759ccd', 'fff1d1', 'fffecf', '969cb2', '697f9b', '3a5b74', '203b47'),
        ('ed947c', 'ffddab', 'fff4c3', 'd98c75', '996674', '55445e', '302f48'),
        ('76afb4', 'f3f3d0', 'fff4ce', '8bb5a7', '569184', '305963', '18373a'),
        ('232c61', 'd69eb3', 'fffad6', '856d96', '554979', '313461', '131a36'),
    ]
    sky, horizon, sun, *hills = map(bytes.fromhex, palettes[n])
    rng = random.Random(99+n)

    def ridge(k, x):
        return h*(.45 + k*.105 + sum(.065*(.53**j)*math.sin(
            (5+j*1.7)*(1.92**j)*x/w + k*4 + n*2.3) for j in range(8)))

    edges = [[ridge(k, x) for x in range(w)] for k in range(4)]
    pixels = bytearray()
    for y in range(h):
        pixels.append(0)
        t = min(1, y/h*1.8)
        tint = [int((1-t)*a+t*b) for a, b in zip(sky, horizon)]
        for x in range(w):
            color = tint
            if (x-w*(.31 if n%2 else .69))**2 + (y-.31*h)**2 < (.08*w)**2:
                color = sun
            elif n == 3 and rng.random() < .001:
                color = horizon
            for i, edge in enumerate(edges):
                if y >= edge[x]:
                    color = hills[i]
            noise = rng.randint(-3, 3)
            pixels.extend(max(0, min(255, channel+noise)) for channel in color)

    def chunk(tag, data):
        return struct.pack('>I', len(data))+tag+data+struct.pack('>I', zlib.crc32(tag+data))

    header = struct.pack('>IIBBBBB', w, h, 8, 2, 0, 0, 0)
    return (b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', header) +
            chunk(b'IDAT', zlib.compress(pixels, 4)) + chunk(b'IEND', b''))


def fixture(path, today):
    def identifier(i):
        return str(uuid.UUID(int=i+1, version=4))

    images = {identifier(100+i): landscape(i, w, h)
              for i, (w, h) in enumerate(((720, 460), (640, 640), (480, 720), (900, 360)))}
    rows = []

    def add(text, ago, hour, tags='', photos=(), favorite=False, trash=False):
        instant = dt.datetime.combine(today-dt.timedelta(days=ago), dt.time(hour, 12+ago%30), dt.timezone.utc)
        rows.append(dict(id=identifier(len(rows)), text=text, time=int(instant.timestamp()*1000),
                         zone='UTC', tags=tags, mood='', weather='', favorite=favorite,
                         deleted=trash, photos=[identifier(100+x) for x in photos]))

    add('风停了。', 0, 21)
    add('沿着湖边走了一小段，看到远山一层一层变蓝。', 0, 17, '散步', [0], True)
    add('两杯热茶，半本书。', 0, 8, '在家')
    add('收集了三种颜色的天空。', 1, 20, '山间 散步', [1, 2, 3])
    add('把旧照片按月份收好。', 2, 13, trash=True)
    add('在车站等第一班车。\n\n街角的面包店刚亮灯，站台上有人捧着热豆浆。车来时，窗上的雾气里透出一排树影。', 2, 7, favorite=True)
    lines = ['今天做了南瓜汤。', '路过花店，买了一小把白色的雏菊。', '猫在阳台晒了一下午太阳。',
             '起了个早，去逛周末的市集。', '邮筒里多了一张从海边寄来的明信片。', '骑车去看芦苇。']
    for i in range(3, 47):
        if i % 7 not in (3, 5):
            add(lines[i % len(lines)], i, 8+i%12, '周末' if i%4 == 0 else '',
                [i%4] if i in (6, 15, 21, 26, 32) else (), favorite=i%9 == 0)
    add('一年前的小路，还和记忆里一样。', 365, 11)
    data = dict(version=1, entries=rows, media={k: hashlib.sha256(v).hexdigest() for k, v in images.items()},
                appearance=dict(dark=1, scale=1, compact=False, calendar=True, language='zh-CN'))
    encoded = json.dumps(data, ensure_ascii=False).encode()
    with zipfile.ZipFile(path, 'w', zipfile.ZIP_DEFLATED) as archive:
        archive.writestr('manifest.json', json.dumps({'version': 1, 'journal.json': hashlib.sha256(encoded).hexdigest()}))
        archive.writestr('journal.json', encoded)
        for key, value in images.items():
            archive.writestr('images/'+key, value)


if __name__ == '__main__':
    fixture(Path('DayTrace-sample.zip'), dt.datetime.now(dt.timezone.utc).date())
