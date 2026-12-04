#!/usr/bin/env python3
"""クローラーの単体テスト（ネットワークを使いません）。"""

import os
import struct
import sys
import unittest
import urllib.parse

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import crawler  # noqa: E402


class TokenizerTest(unittest.TestCase):
    def test_words(self):
        self.assertEqual(crawler.tokenize("Hello, World! 2026"), ["hello", "world", "2026"])

    def test_bigrams(self):
        self.assertEqual(crawler.tokenize("東京都"), ["東京", "京都"])
        self.assertEqual(crawler.tokenize("東京と大阪"), ["東京", "京と", "と大", "大阪"])

    def test_single_cjk(self):
        self.assertEqual(crawler.tokenize("C言語"), ["c", "言語"])

    def test_nfkc(self):
        self.assertEqual(crawler.tokenize("ｶﾞﾝﾀﾞﾑ"), crawler.tokenize("ガンダム"))
        self.assertEqual(crawler.tokenize("ＡＢＣ　１２３"), ["abc", "123"])

    def test_hash(self):
        self.assertEqual(crawler.fnv1a64(b""), 0xCBF29CE484222325)
        self.assertEqual(crawler.fnv1a64(b"a"), 0xAF63DC4C8601EC8C)


class WikipediaTest(unittest.TestCase):
    class FakeFetcher:
        """`json()` が用意した応答を順に返すフェッチャー。"""

        def __init__(self, responses):
            self.responses = list(responses)
            self.urls = []

        def json(self, url, delay=0.3):
            self.urls.append(url)
            if not self.responses:
                return None
            return self.responses.pop(0)

    @staticmethod
    def top(articles):
        """Pageviews API の実際の応答形式。"""
        return {"items": [{"project": "ja.wikipedia", "access": "all-access", "year": "2026",
                           "month": "11", "day": "30", "articles": articles}]}

    def test_titles_from_articles(self):
        fetcher = self.FakeFetcher([
            self.top([
                {"article": "Main_Page", "views": 100, "rank": 1},
                {"article": "特別:検索", "views": 90, "rank": 2},
                {"article": "Special:Search", "views": 80, "rank": 3},
                {"article": "東京都", "views": 70, "rank": 4},
                {"article": "Kotlin_(programming_language)", "views": 60, "rank": 5},
                {"article": "Star_Wars:_Episode_IV", "views": 50, "rank": 6},
                {"article": "-", "views": 40, "rank": 7},
                {"article": "Wikipedia:Main_Page", "views": 30, "rank": 8},
            ]),
            self.top([
                {"article": "東京都", "views": 100, "rank": 1},
                {"article": "機械学習", "views": 90, "rank": 2},
            ]),
        ])
        titles = crawler.wikipedia_titles(fetcher, "ja", days=1, limit=10)
        self.assertEqual(titles, ["東京都", "Kotlin (programming language)", "Star Wars: Episode IV", "機械学習"])
        # 2 日目以降は agent=user を優先して 1 日 1 リクエストで終わります。
        self.assertEqual(len(fetcher.urls), 2)
        self.assertTrue(fetcher.urls[0].startswith(
            "https://wikimedia.org/api/rest_v1/metrics/pageviews/top/ja.wikipedia/all-access/user/"))

    def test_titles_limit(self):
        fetcher = self.FakeFetcher([
            self.top([{"article": f"記事{i}", "views": 100 - i, "rank": i + 1} for i in range(20)]),
        ])
        self.assertEqual(crawler.wikipedia_titles(fetcher, "ja", days=1, limit=3), ["記事0", "記事1", "記事2"])
        self.assertEqual(len(fetcher.urls), 1)

    def test_titles_skips_missing_days(self):
        fetcher = self.FakeFetcher([None, None, self.top([{"article": "Android", "views": 1, "rank": 1}])])
        self.assertEqual(crawler.wikipedia_titles(fetcher, "en", days=2, limit=5), ["Android"])

    def test_is_article(self):
        self.assertTrue(crawler.is_wikipedia_article("Android"))
        self.assertTrue(crawler.is_wikipedia_article("Star_Wars:_Episode_IV"))
        self.assertFalse(crawler.is_wikipedia_article("Main_Page"))
        self.assertFalse(crawler.is_wikipedia_article("メインページ"))
        self.assertFalse(crawler.is_wikipedia_article("-"))
        self.assertFalse(crawler.is_wikipedia_article("Special:Search"))
        self.assertFalse(crawler.is_wikipedia_article("特別:検索"))
        self.assertFalse(crawler.is_wikipedia_article("Template:Infobox"))
        self.assertFalse(crawler.is_wikipedia_article("利用者:Example"))
        self.assertFalse(crawler.is_wikipedia_article(""))

    def test_documents(self):
        fetcher = self.FakeFetcher([{
            "query": {"pages": [
                {"title": "東京都", "extract": "東京都は日本の首都です。", "fullurl": "https://ja.wikipedia.org/wiki/東京都"},
                {"title": "空", "extract": "", "fullurl": "https://ja.wikipedia.org/wiki/空"},
                {"title": "リンクなし", "extract": "本文"},
            ]},
        }])
        documents = crawler.wikipedia_documents(fetcher, "ja", ["東京都", "空", "リンクなし"])
        self.assertEqual(len(documents), 1)
        self.assertEqual(documents[0].title, "東京都")
        self.assertEqual(documents[0].url, "https://ja.wikipedia.org/wiki/東京都")
        self.assertIn("首都", documents[0].text)
        self.assertEqual(len(fetcher.urls), 1)
        self.assertIn("exlimit=20", fetcher.urls[0])
        self.assertIn("titles=%E6%9D%B1%E4%BA%AC%E9%83%BD|%E7%A9%BA|%E3%83%AA%E3%83%B3%E3%82%AF%E3%81%AA%E3%81%97", fetcher.urls[0])

    def test_batches_respect_limits(self):
        # 短いタイトルは 20 件ずつ。
        self.assertEqual([len(b) for b in crawler.wikipedia_batches([f"a{i}" for i in range(45)])], [20, 20, 5])
        # 長いタイトルは URL の長さで区切ります。
        long_titles = ["あ" * 200] * 10
        batches = crawler.wikipedia_batches(long_titles)
        self.assertEqual([len(b) for b in batches], [1, 1, 1, 1, 1, 1, 1, 1, 1, 1])
        for batch in batches:
            self.assertLessEqual(len(urllib.parse.quote("|".join(batch), safe="|")), crawler.WIKIPEDIA_MAX_QUERY_CHARS)
        self.assertEqual(crawler.wikipedia_batches([]), [])

    def test_documents_batches(self):
        fetcher = self.FakeFetcher([{"query": {"pages": []}}, {"query": {"pages": []}}, {"query": {"pages": []}}])
        titles = [f"記事{i}" for i in range(45)]
        self.assertEqual(crawler.wikipedia_documents(fetcher, "ja", titles), [])
        self.assertEqual(len(fetcher.urls), 3)


class UrlTest(unittest.TestCase):
    def test_canonical(self):
        self.assertEqual(
            crawler.canonical_url("https://Example.com/a/b?b=2&utm_source=x&a=1#frag"),
            "https://example.com/a/b?a=1&b=2",
        )
        self.assertEqual(crawler.canonical_url("https://www.example.com:443/x"), "https://www.example.com/x")
        self.assertIsNone(crawler.canonical_url("mailto:a@b.c"))
        self.assertIsNone(crawler.canonical_url("/relative"))

    def test_domain(self):
        self.assertEqual(crawler.registrable_domain("www3.nhk.or.jp"), "nhk.or.jp")
        self.assertEqual(crawler.registrable_domain("news.yahoo.co.jp"), "yahoo.co.jp")
        self.assertEqual(crawler.registrable_domain("developer.android.com"), "android.com")

    def test_dedupe_key(self):
        self.assertEqual(crawler.dedupe_key("https://www.a.test/x"), crawler.dedupe_key("https://a.test/x"))


class ExtractTest(unittest.TestCase):
    HTML = """<!doctype html><html><head><title> テスト ページ </title>
    <meta name="description" content="説明文です">
    <style>.x{color:red}</style><script>var a = 1;</script></head>
    <body><nav>メニュー</nav><h1>見出し</h1><p>本文が<U>ここ</U>にあります。</p>
    <a href="/next?x=1">次へ</a><a href="https://other.example/z">他</a>
    <footer>フッター</footer></body></html>"""

    def test_extract(self):
        title, description, body, links = crawler.extract(self.HTML, "https://a.test/page")
        self.assertEqual(title, "テスト ページ")
        self.assertEqual(description, "説明文です")
        self.assertIn("見出し", body)
        self.assertIn("本文がここにあります。", body)
        self.assertNotIn("メニュー", body)
        self.assertNotIn("フッター", body)
        self.assertNotIn("color:red", body)
        self.assertIn("https://a.test/next?x=1", links)
        self.assertIn("https://other.example/z", links)

    def test_decode(self):
        self.assertEqual(crawler.decode_html("本文".encode("shift_jis"), "text/html"), "本文")
        self.assertEqual(crawler.decode_html("本文".encode("utf-8"), "text/html; charset=UTF-8"), "本文")


class RobotsTest(unittest.TestCase):
    def test_rules(self):
        rules = crawler.RobotsRules()
        rules.parse([
            "User-agent: *",
            "Disallow: /private",
            "Allow: /private/public",
            "Crawl-delay: 2",
            "User-agent: LuminaBot",
            "Disallow: /nope",
        ])
        # LuminaBot 専用の規則があるので、汎用の規則は適用されません。
        self.assertTrue(rules.allowed("https://a.test/private/x"))
        self.assertFalse(rules.allowed("https://a.test/nope"))

    def test_wildcard_group(self):
        rules = crawler.RobotsRules()
        rules.parse(["User-agent: *", "Disallow: /private", "Allow: /private/public", "Crawl-delay: 2"])
        self.assertFalse(rules.allowed("https://a.test/private/x"))
        self.assertTrue(rules.allowed("https://a.test/private/public/x"))
        self.assertTrue(rules.allowed("https://a.test/other"))
        self.assertEqual(rules.crawl_delay(), 2.0)

    def test_wildcard(self):
        rules = crawler.RobotsRules()
        rules.parse(["User-agent: *", "Disallow: /*?print=", "Disallow: /tmp$"])
        self.assertFalse(rules.allowed("https://a.test/page?print=1"))
        self.assertTrue(rules.allowed("https://a.test/page?x=1"))
        self.assertFalse(rules.allowed("https://a.test/tmp"))
        self.assertTrue(rules.allowed("https://a.test/tmp/x"))


class IndexTest(unittest.TestCase):
    DOCS = [
        crawler.Document("https://a.test/1", "Android アプリ開発入門", "Android アプリの開発方法を解説", "Android アプリの開発入門。Kotlin を使ってアプリを作ります。" * 3, ""),
        crawler.Document("https://b.test/2", "Kotlin の基礎", "Kotlin の文法まとめ", "Kotlin の基礎文法について説明します。変数と関数。" * 3, ""),
        crawler.Document("https://c.test/3", "東京の天気", "東京地方の天気予報", "今日の東京は晴れです。明日の東京は雨でしょう。" * 3, ""),
        crawler.Document("https://d.test/4", "Python tutorial", "Learn Python", "Python is a programming language. Python tutorial for beginners." * 3, ""),
    ]

    def test_roundtrip(self):
        data = crawler.build_index(self.DOCS)
        self.assertEqual(data[:8], crawler.MAGIC)
        version, count, terms, table_size, doc_dir, doc_len, doc_data, table, postings, avg = struct.unpack(
            "<10I", data[8:48])
        self.assertEqual(version, 1)
        self.assertEqual(count, 4)
        self.assertEqual(table_size & (table_size - 1), 0)
        self.assertGreaterEqual(table_size, terms * 2)
        self.assertEqual(doc_dir, 48)
        self.assertEqual(doc_len, doc_dir + (count + 1) * 4)
        self.assertEqual(doc_data, doc_len + count * 2)
        offsets = struct.unpack("<5I", data[doc_dir:doc_dir + 20])
        self.assertEqual(offsets[0], 0)
        self.assertEqual(table, doc_data + offsets[-1])
        self.assertEqual(postings, table + table_size * 20)
        # ハッシュ表から "kotlin" を探す
        slot = crawler.fnv1a64(b"kotlin") & (table_size - 1)
        found = None
        for _ in range(table_size):
            base = table + slot * 20
            hashed, start, size, df = struct.unpack("<QIII", data[base:base + 20])
            if df == 0:
                break
            if hashed == crawler.fnv1a64(b"kotlin"):
                found = (start, size, df)
                break
            slot = (slot + 1) & (table_size - 1)
        self.assertIsNotNone(found)
        self.assertEqual(found[2], 2)
        # 空のスロットは 0
        self.assertEqual(len(data), postings + sum(
            struct.unpack("<QIII", data[table + i * 20:table + i * 20 + 20])[2] for i in range(table_size)))

    def test_varint(self):
        out = bytearray()
        crawler.put_varint(out, 0)
        crawler.put_varint(out, 127)
        crawler.put_varint(out, 128)
        crawler.put_varint(out, 300)
        self.assertEqual(bytes(out), bytes([0, 127, 0x80, 0x01, 0xAC, 0x02]))

    def test_state(self):
        import tempfile
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, "state.jsonl.gz")
            crawler.save_state(path, self.DOCS)
            loaded = crawler.load_state(path)
            self.assertEqual(len(loaded), 4)
            self.assertEqual(loaded["https://b.test/2"].title, "Kotlin の基礎")

    def test_outputs(self):
        import json
        import tempfile
        with tempfile.TemporaryDirectory() as directory:
            manifest = crawler.write_outputs(self.DOCS, directory)
            self.assertEqual(manifest["documents"], 4)
            with open(os.path.join(directory, "lumina-index.json"), encoding="utf-8") as handle:
                self.assertEqual(json.load(handle)["sha256"], manifest["sha256"])
            self.assertTrue(os.path.getsize(os.path.join(directory, "lumina-index.bin.gz")) > 0)


if __name__ == "__main__":
    unittest.main()
