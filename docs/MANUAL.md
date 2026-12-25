# Manual: run the FirstPick agent in Burp

About 30 minutes, plus the two practice labs.

## 1. See the agent think (no Burp)
```bash
cd firstpick && python3 try_samples.py jev
```
Each line is one request and the bugs worth testing there. Look at the webhook (SSRF), the search (SQL injection) and the
order page (IDOR). Open `triage/questions.py` next to it: those small questions are the whole "brain".

## 2. Add the extension to Burp
1. Build it once: `bash extension/build.sh`.
2. Burp > **Extensions** > **Installed** > **Add** > type **Java** > choose `extension/build/firstpick.jar`.
3. Two tabs appear: **FirstPick** and **FirstPick settings**.

## 3. Set your model (FirstPick settings tab)
1. **Decision model:** jev (needs a TypeSafe key), gemini (needs a Gemini key), or laya (self-hosted: run `bash laya/start.sh`, paste the key from
   `~/.config/firstpick/laya.env` into **Laya API key**).
2. Paste the API key, click **Test connection** (expect "OK: ... answered"), then **Save settings**.
3. **Payload provider** (for Suggest payloads) and **Results folder** are here too. The provider can be `gemini`
   (hosted) or `openai` — any OpenAI-compatible endpoint: a local **MLX** or **Ollama** model on your machine (URL +
   model name, key blank), or hosted **DeepSeek** (URL + `deepseek-chat` + key). A local model keeps everything on
   your machine. "Refine" (a second tidy-up call) is on by default; "Send full request + response" is off by default
   and is meant for a local model only.

## 4. Lab 1: SQL injection
PortSwigger Academy > SQL injection > **SQL injection vulnerability in WHERE clause allowing retrieval of hidden data**.
1. Open the lab in Burp's browser.
2. Burp > Target > right-click the lab's address > **Add to scope**.
3. Use the site like a normal visitor. Open the pages and use every feature.
4. **Before ranking:** look at Proxy history. Write down which request *you* would test first, and for which bug.
5. FirstPick > model **jev** > **Rank proxy history**. Try the **Show** menu too.
6. Click the top row. Read WHAT TO TEST HERE and WHAT THE MODEL SAW.
7. **Send to Repeater**, then test it by hand with your own steps.
8. **Optional:** with the row still selected, click **Suggest payloads**. A text model lists inputs to try for that bug.
   Read them, pick one, and type it into Repeater yourself. Only on this lab, never a real site without permission.
   Each list is saved automatically in the results folder set in Settings; the panel shows the file path.

## 5. Lab 2: SSRF
PortSwigger Academy > SSRF > **Basic SSRF against the local server**.
Same steps. Use the stock check on a product page, or that request won't be in your history.

## 6. Check how it did
| | Lab 1 | Lab 2 |
|---|---|---|
| Requests in history | | |
| Your pick | | |
| Where the agent ranked the real one, and for which bug | | |
| What it got wrong | | |

Note these each time, good or bad: they show where the ranking helps and where it misses.

## If something goes wrong
| You see | Do this |
|---|---|
| Test connection fails | Check the key and model in FirstPick settings |
| No requests | Add the lab to scope, then browse it through Burp |
| check by hand | The model didn't answer. Click the row to read why |
| No key set | Paste it in FirstPick settings and Save |
| the model's rate limit is used up | Free tiers have a per-minute token limit. Wait a minute, or switch model |

Scores move a little between two runs, so a request close to the 0.45 line can change place.
