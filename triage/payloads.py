"""Optional second stage: a TEXT LLM suggests inputs to try on one request the tester picked.

The decision model (Jev/Laya) decides WHERE to test; this suggests WHAT to try. It is separate on purpose:
- It runs only when the tester asks, for one request, not across the whole history.
- The ideas come from the model and must be reviewed by hand. The tool never sends them anywhere.
- Use it only on labs or targets you have written permission to test: the real parameter values are sent to the model.

The instructions live in `payload_prompt.txt` so the tester owns the wording. FirstPick ships no payloads of its own.
"""
from __future__ import annotations

import json
import os
import re
import time
from pathlib import Path

from . import agent, clients, http_parse, redact, textmodels

SAVE_DIR = Path(os.environ.get("FIRSTPICK_RESULTS", Path(__file__).resolve().parent.parent / "results"))

PROMPT_FILE = Path(__file__).with_name("payload_prompt.txt")
DEFAULT_MODEL = os.environ.get("PAYLOAD_MODEL", "gemini-3.5-flash-lite")   # the default text model (see textmodels)


def _prompt(bug: str, request: dict) -> str:
    text = PROMPT_FILE.read_text()
    params = ", ".join(p.get("name", "") for p in request.get("parameters", [])) or "(none)"
    return (text.replace("$params", params)
                .replace("$request", json.dumps(request, ensure_ascii=False))
                .replace("$bug", bug))


def suggest(request: str, bug: str, response: str = "", post=clients._post, model: "textmodels.TextModel | None" = None) -> dict:
    """Returns {"model": ..., "payloads": [{"where","input","why"}]}. Raises clients.ModelError on failure.
    Uses the active saved text model unless one is given."""
    if not bug:
        raise clients.ModelError("no bug type was chosen for this request")
    r = http_parse.parse(request, response or "")
    view = redact.for_model(r, agent.find_ids(r))      # same cleaning as the ranking step: secrets removed
    t0 = time.perf_counter()
    text, used = textmodels.ask(_prompt(bug, view), 0.4, model, post)
    ms = (time.perf_counter() - t0) * 1000
    model = used.model
    try:
        data = json.loads(text)
    except (KeyError, IndexError, ValueError, TypeError):
        raise clients.ModelError("the model's answer could not be read") from None
    items = data.get("payloads", []) if isinstance(data, dict) else data if isinstance(data, list) else []
    if not isinstance(items, list):
        raise clients.ModelError("the model's answer could not be read")
    out = []
    for it in items[:8]:
        if isinstance(it, dict) and it.get("input"):
            out.append({"where": str(it.get("where", ""))[:80], "input": str(it["input"])[:300],
                        "why": str(it.get("why", ""))[:200]})
    result = {"model": model, "ms": round(ms), "bug": bug, "payloads": out}
    result["saved_to"] = _save(bug, r, view, result)
    return result


def _slug(text: str) -> str:
    return re.sub(r"[^a-z0-9]+", "-", text.lower()).strip("-")[:40] or "x"


def _save(bug: str, r, view: dict, result: dict) -> str | None:
    """Write every generated list to its own file in results/ (git-ignored). Never raises: saving must not
    stop the tester getting the list."""
    try:
        SAVE_DIR.mkdir(exist_ok=True)
        host = next((v for k, v in r.headers if k.lower() == "host"), "target")
        stamp = time.strftime("%Y%m%d-%H%M%S")
        path = SAVE_DIR / f"payloads-{_slug(host)}-{_slug(bug)}-{stamp}.txt"
        lines = [f"# FirstPick payload ideas", f"# {time.strftime('%Y-%m-%d %H:%M:%S')}  host {host}  bug {bug}  model {result['model']}",
                 f"# {r.method} {r.path}",
                 "# AI-generated. Review each one. Run only on a lab or a target you have written permission to test.", ""]
        for p in result["payloads"]:
            lines += [f"[{p['where']}]  {p['input']}", f"    {p['why']}", ""]
        lines += ["# exactly what was sent to the model (secrets removed):", json.dumps(view, ensure_ascii=False, indent=1)]
        path.write_text("\n".join(lines))
        return str(path)
    except OSError:
        return None
