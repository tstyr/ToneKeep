# ToneKeep Windows

ToneKeep Windows 0.3.0は、ローカル音源の再生、ライブラリ管理、ダウンロード、キー変更を備えたWindows x64向け音楽プレーヤーです。ダウンロードしたZIPを展開し、同じフォルダーにあるファイル一式を保ったまま `ToneKeep.exe` を開いてください。

音源をウィンドウへドロップするか、「曲を追加」「フォルダーを追加」からライブラリを作成できます。再生バーの右端から「再生中」「歌詞」「再生キュー」を開けます。曲と同名のUTF-8 LRCは取り込み時に読み込まれます。既存曲は曲のメニューまたは再生バーの歌詞ボタンからLRCを追加できます。再生キューはドラッグして並べ替えられます。曲の情報とジャケットの編集はライブラリに保存されます。

キー変更スタジオでは、波形上で試聴を始める位置を選べます。試聴を作成すると原音と加工音を切り替えられます。書き出しは処理一覧で確認できます。原本は維持され、出力は別ファイルとして登録されます。

通常のデータ保存先は `%LOCALAPPDATA%\ToneKeep` です。旧Windows版と同じライブラリを使用する場合は旧版を閉じてから起動してください。ポータブル版は `portable.mode` のあるフォルダーの `data` を使用します。旧ポータブル版から移行する場合は両方のアプリを閉じ、旧版のデータをバックアップし、新版の横へコピーしてください。

## ビルド

Windows x64のVisual Studio C++ Build Tools、Windows SDK、CMake、.NET SDK、Pythonが必要です。通常の利用にPythonの別途導入は不要です。

```powershell
python windows/scripts/dependencies.py
./windows/scripts/build-winui.ps1
python windows/scripts/verify_audio.py
python windows/scripts/verify_bridge.py
```

成果物は `windows/out/winui-x64` に作成されます。UIはWinUI 3、Windows App SDKと.NETによる自己完結配置です。C++エンジンは `ToneKeepEngine.dll` にまとまり、既存のSQLite、WASAPI、Rubber Bandの処理を利用します。[Windows App SDKの配置方式](https://learn.microsoft.com/en-us/windows/apps/package-and-deploy/unpackage-winui-app)

アプリ本体はGPL-3.0-or-laterです。[依存物とソースの情報](THIRD_PARTY_NOTICES.md)
