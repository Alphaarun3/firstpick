<p align="center"><img src="docs/logo.png" alt="FirstPick, AI request ranker" width="320"></p>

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
1. **Decision model:** `jev` (TypeSafe, hosted), `gemini` (Google, hosted), or `laya` (self-hosted, on your machine).
2. Paste the API key for your model. For `laya`, that's the key `laya/start.sh` made (see below), or blank if your
   laya-serve has no `LAYA_API_KEY`. Keys are stored by Burp on this machine.
3. Click **Test connection**. You should see "OK: ... answered."
4. **Text models** write payload ideas, test cases and feature labels. Click **Add model…**, start from a preset
   (DeepSeek, Sarvam, Gemini, Ollama, MLX, or any OpenAI-compatible endpoint), give it a name, add its key if it is
   hosted, and click **Test**. Save as many as you like. The FirstPick tab's header has both pickers: **Decision model**
   (jev, gemini, laya) and **Text model** (your saved models, plus **Add model…**), so you can switch without leaving
   the tab. Settings made by older versions become your first saved text model.
5. **Save settings.** Keys you save are stored in plain text in Burp's user config
   (Java preferences under `~/.java/.userPrefs/burp/extensions/`) on this machine. Removing the extension from Burp
   can clear them, so keep your own copy of each key.

## Run Laya locally (optional, no GPU)
Laya is an open-weights decision model that speaks Jev's API, so nothing leaves your machine. It runs on CPU
(it preloads its checkpoints: about 3.5 GB RAM). With Docker installed:

    bash laya/start.sh          # builds the image once, starts it on http://127.0.0.1:8900/v1/systemone

The first start downloads the weights. The server listens on localhost only and needs a random API key, kept in
`~/.config/firstpick/laya.env`: paste it into **Laya API key** in FirstPick settings, keep **Laya server URL** as is,
pick `laya`, then **Test decision model**. Stop it with `docker stop firstpick-laya`.

On a laptop CPU one request takes Laya about 10–20 s (around 1 s per question), so FirstPick sends it two at a time
and waits up to 3 minutes each: ranking 50 different endpoints takes several minutes. Jev or Gemini are much faster.

## Use (in the FirstPick tab)
The tab follows Burp's light or dark theme and its fonts. Across the top: **Target** (in-scope requests or all proxy
history), **Decision model**, the text model, **Rank proxy history**, **Crawl scope**, and the **Assessment** menu. On the left, the
features tree. In the middle, the selected feature's **Requests** and **Test cases**. Below, the selected item.

1. Add your target to Burp's scope and browse the site through Burp. Log in and use every feature.
2. Click **Rank proxy history** (Ctrl+Enter). First it shows what the run will cost, for example *"38 calls to jev,
   1 call to deepseek-chat to sort 12 unclear endpoints"*, with nothing sent yet. Rows appear as answers arrive;
   the button turns into **Cancel ranking**, and cancelling keeps every answer already received.
3. Click a row. **AI notes** says what to test there and why; **Request / Response** shows both like Repeater;
   **Payloads** holds payload ideas. **Send to Repeater** (Ctrl+R) and test by hand. Right-click requests anywhere in
   Burp and choose "Rank selected with FirstPick" to rank just those.

### Crawl scope (for Burp Community)
Burp Community has no crawler, so FirstPick has a small one. Click **Crawl scope**, check the start URLs (your
in-scope sites, or the shortest in-scope page if your scope is a folder), the page limit and the wait between
requests, and click **Crawl**.

What it never does:
- send anything but **GET**, or request a URL outside Burp's target scope;
- follow a link whose words say it changes something: logout, delete, change, update, edit, add, send, save, reset,
  cancel, pay… Words are split at `/ - _ . ? =` and camelCase, so `deleteUser` and `/rest/user/change-password` are
  skipped but `dropdown.js` and `/address` are not;
- submit POST forms or forms with a password or file field, or call non-GET API operations. These are **listed** at
  the end (and in the extension output) for you to test by hand.

Where it finds pages: HTML links and scripts; GET forms, filled with harmless values (`q=test`, numbers `1`);
redirects; robots.txt and sitemap.xml; OpenAPI/Swagger files at the usual places (`/openapi.json`, `/v2/api-docs`…),
whose GET paths it visits; and JavaScript, JSON and source maps, up to 8 MB each: quoted paths like `"/api/Products"`,
API-looking relative paths like `"rest/products"`, lazy-loaded chunks and `sourceMappingURL`. Pages already in your
proxy history are read for links without being requested again.

- Pages that answer 404, 405, 410 or 501 aren't kept. A 405 is listed as "probably POST".
- Numbered or ID-like path parts count as one page: `/product/1`…`/product/500` uses 3 requests, not 500.
- **Crawl as me** starts from the Cookie and Authorization of your latest request to each site, keeps cookies the
  site sets during the crawl, and every 25 requests picks up a newer token you sent from the browser. If many pages
  answer 401/403 it tells you the session may have expired.
- Kept pages appear in **Target → Site map** and are included when you rank; it offers to rank when done.
  **Stop crawl** stops after the current request.

It doesn't run JavaScript or click through the app, so browsing the app yourself still finds more. Use it only on
labs and targets you have permission to test.

**Only new requests are ranked.** Endpoints already in the saved assessment are reused at no cost; the new ones get a
**NEW** label. Tick **Ask again about endpoints already ranked** in the cost dialog to redo everything.

The score is a priority, not the chance of a bug. "Skip" means low priority, not safe. If a model call fails, the row
says **check by hand**, never skip, and the status line says how many calls failed.

### Feature groups
Each endpoint gets a feature: Dashboard, Login & signup, Change password, Profile & account, Add funds, Transfer &
payments, Transactions & orders, Cart, Products & search, Messages & reviews, Files & uploads, Admin, or Other. The
tree shows them like Burp's site map: a folder per feature with its endpoint count, an orange badge for how many to
test now, and how many test cases are done. Click a folder to work on that feature, or an endpoint to jump to it.
Code rules on the path and parameter names decide first; the endpoints they can't place go to the text model together
in one call, as method, path and parameter names only (no values, headers or bodies). If that call fails they stay in
Other and the feature header says why. The words for each feature are in `triage/features.json`, shared with the
Python package: edit them to fit an app, then rebuild. FirstPick doesn't crawl: it groups what is in proxy history.

### Feature test cases (business logic)
Injection bugs are what the ranking finds; logic bugs live in how a feature's steps fit together. Pick a feature and
click **Generate test cases for** it. One call to the text model gets that feature's requests in the order you sent
them, one per endpoint, secrets removed (raw only with **Send full request** on, for a local model). It describes how
the feature works and returns up to 10 test cases. The **Test cases** tab lists them with a progress bar; set the
status with **Pass / Fail / N/A** or the keys **P / F / N**. Selecting one shows its idea, steps to tick off, what a
secure app should do, your notes, and the requests it uses (each with **View** and **Repeater**). Generating again
replaces only the cases you haven't touched. AI-generated: review each one; FirstPick never sends anything.

**Evidence.** In Repeater (or anywhere in Burp), right-click a request and choose **Attach to FirstPick test case…**.
Pick the case, add a note, optionally set Pass or Fail, and the request and response are saved on that case's
**Evidence** tab.

### Saved assessment and the AI call log
Burp Community can't save projects, and model calls cost money, so FirstPick keeps the whole assessment itself:
ranked requests with their responses, every AI answer, payload ideas, test cases, statuses, notes, ticked steps,
evidence and the call log. It saves after every change to `firstpick-assessment.json` in the results folder and
brings it back when Burp or the extension starts again, with no model calls. **Assessment → Export…** writes a copy
to a file you choose, **Import…** opens one (it replaces the current assessment), and **New assessment…** clears it.
Responses over 3 MB are saved without their body. The file holds full requests and responses, cookies and tokens
included: it is written owner-only, so keep exports private too.

**Assessment → AI call log…** lists every model call: time, model, what it was for, how long it took, tokens in and
out (where the provider reports them) and the result, with totals per model. Use it with your provider's prices to
see what an assessment cost.

## Suggest payloads (optional)
Select a row and click **Suggest payloads** (pick the bug type if the row has several). A **text model** reads the
request and lists inputs to try in the **Payloads** tab; pick one and click **Open in Repeater with this payload** to
open Repeater with that payload already inserted into the parameter (URL/body values are URL-encoded for you). FirstPick never sends the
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

Saved text models work the same way as in the extension. Keys are never written to disk: each saved model names
the environment variable that holds its key. The list is in `~/.config/firstpick/text_models.json` (owner-only);
`FIRSTPICK_TEXT_MODEL=<name>` picks one for a single run.

    python3 -m triage.textmodels add DeepSeek --provider openai --model deepseek-chat \
        --url https://api.deepseek.com/chat/completions --key-env DEEPSEEK_API_KEY
    python3 -m triage.textmodels list        # * marks the active one
    python3 -m triage.textmodels use DeepSeek
    python3 -m triage.textmodels test        # one tiny call to check it answers

With nothing saved, it uses Gemini (`PAYLOAD_MODEL`, key in `GEMINI_API_KEY`), as before.

The extension does not use the Python; it's for development and testing only.

Not made or endorsed by PortSwigger. Burp Suite is their product.

## Setup and license

API keys and a practice target (OWASP Juice Shop): [docs/SETUP.md](docs/SETUP.md). Step-by-step use: [docs/MANUAL.md](docs/MANUAL.md).

MIT licensed, see [LICENSE](LICENSE). Only use FirstPick on labs or targets you have written permission to test.
