import json
import os
import stat
import tempfile
import unittest
from unittest import mock

from tests.samples import req
from triage import clients, features, payloads, textmodels
from triage.textmodels import TextModel

DEEPSEEK = TextModel("DeepSeek", "openai", "deepseek-chat", "https://api.deepseek.com/chat/completions", "DEEPSEEK_API_KEY")
OLLAMA = TextModel("Ollama", "openai", "llama3.2:3b", "http://localhost:11434/v1/chat/completions", "")


class Isolated(unittest.TestCase):
    """Every test gets its own config folder and fake keys, so a real setup on this machine is never read or changed."""
    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        env = {"FIRSTPICK_CONFIG": self.dir.name, "GEMINI_API_KEY": "g-test", "DEEPSEEK_API_KEY": "d-test"}
        self.env = mock.patch.dict(os.environ, env)
        self.env.start()
        os.environ.pop("FIRSTPICK_TEXT_MODEL", None)
        os.environ.pop("PAYLOAD_MODEL", None)

    def tearDown(self):
        self.env.stop()
        self.dir.cleanup()


class Saved(Isolated):
    def test_no_file_means_the_old_gemini_default(self):
        models, active = textmodels.load()
        self.assertEqual([m.provider for m in models], ["gemini"])
        self.assertEqual(active, models[0].name)

    def test_add_use_remove_and_file_is_private(self):
        textmodels.add(DEEPSEEK)
        textmodels.add(OLLAMA, make_active=False)
        models, active = textmodels.load()
        self.assertEqual([m.name for m in models], ["gemini-3.5-flash-lite", "DeepSeek", "Ollama"])
        self.assertEqual(active, "DeepSeek")
        self.assertEqual(stat.S_IMODE(os.stat(textmodels.path()).st_mode), 0o600)
        textmodels.use("Ollama")
        self.assertEqual(textmodels.active().name, "Ollama")
        textmodels.remove("Ollama")                     # removing the active one falls back to the first
        self.assertEqual(textmodels.load()[1], "gemini-3.5-flash-lite")
        with self.assertRaises(ValueError):
            textmodels.add(DEEPSEEK)                    # same name twice
        textmodels.remove("DeepSeek")
        with self.assertRaises(ValueError):
            textmodels.remove("gemini-3.5-flash-lite")  # always keep one

    def test_keys_are_never_written(self):
        textmodels.add(DEEPSEEK)
        text = textmodels.path().read_text()
        self.assertNotIn("d-test", text)
        self.assertIn("DEEPSEEK_API_KEY", text)
        with self.assertRaises(ValueError):            # a key pasted where the variable name goes is refused
            textmodels.add(TextModel("Bad", "openai", "m", "https://x.example/v1", "sk-abc123secret"))

    def test_bad_models_are_refused(self):
        for bad in (TextModel("", "openai", "m", "https://x.example"), TextModel("A", "other", "m"),
                    TextModel("A", "openai", "", "https://x.example"), TextModel("A", "openai", "m", "ftp://x")):
            with self.assertRaises(ValueError):
                textmodels.add(bad)

    def test_env_picks_the_active_one_for_a_run(self):
        textmodels.add(DEEPSEEK)
        textmodels.add(OLLAMA, make_active=False)
        with mock.patch.dict(os.environ, {"FIRSTPICK_TEXT_MODEL": "Ollama"}):
            self.assertEqual(textmodels.active().name, "Ollama")
        with mock.patch.dict(os.environ, {"FIRSTPICK_TEXT_MODEL": "Nope"}):
            with self.assertRaises(clients.ModelError):
                textmodels.active()

    def test_broken_file_is_a_clear_error(self):
        textmodels.path().parent.mkdir(parents=True, exist_ok=True)
        textmodels.path().write_text("{not json")
        with self.assertRaises(clients.ModelError):
            textmodels.load()


class Calls(Isolated):
    def openai_reply(self, content):
        def post(url, body, headers, timeout=60):
            post.url, post.body, post.headers, post.timeout = url, body, headers, timeout
            return {"choices": [{"message": {"role": "assistant", "content": content}}]}, 5.0
        return post

    def test_openai_call_shape_key_and_fenced_json(self):
        textmodels.add(DEEPSEEK)
        post = self.openai_reply('Sure:\n```json\n{"payloads": [{"where": "q", "input": "1", "why": "w"}]}\n```')
        out = payloads.suggest(req("GET /find?q=teapot"), "SQL injection", post=post)
        self.assertEqual(post.url, DEEPSEEK.url)
        self.assertEqual(post.body["model"], "deepseek-chat")
        self.assertEqual(post.headers, {"Authorization": "Bearer d-test"})
        self.assertEqual(out["model"], "deepseek-chat")
        self.assertEqual(len(out["payloads"]), 1)

    def test_local_model_sends_no_key_and_waits_longer(self):
        textmodels.add(OLLAMA)
        post = self.openai_reply('{"features": {"1": "Cart", "2": "Made up"}}')
        got = features.label(["1 | GET | /x | basket", "2 | GET | /y | "], post=post)
        self.assertEqual(post.headers, {})
        self.assertEqual(post.timeout, 180)
        self.assertEqual(got, {"1": "Cart", "2": features.OTHER})

    def test_missing_key_is_a_clear_error(self):
        textmodels.add(DEEPSEEK)
        with mock.patch.dict(os.environ, {"DEEPSEEK_API_KEY": ""}):
            with self.assertRaises(clients.ModelError) as e:
                payloads.suggest(req("GET /x?id=1"), "IDOR", post=self.openai_reply("{}"))
        self.assertIn("DEEPSEEK_API_KEY", str(e.exception))

    def test_unreadable_answer_is_an_error(self):
        textmodels.add(DEEPSEEK)
        bad = lambda u, b, h, timeout=60: ({"choices": []}, 1.0)
        with self.assertRaises(clients.ModelError):
            payloads.suggest(req("GET /x?id=1"), "IDOR", post=bad)

    def test_cli_list_add_use_test(self):
        import io
        from contextlib import redirect_stdout
        self.assertEqual(textmodels._main(["add", "DeepSeek", "--provider", "openai", "--model", "deepseek-chat",
                                           "--url", DEEPSEEK.url, "--key-env", "DEEPSEEK_API_KEY"]), 0)
        buf = io.StringIO()
        with redirect_stdout(buf):
            textmodels._main(["list"])
        self.assertIn("* DeepSeek", buf.getvalue())
        self.assertNotIn("d-test", buf.getvalue())
        self.assertEqual(textmodels._main(["use", "Nope"]), 1)



class QAFixes(unittest.TestCase):
    def test_local_rule_matches_the_extension(self):
        for url, want in [("http://localhost:11434/v1", True), ("HTTP://LOCALHOST/", True), ("http://127.0.0.1:8081/", True),
                          ("http://10.1.2.3/", True), ("http://172.20.0.5/", True), ("http://192.168.1.9/", True),
                          ("http://[::1]:9/", True), ("http://localhost.evil.example/", False),
                          ("http://127.0.0.1@evil.example/", False), ("http://10.evil.example/", False),
                          ("https://api.deepseek.com/chat/completions", False), ("ftp://127.0.0.1/", False),
                          ("http://8.8.8.8/", False)]:
            self.assertEqual(textmodels.is_local_url(url), want, url)

    def test_json_with_a_sentence_after_it(self):
        self.assertEqual(json.loads(textmodels._json_text('Here you go: {"a": [1]} Hope that helps.')), {"a": [1]})

    def test_duplicate_names_in_a_hand_edited_file(self):
        textmodels.path().parent.mkdir(parents=True, exist_ok=True)
        m = {"provider": "openai", "model": "x", "url": "http://localhost:1/v1", "key_env": ""}
        textmodels.path().write_text(json.dumps({"active": "A", "models": [{"name": "A", **m}, {"name": "A", **m}, {"name": "B", **m}]}))
        models, _ = textmodels.load()
        self.assertEqual([x.name for x in models], ["A", "B"])
        textmodels.remove("A")
        self.assertEqual([x.name for x in textmodels.load()[0]], ["B"])
        textmodels.path().unlink()

    def test_odd_payload_answers_are_model_errors(self):
        from triage import payloads
        req = "GET /a?q=1 HTTP/1.1\r\nHost: shop.example\r\n\r\n"
        for answer in ('{"payloads": null}', '{"payloads": {}}', '"just text"'):
            post = lambda url, body, headers, timeout=60, a=answer: ({"candidates": [{"content": {"parts": [{"text": a}]}}]}, 1)
            try:
                r = payloads.suggest(req, "XSS", post=post)
                self.assertEqual(r["payloads"], [], answer)
            except clients.ModelError:
                pass

if __name__ == "__main__":
    unittest.main()
