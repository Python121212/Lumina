# Lumina Search

Android 用の検索エンジンアプリです。キーワードを入力すると、選んだ検索エンジンの検索結果を表示します。

## 主な機能

- **8 種類の検索エンジンに対応**
  Google / Bing / DuckDuckGo / Yahoo! JAPAN / Brave / Wikipedia / YouTube / GitHub
- **検索エンジンの切り替え** — 選択したエンジンは次回以降も既定として使われます
- **入力候補（サジェスト）** — キーワードの入力中に候補を表示
- **検索履歴** — ホーム画面から再検索・個別削除・全消去（最大 20 件）
- **URL の直接入力** — URL らしい文字列はそのままページを開きます
- **ページ操作** — 戻る / 進む、再読み込み、ブラウザで開く、共有
- **ライト / ダークテーマ対応**

## インストール

[Releases](https://github.com/Python121212/Lumina/releases/latest) から最新の
`lumina-search-vX.Y.Z.apk` をダウンロードし、Android 端末でインストールしてください。

- 対応 OS: Android 7.0 (API 24) 以降
- 署名: 現在はデバッグ鍵で署名しています。別の鍵で署名した APK へ上書きインストールする場合は、
  先にアプリをアンインストールする必要があります。

## ビルド方法

Android Studio でこのリポジトリを開き、`app` を実行するか、コマンドラインで以下を実行します。

```bash
./gradlew :app:assembleDebug    # デバッグ APK
./gradlew :app:assembleRelease  # リリース APK
```

生成物は `app/build/outputs/apk/` に出力されます。

必要な環境:

- JDK 17
- Android SDK (compileSdk 35 / build-tools 35.0.0)

## 自動ビルドと Releases への公開

`main` ブランチへ push すると、GitHub Actions
([`.github/workflows/build-apk.yml`](.github/workflows/build-apk.yml)) がリリース APK をビルドし、
GitHub Releases に `lumina-search-v{versionName}.apk` として公開します。

バージョンは `app/build.gradle.kts` の `versionName` で決まります。プルリクエストでは
ビルドと署名検証のみを行い、Releases への公開は `main` への push 時だけです。

## 自分の署名鍵を使う

`app/build.gradle.kts` の `release` ビルドではデバッグ鍵を使っています。公開配布用の鍵を使う場合は、
鍵を作成し (鍵ファイルはコミットしないでください)、`signingConfigs` を追加して差し替えてください。

```bash
keytool -genkey -v -keystore release.jks -keyalg RSA -keysize 2048 \
  -validity 10000 -alias lumina
```

## プロジェクト構成

```
.
├── app/                                # アプリ本体
│   ├── src/main/java/com/lumina/search/
│   │   ├── MainActivity.kt             # 画面・WebView・検索処理
│   │   ├── SearchEngine.kt             # 検索エンジンの定義
│   │   └── SearchPrefs.kt              # 既定エンジンと検索履歴の保存
│   └── src/main/res/                   # レイアウト・色・文字列・アイコン
├── tools/generate_icons.py             # レガシーアイコン (PNG) の生成スクリプト
└── .github/workflows/build-apk.yml     # APK ビルドと Releases への公開
```
