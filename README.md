# FirstPick: what should I test first?

A Burp Suite extension with an AI agent. It reads your proxy history and says, for each request, **which bugs are
worth testing for**, best first. You do the testing. It never sends a request to the target.

**Use it only on labs, or on apps you have written permission to test.**

Everything runs inside the extension — pick the model and paste your API key in the **FirstPick settings** tab.
No separate server or terminal.

## Bug types
| Decided by | Types |
|---|---|
| The model's answers | SQL injection, SSRF, command injection, path traversal, template injection (SSTI), IDOR, broken access control, stored XSS, open redirect |
| Code, no AI | file upload, XXE (XML body), reflected XSS (the page prints the value back) |

Not covered: CSRF, CORS, request smuggling, JWT, login/session bugs, race conditions, DOM XSS, business logic. Cookies
aren't tested. Command injection is often invisible from outside, so a low score proves nothing.

## Install
Needs Burp Suite (Community or Professional) and, to build, a JDK 17+.

    bash extension/build.sh                 # makes extension/build/firstpick.jar

In Burp: **Extensions > Installed > Add > Java >** choose `firstpick.jar`. Two tabs appear: **FirstPick** and **FirstPick settings**.

## Set up (in the FirstPick settings tab)
1. **Decision model:** `jev` (TypeSafe, hosted), `gemini` (Google, hosted), or `laya` (self-hosted, no key).
2. Paste the API key for your model. Keys are stored by Burp on this machine.
3. Click **Test connection**. You should see "OK: ... answered."
4. **Save settings.** Keys you save are stored in plain text in Burp's user config
   (`~/.BurpSuite/UserConfig*.json`) on this machine — the same place Burp keeps its own settings.

## Use (in the FirstPick tab)
1. Set your target scope in Burp and browse the site through Burp.
2. **Rank proxy history.** Each request shows what to test for, best first. The **Show** menu filters by bug type.
3. Click a row to read WHAT TO TEST HERE, the model's answers, and exactly what it was shown (secrets removed).
4. **Send to Repeater**, then test by hand with your own steps. Right-click any requests and "Rank selected with FirstPick" also works.

The score is a priority, not the chance of a bug. "Skip" means low priority, not safe. If the model can't answer, the
row says **check by hand**, never skip.

## Suggest payloads (optional)
Select a row and click **Suggest payloads**. A **text model** reads the request and lists inputs to try. Each idea
loads into the **Payload** box; pick one and click **Send to Repeater with payload** to open Repeater with that
payload already inserted into the parameter (URL/body values are URL-encoded for you). FirstPick never sends the
request — you review and send it in Repeater.

**Choose the text model in Settings → Payload provider:**

| Provider | Where it runs | Settings |
|---|---|---|
| `gemini` | Google, hosted | model `gemini-3.5-flash-lite`, uses the Gemini key |
| `openai` → MLX | local on your Mac | URL `http://<mac-ip>:8080/v1/chat/completions`, model e.g. `mlx-community/Llama-3.2-3B-Instruct-4bit`, key blank |
| `openai` → Ollama | local | URL `http://localhost:11434/v1/chat/completions`, model e.g. `llama3.2:3b`, key blank |
| `openai` → DeepSeek | DeepSeek, hosted | URL `https://api.deepseek.com/chat/completions`, model `deepseek-chat` (→ `deepseek-flash`), needs a key |
| `openai` → Sarvam (DeepSeek) | Sarvam, hosted | URL `https://api.sarvam.ai/v2/chat/completions`, model `deepseekv4.1-flash-1017`, Sarvam key (sent as Bearer; `/v2` DeepSeek may need enabling on the key) |

`openai` means any OpenAI-compatible `/v1/chat/completions` endpoint. A local model (MLX/Ollama) keeps everything on
your machine — no key, nothing leaves it. You can host the model on one machine (e.g. a Mac) and point Burp at it from
another over the LAN; bind the server to `0.0.0.0` and use the host's IP in the URL.

- **Refine (Settings):** on by default — a second call keeps and tidies the candidates most likely to work. Turn it off for one call.
- **Send full request + response (Settings):** off by default. On, it sends the raw request and response (no stripping) — **for a local model only**, since nothing leaves your machine. Leave it off for any hosted model (Gemini/DeepSeek), which then gets the request with secrets removed plus the response body.
- **Labs and authorised targets only.** The ideas are **AI-generated: review each one.** FirstPick never runs them.
- The wording each call is given is in the **Payload prompt** and **Refine prompt** boxes in Settings — edit them to match how you test.
- Every list is **saved** to the results folder (set in Settings; default `~/FirstPick-results`).

## For developers
The same engine is also a small Python package (`triage/`, `server.py`), handy for showing the design without Burp:

    python3 try_samples.py jev              # rank made-up requests
    python3 try_payloads.py "SSRF" webhook  # one payload suggestion
    python3 -m unittest discover -s tests -t .

The extension does not use the Python; it's for development and testing only.

Not made or endorsed by PortSwigger. Burp Suite is their product.

## Setup and license

API keys and a practice target (OWASP Juice Shop): [docs/SETUP.md](docs/SETUP.md). Step-by-step use: [docs/MANUAL.md](docs/MANUAL.md).

MIT licensed, see [LICENSE](LICENSE). Only use FirstPick on labs or targets you have written permission to test.
