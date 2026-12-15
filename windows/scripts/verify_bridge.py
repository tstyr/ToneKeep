"""Exercise the same C ABI that the WinUI application uses, with an isolated SQLite profile."""
import ctypes
import sys
import hashlib
import json
import os
import pathlib
import sqlite3
import tempfile
import threading
import time
from contextlib import contextmanager, closing
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from functools import partial
from argparse import ArgumentParser
from verify_audio import make_fixture


WINDOWS = pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0,str(WINDOWS.parent/"scripts"))
from range_fixture import generate


@contextmanager
def open_engine(dll):
    error = ctypes.c_void_p()
    handle = dll.tk_create(None, ctypes.byref(error))
    if not handle:
        raise RuntimeError(ctypes.string_at(error).decode("utf-8") if error.value else "engine init failed")

    def call(method, **args):
        response = dll.tk_call(handle, method.encode(), json.dumps(args).encode())
        try:
            value = json.loads(ctypes.string_at(response))
            if "error" in value:
                raise RuntimeError(value["error"])
            return value["result"]
        finally:
            dll.tk_free(response)
    try:
        yield call
    finally:
        dll.tk_destroy(handle)


def wait_for(check, timeout=45):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        if result := check():
            return result
        time.sleep(.1)
    raise AssertionError("operation timed out")


def completed(call, kind, count=1):
    matches = [job for job in call("jobs") if job["kind"] == kind]
    assert all(job["state"] != "failed" for job in matches), matches
    done = [job for job in matches if job["state"] == "complete"]
    return done if len(done) >= count else None


def range_checks(call, root):
    tracks = {}
    for mode in ("vocal", "mixed", "sides"):
        path = root/f"range-{mode}.wav"
        generate(path, mode)
        tracks[mode] = path
    call("import", paths=[str(path) for path in tracks.values()])
    wait_for(lambda: len(call("tracks",query="range-"))==3)
    ids={mode:call("tracks",query=f"range-{mode}")[0]["id"] for mode in tracks}
    mixed=ids["mixed"]
    for mode in ("vocal","mixed","sides"):
        begin=time.monotonic()
        call("rangeEnqueue",ids=[ids[mode]],isolated=mode=="vocal")
        job=wait_for(lambda: next((j for j in call("jobs") if j["kind"]=="range" and j["input"]==str(tracks[mode])
                                    and j["state"] in ("complete","failed")),None))
        if mode=="sides":
            assert job["state"]=="failed" and call("range",id=ids[mode]) is None,job
        else:
            result=call("range",id=ids[mode])["range"]
            assert (result["low"],result["high"])==(57,75),result
            assert result["confidence"] <= (.55 if mode=="mixed" else .95)
        print(f"Range {mode}: {time.monotonic()-begin:.2f}s")
    cached=call("range",id=mixed)["range"]
    assert call("rangeEnqueue",ids=[mixed])==0
    catalog_path=root/"range.json"
    original=tracks["mixed"]
    copy=root/"duplicate.wav"
    copy.write_bytes(original.read_bytes()+b"\x00\x00")
    hand= dict(cached,source="fixture catalogue",audioHash=hashlib.sha256(copy.read_bytes()).hexdigest())
    catalog_path.write_text(json.dumps(hand),encoding="utf-8")
    call("rangeImport",path=str(catalog_path))
    call("import",paths=[str(copy)])
    duplicate=wait_for(lambda: call("tracks",query="duplicate"))[0]["id"]
    call("rangeEnqueue",ids=[duplicate],lookup=True)
    assert wait_for(lambda:call("range",id=duplicate))["range"]["source"]=="fixture catalogue"
    call("lyricSave",id=mixed,document={"plain":"自作の通常歌詞","synced":"[00:01.00]自作の同期歌詞","offsetMs":250,"source":"fixture"})
    assert call("lyrics",id=mixed)==[{"seconds":1.25,"text":"自作の同期歌詞"}]
    assert call("lyrics",id=mixed,plain=True)==[{"seconds":-1.0,"text":"自作の通常歌詞"}]
    call("pitch",path=str(original),title="range shift",options={"semitones":-3,"format":"flac","formants":True})
    derived=wait_for(lambda:call("tracks",query="range shift"))[0]["id"]
    rr=wait_for(lambda:call("range",id=derived))
    assert rr["original"]==mixed and rr["shift"]==-3 and rr["range"]["low"]==57
    assert call("lyrics",id=derived)==call("lyrics",id=mixed)
    assert hashlib.sha256(original.read_bytes()).hexdigest()==cached["audioHash"]


def main():
    parser = ArgumentParser()
    parser.add_argument("--build", type=pathlib.Path, default=WINDOWS/"out/msvc")
    parser.add_argument("--audio", action="store_true")
    parser.add_argument("--range", action="store_true")
    args = parser.parse_args()
    os.environ["TONEKEEP_TOOLS"] = str(WINDOWS/"runtime")
    dll = ctypes.CDLL(str((args.build/"ToneKeepEngine.dll").resolve()))
    dll.tk_create.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.c_void_p)]
    dll.tk_create.restype = ctypes.c_void_p
    dll.tk_call.argtypes = [ctypes.c_void_p, ctypes.c_char_p, ctypes.c_char_p]
    dll.tk_call.restype = ctypes.c_void_p
    dll.tk_free.argtypes = [ctypes.c_void_p]
    dll.tk_destroy.argtypes = [ctypes.c_void_p]

    with tempfile.TemporaryDirectory(prefix="ToneKeep-winui-") as temp:
        root = pathlib.Path(temp)
        profile = root/"profile"
        os.environ["TONEKEEP_DATA_DIR"] = str(profile)
        tone = root/"自作の曲.wav"
        make_fixture(tone)
        tone.with_suffix(".lrc").write_text("[00:01.00]春のうた\n[00:04.50]夏のうた\n", encoding="utf-8")
        original = hashlib.sha256(tone.read_bytes()).hexdigest()

        with open_engine(dll) as call:
            call("import", paths=[str(tone)])
            wait_for(lambda: completed(call,"import"))
            track = wait_for(lambda: call("tracks",query="自作"))[0]
            identity = track["id"]
            assert [line["seconds"] for line in call("lyrics",id=identity)] == [1,4.5]
            call("favorite",id=identity)
            playlist = call("playlistNew",name="自作プレイリスト")
            call("playlistAdd",playlist=playlist,id=identity)
            call("setting",key="theme",value="light")
            wave = call("wave",id=identity,token="wave")
            assert len(wave["peaks"]) == 900 and max(wave["peaks"]) > 0.1
            call("cancelOperation",token="cancel-preview")
            try:
                call("preview",id=identity,token="cancel-preview",key=3,start=1)
            except RuntimeError:
                pass
            else:
                raise AssertionError("cancelled preview was accepted")
            preview = call("preview",id=identity,token="pitch-preview",key=3,start=1)
            cached = call("preview",id=identity,token="pitch-repeat",key=3,start=1)
            assert cached == preview and pathlib.Path(preview["path"]).is_file()
            call("pitch",path=str(tone),title="自作の曲 [+3]",options={"semitones":3,"format":"flac","formants":True})
            output = wait_for(lambda: completed(call,"pitch"))[0]
            assert pathlib.Path(output["output"]).suffix==".flac"
            wait_for(lambda: len(call("tracks"))==2)

            media = root/"owned.wav"
            make_fixture(media,seconds=1)
            handler = partial(SimpleHTTPRequestHandler,directory=str(root))
            server = ThreadingHTTPServer(("127.0.0.1",0),handler)
            thread = threading.Thread(target=server.serve_forever,daemon=True)
            thread.start()
            try:
                url = f"http://127.0.0.1:{server.server_port}/owned.wav"
                payload=[{"title":"自作HTTP","url":url}]
                found=call("search",query=url,soundcloud=False,token="local-search")
                assert len(found)==1 and found[0]["url"]==url
                call("download",items=payload)
                saved=wait_for(lambda: completed(call,"download"))[0]
                assert pathlib.Path(saved["output"]).read_bytes()==media.read_bytes()
                call("download",items=payload)
                assert len([j for j in call("jobs") if j["kind"]=="download"])==1
            finally:
                server.shutdown()
                thread.join()
                server.server_close()

            if args.audio:
                call("volume", value=0)
                second = next(item["id"] for item in call("tracks") if item["id"] != identity)
                call("play",id=identity,queue=[identity,second,identity])
                call("queueReorder",order=[1,2,0],ids=[second,identity,identity])
                queue = call("queue")
                assert [entry["id"] for entry in queue] == [second,identity,identity]
                assert [entry["index"] for entry in queue if entry["current"]] == [2]
                try:
                    call("queueReorder",order=[2,1,0],ids=[identity,identity,identity])
                except RuntimeError:
                    pass
                else:
                    raise AssertionError("stale queue order was accepted")
                assert call("queue") == queue
                wait_for(lambda: call("state")["position"] > .2,12)
                call("pause")
                call("seek",position=4.5)
                state=call("state")
                assert state["position"] == 4.5 and not state["playing"]
                call("remember")
        with open_engine(dll) as call:
            assert call("settings")["theme"]=="light"
            assert call("tracks",view=6,playlist=playlist)[0]["id"]==identity
            assert call("tracks",view=5)[0]["id"]==identity
            assert len(call("jobs"))==3
            if args.audio:
                state=call("state")
                assert state["track"]["id"]==identity and abs(state["position"]-4.5)<0.1 and not state["playing"]
                assert [entry["index"] for entry in call("queue") if entry["current"]] == [2]
            if args.range:
                range_checks(call,root)
        assert hashlib.sha256(tone.read_bytes()).hexdigest()==original
        with closing(sqlite3.connect(profile/"library.db")) as database:
            assert database.execute("PRAGMA integrity_check").fetchone()[0]=="ok"
    print("PASS C ABI import, lyrics, SQLite compatibility, preview/cache/cancel, pitch export, HTTP search/download/dedup, restoration" + (", queue reorder, WASAPI" if args.audio else ""))


if __name__ == "__main__":
    main()
