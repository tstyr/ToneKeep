#include "audio.hpp"
#include "jobs.hpp"
#include <iostream>
using namespace tk;
void expect(bool yes, const char *message) {
    if (!yes)
        throw std::runtime_error(message);
}
template <class F> void rejects(F f) {
    bool rejected = false;
    try {
        f();
    } catch (const std::exception &) {
        rejected = true;
    }
    expect(rejected, "Expected rejection");
}
int wmain(int argc, wchar_t **argv) {
    try {
        ComApartment apartment;
        if (argc > 3 && std::wstring_view(argv[1]) == L"--gapless") {
            auto first = probe(argv[2]), second = probe(argv[3]);
            std::atomic<int> ended{0};
            Audio audio([&](bool end, uint64_t) {
                if (end)
                    ++ended;
            });
            audio.volume(0);
            audio.play(first, std::max(0., first.duration - 1.5));
            auto serial = audio.snapshot().trackSerial;
            audio.setNext(second, serial);
            bool transitioned = false;
            auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(40);
            while (std::chrono::steady_clock::now() < deadline && ended == 0) {
                auto state = audio.snapshot();
                if (!state.error.empty())
                    throw std::runtime_error(state.error);
                if (state.trackSerial != serial) {
                    expect(state.track.path == second.path || !state.playing, "Wrong preloaded source");
                    transitioned = true;
                    audio.setNext({}, state.trackSerial);
                }
                Sleep(10);
            }
            expect(ended == 1 && transitioned, "Gapless transition did not finish");
            expect(audio.snapshot().underruns == 0, "WASAPI buffer starved during track transition");
            std::cout << "Gapless prefetch/continuous render/metadata transition passed; underruns=0 (muted "
                         "output)\n";
            return 0;
        }
        if (argc > 2 && std::wstring_view(argv[1]) == L"--wasapi") {
            auto t = probe(argv[2]);
            std::atomic<int> ends{0};
            Audio audio([&](bool ended, uint64_t) {
                if (ended)
                    ++ends;
            });
            audio.volume(0);
            audio.play(t);
            auto wait = [&](auto predicate) {
                auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(12);
                while (std::chrono::steady_clock::now() < deadline) {
                    auto s = audio.snapshot();
                    if (!s.error.empty())
                        throw std::runtime_error(s.error);
                    if (predicate(s))
                        return;
                    Sleep(20);
                }
                throw std::runtime_error("WASAPI timed out");
            };
            wait([](auto &s) { return s.position > .2 && !s.loading; });
            audio.pause();
            Sleep(150);
            double paused = audio.snapshot().position;
            Sleep(350);
            expect(std::abs(audio.snapshot().position - paused) < .03, "Pause clock continued");
            audio.seek(3);
            Sleep(200);
            expect(std::abs(audio.snapshot().position - 3) < .03, "Paused seek wrong");
            audio.toggle();
            wait([](auto &s) { return s.position > 3.2; });
            for (int i = 0; i < 8; ++i)
                audio.seek(i % 2 ? 5 : 1);
            wait([](auto &s) { return s.position > 5.15 && s.position < 6.5; });
            audio.stop();
            Sleep(200);
            expect(!audio.snapshot().playing && ends == 0, "Stopped session completed late");
            std::cout << "WASAPI playback/pause/seek/generation/stop passed (muted output)\n";
            return 0;
        }
        if (argc > 1 && std::wstring_view(argv[1]) == L"--echo") {
            Json a = Json::array();
            for (int i = 2; i < argc; ++i)
                a.push_back(utf8(argv[i]));
            std::cout << a.dump();
            return 0;
        }
        if (argc > 2 && std::wstring_view(argv[1]) == L"--delayed") {
            Sleep(3000);
            atomicWrite(argv[2], "escaped");
            return 0;
        }
        if (argc > 2 && std::wstring_view(argv[1]) == L"--spawn-child") {
            Process child(executableDir() / L"ToneKeepTests.exe", {L"--delayed", argv[2]});
            Sleep(15000);
            return 0;
        }
        if (argc > 6 && std::wstring_view(argv[1]) == L"--render") {
            Pitch p{std::stoi(argv[4]), std::wstring_view(argv[6]) == L"1", utf8(argv[5])};
            auto path = renderPitch(argv[2], argv[3], p, {}, [](double, std::string_view) {});
            std::cout << utf8(path.wstring());
            return 0;
        }
        if (argc > 2 && std::wstring_view(argv[1]) == L"--probe") {
            auto t = probe(argv[2]);
            std::cout << Json({{"title", t.title},
                               {"artist", t.artist},
                               {"album", t.album},
                               {"duration", t.duration},
                               {"rate", t.rate},
                               {"channels", t.channels},
                               {"codec", t.codec}})
                             .dump();
            return 0;
        }
        if (argc > 3 && std::wstring_view(argv[1]) == L"--download") {
            Store s(fs::path(argv[3]) / L"download-test.db");
            s.setSetting("destination", utf8((fs::path(argv[3]) / L"output").wstring()));
            auto id = s.enqueue("download", validateUrl(utf8(argv[2])), "自作HTTP音源");
            {
                Jobs worker(s, [] {});
                auto end = std::chrono::steady_clock::now() + std::chrono::seconds(60);
                bool complete = false;
                while (std::chrono::steady_clock::now() < end) {
                    for (auto &j : s.jobs())
                        if (j.id == id) {
                            if (j.state == "failed")
                                throw std::runtime_error(j.message);
                            if (j.state == "complete") {
                                std::cout << j.output;
                                complete = true;
                                break;
                            }
                        }
                    if (complete)
                        break;
                    Sleep(50);
                }
                expect(complete, "Download timeout");
            }
            expect(s.count() == 1, "Output not registered");
            return 0;
        }
        auto dir = fs::temp_directory_path() / wide("ToneKeep-tests-" + guid());
        fs::create_directories(dir);
        struct Cleanup {
            fs::path p;
            ~Cleanup() {
                std::error_code ec;
                fs::remove_all(p, ec);
            }
        } cleanup{dir};
        int passed = 0;
        auto test = [&](const char *name, auto f) {
            f();
            ++passed;
            std::cout << "PASS " << name << '\n';
        };
        test("Runtime SHA256 verification rejects a modified executable", [&] {
            auto tools = dir / L"checked-tools";
            fs::create_directories(tools);
            auto binary = tools / L"checksum-fixture.exe";
            atomicWrite(binary, "abc");
            atomicWrite(tools / L"SHA256SUMS.json", Json{{"checksum-fixture.exe", sha256(binary)}}.dump());
            wchar_t previous[32768]{};
            DWORD n = GetEnvironmentVariableW(L"TONEKEEP_TOOLS", previous, 32768);
            SetEnvironmentVariableW(L"TONEKEEP_TOOLS", tools.c_str());
            struct Restore {
                std::wstring value;
                ~Restore() {
                    SetEnvironmentVariableW(L"TONEKEEP_TOOLS", value.empty() ? nullptr : value.c_str());
                }
            } restore{n && n < 32768 ? previous : L""};
            expect(tool(L"checksum-fixture.exe") == binary, "Verified executable rejected");
            atomicWrite(binary, "bad");
            fs::last_write_time(binary, fs::last_write_time(binary) + std::chrono::seconds(1));
            rejects([&] { tool(L"checksum-fixture.exe"); });
        });
        test("Schema v1 migrates without losing tracks", [&] {
            auto db = dir / L"version1.db";
            {
                Store s(db);
                Track t;
                t.path = utf8((dir / L"migration.wav").wstring());
                t.title = "移行前の曲";
                s.upsert(t);
                s.exec("ALTER TABLE jobs DROP COLUMN publication_sha256; PRAGMA user_version=1;");
            }
            {
                Store s(db);
                expect(s.count() == 1 && s.tracks()[0].title == "移行前の曲", "Migration erased tracks");
                s.enqueue("pitch", "source", "migrated");
                expect(s.claim().has_value(), "Migrated queue failed");
            }
        });
        test("Transfer lanes cannot claim two heavy pitch jobs", [&] {
            Store s(dir / L"lanes.db");
            auto pitch = s.enqueue("pitch", "source-a", "pitch");
            auto download = s.enqueue("download", "https://example.com/owned.wav", "download");
            auto a = s.claim(1), b = s.claim(2);
            expect(a && a->id == download && b && b->id == pitch, "Worker lane selection failed");
            expect(!s.claim(1) && !s.claim(2), "Job claimed twice");
        });
        test("Unicode and Windows filename safety", [&] {
            expect(wide(utf8(L"日本語 音楽 U0001f3b5")) == L"日本語 音楽 U0001f3b5", "Unicode roundtrip");
            rejects([] { wide("\xff"); });
            expect(safeName("NUL") == "ToneKeep NUL", "DOS device name");
            expect(safeName("../CON:?.wav").find('/') == std::string::npos, "Traversal name");
            expect(pathKey(dir / L"A.wav") == pathKey(dir / L"a.wav"), "Case identity");
        });
        test("Atomic writes and SHA256", [&] {
            auto p = dir / L"保存.txt";
            atomicWrite(p, "abc");
            expect(sha256(p) == "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", "SHA256");
            atomicWrite(p, "日本語");
            expect(readFile(p) == "日本語", "Atomic overwrite");
            rejects([&] { readFile(p, 1); });
        });
        test("Library identity, edits, favorites and reopen", [&] {
            auto db = dir / L"library.db";
            int64_t id;
            {
                Store s(db);
                Track a;
                a.path = utf8((dir / L"同名.wav").wstring());
                a.title = "同名";
                a.artist = "自作";
                id = s.upsert(a);
                auto b = a;
                b.path = utf8((dir / L"別" / L"同名.wav").wstring());
                s.upsert(b);
                expect(s.count() == 2, "Same names conflated");
                a.id = id;
                a.title = "編集した曲名";
                s.edit(a);
                s.upsert(a);
                s.favorite(id, true);
                s.played(id);
                expect(s.tracks(LibraryView::Favorites).size() == 1, "Favorites");
                expect(s.tracks(LibraryView::RecentPlayed)[0].plays == 1, "Play count");
                expect(s.tracks(LibraryView::Songs, "編集した").size() == 1, "Japanese search");
                expect(s.tracks(LibraryView::Songs, "%' OR 1=1 --").empty(), "SQL injection");
                s.setSetting("theme", "dark");
            }
            {
                Store s(db);
                expect(s.count() == 2 && s.track(id)->title == "編集した曲名", "Reopen lost data");
                expect(s.setting("theme") == "dark", "Setting lost");
            }
        });
        test("Playlist M3U8 and registration does not delete files", [&] {
            Store s(dir / L"playlist.db");
            Track t;
            t.path = utf8((dir / L"原本.wav").wstring());
            t.title = "曲";
            atomicWrite(wide(t.path), "original");
            auto id = s.upsert(t);
            auto p = s.createPlaylist("作品集");
            s.addToPlaylist(p, id);
            s.addToPlaylist(p, id);
            expect(s.tracks(LibraryView::Playlist, {}, 0, p).size() == 1, "Playlist duplicate");
            auto file = dir / L"曲集.m3u8";
            s.exportM3u(file, p);
            auto other = s.createPlaylist("読み込み");
            s.importM3u(file, other);
            expect(s.tracks(LibraryView::Playlist, {}, 0, other).size() == 1, "M3U8 import");
            s.remove(id);
            expect(s.tracks(LibraryView::Playlist, {}, 0, p).empty(), "Orphan playlist reference");
            expect(readFile(wide(t.path)) == "original", "Original deleted");
        });
        test("Cancel, retry and stale callback publication", [&] {
            Store s(dir / L"cancel.db");
            auto id = s.enqueue("pitch", "input", "test", {{"key", 2}});
            expect(s.enqueue("pitch", "input", "test", {{"key", 2}}) == id, "Duplicate job");
            auto j = *s.claim();
            auto staged = dir / L"stage.wav", output = dir / L"final.wav";
            atomicWrite(staged, "test");
            s.cancel(id);
            s.progress(j, .8, "late");
            expect(!s.finish(j, "complete", "late"), "Stale finish");
            expect(!s.publish(j, staged, output) && !fs::exists(output), "Cancelled publish");
            s.retry(id);
            auto retry = *s.claim();
            expect(retry.token != j.token, "Reused lease");
            expect(!s.finish(j, "failed", "stale"), "Old retry callback");
            expect(s.publish(retry, staged, output), "Retry publish");
            s.cancel(id);
            expect(s.jobs()[0].state == "complete", "Completed file cancelled");
            expect(readFile(output) == "test" && !fs::exists(staged), "Not renamed");
        });
        test("Publish never overwrites original", [&] {
            Store s(dir / L"overwrite.db");
            s.enqueue("pitch", "a", "test");
            auto j = *s.claim();
            auto a = dir / L"existing.wav", b = dir / L"different.wav";
            atomicWrite(a, "original");
            atomicWrite(b, "new");
            rejects([&] { s.publish(j, b, a); });
            expect(readFile(a) == "original", "Original overwritten");
        });
        test("Interrupted recovery preserves queued work", [&] {
            auto db = dir / L"recovery.db";
            {
                Store s(db);
                s.enqueue("pitch", "a", "running");
                s.claim();
                s.enqueue("download", "b", "waiting");
            }
            {
                Store s(db);
                s.recover();
                bool failed = false, queued = false;
                for (auto &j : s.jobs()) {
                    failed |= j.state == "failed";
                    queued |= j.state == "queued";
                }
                expect(failed && queued, "Recovery states");
            }
        });
        test("1000 persistent jobs, order and cancellation", [&] {
            Store s(dir / L"queue.db");
            s.exec("BEGIN");
            for (int i = 0; i < 1000; ++i)
                s.enqueue("pitch", "input" + std::to_string(i), "batch");
            s.exec("COMMIT");
            auto all = s.jobs();
            expect(all.size() == 1000, "Queue count");
            s.moveJob(all[1].id, -1);
            expect(s.claim()->id == all[1].id, "Queue order");
            s.cancelAll();
            for (auto &j : s.jobs())
                expect(j.state == "cancelled", "Missed cancellation");
        });
        test("10000 tracks and library search performance", [&] {
            Store s(dir / L"large.db");
            auto start = std::chrono::steady_clock::now();
            s.exec("BEGIN");
            for (int i = 0; i < 10000; ++i) {
                Track t;
                t.path = utf8((dir / (std::to_wstring(i) + L".flac")).wstring());
                t.title = "曲 " + std::to_string(i);
                t.artist = "作家 " + std::to_string(i % 100);
                t.album = "作品 " + std::to_string(i % 500);
                s.upsert(t);
            }
            s.exec("COMMIT");
            auto inserted = std::chrono::steady_clock::now();
            expect(s.tracks().size() == 10000, "Library count");
            auto loaded = std::chrono::steady_clock::now();
            expect(s.tracks(LibraryView::Songs, "9999").size() == 1, "Search result");
            auto done = std::chrono::steady_clock::now();
            auto ms = [](auto d) { return std::chrono::duration_cast<std::chrono::milliseconds>(d).count(); };
            std::cout << "METRIC insert_ms=" << ms(inserted - start) << " load_ms=" << ms(loaded - inserted)
                      << " search_ms=" << ms(done - loaded) << '\n';
        });
        test("LRC offset, ordering and repeated timestamps", [&] {
            auto l = parseLrc("[offset:-100]\n[00:02.500]二行目\n[00:00.10][00:04.100]<00:00.10>はじまり\n["
                              "00:99.00]invalid");
            expect(l.size() == 3, "LRC count");
            expect(std::abs(l[0].seconds) < .001 && std::abs(l[1].seconds - 2.4) < .001 &&
                       std::abs(l[2].seconds - 4) < .001,
                   "LRC time");
            expect(l[0].text == "はじまり", "Enhanced markup");
        });
        test("Pitch ratio, formants and headroom match Android", [&] {
            Pitch p{12, true, "flac"};
            expect(pitchFilter(p).find(L"tempo=1:pitch=2.000000000000") != std::wstring::npos, "Pitch ratio");
            expect(pitchFilter(p).find(L"formant=preserved") != std::wstring::npos, "Formants");
            p.semitones = -12;
            expect(pitchFilter(p).find(L"pitch=0.500000000000") != std::wstring::npos, "Negative ratio");
            p.semitones = 13;
            rejects([&] { pitchFilter(p); });
            expect(std::abs(gainForPeak("Peak level dB: 6.0") - std::pow(10., -6.1 / 20)) < 1e-10,
                   "Peak gain");
            expect(gainForPeak("Peak level dB: -6") == 1, "Unneeded attenuation");
        });
        test("URL input validation", [&] {
            for (auto u : {"file:///C:/a", "javascript:alert(1)", "https://name:secret@example.com/",
                           "https://spotify.com/track/a", "https://music.apple.com/a", "--exec calc"})
                rejects([&] { validateUrl(u); });
            expect(validateUrl("https://soundcloud.com/a/b").starts_with("https://"), "Valid URL");
        });
        test("CreateProcess Unicode quoting without a shell", [&] {
            std::vector<std::wstring> values = {
                L"",     L"日本語 音源",   L"a\"b", L"C:\\spaces here\\", L"& echo unsafe > injected.txt",
                L"`$()", L"slash\\\"end\\"};
            auto args = values;
            args.insert(args.begin(), L"--echo");
            auto r = runProcess(executableDir() / L"ToneKeepTests.exe", args);
            expect(!r.code, "Echo code");
            auto j = Json::parse(r.output);
            expect(j.size() == values.size(), "Argument count");
            for (size_t i = 0; i < values.size(); ++i)
                expect(j[i] == utf8(values[i]), "Argument changed");
        });
        test("Job Object kills child processes after timeout", [&] {
            auto marker = dir / L"must-not-exist.txt";
            rejects([&] {
                runProcess(executableDir() / L"ToneKeepTests.exe", {L"--spawn-child", marker.wstring()}, {},
                           std::chrono::seconds(1));
            });
            Sleep(3200);
            expect(!fs::exists(marker), "Descendant escaped");
        });
        std::cout << passed << " checks passed\n";
        return 0;
    } catch (const std::exception &e) {
        std::cerr << "FAIL " << e.what() << '\n';
        return 1;
    }
}
