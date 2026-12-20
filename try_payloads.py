"""python3 try_payloads.py "<bug>" <sample-name>   One request, text LLM suggests inputs. Needs GEMINI_API_KEY.
Example: python3 try_payloads.py "SQL injection" "category filter" """
import sys

from tests.samples import SAMPLES
from triage import payloads

bug = sys.argv[1] if len(sys.argv) > 1 else "SQL injection"
want = sys.argv[2] if len(sys.argv) > 2 else "category filter"
req, resp = next(((q, s) for n, q, s, _ in SAMPLES if n == want), (None, None))
if not req:
    sys.exit(f"no sample called {want!r}")
out = payloads.suggest(req, bug, resp or "")
print(f'{out["model"]} suggested {len(out["payloads"])} ideas for {bug} on "{want}" ({out["ms"]} ms):\n')
for p in out["payloads"]:
    print(f'  [{p["where"]}] {p["input"]}\n      {p["why"]}')
print("\nReview these by hand. Run them only on a lab or a target you have permission to test.")
