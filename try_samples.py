"""python3 try_samples.py [jev|gemini|laya]   Ranks the made-up sample requests, so you can see the agent work without Burp."""
import sys

from tests.samples import SAMPLES, items
from triage import agent

model = sys.argv[1] if len(sys.argv) > 1 else "jev"
rows = agent.rank(items(), model)
missed = extra = 0
for r in rows:
    name, _, _, want = SAMPLES[r["id"]]
    got = {t["name"] for t in r["tests"]}
    miss = sorted((want or set()) - got)
    more = sorted(t["name"] for t in r["tests"] if t["bucket"] == "test now" and t["name"] not in (want or set()))
    missed, extra = missed + len(miss), extra + len(more)
    print(f'{r["bucket"]:14}{name:20} ' + (", ".join(f'{t["name"]} {t["score"]:.2f}' for t in r["tests"]) or r["reason"])
          + (f'   <-- MISSED {", ".join(miss)}' if miss else "") + (f'   (not on my list: {", ".join(more)})' if more else ""))
ms = [r["ms"] for r in rows if "ms" in r]
print(f'\n{model}: {len(ms)} model calls, about {sum(ms) // max(len(ms), 1)} ms each, {sum(r.get("tokens", 0) for r in rows)} tokens. '
      f'Against my own labels: {missed} missed, {extra} extra "test now".')
