"""Group endpoints into app features (Dashboard, Change password, Add funds, Transactions...).

Same rules as the extension (Features.java): both read features.json. Code rules on the path and parameter names
decide first; the endpoints they can't place go to the text model together in one call (label).
"""
from __future__ import annotations

import json
import re
from pathlib import Path

_DATA = json.loads((Path(__file__).with_name("features.json")).read_text(encoding="utf-8"))
OTHER = _DATA["other"]
STATIC = _DATA["static"]          # set by the static-file code rule, never offered to the LLM
ALL = {r["feature"]: r["covers"] for r in _DATA["rules"]} | {OTHER: "anything else"}


def _words(alternatives: list) -> re.Pattern | None:
    if not alternatives:
        return None
    return re.compile(r"(^| )(" + "|".join(map(re.escape, alternatives)) + r")s?( |$)")


PATH_RULES = {r["feature"]: p for r in _DATA["rules"] if (p := _words(r["path"]))}
PARAM_RULES = {r["feature"]: p for r in _DATA["rules"] if (p := _words(r["params"]))}
_SKIP_SEGMENT = re.compile(r"\d+|v\d+|api|rest|[0-9a-f-]{16,}")


def words_of(s: str | None) -> str:
    """"/rest/user/changePassword" -> "rest user change password"."""
    if not s:
        return ""
    s = re.sub(r"\?.*$", "", s)
    s = re.sub(r"([a-z0-9])([A-Z])", r"\1 \2", s)
    return re.sub(r" +", " ", re.sub(r"[^A-Za-z0-9]+", " ", s).lower().strip())


def by_rules(path: str, param_names) -> str | None:
    """The feature the rules give, or None. The path decides first, read from its last segment back."""
    for seg in reversed(re.sub(r"\?.*$", "", path or "").split("/")):
        w = words_of(seg)
        if not w or _SKIP_SEGMENT.fullmatch(w):
            continue
        for feature, pat in PATH_RULES.items():
            if pat.search(w):
                return feature
    names = " ".join(words_of(n) for n in (param_names or []))
    if "Change password" in PARAM_RULES and PARAM_RULES["Change password"].search(names):
        return "Change password"           # "new/current password" beside it is a change; alone it is a login
    for feature in ALL:
        pat = PARAM_RULES.get(feature)
        if pat and feature != "Change password" and pat.search(names):
            return feature
    return "Dashboard" if not words_of(path) else None


LABEL_PROMPT = Path(__file__).with_name("feature_label_prompt.txt")
GEMINI_GEN = "https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent"


def label(lines: list, post=None, model: str | None = None) -> dict:
    """Endpoints the rules can't place go to the text model together, 150 per call, not one call each.
    Each line is "id | METHOD | path | parameter names": no values. Returns {id: feature}; unknown names become Other."""
    from . import clients, payloads                       # late import: payloads imports agent, which imports us
    post = post or clients._post
    model = model or payloads.DEFAULT_MODEL
    feats = "\n".join(f"- {f}: {c}" for f, c in ALL.items())
    out = {}
    for i in range(0, len(lines), 150):
        prompt = LABEL_PROMPT.read_text().replace("$features", feats).replace("$endpoints", "\n".join(lines[i:i + 150]))
        body = {"contents": [{"role": "user", "parts": [{"text": prompt}]}],
                "generationConfig": {"responseMimeType": "application/json", "temperature": 0.2}}
        raw, _ = post(GEMINI_GEN.format(model=model), body, {"x-goog-api-key": clients._key("GEMINI_API_KEY")})
        try:
            got = json.loads(raw["candidates"][0]["content"]["parts"][0]["text"])["features"]
            out.update({str(k).strip(): (str(v).strip() if str(v).strip() in ALL else OTHER) for k, v in got.items()})
        except (KeyError, IndexError, ValueError, TypeError, AttributeError):
            raise clients.ModelError("the model's answer could not be read") from None
    return out
