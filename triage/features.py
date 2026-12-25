"""Group endpoints into app features (Dashboard, Change password, Add funds, Transactions...).

Same rules as the extension (Features.java): both read features.json. Code rules on the path and parameter names
decide first; an endpoint they can't place gets one extra choice question in the model call it already makes.
"""
from __future__ import annotations

import json
import re
from pathlib import Path

_DATA = json.loads((Path(__file__).with_name("features.json")).read_text(encoding="utf-8"))
OTHER = _DATA["other"]
STATIC = _DATA["static"]          # set by the static-file code rule, never offered to the model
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


def key(feature: str) -> str:
    return words_of(feature).replace(" ", "_")


def question() -> dict:
    return {"type": "choice", "instructions": "Which feature of the web application does this request belong to?",
            "criteria": {key(f): f"{f}: {covers}." for f, covers in ALL.items()}}


def from_answer(answer: dict | None) -> str:
    """The model's pick, or Other when it is less than half sure: a wrong group hides an endpoint, Other doesn't."""
    if not answer or not answer.get("choice"):
        return OTHER
    if answer.get("probabilities", {}).get(answer["choice"], 0) < 0.5:
        return OTHER
    return next((f for f in ALL if key(f) == answer["choice"]), OTHER)
