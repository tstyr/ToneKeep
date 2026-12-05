"""Exercise the actual C++ media/queue implementation with original synthetic audio."""
import argparse
import hashlib
import http.server
import json
import math
import os
import pathlib
import struct
import subprocess
import tempfile
import threading
import wave

ROOT = pathlib.Path(__file__).resolve().parents[1]


def run(args, **kwargs):
    return subprocess.run([str(a) for a in args], check=True, capture_output=True, **kwargs).stdout


def make_fixture(path, seconds=8):
    rate = 44100
    with wave.open(str(path), 'wb') as out:
        out.setparams((2, 2, rate, 0, 'NONE', 'not compressed'))
        samples = bytearray()
        for n in range(int(rate * seconds)):
            fade = min(1, n / (rate * .03), (rate * seconds - n) / (rate * .03))
            x = int(26000 * fade * math.sin(2 * math.pi * 440 * n / rate))
            samples += struct.pack('<hh', x, x)
        out.writeframes(samples)


def frequency(samples, rate):
    # Zero crossings in the stable center of our single-frequency test material.
    start, end = int(rate * 2), min(len(samples), int(rate * 5))
    crossings = sum(samples[i - 1] <= 0 < samples[i] for i in range(start + 1, end))
    return crossings * rate / (end - start)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--build', type=pathlib.Path, default=ROOT / 'out' / 'msvc')
    parser.add_argument('--report', type=pathlib.Path, default=ROOT / 'out' / 'audio-verification.json')
    args = parser.parse_args()
    runner = args.build.resolve() / 'ToneKeepTests.exe'
    ffmpeg = ROOT / 'runtime' / 'ffmpeg.exe'
    os.environ['TONEKEEP_TOOLS'] = str(ROOT / 'runtime')
    records = []
    with tempfile.TemporaryDirectory(prefix='ToneKeep-audio-') as temporary:
        folder = pathlib.Path(temporary)
        os.environ['TONEKEEP_DATA_DIR'] = str(folder / 'application-data')
        original = folder / '自作 日本語音源.wav'
        make_fixture(original)
        digest = hashlib.sha256(original.read_bytes()).hexdigest()
        for form, semitones in [('flac', 3), ('wav', -3), ('mp3', 12), ('m4a', -12), ('opus', 3), ('ogg', -3)]:
            work = folder / (form + '-work')
            output = pathlib.Path(run([runner, '--render', original, work, semitones, form, 1]).decode('utf-8'))
            info = json.loads(run([runner, '--probe', output]))
            pcm = run([ffmpeg, '-nostdin', '-v', 'error', '-i', output, '-ar', '48000', '-ac', '2', '-f', 'f32le', 'pipe:1'])
            samples = [x[0] for x in struct.iter_unpack('<f', pcm)]
            measured = frequency(samples[::2], 48000)
            expected = 440 * 2 ** (semitones / 12)
            peak = max(abs(x) for x in samples)
            duration = len(samples) / (48000 * 2)
            assert abs(measured / expected - 1) < .01, (form, measured, expected)
            assert abs(duration - 8) < .12, (form, duration)
            assert peak <= 1.001, (form, peak)
            if form in ('flac', 'wav'):
                assert (info['rate'], info['channels']) == (44100, 2), info
            records.append(dict(format=form, semitones=semitones, frequency_hz=measured, expected_hz=expected,
                                duration_s=duration, peak=peak, sample_rate=info['rate'], channels=info['channels']))
        assert hashlib.sha256(original.read_bytes()).hexdigest() == digest, 'Original modified'
        overshoot = folder / 'floating-overshoot.wav'
        run([ffmpeg, '-nostdin', '-v', 'error', '-i', original, '-af', 'volume=2', '-c:a', 'pcm_f32le', overshoot])
        protected = pathlib.Path(run([runner, '--render', overshoot, folder / 'overshoot-work', 0, 'wav', 1]).decode('utf-8'))
        pcm = run([ffmpeg, '-nostdin', '-v', 'error', '-i', protected, '-f', 'f32le', 'pipe:1'])
        protected_peak = max(abs(x[0]) for x in struct.iter_unpack('<f', pcm))
        assert .95 < protected_peak < .99, ('Float headroom', protected_peak)

        class Handler(http.server.SimpleHTTPRequestHandler):
            def __init__(self, *a, **kw):
                super().__init__(*a, directory=str(folder), **kw)

            def log_message(self, *_):
                pass

        # A locally authored WAV is the only downloaded content in this test.
        network_file = folder / 'owned.wav'
        make_fixture(network_file, 1)
        server = http.server.ThreadingHTTPServer(('127.0.0.1', 0), Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            url = f'http://127.0.0.1:{server.server_port}/owned.wav'
            downloaded = pathlib.Path(run([runner, '--download', url, folder / 'download']).decode('utf-8'))
            assert downloaded.is_file()
            assert hashlib.sha256(downloaded.read_bytes()).hexdigest() == hashlib.sha256(network_file.read_bytes()).hexdigest()
        finally:
            server.shutdown()
            thread.join()
            server.server_close()
    args.report.parent.mkdir(parents=True, exist_ok=True)
    args.report.write_text(json.dumps(dict(pitch=records, original_preserved=True, float_peak=protected_peak, local_http_download=True), indent=2) + '\n')
    print(json.dumps(records, indent=2))
    print('6 formats, pitch/duration/peak, original checksum and persistent HTTP download passed')


if __name__ == '__main__':
    main()
