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

    def test_unsure_model_answer_stays_other(self):
        self.assertEqual(features.from_answer({"choice": "admin", "probabilities": {"admin": 0.4}}), features.OTHER)
        self.assertEqual(features.from_answer({"choice": "add_funds", "probabilities": {"add_funds": 0.9}}), "Add funds")
        self.assertEqual(features.from_answer(None), features.OTHER)

    def test_question_offers_every_feature_but_static(self):
        opts = features.question()["criteria"]
        self.assertEqual(len(opts), len(features.ALL))
        self.assertNotIn(features.key(features.STATIC), opts)


class InAgent(unittest.TestCase):
    def test_rules_skip_the_feature_question(self):
        row = agent.look_at({"request": req("GET /wallet/add-funds?amount=5"), "response": ""}, "jev", fake())
        self.assertEqual((row["feature"], row["feature_by"]), ("Add funds", "rules"))
        self.assertNotIn("feature", fake.asked)

    def test_unclear_endpoint_asks_the_model(self):
        def decide(model, state, ask):
            d = fake()(model, state, ask)
            d["answers"]["feature"] = {"choice": "cart", "probabilities": {"cart": 0.8}}
            return d
        row = agent.look_at({"request": req("GET /xyz/frob?thing=7"), "response": ""}, "jev", decide)
        self.assertEqual((row["feature"], row["feature_by"]), ("Cart", "model"))

    def test_static_file(self):
        row = agent.look_at({"request": req("GET /assets/images/logo.png"), "response": ""}, "jev", fake())
        self.assertEqual(row["feature"], features.STATIC)


if __name__ == "__main__":
    unittest.main()
