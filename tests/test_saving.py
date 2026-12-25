import json
import os
import tempfile
import unittest
from pathlib import Path


class Saving(unittest.TestCase):
    def test_writes_one_file_without_secrets(self):
        d = tempfile.mkdtemp()
        before = os.environ.get("FIRSTPICK_RESULTS")
        os.environ["FIRSTPICK_RESULTS"] = d
        import importlib

        from triage import payloads
        importlib.reload(payloads)        # pick up the env dir
        post = lambda u, b, h, timeout=60: ({"candidates": [{"content": {"parts": [{"text": json.dumps(
            {"payloads": [{"where": "category", "input": "Gifts'", "why": "syntax error"}]})}]}}]}, 5.0)
        q = "GET /filter?category=Gifts HTTP/1.1\nHost: shop.example\nCookie: session=SECRETCOOKIE\n\n"
        out = payloads.suggest(q, "SQL injection", post=post)
        files = list(Path(d).glob("*.txt"))
        self.assertEqual(len(files), 1)
        self.assertEqual(out["saved_to"], str(files[0]))
        text = files[0].read_text()
        self.assertIn("Gifts'", text)
        self.assertIn("shop.example", text)         # host is context, kept
        self.assertNotIn("SECRETCOOKIE", text)      # the secret is not
        self.assertIn("permission", text.lower())
        if before is None:                          # put it back as it was, so later tests don't write to results/
            del os.environ["FIRSTPICK_RESULTS"]
        else:
            os.environ["FIRSTPICK_RESULTS"] = before
        importlib.reload(payloads)


if __name__ == "__main__":
    unittest.main()
