"""Step 1: raw HTTP text in, a small Request object out. Also finds every value that could point at an object."""
from __future__ import annotations

import json
import re
from dataclasses import dataclass, field
from urllib.parse import parse_qsl, unquote, urlsplit

UUID = re.compile(r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$", re.I)
NUMBER_FILE = re.compile(r"^\d+(\.[a-z0-9]{1,5})?$", re.I)      # 42 or 42.txt
HEXISH = re.compile(r"^[0-9a-f]{16,}$", re.I)
VERSION = re.compile(r"^v\d+$", re.I)


@dataclass
class Request:
    method: str
    path: str
    query: list
    headers: list
    body: str
    params: list = field(default_factory=list)     # (where, name, value)
    status: int = 0
    response_headers: list = field(default_factory=list)
    response_body: str = ""


def _split(raw: str):
    raw = raw.replace("\r\n", "\n")
    head, _, body = raw.partition("\n\n")
    lines = head.split("\n")
    headers = [tuple(p.strip() for p in ln.split(":", 1)) for ln in lines[1:] if ":" in ln]
    return lines[0], headers, body


def _json_values(value, name=""):
    if isinstance(value, dict):
        for k, v in value.items():
            yield from _json_values(v, f"{name}.{k}" if name else str(k))
    elif isinstance(value, list):
        for v in value[:5]:
            yield from _json_values(v, f"{name}[]")
    elif value is not None and not isinstance(value, bool):
        yield name, str(value)


def parse(raw_request: str, raw_response: str = "") -> Request:
    first, headers, body = _split(raw_request)
    parts = first.split(" ")
    if len(parts) < 2:
        raise ValueError("not an HTTP request")
    url = urlsplit(parts[1])
    query = parse_qsl(url.query, keep_blank_values=True)
    r = Request(parts[0].upper(), url.path or "/", query, headers, body)
    r.params = [("query", k, v) for k, v in query]
    ctype = header(headers, "content-type").lower()
    if "json" in ctype:
        try:
            r.params += [("body", k, v) for k, v in _json_values(json.loads(body))]
        except ValueError:
            pass
    elif "x-www-form-urlencoded" in ctype:
        r.params += [("body", k, v) for k, v in parse_qsl(body.strip(), keep_blank_values=True)]
    elif "multipart/form-data" in ctype:
        for name, filename in re.findall(r'(?i)content-disposition:[^\n]*?\bname="([^"]*)"(?:;\s*filename="([^"]*)")?', body):
            r.params.append(("file" if filename else "body", name, filename))
    elif "xml" in ctype:
        r.params += [("xml", k, v) for k, v in re.findall(r"<([\w:.-]+)[^<>]*>([^<>]+)</\1>", body)]
    if raw_response:
        status_line, r.response_headers, r.response_body = _split(raw_response)
        m = re.search(r"\s(\d{3})(\s|$)", status_line)
        r.status = int(m.group(1)) if m else 0
    return r


def header(headers: list, name: str) -> str:
    return next((v for k, v in headers if k.lower() == name), "")


def cookie_names(r: Request) -> list:
    return [c.split("=", 1)[0].strip() for c in header(r.headers, "cookie").split(";") if "=" in c]


def id_kind(value: str) -> str | None:
    """number / random / name, or None when the value can't point at one object."""
    v = unquote(value).strip()
    if not v or len(v) > 100:
        return None
    if NUMBER_FILE.match(v):
        return "number"
    if UUID.match(v) or HEXISH.match(v):
        return "random"
    if re.match(r"^[\w.@+-]{2,64}$", v):
        return "name"
    return None


def path_ids(path: str) -> list:
    """Only numbers and random IDs count in a path: a plain word there is normally the page name."""
    out = []
    for seg in path.split("/"):
        kind = id_kind(seg)
        if kind in ("number", "random") and not VERSION.match(seg):
            out.append(("path", seg, kind))
    return out


def template(r: Request) -> tuple:
    """Same endpoint, different ID -> same key, so 50 copies of one request are asked about once."""
    segs = ["{id}" if id_kind(s) in ("number", "random") else s for s in r.path.split("/")]
    return r.method, "/".join(segs), tuple(sorted({(w, n) for w, n, _ in r.params}))
