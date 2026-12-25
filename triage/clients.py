"""The model switch. All of them answer the same questions in the same shape, so the agent doesn't care which runs.

    jev      hosted by TypeSafe        TYPESAFE_API_KEY
    gemini   hosted by Google          GEMINI_API_KEY, model in GEMINI_DECISION_MODEL
    laya     open source, your machine `laya-serve` speaks Jev's API: LAYA_URL, and LAYA_API_KEY if the server has one
"""
from __future__ import annotations

import json
import os
import re
import time
import urllib.error
import urllib.request

GEMINI_URL = "https://generativelanguage.googleapis.com/v1beta/decisions"
JEV_URL = "https://api.typesafe.ai/v1/systemone"
NAMES = ("jev", "gemini", "laya")


class ModelError(RuntimeError):
    pass


class ModelRefused(ModelError):
    """The provider's own filter refused to read the input. That is not a "safe" answer."""


def _post(url: str, body: dict, headers: dict, timeout: float = 60) -> tuple:
    req = urllib.request.Request(url, json.dumps(body).encode(), {"Content-Type": "application/json", **headers})
    for attempt in range(3):
        t0 = time.perf_counter()
        try:
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                raw = resp.read()
            try:
                return json.loads(raw), (time.perf_counter() - t0) * 1000
            except ValueError:
                raise ModelError(f"{url.split('/')[2]} answered, but not with JSON") from None
        except urllib.error.HTTPError as e:            # never print headers: they hold the key
            text = e.read().decode(errors="replace")[:300]
            if e.code in (429, 503) and attempt < 2:
                wait = re.search(r"retry in (\d+)", text)          # free tiers say how long to wait
                time.sleep(min(int(wait.group(1)) + 1, 30) if wait else 2 * (attempt + 1))
                continue
            if e.code == 429:
                raise ModelError("the model's rate limit is used up: wait a minute, or rank fewer requests") from None
            if e.code == 400 and "blocked" in text.lower():
                raise ModelRefused("the provider's filter refused this request") from None
            raise ModelError(f"HTTP {e.code}: {text}") from None
        except (urllib.error.URLError, TimeoutError) as e:
            raise ModelError(f"can't reach {url.split('/')[2]}: {getattr(e, 'reason', e)}") from None


def _key(env: str) -> str:
    if not os.environ.get(env):
        raise ModelError(f"set {env} first")
    return os.environ[env]


def _answer(a: dict) -> dict:
    if a["type"] == "noul":
        return {"type": "noul", "p_true": float(a["noul"])}
    return {"type": "choice", "choice": a["choice"],
            "probabilities": {k: float(v) for k, v in (a.get("probabilities") or {a["choice"]: 1.0}).items()}}


def _flat(questions: dict) -> dict:
    """Jev's yes/no question has no separate true/false text, so it goes into the instructions."""
    out = {}
    for name, q in questions.items():
        q = dict(q)
        if q["type"] == "noul":
            c = q.pop("criteria")
            q["instructions"] += f" Answer true if: {c['true_description']} Answer false if: {c['false_description']}"
        out[name] = q
    return out


def decide(name: str, state: dict, questions: dict, post=_post) -> dict:
    text = json.dumps(state, ensure_ascii=False)
    if name == "gemini":
        model = os.environ.get("GEMINI_DECISION_MODEL", "gemini-decision-1")
        raw, ms = post(GEMINI_URL, {"model": model, "input": text, "questions": questions},
                       {"x-goog-api-key": _key("GEMINI_API_KEY")})
        tokens = raw.get("usage", {}).get("total_input_tokens", 0)
    elif name in ("jev", "laya"):
        if name == "jev":
            url, headers, model = JEV_URL, {"Authorization": f"Bearer {_key('TYPESAFE_API_KEY')}"}, "jev-latest"
        else:
            url, model = os.environ.get("LAYA_URL", "http://127.0.0.1:8900/v1/systemone"), "laya"
            laya_key = os.environ.get("LAYA_API_KEY", "")  # only if laya-serve was started with one
            headers = {"Authorization": f"Bearer {laya_key}"} if laya_key else {}
        body = {"model": model, "state": text, "questions": _flat(questions)}
        # Laya on a CPU takes ~1 s a question, so a full request can need well over a minute.
        raw, ms = post(url, body, headers, timeout=180) if name == "laya" else post(url, body, headers)
        model = raw.get("model", model)
        tokens = raw.get("usage", {}).get("input_tokens", 0)
    else:
        raise ModelError(f"unknown model {name!r}, use one of {', '.join(NAMES)}")
    missing = set(questions) - set(raw.get("answers", {}))
    if missing:
        raise ModelError(f"the model didn't answer: {', '.join(sorted(missing))}")
    return {"model": model, "ms": round(ms), "tokens": tokens,
            "answers": {n: _answer(raw["answers"][n]) for n in questions}}
