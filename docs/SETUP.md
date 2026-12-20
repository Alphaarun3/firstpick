# FirstPick — setup (API keys + a practice target)

What to have in place before you use FirstPick. It needs **two kinds of model**:

- a **decision model** (ranks *where* to test) — Jev/TypeSafe or Gemini, hosted;
- a **payload model** (suggests *what* to try) — Gemini, DeepSeek, or DeepSeek via Sarvam, or a local model.

You only need a key for the providers you actually switch on in Settings.

---

## 1. Where to create / copy each API key

| Provider | Used for | Create / copy the key at | Notes |
|---|---|---|---|
| **Gemini** | decision + default payload | https://aistudio.google.com/apikey → **Get API key** | Free tier is fine to try it. |
| **Jev / TypeSafe** | decision model (main) | https://console.typesafe.ai → **API Keys** (direct: `console.typesafe.ai/keys`) | Store as `TYPESAFE_API_KEY`. May be invite/waitlist — if you already have a key, just reuse it. |
| **DeepSeek (direct)** | payload model | https://platform.deepseek.com → **API keys** | Endpoint `https://api.deepseek.com/chat/completions`, model `deepseek-chat` (→ `deepseek-flash`). |
| **Sarvam (DeepSeek)** | payload model | https://dashboard.sarvam.ai → **API Keys** (or `indus.sarvam.ai/key-management`) | Endpoint `https://api.sarvam.ai/v2/chat/completions`, model `deepseekv4.1-flash-1017`. `/v2` DeepSeek may need enabling on the key. |

**The key is shown only once at creation** on every dashboard — copy it right then. If you lose it, delete it and make a new one.

### Where the keys go in FirstPick
Open Burp → **FirstPick → Settings**:
- **Decision model** = Jev or Gemini; paste its key in the key field.
- **Payload provider** = `gemini`, or `openai` for DeepSeek/Sarvam/Ollama/MLX.
  - For `openai`: set **Endpoint URL**, **Payload model** (must match the provider's model name **exactly**, or you get a 404), and **Payload API key** (blank for local).
- Keep **Send full request + response** OFF for any hosted model (secrets stay stripped).
- Click **Save**, then **Test decision model** / **Test payload model** → expect "OK".

---


## 2. OWASP Juice Shop (practice target)

With Docker installed, run Juice Shop on your own machine:

```bash
docker run -d --name juice-shop -p 3000:3000 bkimminich/juice-shop
```

- Open it at `http://localhost:3000`.
- Point Burp's proxy at it (browser → Burp on `127.0.0.1:8080`), browse a few pages so FirstPick has proxy history to rank.
- Stop/remove later with: `docker rm -f juice-shop`.

PortSwigger Web Security Academy labs also work — they need an Academy login in the browser, no install.

Only use FirstPick on labs or targets you have written permission to test.

---

## 3. Checklist

- [ ] Decision model key pasted + **Test decision model** = OK
- [ ] Payload provider chosen + **Test payload model** = OK
- [ ] Juice Shop up at `localhost:3000`, Burp proxy catching its traffic
- [ ] Send-raw OFF for hosted models
- [ ] (Local model) your MLX / Ollama server running, its URL set as the Endpoint URL
