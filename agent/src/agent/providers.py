"""Search and page-reading providers used by the RecoSQL MCP tools."""

from __future__ import annotations

import asyncio
import hashlib
import html
import json
import os
import re
from html.parser import HTMLParser
from typing import Any
from urllib.error import HTTPError, URLError
from urllib.parse import urlparse
from urllib.request import Request, urlopen

SMOKE_URL = "https://docs.example.test/sql/integer-cast-window"
SMOKE_PAGE = """# Integer casts and window expressions (local smoke fixture)

Cast an integer input to `DECIMAL(20, 0)` before using it as input to `SUM`. The five
evaluation DBMSs accept the following deterministic window expression:

```sql
SUM(CAST(amount AS DECIMAL(20, 0))) OVER (
  ORDER BY id ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW
)
```

Keep the input relation and the window calculation inside the base query. A
TLP test can partition the output relation using a deterministic boolean
predicate and compare the result bags for TRUE, FALSE, and UNKNOWN.
"""


class _TextExtractor(HTMLParser):
    def __init__(self) -> None:
        super().__init__()
        self.parts: list[str] = []
        self._hidden = 0

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        if tag in {"script", "style", "noscript", "svg"}:
            self._hidden += 1
        elif tag in {"p", "div", "li", "h1", "h2", "h3", "br", "pre"}:
            self.parts.append("\n")

    def handle_endtag(self, tag: str) -> None:
        if tag in {"script", "style", "noscript", "svg"} and self._hidden:
            self._hidden -= 1
        elif tag in {"p", "div", "li", "h1", "h2", "h3", "pre"}:
            self.parts.append("\n")

    def handle_data(self, data: str) -> None:
        if not self._hidden:
            self.parts.append(data)


def search(
    query: str,
    official_domains: list[str] | None,
    version_hint: str | None,
    demo: bool,
) -> dict[str, Any]:
    if not query.strip():
        return {"error": "query must not be empty", "items": []}
    if demo:
        return {
            "provider": "local-fixture",
            "items": [
                {
                    "title": "SQL integer casts and window functions",
                    "url": SMOKE_URL,
                    "snippet": "Integer suppliers, DECIMAL casts, and deterministic window aggregation.",
                }
            ],
        }

    api_key = os.getenv("SERPER_API_KEY")
    if not api_key:
        return {"error": "SERPER_API_KEY is required for the Serper search provider.", "items": []}

    terms = [query.strip()]
    if version_hint:
        terms.append(version_hint.strip())
    domains = [domain.strip().lower().removeprefix("www.") for domain in official_domains or [] if domain.strip()]
    if domains:
        terms.append("(" + " OR ".join(f"site:{domain}" for domain in domains) + ")")
    payload = json.dumps({"q": " ".join(terms), "num": 10}).encode()
    request = Request(
        "https://google.serper.dev/search",
        data=payload,
        headers={"X-API-KEY": api_key, "Content-Type": "application/json"},
        method="POST",
    )
    try:
        with urlopen(request, timeout=30) as response:
            data = json.load(response)
    except (HTTPError, URLError, TimeoutError, ValueError) as exc:
        return {"error": f"Serper request failed: {exc}", "items": []}

    rows = data.get("organic", [])
    if domains:
        rows = [
            row
            for row in rows
            if any(
                (host := (urlparse(row.get("link", "")).hostname or "").lower()) == domain
                or host.endswith("." + domain)
                for domain in domains
            )
        ]
    return {
        "provider": "serper",
        "items": [
            {"title": row.get("title", ""), "url": row.get("link", ""), "snippet": row.get("snippet", "")}
            for row in rows[:10]
        ],
    }


async def read_page(url: str, offset: int, max_chars: int, demo: bool) -> dict[str, Any]:
    if urlparse(url).scheme not in {"http", "https"} or not urlparse(url).hostname:
        return {"url": url, "error": "Only absolute HTTP(S) pages can be read."}
    if offset < 0 or not 1 <= max_chars <= 24000:
        return {"url": url, "error": "offset must be nonnegative and max_chars must be between 1 and 24000."}
    if demo and url == SMOKE_URL:
        content, status = SMOKE_PAGE, "fixture"
    else:
        try:
            content, status = await _read_with_crawl4ai(url)
        except Exception as crawl_error:
            # Keep the tool usable when browser dependencies or rendering fail.
            try:
                content = await asyncio.to_thread(_read_static, url)
                status = f"static-fallback: {type(crawl_error).__name__}"
            except Exception as exc:
                return {"url": url, "error": f"Read failed: {exc}", "browser_status": "failed"}

    return {**page_portion(url, content, offset, max_chars, status), "_full_markdown": content}


def page_portion(url: str, content: str, offset: int, max_chars: int, status: str) -> dict[str, Any]:
    if offset < 0 or not 1 <= max_chars <= 24000:
        return {"url": url, "error": "offset must be nonnegative and max_chars must be between 1 and 24000."}
    digest = hashlib.sha256(content.encode("utf-8")).hexdigest()
    start = min(offset, len(content))
    end = min(len(content), start + max_chars)
    links = re.findall(r"https?://[^\s)\]>]+", content)
    return {
        "url": url,
        "content_hash": digest,
        "markdown_portion": content[start:end],
        "links": links[:100],
        "next_offset": end if end < len(content) else None,
        "browser_status": status,
        "characters": len(content),
    }


async def _read_with_crawl4ai(url: str) -> tuple[str, str]:
    service_url = os.getenv("CRAWL4AI_URL", "").rstrip("/")
    if service_url:
        token = os.getenv("CRAWL4AI_TOKEN")
        if not token:
            raise RuntimeError("CRAWL4AI_TOKEN is required when CRAWL4AI_URL is configured")
        request = Request(
            f"{service_url}/md",
            data=json.dumps({"url": url}).encode(),
            headers={"Authorization": f"Bearer {token}", "Content-Type": "application/json"},
            method="POST",
        )
        data = await asyncio.to_thread(_request_json, request)
        markdown = data.get("markdown") or data.get("result", {}).get("markdown")
        if isinstance(markdown, dict):
            markdown = markdown.get("raw_markdown") or markdown.get("fit_markdown")
        if not markdown:
            raise RuntimeError("Crawl4AI service returned no markdown")
        return str(markdown), "crawl4ai-http"

    return await _crawl4ai(url), "crawl4ai-sdk"


def _request_json(request: Request) -> Any:
    with urlopen(request, timeout=90) as response:
        return json.load(response)


async def _crawl4ai(url: str) -> str:
    # The Docker HTTP provider requires no browser SDK in the default environment.
    # Load the optional SDK only when the user selects the in-process fallback.
    from importlib import import_module

    try:
        AsyncWebCrawler = import_module("crawl4ai").AsyncWebCrawler
    except ModuleNotFoundError as exc:
        raise RuntimeError("Configure CRAWL4AI_URL or install the SDK with uv sync --extra browser.") from exc

    async with AsyncWebCrawler() as crawler:
        result = await crawler.arun(url=url)
    if not getattr(result, "success", True):
        raise RuntimeError(getattr(result, "error_message", "Crawl4AI returned no content"))
    markdown = getattr(result, "markdown", "")
    if not markdown:
        raise RuntimeError("Crawl4AI returned an empty page")
    return str(markdown)


def _read_static(url: str) -> str:
    if urlparse(url).scheme not in {"http", "https"}:
        raise ValueError("Only HTTP(S) pages can be read")
    request = Request(url, headers={"User-Agent": "RecoSQL research agent"})
    with urlopen(request, timeout=45) as response:
        body = response.read(5_000_000)
        charset = response.headers.get_content_charset() or "utf-8"
    parser = _TextExtractor()
    parser.feed(body.decode(charset, errors="replace"))
    text = html.unescape("".join(parser.parts))
    text = re.sub(r"[ \t]+", " ", text)
    text = re.sub(r"\n{3,}", "\n\n", text).strip()
    if not text:
        raise RuntimeError("The page contained no readable text")
    return text
