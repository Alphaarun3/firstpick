import json
import unittest

from tests.samples import req, ok
from triage import clients, payloads


def fake_llm(answer):
    def post(url, body, headers, timeout=60):
        fake_llm.sent = body["contents"][0]["parts"][0]["text"]
        return {"candidates": [{"content": {"parts": [{"text": json.dumps(answer)}]}}]}, 12.0
    return post


class Payloads(unittest.TestCase):
    def test_shape_and_limit(self):
        many = {"payloads": [{"where": "q", "input": f"x{i}", "why": "w"} for i in range(20)]}
        out = payloads.suggest(req("GET /find?q=teapot"), "SQL injection", ok("0 results"), post=fake_llm(many))
        self.assertLessEqual(len(out["payloads"]), 8)                 # the prompt caps at 8
        self.assertEqual(out["bug"], "SQL injection")
        self.assertTrue(all({"where", "input", "why"} == set(p) for p in out["payloads"]))

    def test_bug_and_request_reach_the_prompt_but_secrets_do_not(self):
        q = ("POST /pay HTTP/1.1\nHost: shop.example\nCookie: session=SECRETCOOKIE\n"
             "Content-Type: application/json\n\n{\"accountId\": 311, \"token\": \"QTOKEN99\"}")
        payloads.suggest(q, "SSRF", "", post=fake_llm({"payloads": []}))
        self.assertIn("SSRF", fake_llm.sent)
        self.assertIn("accountId", fake_llm.sent)
        self.assertNotIn("SECRETCOOKIE", fake_llm.sent)
        self.assertNotIn("QTOKEN99", fake_llm.sent)

    def test_no_bug_is_refused(self):
        with self.assertRaises(clients.ModelError):
            payloads.suggest(req("GET /x?id=1"), "", post=fake_llm({"payloads": []}))

    def test_junk_answer_is_an_error_not_a_crash(self):
        bad = lambda u, b, h, timeout=60: ({"candidates": [{"content": {"parts": [{"text": "not json"}]}}]}, 1.0)
        with self.assertRaises(clients.ModelError):
            payloads.suggest(req("GET /x?id=1"), "SQL injection", post=bad)


if __name__ == "__main__":
    unittest.main()
