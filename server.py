"""The agent as a local service for the Burp extension.

    python3 server.py                 http://127.0.0.1:8777
    GET  /health    decision models, saved text model names and the active one (never keys)
    POST /triage    {"model": "jev", "items": [{"id": 1, "host": "...", "request": "raw HTTP", "response": "raw HTTP"}]}
    POST /payloads  {"bug": "SSRF", "request": "raw HTTP", "response": "raw HTTP", "text_model": "DeepSeek"}
                    one request, a text model suggests inputs; text_model is optional (default: the active one)

It listens on this computer only, and refuses calls that come from a web page (they carry an Origin header, or the
wrong Host): the pages you test in your browser must not be able to use it.
"""
import argparse
import json
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from triage import agent, clients, payloads, textmodels

MAX_BODY, MAX_ITEMS = 60_000_000, 1000


class Handler(BaseHTTPRequestHandler):
    def reply(self, code, obj):
        data = json.dumps(obj, ensure_ascii=False).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def allowed(self):
        port = self.server.server_address[1]
        if self.headers.get("Origin") or self.headers.get("Host") not in (f"127.0.0.1:{port}", f"localhost:{port}"):
            self.reply(403, {"error": "local tools only"})
            return False
        return True

    def do_GET(self):
        if self.allowed():
            if self.path != "/health":
                return self.reply(404, {"error": "not found"})
            try:
                saved, active = textmodels.load()
                text = {"text_models": [m.name for m in saved], "active_text_model": active}
            except clients.ModelError as e:
                text = {"text_models_error": str(e)}
            self.reply(200, {"ok": True, "models": clients.NAMES, **text})

    def do_POST(self):
        if not self.allowed():
            return
        if self.path not in ("/triage", "/payloads"):
            return self.reply(404, {"error": "not found"})
        if "application/json" not in (self.headers.get("Content-Type") or ""):
            return self.reply(415, {"error": "send JSON"})
        try:
            n = int(self.headers.get("Content-Length") or 0)
            if not 0 < n <= MAX_BODY:
                return self.reply(413, {"error": "too much data, select fewer requests"})
            body = json.loads(self.rfile.read(n))
        except (ValueError, TypeError) as e:
            return self.reply(400, {"error": f"bad input: {e}"})
        if not isinstance(body, dict):
            return self.reply(400, {"error": "send a JSON object"})
        if self.path == "/payloads":
            return self.payloads(body)
        try:
            items, model = body["items"], body.get("model", "jev")
            if not isinstance(items, list) or not all(isinstance(i, dict) for i in items):
                raise ValueError("items must be a list of requests")
        except (KeyError, TypeError, ValueError) as e:
            return self.reply(400, {"error": f"bad input: {e}"})
        if model not in clients.NAMES:
            return self.reply(400, {"error": f"model must be one of {', '.join(clients.NAMES)}"})
        if len(items) > MAX_ITEMS:
            return self.reply(400, {"error": f"{len(items)} requests; the limit is {MAX_ITEMS}. Set a scope first."})
        rows = agent.rank(items, model)
        self.reply(200, {"model": model, "received": len(items), "endpoints": len(rows),
                         "asked_model": sum(r["by"] == "model" for r in rows),
                         "tokens": sum(r.get("tokens", 0) for r in rows), "rows": rows})

    def payloads(self, body):
        request = body.get("request")
        if not isinstance(request, str) or not request.strip():
            return self.reply(400, {"error": "request (raw HTTP) is required"})
        try:
            model = None
            name = body.get("text_model")
            if name is not None and not isinstance(name, str):
                return self.reply(400, {"error": "text_model must be the name of a saved text model"})
            if name:
                saved, _ = textmodels.load()
                model = next((m for m in saved if m.name == name), None)
                if model is None:
                    return self.reply(400, {"error": "no saved text model with that name"})
            result = payloads.suggest(request, str(body.get("bug", "")), str(body.get("response", "")), model=model)
        except clients.ModelRefused:
            return self.reply(502, {"error": "the model declined to answer for this request"})
        except clients.ModelError as e:
            return self.reply(502, {"error": str(e)})
        self.reply(200, result)

    def log_message(self, fmt, *args):
        print(self.command, self.path.split("?")[0], args[1] if len(args) > 1 else "")


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=8777)
    port = ap.parse_args().port
    print(f"Agent ready on http://127.0.0.1:{port}  (Ctrl+C to stop)", flush=True)
    ThreadingHTTPServer(("127.0.0.1", port), Handler).serve_forever()
