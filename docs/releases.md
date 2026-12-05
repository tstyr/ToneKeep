# リリース

AndroidとWindowsは独立してバージョンを付けます。既存の preview-* と v1.5.0-preview.1 は過去のタグです。

| 対象 | タグの形式 | 配布内容 |
| --- | --- | --- |
| Android | android-v1.6.0-preview.1 | APK、SHA256SUMS.txt |
| Windows | windows-v0.3.0-preview.1 | x64インストーラー、ポータブルZIP、SHA256SUMS.txt |

1. Androidは app/build.gradle、Windowsは windows/WinUI/ToneKeep.csproj と windows/scripts/package.ps1 のバージョンを更新します。
2. 対象プラットフォームのチェックが通り、PRがmainに入ったことを確認します。
3. 配布したいコミットに git tag -a で注釈付きタグを1つ作成し、git push origin にタグ名を指定します。
4. タグから起動したActionsが成功すると、対応プラットフォームのプレリリースに成果物が添付されます。Androidではエミュレーター検証も必須です。
5. ReleasesのAssetsとSHA-256、ソースのタグを確認します。配布済みのタグは動かさず、修正版には新しい番号を使います。

ブランチへのpushやPRでも検証を行います。プレビューの公開はプラットフォーム別タグで行います。Androidで使用する公開検証鍵の説明は [.ci/README.md](../.ci/README.md) にあります。Windowsのプレビューは未署名です。

GitHubの自動生成ソースZIPにはサブモジュールの中身が入りません。対応ソースを取得するときはタグを指定してcloneし、サブモジュールを初期化してください。第三者依存物のソース、バージョン、取得手順は [Android](../THIRD_PARTY_NOTICES.md)・[Windows](../windows/THIRD_PARTY_NOTICES.md) の通知に記載しています。
