import json
import threading
import unittest
import urllib.error
import urllib.request
from http.server import ThreadingHTTPServer

import server
from tests.samples import items, ok, req
from triage import agent, clients, http_parse, redact


def fake(yes=0.9, **over):
    """A stand-in model: says yes to everything, except what `over` names."""
    def decide(model, state, ask):
        fake.asked = set(ask)
        ans = {n: {"p_true": over.get(n, yes)} for n, q in ask.items() if q["type"] == "noul"}
        if "owner" in ask:
            ans["owner"] = {"choice": "one_user", "probabilities": {"one_user": yes}}
            ans["action"] = {"choice": "read", "probabilities": {"read": 1.0}}
        return {"model": "fake", "ms": 1, "tokens": 1, "answers": ans}
    return decide


def names(line, body="", response="", ctype="application/x-www-form-urlencoded", yes=0.0, **over):
    return {t["name"]: t["bucket"] for t in
            agent.look_at({"request": req(line, body, ctype=ctype), "response": response}, "jev", fake(yes, **over))["tests"]}


class Clean(unittest.TestCase):
    def sent(self, q, s=""):
        r = http_parse.parse(q, s)
        return json.dumps(redact.for_model(r, agent.find_ids(r)))

    def test_secrets_never_leave(self):
        q = ("POST /pay?token=QTOKEN99&id=5 HTTP/1.1\nHost: client.example\nCookie: session=SECRETCOOKIE\n"
             "Authorization: Bearer ABCSECRET\nX-Api-Key: HEADERKEY\nContent-Type: application/json\n\n"
             '{"password":"hunter2","user":{"email":"a.b@corp.com"},"apiKey":"k-1234","hook":"https://bob:urlpass@inner.client.net/in"}')
        s = ok('<input type=password name=password value="peterpw">'
               '<div>Your API Key is: Zx81kQpLw0aaBBcc12345678abcd</div> "secret":"s3cr3t" a.b@corp.com '
               'eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.abcdefghij <script>var t="SCRIPTSECRET"</script>')
        out = self.sent(q, s)
        for x in ("QTOKEN99", "SECRETCOOKIE", "ABCSECRET", "HEADERKEY", "hunter2", "a.b@corp.com", "k-1234", "peterpw",
                  "Zx81kQpLw0", "s3cr3t", "eyJ", "SCRIPTSECRET", "client.example", "inner.client.net", "urlpass"):
            self.assertNotIn(x, out)
        self.assertIn("[email]", out)

    def test_uuid_and_email_in_path(self):
        out = self.sent(req("GET /u/3f2b8c1e-5d4a-4f6b-9c7d-1a2b3c4d5e6f/a.b@corp.com"))
        self.assertNotIn("3f2b8c1e", out)
        self.assertNotIn("a.b@corp.com", out)


class Rules(unittest.TestCase):
    def kinds(self, line, body=""):
        return [k for _, _, k in agent.find_ids(http_parse.parse(req(line, body)))]

    def test_ids(self):
        self.assertEqual(self.kinds("GET /files/2.txt"), ["number"])
        self.assertEqual(self.kinds("GET /me?id=ravi"), ["name"])
        self.assertEqual(self.kinds("GET /me?id=3f2b8c1e-5d4a-4f6b-9c7d-1a2b3c4d5e6f"), ["random"])
        self.assertEqual(self.kinds("GET /api/v2/health"), [])
        self.assertEqual(self.kinds("POST /x", "csrf=abcdef"), [])

    def test_bugs_read_by_code(self):
        self.assertIn("XXE", names("POST /x", "<a><id>7</id></a>", ctype="application/xml"))
        self.assertIn("XSS (reflected)", names("GET /f?q=teapot", response=ok("0 results for teapot")))
        self.assertNotIn("XSS (reflected)", names("GET /f?q=teapot", response=ok("nothing")))
        up = '--x\nContent-Disposition: form-data; name="f"; filename="a.png"\n\nPNG\n--x--'
        self.assertIn("File upload", names("POST /u", up, ctype="multipart/form-data; boundary=x"))

    def test_sql_on_plain_id_waits(self):
        self.assertEqual(names("GET /product?id=7", db_lookup=0.95)["SQL injection"], "later")
        self.assertEqual(names("GET /filter?category=Gifts", db_lookup=0.95)["SQL injection"], "test now")

    def test_admin_page_without_values_is_asked(self):
        self.assertEqual(names("GET /admin", staff_only=0.9), {"Broken access control": "test now"})

    def test_cookie_is_looked_at_once_and_value_stays_here(self):
        q = "GET /{} HTTP/1.1\nHost: a\nCookie: session=S1SECRET; TrackingId=TRACKVALUE\n\n"
        rows = agent.rank([{"id": i, "host": "a", "request": q.format(p)} for i, p in enumerate(("", "about", "shop"))], "jev", fake())
        self.assertEqual(sum(r["by"] == "model" for r in rows), 1)
        self.assertNotIn("TRACKVALUE", json.dumps(rows))
        self.assertNotIn("S1SECRET", json.dumps(rows))

    def test_code_skips_without_asking(self):
        def boom(*a): raise AssertionError("model was asked")
        for line in ("GET /", "GET /img/4.png", "OPTIONS /orders/4"):
            self.assertEqual(agent.look_at({"request": req(line)}, "jev", boom)["bucket"], "skip")

    def test_model_failure_is_not_skip(self):
        def boom(*a): raise clients.ModelRefused("refused")
        self.assertEqual(agent.look_at({"request": req("GET /orders/4")}, "jev", boom)["bucket"], "check by hand")

    def test_unreadable_is_not_skip(self):
        self.assertEqual(agent.rank([{"id": 1, "request": ""}], "jev", fake())[0]["bucket"], "check by hand")

    def test_same_endpoint_asked_once(self):
        rows = agent.rank([{"id": i, "host": "a", "request": req(f"GET /orders/{i}")} for i in range(1, 6)], "jev", fake())
        self.assertEqual(len(rows), 1)
        self.assertEqual(rows[0]["same"], [2, 3, 4, 5])

    def test_order(self):
        rows = agent.rank(items(), "jev", fake())
        order = [agent.ORDER[r["bucket"]] for r in rows]
        self.assertEqual(order, sorted(order))


class Api(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.s = ThreadingHTTPServer(("127.0.0.1", 0), server.Handler)
        threading.Thread(target=cls.s.serve_forever, daemon=True).start()

    @classmethod
    def tearDownClass(cls):
        cls.s.shutdown(); cls.s.server_close()

    def call(self, body=b"{}", **h):
        r = urllib.request.Request(f"http://127.0.0.1:{self.s.server_address[1]}/triage", body, h)
        try:
            return urllib.request.urlopen(r).status
        except urllib.error.HTTPError as e:
            e.read(); e.close()
            return e.code

    def test_web_pages_are_refused(self):
        j = {"Content-Type": "application/json"}
        self.assertEqual(self.call(Origin="https://evil.example", **j), 403)
        self.assertEqual(self.call(Host="evil.example", **j), 403)
        self.assertEqual(self.call(**{"Content-Type": "text/plain"}), 415)

    def test_bad_input(self):
        j = {"Content-Type": "application/json"}
        for b in (b"[]", b"{}", b'{"items": 5}', b'{"items": [1]}', b'{"items": [], "model": "x"}'):
            self.assertEqual(self.call(b, **j), 400, b)
        self.assertEqual(self.call(b'{"items": []}', **j), 200)


if __name__ == "__main__":
    unittest.main()
