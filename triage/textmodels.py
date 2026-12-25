"""Saved text models: the model that writes payload ideas and sorts unclear endpoints into features.

Mirrors the extension's saved text models. Several can be saved; one is active. Each is Gemini or any
OpenAI-compatible chat endpoint (DeepSeek, Sarvam, Ollama, MLX...).

Keys are never written to disk here: a saved model names the environment variable that holds its key
(for example DEEPSEEK_API_KEY). The list lives in ~/.config/firstpick/text_models.json (owner-only), or in
$FIRSTPICK_CONFIG/text_models.json. $FIRSTPICK_TEXT_MODEL picks the active one for a single run.

    python3 -m triage.textmodels list
    python3 -m triage.textmodels add DeepSeek --provider openai --model deepseek-chat \\
        --url https://api.deepseek.com/chat/completions --key-env DEEPSEEK_API_KEY
    python3 -m triage.textmodels use DeepSeek
    python3 -m triage.textmodels test
    python3 -m triage.textmodels remove DeepSeek
"""
from __future__ import annotations

import argparse
import json
import os
import ipaddress
import re
import urllib.parse
import sys
import tempfile
from dataclasses import asdict, dataclass
from pathlib import Path

from . import clients

GEMINI_GEN = "https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent"
PROVIDERS = ("gemini", "openai")
_ENV_NAME = re.compile(r"^[A-Z_][A-Z0-9_]{0,63}$")


@dataclass(frozen=True)
class TextModel:
    name: str
    provider: str          # gemini | openai
    model: str
    url: str = ""          # openai only
    key_env: str = ""      # name of the environment variable with the key; blank = no key (local model)

    @property
    def local(self) -> bool:
        return self.provider == "openai" and is_local_url(self.url)


def is_local_url(url: str) -> bool:
    """True only for http(s) URLs whose host is this machine or a private address, written as an IP or as
    "localhost" (same rule as the extension). localhost.evil.example, 10.evil.example and user@host are not local."""
    try:
        u = urllib.parse.urlsplit(url.strip())
        if u.scheme.lower() not in ("http", "https") or "@" in u.netloc or not u.hostname:
            return False
        h = u.hostname.lower()
        if h == "localhost":
            return True
        a = ipaddress.ip_address(h)          # a name, not an address, raises: never resolve it
        return a.is_loopback or a.is_private and not a.is_link_local or a.is_unspecified
    except ValueError:
        return False


def _dir() -> Path:
    return Path(os.environ.get("FIRSTPICK_CONFIG") or Path.home() / ".config" / "firstpick")


def path() -> Path:
    return _dir() / "text_models.json"


def default() -> TextModel:
    """What the package used before saved models: Gemini, model from $PAYLOAD_MODEL."""
    m = os.environ.get("PAYLOAD_MODEL", "gemini-3.5-flash-lite")
    return TextModel(m, "gemini", m, "", "GEMINI_API_KEY")


def check(t: TextModel) -> TextModel:
    """Refuse a model that can't work, before it is saved or used."""
    if not t.name.strip() or len(t.name) > 80:
        raise ValueError("give the model a name (at most 80 characters)")
    if t.provider not in PROVIDERS:
        raise ValueError(f"provider must be one of {', '.join(PROVIDERS)}")
    if not t.model.strip():
        raise ValueError("enter the model name exactly as the provider spells it")
    if t.provider == "openai" and not re.match(r"^https?://[^\s/]+", t.url):
        raise ValueError("an openai model needs its endpoint URL (http:// or https://)")
    if t.key_env and not _ENV_NAME.match(t.key_env):
        raise ValueError("--key-env is the NAME of an environment variable, like DEEPSEEK_API_KEY, not the key itself")
    return t


def load() -> tuple[list[TextModel], str]:
    """(saved models, active name). With no file, the old default is the one model."""
    try:
        data = json.loads(path().read_text())
        models = [check(TextModel(str(m["name"]), str(m["provider"]), str(m["model"]),
                                  str(m.get("url", "")), str(m.get("key_env", ""))))
                  for m in data.get("models", [])]
        active = str(data.get("active", ""))
    except FileNotFoundError:
        models, active = [], ""
    except (ValueError, KeyError, TypeError, AttributeError) as e:
        raise clients.ModelError(f"{path()} can't be read ({e}); fix or delete it") from None
    seen: set[str] = set()
    models = [m for m in models if not (m.name in seen or seen.add(m.name))]     # hand-edited duplicates: keep the first
    if not models:
        models = [default()]
    if active not in {m.name for m in models}:
        active = models[0].name
    return models, active


def save(models: list[TextModel], active: str) -> None:
    """Write the list owner-only, atomically, so a crash never leaves half a file."""
    d = _dir()
    d.mkdir(parents=True, exist_ok=True)
    data = {"active": active, "models": [asdict(check(m)) for m in models]}
    fd, tmp = tempfile.mkstemp(dir=d, prefix=".text_models-", suffix=".json")
    try:
        with os.fdopen(fd, "w") as f:
            json.dump(data, f, indent=1)
        os.chmod(tmp, 0o600)
        os.replace(tmp, path())
    except BaseException:
        Path(tmp).unlink(missing_ok=True)
        raise


def active() -> TextModel:
    models, name = load()
    want = os.environ.get("FIRSTPICK_TEXT_MODEL") or name
    for m in models:
        if m.name == want:
            return m
    raise clients.ModelError(f"no saved text model called {want!r}; see: python3 -m triage.textmodels list")


def add(t: TextModel, make_active: bool = True) -> None:
    models, name = load()
    check(t)
    if any(m.name == t.name for m in models):
        raise ValueError(f"there is already a text model called {t.name!r}")
    save(models + [t], t.name if make_active else name)


def use(name: str) -> None:
    models, _ = load()
    if name not in {m.name for m in models}:
        raise ValueError(f"no saved text model called {name!r}")
    save(models, name)


def remove(name: str) -> None:
    models, cur = load()
    if name not in {m.name for m in models}:
        raise ValueError(f"no saved text model called {name!r}")
    if len(models) == 1:
        raise ValueError("keep at least one text model")
    rest = [m for m in models if m.name != name]
    save(rest, rest[0].name if cur == name else cur)


def _key(t: TextModel) -> str:
    env = t.key_env or ("GEMINI_API_KEY" if t.provider == "gemini" else "")
    return clients._key(env) if env else ""


def _json_text(text: str) -> str:
    """Chat models often wrap JSON in ``` fences or a sentence: keep the JSON part."""
    fence = re.search(r"```(?:json)?\s*(.*?)```", text, re.S)
    if fence:
        text = fence.group(1)
    start = min([i for i in (text.find("{"), text.find("[")) if i >= 0], default=-1)
    if start < 0:
        return text.strip()
    end = max(text.rfind("}"), text.rfind("]"))         # drop a sentence after the JSON too, as the extension does
    return text[start:end + 1].strip() if end > start else text[start:].strip()


def ask(prompt: str, temperature: float = 0.3, model: TextModel | None = None, post=clients._post) -> tuple[str, TextModel]:
    """Send one prompt to the text model (the active one unless given). Returns (JSON text of the answer, model)."""
    t = model or active()
    if t.provider == "gemini":
        body = {"contents": [{"role": "user", "parts": [{"text": prompt}]}],
                "generationConfig": {"responseMimeType": "application/json", "temperature": temperature}}
        raw, _ = post(GEMINI_GEN.format(model=t.model), body, {"x-goog-api-key": _key(t)})
        try:
            text = raw["candidates"][0]["content"]["parts"][0]["text"]
        except (KeyError, IndexError, TypeError):
            raise clients.ModelError("the model's answer could not be read") from None
    else:
        key = _key(t)
        body = {"model": t.model, "temperature": temperature, "stream": False,
                "messages": [{"role": "user", "content": prompt}]}
        raw, _ = post(t.url, body, {"Authorization": f"Bearer {key}"} if key else {}, timeout=180 if t.local else 60)
        try:
            text = raw["choices"][0]["message"]["content"]
        except (KeyError, IndexError, TypeError):
            raise clients.ModelError("the model's answer could not be read") from None
    return _json_text(str(text)), t


def _main(argv=None) -> int:
    p = argparse.ArgumentParser(prog="python3 -m triage.textmodels", description="Saved text models for FirstPick.")
    sub = p.add_subparsers(dest="cmd", required=True)
    sub.add_parser("list")
    a = sub.add_parser("add")
    a.add_argument("name")
    a.add_argument("--provider", choices=PROVIDERS, required=True)
    a.add_argument("--model", required=True)
    a.add_argument("--url", default="")
    a.add_argument("--key-env", default="", help="NAME of the environment variable holding the key (blank for local)")
    a.add_argument("--keep-active", action="store_true", help="add it without switching to it")
    for c in ("use", "remove"):
        sub.add_parser(c).add_argument("name")
    sub.add_parser("test").add_argument("name", nargs="?")
    args = p.parse_args(argv)
    try:
        if args.cmd == "list":
            models, _ = load()
            cur = active().name
            for m in models:
                where = "Gemini" if m.provider == "gemini" else ("your network " if m.local else "") + m.url
                key = f"key from ${m.key_env}" if m.key_env else "no key"
                print(f"{'*' if m.name == cur else ' '} {m.name:<24} {m.model:<32} {where}  ({key})")
            if not path().exists():
                print(f"(nothing saved yet: this is the default. Saved list: {path()})")
        elif args.cmd == "add":
            add(TextModel(args.name, args.provider, args.model, args.url, args.key_env), not args.keep_active)
            print(f"Added {args.name}" + ("" if args.keep_active else " and made it the text model") + ".")
        elif args.cmd == "use":
            use(args.name)
            print(f"Text model: {args.name}.")
        elif args.cmd == "remove":
            remove(args.name)
            print(f"Removed {args.name}.")
        elif args.cmd == "test":
            models, _ = load()
            t = next((m for m in models if m.name == args.name), None) if args.name else active()
            if t is None:
                raise ValueError(f"no saved text model called {args.name!r}")
            text, _ = ask('Answer with JSON only: {"ok": true}', 0, t)
            json.loads(text)
            print(f"OK: {t.name} ({t.model}) answered.")
    except (ValueError, clients.ModelError) as e:
        print(f"error: {e}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(_main())
