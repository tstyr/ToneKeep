# ToneKeep

ToneKeepは、手元の音源を聴き、保存・整理し、テンポを保ったままキーを変えられる音楽アプリです。AndroidとWindowsで使えます。

## ダウンロード

[GitHub Releases](https://github.com/tstyr/ToneKeep/releases) から、使う端末に合ったプレビューを選んでください。

| 端末 | ファイル | 対応環境 |
| --- | --- | --- |
| Android | ToneKeep-preview.apk | Android 10以降、arm64-v8a / armeabi-v7a / x86_64 |
| Windows | setup.exe または portable.zip | Windows x64。ポータブル版は全体を展開して ToneKeep.exe を起動 |

Androidの **Studio** では、波形を見ながら小数半音・フォルマント・テンポを調整し、EQ や各種エフェクトを組み合わせられます。Vocal Lab は単音ボーカルのピッチ分析と補正に対応し、加工は端末内で実行します。

Androidでは曲名やURLから音源を探し、端末に保存できます。ライブラリには曲名・アーティスト・ジャケットを表示し、再生は通知パネルからも操作できます。歌詞は検索・貼り付け・手動同期に対応し、端末内AIによる認識や時刻推定も試せます。詳しくは [Androidの使い方](docs/android.ja.md) を参照してください。

Windowsでは、手元の曲やフォルダーをドラッグしてライブラリを作れます。アルバム再生、キュー、ローカルLRC、実波形を使ったキー変更を備えています。[Windowsの使い方とビルド方法](windows/README.ja.md)

保存・利用する権利のある音源に使ってください。対応サイトや音声形式は取得元によって異なります。

## ソースからビルド

各ビルドの要件や検証方法は [開発ガイド](CONTRIBUTING.md) にまとめています。

AndroidのビルドにはJDK 17、Android SDK 35、NDK 28.2.13676358、CMake 3.22.1と、Whisper / Rubber Band のサブモジュールが必要です。

```sh
git clone --recurse-submodules https://github.com/tstyr/ToneKeep.git
cd ToneKeep
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
```

WindowsのPowerShellでは ./gradlew.bat を使います。リリースの命名と公開手順は [リリースガイド](docs/releases.md) にあります。

## データとライセンス

履歴、曲情報、歌詞は端末内に保存します。音源検索・保存・サムネイル表示・オンライン歌詞取得を使うと、必要な検索語、ID、URL等が対応する取得先に送られます。端末内AIは、モデル取得後に音声を端末内で解析します。

ToneKeepのソースは [GPL-3.0-or-later](LICENSE) です。[Androidの依存物とソース](THIRD_PARTY_NOTICES.md) · [Windowsの依存物とソース](windows/THIRD_PARTY_NOTICES.md)
