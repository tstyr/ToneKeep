"""Exercise the production R3 and variable-pitch Studio paths with generated PCM."""
import array
import hashlib
import json
import math
import os
import pathlib
import subprocess
import sys
import tempfile
import time

ROOT = pathlib.Path(__file__).resolve().parents[1]
CPP = ROOT / "app/src/main/cpp"
RATE = 48000


def write(path, samples):
    data = array.array("f", samples)
    if sys.byteorder != "little":
        data.byteswap()
    path.write_bytes(data.tobytes())


def read(path):
    data = array.array("f")
    data.frombytes(path.read_bytes())
    if sys.byteorder != "little":
        data.byteswap()
    assert all(map(math.isfinite, data))
    return data


def sine(hz, frames):
    return (.25 * math.sin(2 * math.pi * hz * i / RATE) for i in range(frames))


def fundamental(data):
    # Sine reference measurements. Use the mean positive crossing interval
    # away from boundaries to avoid padding and attack transients.
    samples = data[RATE // 3:-RATE // 3]
    crossings = [i - 1 - a / (b - a) for i, (a, b) in enumerate(zip(samples, samples[1:]), 1) if a < 0 <= b]
    return RATE * (len(crossings) - 1) / (crossings[-1] - crossings[0])


def synth_vowel():
    # Generated pulse harmonics with two broad formants and a spectral tilt.
    f0 = 110
    harmonics = [(f0 * h, (.005 + .8 * math.exp(-.5 * ((h * f0 - 770) / 130)**2)
                           + .42 * math.exp(-.5 * ((h * f0 - 1870) / 200)**2)) / h**.45)
                 for h in range(1, 38)]
    period = [sum(weight * math.cos(2 * math.pi * f * i / RATE) for f, weight in harmonics) * .16
              for i in range(math.ceil(RATE / f0) + 1)]
    for i in range(RATE * 3):
        sample = i % (RATE / f0)
        n = int(sample)
        yield period[n] + (period[n + 1] - period[n]) * (sample - n)


def envelope_center(data, f0, low, high):
    # Measure the power centroid over harmonic peaks inside one formant band.
    region = data[RATE:RATE + RATE // 5]
    weighted, power = 0, 0
    for harmonic in range(math.ceil(low / f0), math.floor(high / f0) + 1):
        hz = harmonic * f0
        phase = 2 * math.pi * hz / RATE
        magnitude = sum(v * complex(math.cos(phase * i), math.sin(phase * i)) for i, v in enumerate(region))
        weight = abs(magnitude)**2
        weighted += hz * weight
        power += weight
    return weighted / power


with tempfile.TemporaryDirectory(prefix="tonekeep-studio-") as directory:
    work = pathlib.Path(directory)
    runner = work / "studio"
    subprocess.run([os.environ.get("CXX", "c++"), "-std=c++17", "-O3", "-DNDEBUG",
                    "-I", str(CPP / "rubberband"), str(ROOT / "scripts/StudioFixtureRunner.cpp"),
                    str(CPP / "studio/voice.cpp"), str(CPP / "rubberband/single/RubberBandSingle.cpp"),
                    "-o", str(runner)], check=True, timeout=180)

    timings = {}

    def render(name, source, pitch=0, tempo=1, mode=0, formant=0, channels=1, plan=None):
        target = work / f"{name}.pcm"
        args = [str(runner), str(source), str(target), str(RATE), str(channels)]
        args += ["correct", str(plan), "0", "0"] if plan else [
            str(2**(pitch / 12)), str(tempo), str(mode), str(2**(formant / 12))]
        start = time.monotonic()
        process = subprocess.Popen(args)
        status_file = pathlib.Path(f"/proc/{process.pid}/status")
        peak_rss = 0
        while process.poll() is None:
            try:
                for entry in status_file.read_text().splitlines():
                    if entry.startswith("VmHWM:"):
                        peak_rss = max(peak_rss, int(entry.split()[1]))
                        break
            except FileNotFoundError:
                pass
            if time.monotonic() - start > 180:
                process.kill()
                process.wait()
                raise subprocess.TimeoutExpired(args, 180)
            time.sleep(.01)
        if process.returncode != 0:
            raise subprocess.CalledProcessError(process.returncode, args)
        timings[name] = {"wall_seconds": round(time.monotonic() - start, 3),
                         "peak_rss_kib": peak_rss or None}
        return target

    tone = work / "tone.pcm"
    write(tone, sine(440, RATE * 3))
    original = hashlib.sha256(tone.read_bytes()).digest()
    measurements = {}
    for pitch in (1, .5):
        out = read(render(f"pitch-{pitch}", tone, pitch=pitch))
        hz = fundamental(out)
        assert abs(hz - 440 * 2**(pitch / 12)) < .8, (pitch, hz)
        assert abs(len(out) - 3 * RATE) <= 1
        measurements[f"pitch_{pitch}_hz"] = round(hz, 2)

    out = read(render("tempo-125", tone, tempo=1.25))
    assert abs(len(out) - 2.4 * RATE) <= 1
    assert abs(fundamental(out) - 440) < .8
    measurements["tempo_125_duration_s"] = len(out) / RATE

    out = read(render("formant-only", tone, mode=2, formant=4))
    f0 = fundamental(out)
    assert abs(f0 - 440) < .8, f0
    measurements["formant_only_f0_hz"] = round(f0, 2)
    vowel = work / "vowel.pcm"
    write(vowel, synth_vowel())
    dry = envelope_center(read(vowel), 110, 450, 1300)
    results = {}
    for label, pitch, mode, formant in [("preserve", 4, 0, 0), ("follow", 4, 1, 0),
                                        ("custom_zero", 4, 2, 0), ("custom_raise", 4, 2, 4),
                                        ("custom_lower", 4, 2, -3), ("custom_only", 0, 2, 4)]:
        result = read(render(label, vowel, pitch, mode=mode, formant=formant))
        center = envelope_center(result, 110 * 2**(pitch / 12), 450, 1300)
        results[label] = round(center, 1)
    assert abs(results["preserve"] / dry - 1) < .10, (dry, results)
    assert abs(results["custom_zero"] - results["preserve"]) < 8, results
    assert results["follow"] > results["preserve"] + 95, results
    assert results["custom_raise"] > results["custom_zero"] + 95, results
    assert results["custom_lower"] < results["custom_zero"] - 70, results
    assert results["custom_only"] > dry + 95, (dry, results)
    measurements["vowel_f1_band_centroid_hz"] = {"source": round(dry, 1), **results}

    # A single output must correct two differently detuned regions independently.
    detuned = work / "detuned.pcm"
    plan = work / "correction.plan"
    write(detuned, (*sine(451, RATE * 2), *sine(513, RATE * 2)))
    write(plan, [440 / 451] * 100 + [523.251 / 513] * 99)
    corrected = read(render("time-varying-correction", detuned, plan=plan))
    frequencies = [fundamental(corrected[:RATE * 2]), fundamental(corrected[RATE * 2:])]
    assert len(corrected) == RATE * 4
    assert abs(frequencies[0] - 440) < 1 and abs(frequencies[1] - 523.251) < 1, frequencies
    measurements["corrected_hz"] = [round(hz, 2) for hz in frequencies]

    for name, frames in [("short", 32), ("silence", RATE)]:
        source = work / f"{name}.input.pcm"
        write(source, [0] * frames)
        silence = read(render(name, source, pitch=1))
        assert len(silence) == frames and max(map(abs, silence)) < 1e-7, name

    invalid = work / "non-finite.pcm"
    write(invalid, [math.nan, math.inf, -math.inf] * 1000)
    finite = read(render("finite-output", invalid, pitch=.5))
    assert len(finite) == 3000 and max(map(abs, finite)) < 1e-7

    # Bounded DSP memory on an interleaved one-minute source.
    long_source = work / "long.pcm"
    with long_source.open("wb") as handle:
        second = array.array("f", (v for ch in zip(sine(440, RATE), sine(660, RATE)) for v in ch))
        if sys.byteorder != "little":
            second.byteswap()
        for _ in range(60):
            handle.write(second.tobytes())
    long_output = render("60s-stereo-r3", long_source, pitch=.5, channels=2)
    assert long_output.stat().st_size == long_source.stat().st_size
    assert hashlib.sha256(tone.read_bytes()).digest() == original
    print(json.dumps({"result": "PASS", "measurements": measurements, "host_x86_64": timings}, ensure_ascii=False))
