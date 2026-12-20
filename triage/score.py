"""Step 4: answers -> one score per bug type -> a bucket. The numbers are a first guess, tuned on labelled requests.
A score says how well the request fits that kind of test. It is NOT the chance that a bug exists."""

ACTION_WEIGHT = {"delete": 1.0, "change": 0.95, "read": 0.85}
# A random ID is harder to guess, so it waits a little. It never drops a request: a random ID can leak elsewhere.
ID_WEIGHT = {"number": 1.0, "name": 0.95, "random": 0.85}
# Almost every value reaches a database, so without this every request would say "test now" for SQL injection.
# Text (search, filter, sort, login, cookie) goes first. A request with only plain record IDs waits for "later".
SQL_ONLY_IDS = 0.5
TEST_NOW, TEST_LATER = 0.45, 0.15

# bug type -> (the question behind it, what "yes" means). Weight below 1 = wait behind the more serious ones.
FROM_ANSWER = {
    "SQL injection": ("db_lookup", "a value is used in a database lookup", 0.85),
    "SSRF": ("fetches_url", "the server calls an address from the request", 1.0),
    "Command injection": ("runs_command", "the server seems to run a system tool with a value", 1.0),
    "Path traversal": ("opens_file", "a value names a file the server opens", 0.9),
    "Template injection (SSTI)": ("fills_template", "user text is rendered as a template", 0.9),
    "Open redirect": ("sends_browser_on", "a value decides the next page", 0.6),
    "XSS (stored)": ("shown_to_others", "saved text is shown to other people", 0.75),
    "Broken access control": ("staff_only", "looks like a staff-only function", 0.95),
}


def idor(answers: dict, id_kinds: list) -> float:
    owner = answers["owner"]["probabilities"].get("one_user", 0.0)
    acts = answers["action"]["probabilities"]
    action = sum(ACTION_WEIGHT.get(a, 0.85) * p for a, p in acts.items()) / (sum(acts.values()) or 1.0)
    kind = max((ID_WEIGHT[k] for k in id_kinds), default=0.0)
    return owner * answers["picks_object"]["p_true"] * action * (0.6 + 0.4 * answers["private_data"]["p_true"]) * kind


def bucket(s: float) -> str:
    return "test now" if s >= TEST_NOW else "later" if s >= TEST_LATER else "skip"


def tests(answers: dict, id_kinds: list, from_code: list, has_text: bool = True) -> list:
    """Every bug type that reached "later" or higher, best first."""
    out = [{"name": n, "score": s, "why": w} for n, s, w in from_code]
    if "owner" in answers:
        act = {"read": "reads", "change": "changes", "delete": "deletes"}.get(answers["action"]["choice"], "uses")
        out.append({"name": "IDOR", "score": idor(answers, id_kinds), "why": f"an ID picks one user's data, and the request {act} it"})
    for name, (question, why, weight) in FROM_ANSWER.items():
        if name == "SQL injection" and not has_text:
            weight *= SQL_ONLY_IDS
        if question in answers:
            out.append({"name": name, "score": answers[question]["p_true"] * weight, "why": why})
    for t in out:
        t["score"] = round(t["score"], 2)
        t["bucket"] = bucket(t["score"])
    return sorted((t for t in out if t["bucket"] != "skip"), key=lambda t: -t["score"])
