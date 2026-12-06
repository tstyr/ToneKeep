"""Verify the Studio JNI ELF PT_LOAD alignment in each packaged Android ABI."""
import argparse
import json
import pathlib
import struct
import zipfile

ABIS = ("arm64-v8a", "armeabi-v7a", "x86_64")


def load_alignment(elf):
    assert elf[:4] == b"\x7fELF" and elf[5] == 1
    bits = elf[4]
    assert bits in (1, 2)
    if bits == 1:
        offset = struct.unpack_from("<I", elf, 28)[0]
        stride, count = struct.unpack_from("<HH", elf, 42)
        headers = struct.Struct("<IIIIIIII")
    else:
        offset = struct.unpack_from("<Q", elf, 32)[0]
        stride, count = struct.unpack_from("<HH", elf, 54)
        headers = struct.Struct("<IIQQQQQQ")
    return [header[-1] for i in range(count)
            if (header := headers.unpack_from(elf, offset + stride * i))[0] == 1]


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("apk", type=pathlib.Path)
    apk = parser.parse_args().apk
    with zipfile.ZipFile(apk) as archive:
        result = {}
        for abi in ABIS:
            path = f"lib/{abi}/libtonekeep_studio.so"
            alignments = load_alignment(archive.read(path))
            assert alignments and min(alignments) >= 16384, (path, alignments)
            result[abi] = {"minimum_pt_load_alignment": min(alignments), "packed_bytes": archive.getinfo(path).compress_size}
    print(json.dumps({"apk_bytes": apk.stat().st_size, "studio": result}))
