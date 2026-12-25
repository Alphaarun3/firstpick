import unittest

from tests.samples import req
from triage import agent, features
from tests.test_agent import fake

CASES = {
    ("/rest/user/change-password", "current,new,repeat"): "Change password",
    ("/api/v1/account/changePassword", ""): "Change password",
    ("/rest/user/login", "email,password"): "Login & signup",
    ("/rest/2fa/status", ""): "Login & signup",
    ("/dashboard", ""): "Dashboard",
    ("/", ""): "Dashboard",
    ("/wallet/add-funds", "amount"): "Add funds",
    ("/api/Cards", ""): "Add funds",
    ("/transfer", "to_account,amount"): "Transfer & payments",
    ("/xyz/frob", "amount,toAccount"): "Transfer & payments",
    ("/api/account/transactions", ""): "Transactions & orders",
    ("/rest/track-order/5267-f9", ""): "Transactions & orders",
    ("/rest/basket/6", ""): "Cart",
    ("/rest/products/search", "q"): "Products & search",
    ("/api/Feedbacks", "comment,rating"): "Messages & reviews",
    ("/file-upload", "file"): "Files & uploads",
    ("/administration", ""): "Admin",
    ("/api/Addresss", ""): "Profile & account",
    ("/socket.io/", "EIO,transport"): None,
}


class Rules(unittest.TestCase):
    def test_paths_and_params_map_to_features(self):
        for (path, params), want in CASES.items():
            with self.subTest(path=path):
                self.assertEqual(features.by_rules(path, params.split(",") if params else []), want)

    def test_last_path_segment_wins(self):
        self.assertEqual(features.by_rules("/account/transactions", []), "Transactions & orders")

    def test_label_reads_one_call_and_drops_unknown_names(self):
        sent = []
        def post(url, body, headers):
            sent.append(body["contents"][0]["parts"][0]["text"])
            text = '{"features": {"1": "Cart", "2": "Made up", "3": "Admin"}}'
            return {"candidates": [{"content": {"parts": [{"text": text}]}}]}, 5
        import os
        from unittest import mock
        with mock.patch.dict(os.environ, {"GEMINI_API_KEY": "test"}):
            got = features.label(["1 | GET | /xyz/frob | thing", "2 | GET | /a | ", "3 | POST | /b | role"], post=post)
        self.assertEqual(got, {"1": "Cart", "2": features.OTHER, "3": "Admin"})
        self.assertEqual(len(sent), 1)
        self.assertIn("/xyz/frob", sent[0])
        self.assertNotIn("$endpoints", sent[0])


class InAgent(unittest.TestCase):
    def test_rules_place_it_without_the_llm(self):
        row = agent.look_at({"request": req("GET /wallet/add-funds?amount=5"), "response": ""}, "jev", fake())
        self.assertEqual((row["feature"], row["feature_by"]), ("Add funds", "rules"))
        self.assertNotIn("endpoint", row)
        self.assertNotIn("feature", fake.asked)

    def test_unclear_endpoints_go_to_the_llm_in_one_call(self):
        calls = []
        def label(lines):
            calls.append(lines)
            return {line.split(" | ")[0]: "Cart" for line in lines}
        items = [{"id": 1, "request": req("GET /xyz/frob?thing=7"), "response": ""},
                 {"id": 2, "request": req("GET /qq/zork?other=1"), "response": ""},
                 {"id": 3, "request": req("GET /wallet/add-funds?amount=5"), "response": ""}]
        rows = {r["id"]: r for r in agent.rank(items, "jev", fake(), label)}
        self.assertEqual(len(calls), 1)
        self.assertEqual(len(calls[0]), 2)
        self.assertNotIn("7", calls[0][0].split(" | ", 1)[1])          # parameter names only, no values
        self.assertEqual((rows[1]["feature"], rows[1]["feature_by"]), ("Cart", "LLM"))
        self.assertEqual((rows[3]["feature"], rows[3]["feature_by"]), ("Add funds", "rules"))

    def test_llm_failure_leaves_other(self):
        from triage import clients
        def label(lines):
            raise clients.ModelError("no key")
        rows = agent.rank([{"id": 1, "request": req("GET /xyz/frob?thing=7"), "response": ""}], "jev", fake(), label)
        self.assertEqual(rows[0]["feature"], features.OTHER)
        self.assertIn("no key", rows[0]["feature_by"])

    def test_static_file(self):
        row = agent.look_at({"request": req("GET /assets/images/logo.png"), "response": ""}, "jev", fake())
        self.assertEqual(row["feature"], features.STATIC)


if __name__ == "__main__":
    unittest.main()
