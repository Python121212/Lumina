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
- 署名: v1.0.1 以降はリリース用の鍵で署名しています。
  v1.0.0 はデバッグ鍵で署名した試作版のため、インストール済みの場合は一度アンインストールしてください
  （署名が異なるため上書きインストールはできません）。

## ビルド方法

Android Studio でこのリポジトリを開き、`app` を実行するか、コマンドラインで以下を実行します。

```bash
./gradlew :app:assembleDebug    # デバッグ APK
./gradlew :app:assembleRelease  # リリース APK（難読化あり）
```

生成物は `app/build/outputs/apk/` に出力されます。

必要な環境:

- JDK 17
- Android SDK (compileSdk 35 / build-tools 35.0.0)

### ローカルでリリース署名を使う

リリース鍵（PKCS#12）を用意し、`local.properties` に以下を追記します。鍵ファイルはコミットしないでください。

```properties
lumina.keystore.path=/absolute/path/to/lumina-release.p12
lumina.keystore.password=...
lumina.key.alias=lumina
lumina.key.password=...
```

未設定の場合はデバッグ鍵で署名されます。

## 自動ビルドと Releases への公開

`main` ブランチへ push すると、GitHub Actions
（[`.github/workflows/build-apk.yml`](.github/workflows/build-apk.yml)）がリリース APK をビルドし、
GitHub Releases に `lumina-search-v{versionName}.apk` として公開します。

- バージョンは `app/build.gradle.kts` の `versionName` で決まります
- リリース APK は R8 で難読化・最適化され、不要なリソースも削除されます
- `main` への push ではリリース鍵で署名します。プルリクエストのビルドはデバッグ鍵で署名し、
  Releases には公開しません

## 署名鍵について

公開配布用の署名鍵は
[`.github/workflows/setup-signing.yml`](.github/workflows/setup-signing.yml) が GitHub のランナー上で生成し、
GitHub Actions のシークレットとして保存しています。

| シークレット名 | 内容 |
| --- | --- |
| `LUMINA_KEYSTORE_BASE64` | 鍵ファイル（PKCS#12）を Base64 にしたもの |
| `LUMINA_KEYSTORE_PASSWORD` | 鍵ストアのパスワード |
| `LUMINA_KEY_ALIAS` | 鍵のエイリアス（`lumina`） |
| `LUMINA_KEY_PASSWORD` | 鍵のパスワード |

- 鍵は GitHub の外に出ないため、**GitHub から取り出すことはできません**。
  このリポジトリの Actions 経由で APK を公開し続ける限り、鍵を別で保管する必要はありません。
- 鍵を自分の管理下に置きたい場合は、自分の鍵を作成して上記シークレットを置き換えてください。
  ただし署名鍵を変えると、インストール済みのアプリは上書き更新できなくなります
  （新しい `applicationId` にするか、ユーザーに一度アンインストールしてもらう必要があります）。
- 鍵を作り直すときは、既存のシークレットを削除してから Actions タブの
  「Set up release signing key」を手動実行してください。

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
└── .github/workflows/
    ├── build-apk.yml                   # APK ビルドと Releases への公開
    └── setup-signing.yml               # リリース署名鍵の生成とシークレットへの保存
```
