# Lumina Search

Android 用の検索エンジンアプリです。キーワードを入力すると、選んだ検索エンジンの検索結果を表示します。

## 主な機能

- **9 種類の検索エンジンに対応**
  Lumina（独自の検索エンジン）/ Google / Bing / DuckDuckGo / Yahoo! JAPAN / Brave /
  Wikipedia / YouTube / GitHub
- **独自の検索エンジン「Lumina」** — クローラーが作ったインデックスを端末にダウンロードし、
  端末内で検索します（詳細は「独自の検索エンジン」を参照）
- **タブ機能** — 複数のページをタブで切り替えられます。タブごとに履歴とスクロール位置を保存し、
  タブを切り替えるたびにページを読み込み直しません
- **検索エンジンの切り替え** — 選択したエンジンは次回以降も既定として使われます
- **入力候補（サジェスト）** — キーワードの入力中に候補を表示
- **検索履歴** — ホーム画面から再検索・個別削除・全消去（最大 20 件）
- **広告ブロック** — 広告・トラッカーの通信を遮断し、ページ内の広告要素を非表示にします
  - ツールバーのメニューから ON / OFF を切り替えられます（既定は ON）
  - 「このサイトで広告を許可」でサイトごとに除外できます
  - 「カスタムブロックルール」でブロックするドメインや URL パス、EasyList 形式のルールを追加できます
  - ブロックした件数はツールバーのサブタイトルに表示されます
  - 内蔵ルール（約 430 件）に加えて、EasyList / EasyPrivacy / AdGuard Japanese filter を
    取得して約 11 万件のルールで判定します（「フィルタリストを更新」で手動更新、
    1 日 1 回 Wi-Fi 接続時に自動で更新します）
- **URL の直接入力** — URL らしい文字列はそのままページを開きます
- **ページ操作** — 戻る / 進む、再読み込み、ブラウザで開く、共有
- **ライト / ダークテーマ対応**

## インストール

[Releases](https://github.com/Python121212/Lumina/releases/latest) から最新の
`lumina-search-vX.Y.Z.apk` をダウンロードし、Android 端末でインストールしてください。

- 対応 OS: Android 7.0 (API 24) 以降
- 署名: v1.2.0 以降はリリース用の鍵で署名しています。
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

`main` ブランチへ push するか、`main` で Actions の「Build APK」を手動実行すると、GitHub Actions
（[`.github/workflows/build-apk.yml`](.github/workflows/build-apk.yml)）がリリース APK をビルドし、
GitHub Releases に `lumina-search-v{versionName}.apk` として公開します。

- バージョンは `app/build.gradle.kts` の `versionName` で決まります
- リリース APK は R8 で難読化・最適化され、不要なリソースも削除されます
- `main` への push と `main` での手動実行ではリリース鍵で署名します。プルリクエストのビルドはデバッグ鍵で署名し、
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

## 独自の検索エンジン

「Lumina」は、このリポジトリの GitHub Actions がクロールして作ったインデックスを
端末内で検索する独自の検索エンジンです。サーバーは必要ありません。

1. `.github/workflows/search-index.yml`（毎日 04:17 JST、手動実行も可）が
   `search-engine/crawler.py` を実行します。
2. クローラーは Wikipedia（閲覧数の多い記事）と `search-engine/seeds.txt` のサイトを取得します。
   robots.txt とホストごとの取得間隔を守ります。
3. タイトル・説明・本文をトークン（単語と CJK バイグラム）に分割し、BM25 で検索できる
   バイナリインデックスを作ります。
4. インデックスを Releases の `search-index` タグへ公開します。
5. アプリは「フィルタリストを更新」と同様にインデックスを取得し、端末内で検索します。
   検索は数ミリ秒で終わり、オフラインでも使えます。

取得するページは 1 日 1 回（Wi-Fi 接続時は初回も）更新されます。検索結果は一覧に表示され、
タップするとページを開きます。

## 広告ブロックのフィルタリスト

フィルタリストは実行時に取得し、端末内（`files/filters/`）に保存します。リストそのものは
アプリに同梱していません。取得するリストとライセンスは次のとおりです。

| リスト | URL | ライセンス |
| --- | --- | --- |
| EasyList | `https://easylist.to/easylist/easylist.txt` | GPL-3.0 以降 または CC BY-SA 3.0 以降（EasyList authors） |
| EasyPrivacy | `https://easylist.to/easylist/easyprivacy.txt` | GPL-3.0 以降 または CC BY-SA 3.0 以降（EasyList authors） |
| AdGuard Japanese filter | `https://filters.adtidy.org/extension/ublock/filters/7.txt` | GPL-3.0（AdGuard） |

対応している書式は、`||domain^`、`||domain/path`、汎用パターン（`*` `^` `|`）、`@@`、
`$third-party` / `$~third-party` / `$domain=` / 種別指定、`##selector`、`domain##selector`、
`domain#@#selector` です。正規表現、scriptlet、拡張セレクタ、ポップアップなどの
ページ単位のルールは読み飛ばします。

## プロジェクト構成

```
.
├── app/                                # アプリ本体
│   ├── src/main/java/com/lumina/search/
│   │   ├── MainActivity.kt             # 画面・WebView・検索処理
│   │   ├── SearchEngine.kt             # 検索エンジンの定義
│   │   ├── SearchPrefs.kt              # 既定エンジン・検索履歴・広告ブロック設定の保存
│   │   ├── AdBlocker.kt                # リクエストのブロック判定
│   │   ├── FilterListUpdater.kt        # フィルタリストの取得とキャッシュ
│   │   ├── CosmeticInjector.kt         # 要素非表示ルールの注入
│   │   ├── IndexUpdater.kt             # 検索インデックスの取得と保存
│   │   ├── SearchResultsAdapter.kt     # 端末内検索の結果一覧
│   │   ├── index/                      # 端末内検索
│   │   │   ├── Tokenizer.kt            # 単語と CJK バイグラムへの分割
│   │   │   └── SearchIndex.kt          # メモリマップしたインデックスの BM25 検索
│   │   └── filter/                     # EasyList 互換のフィルタエンジン
│   │       ├── BuiltinRules.kt         # 内蔵ルール
│   │       ├── FilterCatalog.kt        # 取得するフィルタリストの定義
│   │       ├── FilterParser.kt         # ルールの解析
│   │       ├── UrlPattern.kt           # URL パターンの照合
│   │       ├── AhoCorasick.kt          # 汎用ルール用の複数パターン検索
│   │       └── FilterEngine.kt         # コンパイル済みのルールによる判定
│   └── src/main/res/                   # レイアウト・色・文字列・アイコン
├── search-engine/                      # 独自の検索エンジン
│   ├── crawler.py                      # クローラーとインデックス生成（標準ライブラリのみ）
│   ├── seeds.txt                       # 取得するサイト
│   └── test_crawler.py                 # クローラーの単体テスト
├── tools/generate_icons.py             # レガシーアイコン (PNG) の生成スクリプト
├── .github/workflows/build-apk.yml     # APK ビルドと Releases への公開
└── .github/workflows/search-index.yml  # クロールとインデックスの公開
```
