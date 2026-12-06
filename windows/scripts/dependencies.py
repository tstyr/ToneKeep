"""Fetch fixed upstream dependencies. Hashes are reviewed in dependencies.lock.json.

Never run a downloaded executable before verifying its hash. No pip requirements.
Source-only mode is enough to compile the application and its unit tests.
"""
import argparse
import concurrent.futures
import hashlib
import json
import pathlib
import shutil
import urllib.request
import zipfile

ROOT = pathlib.Path(__file__).resolve().parents[1]
CACHE = ROOT.parent / '.tools' / 'windows'


def fetch(name, item):
    suffix = '.zip' if name in ('sqlite', 'ffmpeg', 'deno') else '.hpp' if name == 'json' else '.exe'
    path = CACHE / (name + suffix)
    if not path.is_file() or hashlib.sha256(path.read_bytes()).hexdigest() != item['sha256']:
        temporary = path.with_suffix(path.suffix + '.part')
        request = urllib.request.Request(item['url'], headers={'User-Agent': 'ToneKeep-build/0.1'})
        try:
            with urllib.request.urlopen(request, timeout=60) as response, temporary.open('wb') as out:
                shutil.copyfileobj(response, out, 1024 * 1024)
            if hashlib.sha256(temporary.read_bytes()).hexdigest() != item['sha256']:
                raise RuntimeError(name + ': SHA-256 mismatch')
            temporary.replace(path)
        finally:
            temporary.unlink(missing_ok=True)
    print('Verified ' + name, flush=True)
    return name, path


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--source-only', action='store_true')
    args = parser.parse_args()
    CACHE.mkdir(parents=True, exist_ok=True)
    lock = json.loads((ROOT / 'dependencies.lock.json').read_text())
    names = ['sqlite', 'json'] if args.source_only else list(lock)
    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
        fetched = dict(pool.map(lambda name: fetch(name, lock[name]), names))
    vendor = ROOT / 'vendor'
    (vendor / 'sqlite').mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(fetched['sqlite']) as archive:
        for filename in ['sqlite3.c', 'sqlite3.h']:
            member = next(n for n in archive.namelist() if n.endswith('/' + filename))
            (vendor / 'sqlite' / filename).write_bytes(archive.read(member))
    shutil.copy2(fetched['json'], vendor / 'json.hpp')
    if args.source_only:
        return
    runtime = ROOT / 'runtime'
    licenses = ROOT / 'licenses' / 'ffmpeg'
    runtime.mkdir(exist_ok=True)
    licenses.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(fetched['ffmpeg']) as archive:
        for name in ('ffmpeg.exe', 'ffprobe.exe'):
            member = next(n for n in archive.namelist() if n.endswith('/bin/' + name))
            (runtime / name).write_bytes(archive.read(member))
        for member in archive.namelist():
            # Only explicitly selected filenames, never archive-controlled paths.
            basename = pathlib.PurePosixPath(member).name
            if basename.lower().startswith(('license', 'copying', 'readme')) and not member.endswith('/'):
                (licenses / basename).write_bytes(archive.read(member))
    shutil.copy2(fetched['yt-dlp'], runtime / 'yt-dlp.exe')
    with zipfile.ZipFile(fetched['deno']) as archive:
        (runtime / 'deno.exe').write_bytes(archive.read('deno.exe'))
    checksums = {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in sorted(runtime.glob('*.exe'))}
    (runtime / 'SHA256SUMS.json').write_text(json.dumps(checksums, indent=2) + '\n')


if __name__ == '__main__':
    main()
