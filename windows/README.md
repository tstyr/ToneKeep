# ToneKeep Windows

ToneKeep is a local music player, downloader and pitch studio for Windows x64. Extract the entire ZIP and launch `ToneKeep.exe`. The self-contained app includes WinUI, .NET and the audio tools.

Drop music or folders into the library. Use the playback bar to open Now Playing, lyrics, the queue or the mini player. ToneKeep reads UTF-8 LRC sidecars on import. To add lyrics to an existing track, use its context menu. The pitch studio uses the real waveform and can switch between original audio and a cached processed preview.

The regular data folder is `%LOCALAPPDATA%\ToneKeep`. A portable build uses the `data` folder next to `portable.mode`. Close the previous version before opening the same library with WinUI. To reuse a portable profile, close both apps, back up the profile and copy it to the new application folder.

Build with Visual Studio C++ Build Tools, a Windows SDK, CMake, the .NET SDK and Python.

```powershell
python windows/scripts/dependencies.py
./windows/scripts/build-winui.ps1
python windows/scripts/verify_audio.py
python windows/scripts/verify_bridge.py
```

The result is in `windows/out/winui-x64`. See the [Japanese guide](README.ja.md) and [third-party notices](THIRD_PARTY_NOTICES.md). ToneKeep is GPL-3.0-or-later.
