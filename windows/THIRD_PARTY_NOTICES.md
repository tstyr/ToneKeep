# ToneKeep Windows third-party components

ToneKeep source is licensed under GPL-3.0-or-later. The Windows package includes components with separate licenses. Runtime ZIPs and executables are pinned in `dependencies.lock.json`; the checked extraction script is `scripts/dependencies.py`. Build resources reference the checked-out source.

| Component | License and source |
| --- | --- |
| Windows App SDK / WinUI 3 | Microsoft NuGet package [1.8.260921001](https://www.nuget.org/packages/Microsoft.WindowsAppSDK/1.8.260921001). See [Windows App SDK source and notices](https://github.com/microsoft/WindowsAppSDK) and the individual package license files. |
| .NET | MIT and component notices. [Microsoft .NET runtime source](https://github.com/dotnet/runtime). |
| SQLite 3.54.1 | Public domain. [SQLite download and source](https://sqlite.org/download.html). |
| nlohmann/json 3.12.0 | MIT. [Tagged source](https://github.com/nlohmann/json/tree/v3.12.0) and `licenses/json-MIT.txt`. |
| FFmpeg 0c92fd587b | GPL build. [Source commit](https://github.com/FFmpeg/FFmpeg/tree/0c92fd587b), [build recipes, linked sources and compilation scripts](https://github.com/yt-dlp/FFmpeg-Builds/tree/2b1ff36a6947f76cfbd987bc2b4da4fd9c18e96a), and `licenses/ffmpeg/LICENSE.txt`. The recipe inventory is recorded in `dependency-sources.json`. |
| Rubber Band | GPL, invoked through FFmpeg. [Exact library source](https://github.com/breakfastquay/rubberband/tree/e4296ac80b1170018a110bc326fd0d45a0eb27d6). |
| yt-dlp 2026.11.23 | [Tagged source and component licensing](https://github.com/yt-dlp/yt-dlp/tree/2026.11.23#license). The executable carries Python and third-party code under their respective licenses. See `licenses/yt-dlp-third-party.txt`. |
| Deno 2.9.8 | MIT and component notices. [Tagged source](https://github.com/denoland/deno/tree/v2.9.8) and `licenses/deno-MIT.md`. |

Local files, lyrics, playback, and processing history are stored locally. Search terms, URL requests and result thumbnail requests are sent to the corresponding online providers when online search or download is used. The optional engine updater requests a GitHub release and verifies its SHA-256 before enabling it.
