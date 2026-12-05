"""Reproduce the application icon without a graphics runtime or external assets."""
import pathlib
import struct
import zlib


def png(size):
    rows = bytearray()
    for y in range(size):
        rows.append(0)
        for x in range(size):
            totals = [0, 0, 0, 0]
            for sy in range(3):
                for sx in range(3):
                    xx, yy = (x + (sx + .5) / 3) / size * 100, (y + (sy + .5) / 3) / size * 100
                    inside = ((max(21 - xx, 0, xx - 79)) ** 2 + max(21 - yy, 0, yy - 79) ** 2 <= 21 ** 2)
                    note = (xx - 47) ** 2 + (yy - 66) ** 2 < 14 ** 2 or 53 <= xx <= 61 and 22 <= yy <= 66 or 53 <= xx <= 81 and 15 + (81 - xx) / 4 <= yy <= 25 + (81 - xx) / 4
                    rgba = (176, 200, 170, 255) if note else (23, 32, 25, 255) if inside else (0, 0, 0, 0)
                    for i in range(4):
                        totals[i] += rgba[i]
            rows.extend(v // 9 for v in totals)

    def chunk(name, data):
        return struct.pack('>I', len(data)) + name + data + struct.pack('>I', zlib.crc32(name + data))

    return b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', struct.pack('>IIBBBBB', size, size, 8, 6, 0, 0, 0)) + chunk(b'IDAT', zlib.compress(rows, 9)) + chunk(b'IEND', b'')


sizes = [16, 32, 48, 256]
images = [png(s) for s in sizes]
offset = 6 + 16 * len(images)
header = struct.pack('<HHH', 0, 1, len(images))
for size, data in zip(sizes, images):
    header += struct.pack('<BBBBHHII', size % 256, size % 256, 0, 0, 1, 32, len(data), offset)
    offset += len(data)
pathlib.Path(__file__).with_name('ToneKeep.ico').write_bytes(header + b''.join(images))
