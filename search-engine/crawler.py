#!/usr/bin/env python3
"""Lumina Search のクローラーとインデックス生成（標準ライブラリのみ）。

GitHub Actions 上で実行し、Wikipedia とシード集めたサイトを取得して、
アプリが端末内で検索できるバイナリインデックスを書き出します。

使い方:
    python3 search-engine/crawler.py --out dist --state state.jsonl.gz

出力:
    dist/lumina-index.bin.gz   インデックス本体（gzip）
    dist/lumina-index.json     メタ情報（件数・更新日時・SHA-256）
"""

from __future__ import annotations

import argparse
import datetime as dt
import gzip
import hashlib
import json
import os
import re
import struct
import sys
import threading
import time
import unicodedata
import urllib.error
import urllib.parse
import urllib.request
from collections import Counter, deque
from concurrent.futures import ThreadPoolExecutor, as_completed
from html.parser import HTMLParser

USER_AGENT = "LuminaBot/1.0 (+https://github.com/Python121212/Lumina; search index crawler)"
MAGIC = b"LUMIDX1\x00"
VERSION = 1

# 文書 1 件あたり索引化する本文の最大文字数と、表示用スニペットの文字数。
MAX_TEXT_CHARS = 1200
SNIPPET_CHARS = 160
# 本文がこれより短いページは索引に入れません。
MIN_BODY_CHARS = 40
# 1 ページからたどるリンクの上限。
MAX_LINKS_PER_PAGE = 60

# これより多く出現する語は索引に入れない（"です" のような語は検索の手がかりにならない）。
MAX_DF_RATIO = 0.35
MAX_DF_FLOOR = 50

TITLE_WEIGHT = 3
DESCRIPTION_WEIGHT = 2
BODY_WEIGHT = 1

# 2 階層の公開サフィックス（登録可能ドメインの判定用。完全な一覧ではありません）。
MULTI_PART_SUFFIXES = {
    "co.jp", "ne.jp", "or.jp", "ac.jp", "ad.jp", "ed.jp", "go.jp", "gr.jp", "lg.jp",
    "co.uk", "org.uk", "ac.uk", "gov.uk", "me.uk", "net.uk", "sch.uk",
    "com.au", "net.au", "org.au", "edu.au", "gov.au",
    "co.nz", "net.nz", "org.nz", "co.kr", "or.kr", "ne.kr", "re.kr", "pe.kr", "go.kr",
    "com.cn", "net.cn", "org.cn", "gov.cn", "com.tw", "org.tw", "idv.tw",
    "com.hk", "org.hk", "edu.hk", "com.sg", "com.my", "com.ph", "com.vn", "co.th", "in.th",
    "co.id", "co.in", "net.in", "org.in", "com.br", "net.br", "org.br", "com.mx", "org.mx",
    "com.ar", "net.ar", "org.ar", "com.co", "com.tr", "com.ua", "com.pl", "com.ru",
    "com.sa", "com.eg", "co.za", "org.za", "co.il", "com.pk", "com.bd", "com.np",
    "co.ke", "com.ng", "com.gh", "com.ec", "com.uy", "com.ve", "com.bo", "com.py",
    "com.pe", "com.do", "com.gt", "com.sv", "com.hn", "com.ni", "com.pa", "com.cu",
    "com.pr", "co.cr", "com.cy", "com.mt", "com.gr", "com.pt", "com.es", "com.de",
    "com.fr", "com.se", "com.no", "com.dk", "com.fi", "com.it", "com.nl", "com.be",
}

TRACKING_PARAMS = {
    "utm_source", "utm_medium", "utm_campaign", "utm_term", "utm_content", "fbclid",
    "gclid", "yclid", "mc_cid", "mc_eid", "igshid", "ref", "ref_src", "spm",
}

SKIP_EXTENSIONS = (
    ".pdf", ".zip", ".gz", ".tar", ".rar", ".7z", ".jpg", ".jpeg", ".png", ".gif", ".webp",
    ".svg", ".ico", ".bmp", ".mp4", ".mp3", ".m4a", ".wav", ".avi", ".mov", ".wmv", ".flv",
    ".doc", ".docx", ".xls", ".xlsx", ".ppt", ".pptx", ".csv", ".exe", ".dmg", ".apk",
    ".css", ".js", ".json", ".xml", ".rss", ".atom",
)

CJK_RANGES = (
    (0x3005, 0x3006), (0x3041, 0x309F), (0x30A0, 0x30FF), (0x31F0, 0x31FF),
    (0x3400, 0x4DBF), (0x4E00, 0x9FFF), (0xF900, 0xFAFF), (0xFF66, 0xFF9F),
    (0x1100, 0x11FF), (0xAC00, 0xD7AF), (0x20000, 0x2FA1F),
)


# ---------------------------------------------------------------------------
# トークナイザ（アプリの Tokenizer.kt と同じ規則）
# ---------------------------------------------------------------------------

def is_cjk(ch: str) -> bool:
    code = ord(ch)
    for low, high in CJK_RANGES:
        if low <= code <= high:
            return True
    return False


def is_word_char(ch: str) -> bool:
    if is_cjk(ch):
        return False
    category = unicodedata.category(ch)
    return category[0] == "L" or category == "Nd"


def tokenize(text: str) -> list[str]:
    """NFKC 正規化 → 小文字化 → 単語と CJK バイグラムに分割します。"""
    if not text:
        return []
    normalized = unicodedata.normalize("NFKC", text).lower()
    tokens: list[str] = []
    index = 0
    length = len(normalized)
    while index < length:
        ch = normalized[index]
        if is_cjk(ch):
            end = index + 1
            while end < length and is_cjk(normalized[end]):
                end += 1
            if end - index == 1:
                tokens.append(normalized[index:end])
            else:
                for start in range(index, end - 1):
                    tokens.append(normalized[start:start + 2])
            index = end
        elif is_word_char(ch):
            end = index + 1
            while end < length and is_word_char(normalized[end]):
                end += 1
            tokens.append(normalized[index:end])
            index = end
        else:
            index += 1
    return tokens


def fnv1a64(data: bytes) -> int:
    value = 0xCBF29CE484222325
    for byte in data:
        value ^= byte
        value = (value * 0x100000001B3) & 0xFFFFFFFFFFFFFFFF
    return value


def put_varint(out: bytearray, value: int) -> None:
    while value >= 0x80:
        out.append((value & 0x7F) | 0x80)
        value >>= 7
    out.append(value)


# ---------------------------------------------------------------------------
# インデックス
# ---------------------------------------------------------------------------

class Document:
    __slots__ = ("url", "title", "description", "text", "snippet", "etag", "last_modified", "links")

    def __init__(self, url: str, title: str, description: str, text: str, snippet: str,
                 etag: str | None = None, last_modified: str | None = None,
                 links: list[str] | None = None):
        self.url = url
        self.title = title
        self.description = description
        self.text = text
        self.snippet = snippet
        self.etag = etag
        self.last_modified = last_modified
        # 同じサイト内のリンク（変更のないページでもたどれるように保存します）。
        self.links = links or []

    def to_json(self) -> dict:
        return {
            "u": self.url, "t": self.title, "d": self.description, "x": self.text,
            "s": self.snippet, "e": self.etag, "m": self.last_modified, "l": self.links,
        }

    @staticmethod
    def from_json(data: dict) -> "Document":
        return Document(
            url=data.get("u", ""), title=data.get("t", ""), description=data.get("d", ""),
            text=data.get("x", ""), snippet=data.get("s", ""),
            etag=data.get("e"), last_modified=data.get("m"), links=data.get("l") or [],
        )


def build_index(documents: list[Document]) -> bytes:
    """文書リストからバイナリインデックスを作ります（形式は SearchIndex.kt を参照）。"""
    count = len(documents)
    postings: dict[str, dict[int, int]] = {}
    doc_lengths: list[int] = []
    doc_data = bytearray()
    doc_offsets = [0]

    for doc_id, doc in enumerate(documents):
        title_tokens = tokenize(doc.title)
        description_tokens = tokenize(doc.description)
        body_tokens = tokenize(doc.text)
        doc_lengths.append(min(65535, len(title_tokens) + len(description_tokens) + len(body_tokens)))

        weights: Counter[str] = Counter()
        for token in title_tokens:
            weights[token] += TITLE_WEIGHT
        for token in description_tokens:
            weights[token] += DESCRIPTION_WEIGHT
        for token in body_tokens:
            weights[token] += BODY_WEIGHT
        for token, weight in weights.items():
            postings.setdefault(token, {})[doc_id] = min(255, weight)

        for value in (doc.title, doc.description, doc.url, doc.snippet):
            encoded = value.encode("utf-8")
            put_varint(doc_data, len(encoded))
            doc_data.extend(encoded)
        doc_offsets.append(len(doc_data))

    max_df = max(MAX_DF_FLOOR, int(count * MAX_DF_RATIO))
    terms = {term: docs for term, docs in postings.items() if len(docs) <= max_df}

    table_size = 1
    while table_size < max(16, len(terms) * 2):
        table_size <<= 1
    table = [None] * table_size
    postings_data = bytearray()
    for term, docs in terms.items():
        hashed = fnv1a64(term.encode("utf-8"))
        slot = hashed & (table_size - 1)
        while table[slot] is not None:
            slot = (slot + 1) & (table_size - 1)
        start = len(postings_data)
        previous = 0
        for doc_id in sorted(docs):
            put_varint(postings_data, doc_id - previous)
            put_varint(postings_data, docs[doc_id])
            previous = doc_id
        table[slot] = (hashed, start, len(postings_data) - start, len(docs))

    header_size = 48
    doc_dir_offset = header_size
    doc_len_offset = doc_dir_offset + (count + 1) * 4
    doc_data_offset = doc_len_offset + count * 2
    table_offset = doc_data_offset + len(doc_data)
    postings_offset = table_offset + table_size * 20
    average = (sum(doc_lengths) / count) if count else 0.0

    out = bytearray()
    out.extend(MAGIC)
    out.extend(struct.pack(
        "<10I", VERSION, count, len(terms), table_size, doc_dir_offset, doc_len_offset,
        doc_data_offset, table_offset, postings_offset, int(round(average * 100)),
    ))
    for offset in doc_offsets:
        out.extend(struct.pack("<I", offset))
    for length in doc_lengths:
        out.extend(struct.pack("<H", length))
    out.extend(doc_data)
    for slot_data in table:
        if slot_data is None:
            out.extend(b"\x00" * 20)
        else:
            hashed, start, size, df = slot_data
            out.extend(struct.pack("<QIII", hashed, start, size, df))
    out.extend(postings_data)
    return bytes(out)


def write_outputs(documents: list[Document], out_dir: str) -> dict:
    os.makedirs(out_dir, exist_ok=True)
    data = build_index(documents)
    compressed = gzip.compress(data, compresslevel=9, mtime=0)
    index_path = os.path.join(out_dir, "lumina-index.bin.gz")
    with open(index_path, "wb") as handle:
        handle.write(compressed)
    manifest = {
        "version": VERSION,
        "generated": dt.datetime.now(dt.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "documents": len(documents),
        "bytes": len(data),
        "sha256": hashlib.sha256(data).hexdigest(),
        "file": "lumina-index.bin.gz",
    }
    with open(os.path.join(out_dir, "lumina-index.json"), "w", encoding="utf-8") as handle:
        json.dump(manifest, handle, ensure_ascii=False, indent=2)
        handle.write("\n")
    return manifest


# ---------------------------------------------------------------------------
# HTML の解析
# ---------------------------------------------------------------------------

SKIP_TAGS = {"script", "style", "noscript", "svg", "iframe", "template", "nav", "footer", "aside"}
BLOCK_TAGS = {
    "p", "br", "div", "li", "ul", "ol", "h1", "h2", "h3", "h4", "h5", "h6", "tr", "td", "th",
    "section", "article", "header", "main", "dd", "dt", "blockquote", "pre", "table", "figure",
}


class PageParser(HTMLParser):
    def __init__(self) -> None:
        super().__init__(convert_charrefs=True)
        self.skip_depth = 0
        self.in_title = False
        self.title_parts: list[str] = []
        self.text_parts: list[str] = []
        self.links: list[str] = []
        self.description = ""
        self.base = ""

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        attributes = {key: (value or "") for key, value in attrs}
        if tag in SKIP_TAGS:
            self.skip_depth += 1
        elif tag == "title":
            self.in_title = True
        elif tag == "meta":
            name = (attributes.get("name") or attributes.get("property") or "").lower()
            if name in ("description", "og:description") and not self.description:
                self.description = attributes.get("content", "").strip()
        elif tag == "base":
            if attributes.get("href"):
                self.base = attributes["href"]
        elif tag == "a":
            href = attributes.get("href", "").strip()
            if href:
                self.links.append(href)
        if tag in BLOCK_TAGS:
            self.text_parts.append("\n")

    def handle_endtag(self, tag: str) -> None:
        if tag in SKIP_TAGS:
            self.skip_depth = max(0, self.skip_depth - 1)
        elif tag == "title":
            self.in_title = False
        if tag in BLOCK_TAGS:
            self.text_parts.append("\n")

    def handle_data(self, data: str) -> None:
        if self.in_title:
            self.title_parts.append(data)
        elif self.skip_depth == 0:
            self.text_parts.append(data)


WHITESPACE = re.compile(r"[ \t\r\f\v\u00a0]+")
NEWLINES = re.compile(r"\n{2,}")


def clean_text(raw: str) -> str:
    text = WHITESPACE.sub(" ", raw)
    text = NEWLINES.sub("\n", text)
    return "\n".join(line.strip() for line in text.split("\n")).strip()


def extract(html: str, url: str) -> tuple[str, str, str, list[str]]:
    """(タイトル, 説明, 本文, リンク) を取り出します。"""
    parser = PageParser()
    try:
        parser.feed(html)
        parser.close()
    except Exception:  # noqa: BLE001 - 壊れた HTML でも可能な範囲で解析します
        pass
    title = clean_text(" ".join(parser.title_parts)).replace("\n", " ")
    description = clean_text(parser.description).replace("\n", " ")
    body = clean_text("".join(parser.text_parts))
    base = urllib.parse.urljoin(url, parser.base) if parser.base else url
    links = []
    for href in parser.links:
        try:
            links.append(urllib.parse.urljoin(base, href))
        except ValueError:
            continue
    return title, description, body, links


def decode_html(data: bytes, content_type: str) -> str:
    charset = None
    match = re.search(r"charset=([\w\-]+)", content_type, re.I)
    if match:
        charset = match.group(1)
    if not charset:
        head = data[:2048].decode("ascii", errors="ignore")
        match = re.search(r'<meta[^>]+charset=["\']?([\w\-]+)', head, re.I)
        if match:
            charset = match.group(1)
    for candidate in (charset, "utf-8", "shift_jis", "euc_jp"):
        if not candidate:
            continue
        try:
            return data.decode(candidate)
        except (LookupError, UnicodeDecodeError):
            continue
    return data.decode("utf-8", errors="replace")


# ---------------------------------------------------------------------------
# URL の正規化と取得
# ---------------------------------------------------------------------------

def canonical_url(url: str) -> str | None:
    try:
        parts = urllib.parse.urlsplit(url)
    except ValueError:
        return None
    if parts.scheme not in ("http", "https") or not parts.netloc:
        return None
    netloc = parts.netloc.lower()
    if netloc.endswith(":80") or netloc.endswith(":443"):
        netloc = netloc.rsplit(":", 1)[0]
    path = parts.path or "/"
    query = [
        (key, value) for key, value in urllib.parse.parse_qsl(parts.query, keep_blank_values=False)
        if key.lower() not in TRACKING_PARAMS
    ]
    query.sort()
    return urllib.parse.urlunsplit((parts.scheme, netloc, path, urllib.parse.urlencode(query), ""))


def dedupe_key(url: str) -> str:
    """同じページの重複を除くためのキー（www. の有無を無視します）。"""
    parts = urllib.parse.urlsplit(url)
    return urllib.parse.urlunsplit((parts.scheme, parts.netloc.removeprefix("www."), parts.path, parts.query, ""))


def registrable_domain(host: str) -> str:
    host = host.lower().removeprefix("www.")
    labels = host.split(".")
    if len(labels) >= 3 and ".".join(labels[-2:]) in MULTI_PART_SUFFIXES:
        return ".".join(labels[-3:])
    return ".".join(labels[-2:]) if len(labels) >= 2 else host


class Response:
    __slots__ = ("status", "url", "body", "content_type", "etag", "last_modified")

    def __init__(self, status: int, url: str, body: bytes = b"", content_type: str = "",
                 etag: str | None = None, last_modified: str | None = None):
        self.status = status
        self.url = url
        self.body = body
        self.content_type = content_type
        self.etag = etag
        self.last_modified = last_modified


class Fetcher:
    """UA・タイムアウト・ホストごとの間隔を守ってページを取得します。"""

    def __init__(self, delay: float = 1.0, timeout: float = 20.0, max_bytes: int = 2_000_000):
        self.delay = delay
        self.timeout = timeout
        self.max_bytes = max_bytes
        self._locks: dict[str, threading.Lock] = {}
        self._last: dict[str, float] = {}
        self._global_lock = threading.Lock()

    def _throttle(self, host: str, delay: float) -> None:
        with self._global_lock:
            lock = self._locks.setdefault(host, threading.Lock())
        with lock:
            wait = self._last.get(host, 0.0) + delay - time.monotonic()
            if wait > 0:
                time.sleep(wait)
            self._last[host] = time.monotonic()

    def _open(self, url: str, headers: dict[str, str]) -> Response:
        request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT, **headers})
        try:
            with urllib.request.urlopen(request, timeout=self.timeout) as response:
                content_type = response.headers.get("Content-Type", "")
                body = response.read(self.max_bytes + 1) if response.status == 200 else b""
                if len(body) > self.max_bytes:
                    body = b""
                return Response(
                    status=response.status, url=response.geturl(), body=body,
                    content_type=content_type, etag=response.headers.get("ETag"),
                    last_modified=response.headers.get("Last-Modified"),
                )
        except urllib.error.HTTPError as error:
            if error.code == 304:
                return Response(304, url)
            if error.code in (429, 503):
                retry_after = error.headers.get("Retry-After")
                if retry_after and retry_after.isdigit():
                    time.sleep(min(30, int(retry_after)))
                return Response(error.code, url)
            return Response(error.code, url)
        except Exception:  # noqa: BLE001 - 接続エラーなどは失敗として扱います
            return Response(0, url)

    def get(self, url: str, etag: str | None = None, last_modified: str | None = None,
            delay: float | None = None) -> Response:
        host = urllib.parse.urlsplit(url).netloc.lower()
        self._throttle(host, self.delay if delay is None else delay)
        headers = {
            "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.5",
            "Accept-Language": "ja,en;q=0.8",
            "Accept-Encoding": "gzip",
        }
        if etag:
            headers["If-None-Match"] = etag
        if last_modified:
            headers["If-Modified-Since"] = last_modified
        response = self._open(url, headers)
        if response.status != 200:
            return response
        if response.body[:2] == b"\x1f\x8b":
            try:
                response.body = gzip.decompress(response.body)
            except OSError:
                return Response(0, url)
        return response

    def json(self, url: str, delay: float = 0.3) -> dict | None:
        host = urllib.parse.urlsplit(url).netloc.lower()
        self._throttle(host, delay)
        response = self._open(url, {"Accept": "application/json", "Accept-Encoding": "gzip"})
        if response.status != 200 or not response.body:
            return None
        body = response.body
        if body[:2] == b"\x1f\x8b":
            try:
                body = gzip.decompress(body)
            except OSError:
                return None
        try:
            return json.loads(body.decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError):
            return None

    def robots(self, url: str) -> "RobotsRules":
        parts = urllib.parse.urlsplit(url)
        robots_url = f"{parts.scheme}://{parts.netloc}/robots.txt"
        response = self.get(robots_url)
        rules = RobotsRules()
        if response.status == 200 and response.body:
            text = decode_html(response.body, response.content_type)
            rules.parse(text.splitlines())
        return rules


class RobotsRules:
    """robots.txt のうち、Disallow / Allow / Crawl-delay だけを扱います。"""

    def __init__(self) -> None:
        self.groups: list[tuple[list[str], list[tuple[str, bool]], float | None]] = []
        self._cache: dict[str, bool] = {}

    def parse(self, lines: list[str]) -> None:
        agents: list[str] = []
        rules: list[tuple[str, bool]] = []
        delay: float | None = None
        seen_rule = False
        for raw in lines:
            line = raw.split("#", 1)[0].strip()
            if not line or ":" not in line:
                continue
            field, _, value = line.partition(":")
            field = field.strip().lower()
            value = value.strip()
            if field == "user-agent":
                if seen_rule:
                    self.groups.append((agents, rules, delay))
                    agents, rules, delay, seen_rule = [], [], None, False
                agents.append(value.lower())
            elif field in ("disallow", "allow"):
                seen_rule = True
                if value:
                    rules.append((value, field == "allow"))
            elif field == "crawl-delay":
                seen_rule = True
                try:
                    delay = float(value)
                except ValueError:
                    pass
        if agents:
            self.groups.append((agents, rules, delay))

    def _group(self) -> tuple[list[tuple[str, bool]], float | None]:
        specific = None
        wildcard = None
        for agents, rules, delay in self.groups:
            for agent in agents:
                if agent == "*":
                    wildcard = (rules, delay)
                elif "luminabot" in agent and specific is None:
                    specific = (rules, delay)
        return specific or wildcard or ([], None)

    def allowed(self, url: str) -> bool:
        if url in self._cache:
            return self._cache[url]
        rules, _ = self._group()
        path = urllib.parse.urlsplit(url).path or "/"
        with_query = path + ("?" + urllib.parse.urlsplit(url).query if urllib.parse.urlsplit(url).query else "")
        decision = True
        best = -1
        for pattern, allow in rules:
            if self._matches(pattern, with_query) and len(pattern) > best:
                best = len(pattern)
                decision = allow
        self._cache[url] = decision
        return decision

    @staticmethod
    def _matches(pattern: str, path: str) -> bool:
        if pattern.endswith("$"):
            return path.endswith(pattern[:-1])
        if "*" in pattern:
            regex = ".*".join(re.escape(part) for part in pattern.split("*"))
            return re.match(regex, path) is not None
        return path.startswith(pattern)

    def crawl_delay(self) -> float | None:
        return self._group()[1]


# ---------------------------------------------------------------------------
# クロール
# ---------------------------------------------------------------------------

def make_document(url: str, title: str, description: str, body: str,
                  etag: str | None, last_modified: str | None,
                  links: list[str] | None = None) -> Document:
    if not description:
        description = body.replace("\n", " ")[:SNIPPET_CHARS]
    return Document(
        url=url, title=title[:200], description=description[:300], text=body[:MAX_TEXT_CHARS],
        snippet=body.replace("\n", " ")[:SNIPPET_CHARS], etag=etag, last_modified=last_modified,
        links=links,
    )


def same_site_links(links: list[str], domain: str, seen: set[str], limit: int) -> list[str]:
    """同じ登録可能ドメインのリンクだけを正規化して返します。"""
    result: list[str] = []
    for link in links:
        target = canonical_url(link)
        if not target or dedupe_key(target) in seen:
            continue
        parts = urllib.parse.urlsplit(target)
        if registrable_domain(parts.netloc) != domain:
            continue
        if parts.path.lower().endswith(SKIP_EXTENSIONS) or len(target) > 200:
            continue
        result.append(target)
        if len(result) >= limit:
            break
    return result


def crawl_site(seed: str, budget: int, fetcher: Fetcher, prior: dict[str, Document],
               max_depth: int = 2, max_queue: int = 400,
               stats: dict | None = None) -> list[Document]:
    """1 サイトを取得します。robots.txt を守り、同じ登録可能ドメイン内だけをたどります。"""
    canonical = canonical_url(seed)
    if not canonical:
        return []
    counts = {"fetched": 0, "ok": 0, "not_modified": 0, "failed": 0, "disallowed": 0, "rejected": 0}
    # 失敗・不採用の理由（HTTP ステータスなど）。レポートで原因が分かるように残します。
    reasons: dict[str, int] = {}

    def note(reason: str) -> None:
        reasons[reason] = reasons.get(reason, 0) + 1
    domain = registrable_domain(urllib.parse.urlsplit(canonical).netloc)
    robots = fetcher.robots(canonical)
    site_delay = max(fetcher.delay, min(5.0, robots.crawl_delay() or 0.0))
    queue: deque[tuple[str, int]] = deque([(canonical, 0)])
    seen = {dedupe_key(canonical)}
    documents: list[Document] = []
    while queue and len(documents) < budget:
        url, depth = queue.popleft()
        if not robots.allowed(url):
            counts["disallowed"] += 1
            continue
        old = prior.get(url)
        response = fetcher.get(url, old.etag if old else None, old.last_modified if old else None, site_delay)
        counts["fetched"] += 1
        if response.status == 304 and old is not None:
            counts["not_modified"] += 1
            documents.append(old)
            # 変更のないページでも、前回見つけたリンクはたどります。
            for target in old.links:
                if dedupe_key(target) not in seen:
                    seen.add(dedupe_key(target))
                    queue.append((target, depth + 1))
            continue
        if response.status != 200 or not response.body:
            counts["failed"] += 1
            note(f"http_{response.status}" if response.status else "connection")
            continue
        if "html" not in response.content_type.lower():
            counts["rejected"] += 1
            note("not_html")
            continue
        html = decode_html(response.body, response.content_type)
        title, description, body, links = extract(html, response.url)
        if not title or len(body) < MIN_BODY_CHARS:
            counts["rejected"] += 1
            note("no_title" if not title else "short_body")
            continue
        counts["ok"] += 1
        final_url = canonical_url(response.url) or url
        room = max(0, max_queue - len(queue))
        targets = same_site_links(links, domain, seen, min(room, MAX_LINKS_PER_PAGE)) if depth < max_depth else []
        documents.append(make_document(
            final_url, title, description, body, response.etag, response.last_modified, targets))
        for target in targets:
            seen.add(dedupe_key(target))
            queue.append((target, depth + 1))
    if stats is not None:
        stats.update(counts)
        if reasons:
            stats["reasons"] = reasons
    return documents


#: 閲覧数ランキングから除く名前空間（記事本文がないページ）。
WIKIPEDIA_NAMESPACES = {
    "special", "file", "image", "media", "help", "wikipedia", "project", "template", "user", "talk",
    "category", "portal", "draft", "module", "mediawiki", "book", "timedtext", "gadget",
    "gadget definition", "widget", "course", "topic",
    "特別", "ファイル", "画像", "ヘルプ", "プロジェクト", "テンプレート", "利用者", "ノート",
    "カテゴリ", "ポータル", "下書き", "モジュール", "MediaWiki",
}


def is_wikipedia_article(title: str) -> bool:
    """ランキングの項目が記事本文を持つかを返します。"""
    if not title or title in ("-", "Main_Page", "メインページ"):
        return False
    prefix, separator, _ = title.partition(":")
    if separator and prefix.replace("_", " ").lower() in WIKIPEDIA_NAMESPACES:
        return False
    return True


def wikipedia_titles(fetcher: Fetcher, lang: str, days: int, limit: int) -> list[str]:
    """閲覧数の多い記事タイトルを新しい順に集めます。

    1 日ごとに上位 1,000 件が返るので、新しい日から順にたどって重複を除きます。
    """
    today = dt.datetime.now(dt.timezone.utc).date()
    titles: list[str] = []
    seen: set[str] = set()
    for back in range(2, 2 + days * 2):
        if len(titles) >= limit:
            break
        day = today - dt.timedelta(days=back)
        data = None
        for agent in ("user", None):
            path = f"all-access/{agent}/" if agent else "all-access/"
            url = (f"https://wikimedia.org/api/rest_v1/metrics/pageviews/top/{lang}.wikipedia/"
                   f"{path}{day.year}/{day.month:02d}/{day.day:02d}")
            data = fetcher.json(url)
            if data:
                break
        if not data:
            continue
        for group in data.get("items", []):
            # 応答は items[].articles[] に記事ごとの {article, views, rank} が入ります。
            for item in group.get("articles", []):
                article = item.get("article", "")
                if article in seen or not is_wikipedia_article(article):
                    continue
                seen.add(article)
                titles.append(article.replace("_", " "))
                if len(titles) >= limit:
                    break
    return titles[:limit]


#: MediaWiki API が 1 リクエストで返す導入文の最大件数。
WIKIPEDIA_BATCH = 20

#: タイトルを URL エンコードした長さの上限（長いタイトルで URL が伸びすぎないようにします）。
WIKIPEDIA_MAX_QUERY_CHARS = 3000


def wikipedia_batches(titles: list[str]) -> list[list[str]]:
    """API の制限（20 件まで）と URL の長さの両方に収まるように、タイトルを分けます。"""
    batches: list[list[str]] = []
    batch: list[str] = []
    size = 0
    for title in titles:
        encoded = len(urllib.parse.quote(title, safe="")) + 1
        if batch and (len(batch) >= WIKIPEDIA_BATCH or size + encoded > WIKIPEDIA_MAX_QUERY_CHARS):
            batches.append(batch)
            batch = []
            size = 0
        batch.append(title)
        size += encoded
    if batch:
        batches.append(batch)
    return batches


def wikipedia_documents(fetcher: Fetcher, lang: str, titles: list[str]) -> list[Document]:
    """MediaWiki API で記事の導入文を取得します（1 リクエスト 20 件まで）。"""
    documents: list[Document] = []
    for batch in wikipedia_batches(titles):
        query = urllib.parse.quote("|".join(batch), safe="|")
        url = (f"https://{lang}.wikipedia.org/w/api.php?action=query&format=json&formatversion=2"
               f"&prop=extracts|info&exintro=1&explaintext=1&exlimit=20&inprop=url&redirects=1&titles={query}")
        data = fetcher.json(url)
        if not data:
            continue
        for page in data.get("query", {}).get("pages", []):
            text = (page.get("extract") or "").strip()
            title = (page.get("title") or "").strip()
            full_url = page.get("fullurl")
            if not text or not title or not full_url:
                continue
            documents.append(make_document(full_url, title, "", text, None, None))
    return documents


# ---------------------------------------------------------------------------
# 状態の保存
# ---------------------------------------------------------------------------

def load_state(path: str) -> dict[str, Document]:
    prior: dict[str, Document] = {}
    if not os.path.exists(path):
        return prior
    try:
        with gzip.open(path, "rt", encoding="utf-8") as handle:
            for line in handle:
                line = line.strip()
                if not line:
                    continue
                try:
                    document = Document.from_json(json.loads(line))
                except json.JSONDecodeError:
                    continue
                if document.url:
                    prior[document.url] = document
    except OSError:
        return {}
    return prior


def save_state(path: str, documents: list[Document]) -> None:
    directory = os.path.dirname(os.path.abspath(path))
    os.makedirs(directory, exist_ok=True)
    with gzip.open(path, "wt", encoding="utf-8") as handle:
        for document in documents:
            handle.write(json.dumps(document.to_json(), ensure_ascii=False))
            handle.write("\n")


def read_seeds(path: str) -> list[tuple[str, int]]:
    seeds: list[tuple[str, int]] = []
    with open(path, encoding="utf-8") as handle:
        for raw in handle:
            line = raw.split("#", 1)[0].strip()
            if not line:
                continue
            parts = line.split()
            url = parts[0]
            budget = int(parts[1]) if len(parts) > 1 and parts[1].isdigit() else 120
            seeds.append((url, budget))
    return seeds


def dedupe(documents: list[Document]) -> list[Document]:
    result: list[Document] = []
    seen: set[str] = set()
    for document in documents:
        key = dedupe_key(document.url) if document.url else ""
        if not key or key in seen:
            continue
        seen.add(key)
        result.append(document)
    return result


def main() -> int:
    parser = argparse.ArgumentParser(description="Lumina Search のインデックスを生成します")
    parser.add_argument("--out", default="dist", help="出力ディレクトリ")
    parser.add_argument("--state", default="state.jsonl.gz", help="前回取得した文書の保存先")
    parser.add_argument("--seeds", default=os.path.join(os.path.dirname(__file__), "seeds.txt"))
    parser.add_argument("--workers", type=int, default=8)
    parser.add_argument("--delay", type=float, default=1.0, help="ホストごとの取得間隔（秒）")
    parser.add_argument("--max-pages", type=int, default=12000, help="シードから取得する最大ページ数")
    parser.add_argument("--wiki-ja", type=int, default=6000)
    parser.add_argument("--wiki-en", type=int, default=3000)
    parser.add_argument("--wiki-days", type=int, default=30)
    args = parser.parse_args()

    fetcher = Fetcher(delay=args.delay)
    prior = load_state(args.state)
    print(f"state: {len(prior)} documents", flush=True)

    started = time.monotonic()
    documents: list[Document] = []
    report: dict = {"sites": []}
    if args.wiki_ja > 0:
        titles = wikipedia_titles(fetcher, "ja", args.wiki_days, args.wiki_ja)
        print(f"wikipedia ja: {len(titles)} titles", flush=True)
        found = wikipedia_documents(fetcher, "ja", titles)
        report["wikipedia_ja"] = {"titles": len(titles), "documents": len(found)}
        documents.extend(found)
    if args.wiki_en > 0:
        titles = wikipedia_titles(fetcher, "en", args.wiki_days, args.wiki_en)
        print(f"wikipedia en: {len(titles)} titles", flush=True)
        found = wikipedia_documents(fetcher, "en", titles)
        report["wikipedia_en"] = {"titles": len(titles), "documents": len(found)}
        documents.extend(found)
    print(f"wikipedia: {len(documents)} documents", flush=True)

    seeds = read_seeds(args.seeds) if os.path.exists(args.seeds) else []
    remaining = max(0, args.max_pages)
    crawled: list[Document] = []
    with ThreadPoolExecutor(max_workers=max(1, args.workers)) as pool:
        futures = {}
        for url, budget in seeds:
            if remaining <= 0:
                break
            budget = min(budget, remaining)
            remaining -= budget
            stats: dict = {}
            futures[pool.submit(crawl_site, url, budget, fetcher, prior, 2, 400, stats)] = (url, stats)
        for future in as_completed(futures):
            url, stats = futures[future]
            try:
                found = future.result()
            except Exception as error:  # noqa: BLE001
                print(f"site failed: {url}: {error}", flush=True)
                report["sites"].append({"seed": url, "error": str(error)})
                continue
            crawled.extend(found)
            report["sites"].append({"seed": url, "pages": len(found), **stats})
            print(f"site: {url} -> {len(found)} pages", flush=True)
    documents.extend(crawled)
    documents = dedupe(documents)
    print(f"total: {len(documents)} documents", flush=True)
    if not documents:
        print("no documents; index not written", file=sys.stderr)
        return 1

    manifest = write_outputs(documents, args.out)
    report["documents"] = len(documents)
    report["bytes"] = manifest["bytes"]
    report["seconds"] = int(time.monotonic() - started)
    report["sites"].sort(key=lambda site: -site.get("pages", 0))
    with open(os.path.join(args.out, "crawl-report.json"), "w", encoding="utf-8") as handle:
        json.dump(report, handle, ensure_ascii=False, indent=1)
    # Wikipedia の記事は毎回 API で取得し直すので、状態には保存しません。
    save_state(args.state, [d for d in documents if "wikipedia.org" not in d.url])
    print(json.dumps(manifest, ensure_ascii=False), flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
