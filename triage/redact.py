"""Step 2: secrets are removed by code BEFORE anything goes to a model. Placeholders keep the meaning:
the model still sees that an email address was there, not whose it was.

This lowers the risk. It can't promise that every secret is found, so client traffic still needs permission
before it goes to a hosted model.
"""
from __future__ import annotations

import html
import re

from .http_parse import Request, header

SECRET_NAME = re.compile(r"(pass(word|wd)?|pwd|secret|token|csrf|xsrf|session|sess(id)?$|api[-_]?key|apikey|auth|otp|jwt|cvv|card)", re.I)

PATTERNS = [
    (re.compile(r"(?i)\b([a-z][a-z0-9+.-]*://)[^/\s:\"'<>?#]+(?:@[^/\s:\"'<>?#]+)?"), r"\1[host]"),
    (re.compile(r"eyJ[\w-]{8,}\.[\w-]{8,}\.[\w-]*"), "[token]"),
    (re.compile(r"-----BEGIN [A-Z ]+-----.*?(-----END [A-Z ]+-----|$)", re.S), "[private key]"),
    (re.compile(r"[\w.+-]+@[\w-]+\.[\w.-]+"), "[email]"),
    (re.compile(r"(?<![\w-])(?:\+\d{1,3}[ -]?)?\d{10}(?![\w-])"), "[phone or long number]"),
    (re.compile(r"(?<!\d)(?:\d[ -]?){13,19}(?!\d)"), "[card or long number]"),
]
NAMED_SECRET = re.compile(
    r"""(?ix)(["']?[\w-]*(?:password|passwd|pwd|secret|token|csrf|api[\s_-]?key|session|otp|cvv)[\w-]*["']?
        \s*(?:[:=]|\bis\b)\s*["']?)([^\s"'<>,;&}]{3,})""")
INPUT_TAG = re.compile(r"<input\b[^>]*>", re.I)
LONG_RANDOM = re.compile(r"\b(?=[A-Za-z0-9_-]*\d)(?=[A-Za-z0-9_-]*[A-Za-z])[A-Za-z0-9_-]{24,}\b")
UUID_ANY = re.compile(r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}", re.I)


def _input_tag(m):
    tag = m.group(0)
    if re.search(r"type\s*=\s*[\"']?password", tag, re.I) or SECRET_NAME.search(tag):
        return re.sub(r"(value\s*=\s*)(\"[^\"]*\"|'[^']*'|[^\s>]+)", r'\1"[secret]"', tag, flags=re.I)
    return tag


def clean_text(text: str) -> str:
    text = INPUT_TAG.sub(_input_tag, text)
    for rx, tag in PATTERNS:
        text = rx.sub(tag, text)
    text = NAMED_SECRET.sub(r"\1[secret]", text)
    return LONG_RANDOM.sub(lambda m: "[id]" if UUID_ANY.fullmatch(m.group(0)) else "[secret]", text)


def clean_value(name: str, value: str) -> str:
    return "[secret]" if SECRET_NAME.search(name) else clean_text(value)[:120]


def page_text(body: str, limit: int) -> str:
    """Keep what a person would read; drop scripts, styles and tags. Field names stay: they say what the data is."""
    body = INPUT_TAG.sub(_input_tag, body)
    body = re.sub(r"(?is)<(script|style|svg|head)\b.*?</\1>", " ", body)
    body = INPUT_TAG.sub(lambda m: " [field %s] " % " ".join(re.findall(r'(?:name|type|value)\s*=\s*["\']?([^"\'\s>]+)', m.group(0))), body)
    body = html.unescape(re.sub(r"<[^>]+>", " ", body))
    return re.sub(r"\s+", " ", clean_text(body)).strip()[:limit]


def clean_path(path: str) -> str:
    return clean_text(path)


def for_model(r: Request, ids: list, body_limit: int = 1500) -> dict:
    """Exactly what leaves this computer. No cookies, no auth headers, no host name."""
    logged_in = any(k.lower() in ("cookie", "authorization") for k, _ in r.headers)
    return {
        "method": r.method,
        "path": clean_path(r.path),
        "parameters": [{"in": w, "name": n, "value": clean_value(n, v)} for w, n, v in r.params[:30]],
        "request_body_type": header(r.headers, "content-type").split(";")[0] or None,
        "values_that_look_like_ids": [{"in": w, "name": n, "type": k} for w, n, k in
                                      [(w, clean_value("", n), k) for w, n, k in ids]],
        "sent_a_cookie_or_login_header": logged_in,
        "response_status": r.status or None,
        "redirects_to": clean_text(header(r.response_headers, "location"))[:200] or None,
        "response_text": page_text(r.response_body.replace(header(r.headers, "host") or "\0", "[host]"), body_limit),
    }
