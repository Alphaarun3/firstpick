"""The agent: read -> clean -> ask -> score -> rank. It suggests what to test. It never sends a request to the target."""
from __future__ import annotations

import re
from concurrent.futures import ThreadPoolExecutor

from . import clients, features, http_parse, questions, redact, score

STATIC = re.compile(r"\.(js|mjs|css|map|png|jpe?g|gif|svg|ico|webp|woff2?|ttf|eot|mp4|webm)$", re.I)
STAFF_WORDS = re.compile(r"(^|[/_.-])(admin\w*|manage\w*|internal|debug|console|staff|roles?|actuator)([/_.-]|$)", re.I)
TRACKERS = re.compile(r"^(_ga|_gid|_gcl|_fbp|cf_|__cf|AWSALB|lang|locale|theme)", re.I)
ORDER = {"test now": 0, "check by hand": 1, "later": 2, "skip": 3}


def find_ids(r) -> list:
    ids = http_parse.path_ids(r.path)
    for where, name, value in r.params:
        kind = http_parse.id_kind(value)
        if kind and where != "file" and not redact.SECRET_NAME.search(name):
            ids.append((where, name, kind))
    return ids


def inputs(r) -> list:
    """Values a tester could change. Passwords and CSRF tokens are left out."""
    return [(w, n, v) for w, n, v in r.params if not redact.SECRET_NAME.search(n)]


def code_tests(r) -> list:
    """Some signs are facts, so code reads them and no model is asked: (bug type, score, why)."""
    out = []
    if any(w == "file" for w, _, _ in r.params):
        out.append(("File upload", 0.9, "the request uploads a file"))
    if "xml" in http_parse.header(r.headers, "content-type").lower():
        out.append(("XXE", 0.85, "the request body is XML"))
    if "html" in http_parse.header(r.response_headers, "content-type").lower():
        back = [n for _, n, v in inputs(r) if len(v) >= 4 and not v.isdigit() and v in r.response_body]
        if back:
            out.append(("XSS (reflected)", 0.7, f"the page prints back: {', '.join(redact.clean_value('', n) for n in back[:3])}"))
    return out


def code_rule(r, ids: list) -> str | None:
    """Things a rule can answer don't go to the model."""
    if r.method in ("OPTIONS", "HEAD"):
        return f"{r.method} request"
    if STATIC.search(r.path) and not inputs(r):
        return "static file"
    if not ids and not inputs(r) and not STAFF_WORDS.search(r.path):
        return "no value to test"
    return None


def look_at(item: dict, model: str, decide=clients.decide) -> dict:
    out = {"id": item.get("id"), "score": 0.0, "bucket": "skip", "by": "code", "reason": "", "tests": [], "same": []}
    try:
        r = http_parse.parse(item["request"], item.get("response") or "")
    except (ValueError, KeyError) as e:
        return {**out, "bucket": "check by hand", "reason": f"couldn't read it: {e}"}
    out.update(method=r.method, path=item["request"].split(" ", 2)[1])      # shown in Burp only, never sent
    r.params += [("cookie", n, "") for n in item.get("new_cookies", [])]
    ids = find_ids(r)
    rule = code_rule(r, ids)
    ruled = features.by_rules(out["path"], [n for _, n, _ in r.params])
    out.update(feature=features.STATIC if rule == "static file" else ruled or features.OTHER, feature_by="rules")
    if ruled is None and rule != "static file":       # the LLM labels these after ranking, all in one call
        out["endpoint"] = f"{r.method} | {redact.clean_text(r.path)} | {', '.join(dict.fromkeys(n for _, n, _ in r.params))}"
    if rule:
        return {**out, "reason": rule}
    ask = {**questions.ACCESS, **(questions.IDOR if ids else {}), **(questions.VALUES if ids or inputs(r) else {})}
    sent = redact.for_model(r, ids)
    out.update(by="model", sent_to_model=sent)
    found = code_tests(r)
    try:
        d = decide(model, sent, ask)
    except clients.ModelError as e:          # no answer is never "skip"
        return {**out, "bucket": "check by hand", "reason": str(e), "tests": score.tests({}, [], found)}
    has_text = any(http_parse.id_kind(v) not in ("number", "random") for w, _, v in inputs(r) if w != "file")
    tests = score.tests(d["answers"], [k for _, _, k in ids], found, has_text)
    top = tests[0] if tests else {"score": 0.0, "bucket": "skip", "why": "nothing here fits a test well"}
    return {**out, "score": top["score"], "bucket": top["bucket"], "reason": top["why"], "tests": tests,
            "answers": d["answers"], "model": d["model"], "ms": d["ms"], "tokens": d["tokens"]}


def label_features(rows: list, label=features.label) -> str:
    """One text-model call sorts every endpoint the rules couldn't place. On failure they stay in Other."""
    unclear = [r for r in rows if r.get("endpoint")]
    if not unclear:
        return ""
    try:
        got = label([f"{r['id']} | {r['endpoint']}" for r in unclear])
    except clients.ModelError as e:
        for r in unclear:
            r["feature_by"] = f"rules; LLM failed: {e}"
        return f"{len(unclear)} endpoints left in Other: the LLM failed ({e})."
    for r in unclear:
        r.update(feature=got.get(str(r["id"]), features.OTHER), feature_by="LLM")
    return f"{len(unclear)} unclear endpoints sorted by the LLM."


def rank(items: list, model: str, decide=clients.decide, label=features.label) -> list:
    """Ask once per endpoint, then sort. Copies are listed on the row that stands for them."""
    first, copies, cookies_seen = {}, {}, set()
    for i, it in enumerate(items):
        new = []
        try:
            r = http_parse.parse(it["request"])
            key = (it.get("host"), *http_parse.template(r))
            # A cookie travels with every request, so it is looked at once per site, on the first request that has it.
            for name in http_parse.cookie_names(r):
                if not (redact.SECRET_NAME.search(name) or TRACKERS.search(name) or (it.get("host"), name) in cookies_seen):
                    cookies_seen.add((it.get("host"), name))
                    new.append(name)
        except (ValueError, KeyError):
            key = ("unreadable", i)
        if key in first and not new:
            copies[key].append(it.get("id"))
        else:
            if key in first:
                key = (*key, "cookie", *new)
            first[key], copies[key] = {**it, "new_cookies": new}, []
    # A self-hosted Laya on a CPU answers one or two requests at a time; more just queue and time out.
    with ThreadPoolExecutor(2 if model == "laya" else 8) as pool:
        rows = list(pool.map(lambda it: look_at(it, model, decide), first.values()))
    for row, key in zip(rows, first):
        row["same"] = copies[key]
    label_features(rows, label)
    return sorted(rows, key=lambda r: (ORDER[r["bucket"]], -r["score"]))
