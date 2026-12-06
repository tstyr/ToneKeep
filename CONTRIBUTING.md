# 開発ガイド

不具合を報告するときはOS・アプリのバージョン、再現手順、期待した結果を添えてください。ログは必要な部分だけを抜き出し、ローカルパス、認証情報、個人の音源や歌詞を除いてください。脆弱性の報告先は [SECURITY.md](SECURITY.md) にあります。

変更は既存の画面や保存データとの互換性を意識し、対象のプラットフォームをPRの説明に記載してください。音声テストには自作音源を使用し、第三者の楽曲・画像・歌詞をテストデータに含めないでください。

## Android

[README](README.md) の手順に加え、SDK Managerから Platform 35、Build-Tools 35.0.0、NDK 28.2.13676358、CMake 3.22.1 を導入します。既存のチェックアウトでは先に git submodule update --init --recursive を実行してください。公開テスト鍵の用途とアプリIDは [署名の説明](.ci/README.md) を参照してください。

FFmpegとffprobeのある環境では、python scripts/smoke_ytdlp.py と python scripts/smoke_pitch.py で、ローカルHTTPからの取得とキー変更を検証できます。GitHub ActionsではAndroid 15エミュレーターで同梱エンジンとMediaStoreも確認します。

## Windows

[Windowsビルドガイド](windows/README.ja.md) に従って依存物を取得し、ネイティブテストとWinUIビルドを行ってください。配布物はInno Setup 6とZIPで生成します。

公開手順は [リリースガイド](docs/releases.md) にあります。

### Android Studio DSP の検証

`git submodule update --init --recursive` で whisper.cpp と Rubber Band 4.0.0 を取得します。NDK 28.2.13676358 と CMake 3.22.1 を使用する通常の Android ビルドに Studio JNI が含まれます。

Linux のホスト検証には C++17 コンパイラーと Python 3 が必要です。合成 PCM を使用し、R3 の小数ピッチ、フォルマント、テンポ、可変ピッチ補正、無音・短尺、1分のステレオ音源を検証します。

```sh
python3 scripts/smoke_studio.py
python3 scripts/check_studio_apk.py app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:connectedDebugAndroidTest
```

Android の `NativeStudioTest` は、パッケージ内の FFmpeg と JNI、書き出しキューおよび Studio UI を対象にします。画面キャプチャはエミュレーターの `Download/ToneKeep-verification` に出力されます。
