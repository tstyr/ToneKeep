"""Generate original PCM test audio with known notes and a stereo distractor."""
import argparse
import math
import struct
import wave
from pathlib import Path


def generate(path, mode, repeats=1):
    rate = 16000
    notes = (57, 60, 75)
    with wave.open(str(path), "wb") as output:
        output.setparams((2, 2, rate, 0, "NONE", "not compressed"))
        for index in range(repeats * len(notes)):
            note = notes[index % len(notes)]
            frequency = 440 * 2 ** ((note - 69) / 12)
            pcm = bytearray()
            for i in range(rate):
                t = i / rate
                envelope = max(0, min(1, t * 45, (.88 - t) * 60))
                voice = envelope * (math.sin(t * frequency * math.tau) * 8000
                                     + math.sin(t * frequency * math.tau * 2) * 2600
                                     + math.sin(t * frequency * math.tau * 3) * 1400)
                distractor = (math.sin(t * 82.41 * math.tau)
                              + math.sin(t * 987.77 * math.tau) * .42)
                if mode == "mixed":
                    left, right = voice + 3100*distractor, voice - 3100*distractor
                elif mode == "sides":
                    left, right = 7500*distractor, -7500*distractor
                else:
                    left = right = voice
                pcm.extend(struct.pack("<hh", int(left), int(right)))
            output.writeframes(pcm)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("output", type=Path)
    parser.add_argument("--mode", choices=("vocal", "mixed", "sides"), default="mixed")
    parser.add_argument("--repeats", type=int, default=1)
    args = parser.parse_args()
    generate(args.output, args.mode, args.repeats)
