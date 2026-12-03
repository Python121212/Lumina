# Lumina Search

Android 用の検索エンジンアプリです。キーワードを入力すると、選んだ検索エンジンの検索結果を表示します。

## 主な機能

- **8 種類の検索エンジンに対応**
  Google / Bing / DuckDuckGo / Yahoo! JAPAN / Brave / Wikipedia / YouTube / GitHub
- **検索エンジンの切り替え** — 選択したエンジンは次回以降も既定として使われます
- **入力候補（サジェスト）** — キーワードの入力中に候補を表示
- **検索履歴** — ホーム画面から再検索・個別削除・全消去（最大 20 件）
- **広告ブロック** — 広告・トラッカーの通信を遮断し、ページ内の広告要素を非表示にします
  - ツールバーのメニューから ON / OFF を切り替えられます（既定は ON）
  - 「このサイトで広告を許可」でサイトごとに除外できます
  - 「カスタムブロックルール」でブロックするドメインや URL パスを追加できます
  - ブロックした件数はツールバーのサブタイトルに表示されます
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
- リリース鍵のシークレットが未設定の場合は、デバッグ鍵でビルドし、Releases への公開もスキップします

## 署名鍵について

公開配布用の APK は、GitHub Actions のシークレットに保存したリリース鍵で署名します。
鍵はリポジトリにはコミットせず、シークレットとしてのみ扱います。

| シークレット名 | 内容 |
| --- | --- |
| `LUMINA_KEYSTORE_BASE64` | 鍵ファイル（PKCS#12）を Base64 にしたもの |
| `LUMINA_KEYSTORE_PASSWORD` | 鍵ストアのパスワード |
| `LUMINA_KEY_ALIAS` | 鍵のエイリアス（`lumina`） |
| `LUMINA_KEY_PASSWORD` | 鍵のパスワード |

- 鍵は **Settings → Secrets and variables → Actions** で設定します。
  シークレットが未設定の間は、デバッグ鍵でビルドし、Releases への公開はスキップされます
  （デバッグ鍵で署名した APK を誤って公開しないためです）。
- 鍵ファイル（`.p12` / `.jks`）とパスワードは、安全な場所にバックアップしてください。
  鍵を失うと、インストール済みのアプリを同じ署名で更新できなくなります。
- 署名鍵を変えると、インストール済みのアプリは上書き更新できなくなります
  （新しい `applicationId` にするか、ユーザーに一度アンインストールしてもらう必要があります）。

### 鍵の作り方

```bash
keytool -genkeypair -v -storetype PKCS12 -keystore lumina-release.p12 \
  -alias lumina -keyalg RSA -keysize 2048 -sigalg SHA256withRSA -validity 10000 \
  -dname "CN=Lumina Search, O=Lumina, C=JP"
base64 -w 0 lumina-release.p12   # → LUMINA_KEYSTORE_BASE64 に設定
```

## プロジェクト構成

```
.
├── app/                                # アプリ本体
│   ├── src/main/java/com/lumina/search/
│   │   ├── MainActivity.kt             # 画面・WebView・検索処理
│   │   ├── SearchEngine.kt             # 検索エンジンの定義
│   │   ├── SearchPrefs.kt              # 既定エンジン・検索履歴・広告ブロック設定の保存
│   │   ├── AdBlocker.kt                # リクエストのブロック判定
│   │   └── AdBlockRules.kt             # 既定のブロックルールと広告要素を隠す CSS
│   └── src/main/res/                   # レイアウト・色・文字列・アイコン
├── tools/generate_icons.py             # レガシーアイコン (PNG) の生成スクリプト
└── .github/workflows/build-apk.yml     # APK ビルドと Releases への公開
```
