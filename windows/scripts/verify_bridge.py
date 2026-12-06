"""Exercise the same C ABI that the WinUI application uses, with an isolated SQLite profile."""
import ctypes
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


def main():
    parser = ArgumentParser()
    parser.add_argument("--build", type=pathlib.Path, default=WINDOWS/"out/msvc")
    parser.add_argument("--audio", action="store_true")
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
        assert hashlib.sha256(tone.read_bytes()).hexdigest()==original
        with closing(sqlite3.connect(profile/"library.db")) as database:
            assert database.execute("PRAGMA integrity_check").fetchone()[0]=="ok"
    print("PASS C ABI import, lyrics, SQLite compatibility, preview/cache/cancel, pitch export, HTTP search/download/dedup, restoration" + (", queue reorder, WASAPI" if args.audio else ""))


if __name__ == "__main__":
    main()
