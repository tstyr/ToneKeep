"""Generate original playable music + original geometric covers for manual UI verification.

Nothing is seeded into a production library. Files are created only at --output.
"""
import argparse
import array
import math
import pathlib
import struct
import subprocess
import wave
import zlib


def png(path, palette, design):
    size = 600
    pixels = bytearray()
    for y in range(size):
        pixels.append(0)
        for x in range(size):
            if design == 0:
                on = ((x - 300) ** 2 + (y - 300) ** 2 < 210 ** 2) and (x + y) % 110 < 75
            elif design == 1:
                on = (x - 360) ** 2 + (y - 250) ** 2 < 195 ** 2 or 100 < x < 180 and y > 130
            else:
                on = abs(y - (280 + 75 * math.sin(x / 125))) < 40 or abs(y - (430 + 75 * math.sin(x / 125))) < 30
            pixels.extend(palette[1 if on else 0])

    def chunk(name, data):
        return struct.pack('>I', len(data)) + name + data + struct.pack('>I', zlib.crc32(name + data))

    path.write_bytes(b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', struct.pack('>IIBBBBB', size, size, 8, 2, 0, 0, 0))
                     + chunk(b'IDAT', zlib.compress(pixels, 9)) + chunk(b'IEND', b''))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--output', required=True, type=pathlib.Path)
    args = parser.parse_args()
    root = args.output.resolve()
    ffmpeg = pathlib.Path(__file__).resolve().parents[1] / 'runtime' / 'ffmpeg.exe'
    albums = [('窓辺の音', [(42, 66, 52), (174, 192, 146)], ['木漏れ日', '午後の静けさ', '風のスケッチ', '帰り道']),
              ('夜の輪郭', [(26, 42, 58), (142, 169, 177)], ['青い時間', '遠い灯り', '月のある部屋', '夜明けまで']),
              ('雨の余白', [(111, 54, 42), (228, 183, 133)], ['雨とピアノ', '水面', '季節のあいだ', '余白'])]
    for album_index, (album, palette, titles) in enumerate(albums):
        folder = root / album
        folder.mkdir(parents=True, exist_ok=True)
        png(folder / 'cover.png', palette, album_index)
        for track_index, title in enumerate(titles):
            output = folder / (title + '.flac')
            if output.exists():
                continue
            source = folder / 'source.wav'
            rate, seconds = 24000, 24
            samples = array.array('h')
            for n in range(rate * seconds):
                t = n / rate
                note = [0, 4, 7, 11, 7, 4, 2, 7][int(t * 2) % 8] + track_index + album_index * 2
                f = 220 * 2 ** (note / 12)
                envelope = math.exp(-3 * (t % .5)) * min(1, t * 2, (seconds - t) * 2)
                value = .16 * envelope * (math.sin(math.tau * f * t) + .25 * math.sin(math.tau * f * 2 * t))
                samples.extend([int(32767 * value), int(32767 * value * .95)])
            with wave.open(str(source), 'wb') as out:
                out.setparams((2, 2, rate, 0, 'NONE', 'not compressed'))
                out.writeframes(samples.tobytes())
            subprocess.run([str(ffmpeg), '-nostdin', '-v', 'error', '-i', str(source), '-c:a', 'flac',
                            '-metadata', 'title=' + title, '-metadata', 'artist=ToneKeep Sessions',
                            '-metadata', 'album=' + album, '-metadata', 'track=' + str(track_index + 1), str(output)], check=True)
            source.unlink()
            output.with_suffix('.lrc').write_text('[00:00.00]窓にひかりが差し込んで\n[00:05.00]風が季節を連れてくる\n[00:10.00]ひとつの音を重ねながら\n[00:15.00]今日の続きを描いていく\n[00:20.00]静かな時間をここに\n', encoding='utf-8')
    print(root)


if __name__ == '__main__':
    main()
