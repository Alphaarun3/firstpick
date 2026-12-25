# Tests never read or change your saved text models, and never use your real keys: every model call in the
# tests goes to a fake `post`, so these placeholder values never leave the process.
import os as _os
import tempfile as _tempfile

_os.environ["FIRSTPICK_CONFIG"] = _tempfile.mkdtemp(prefix="firstpick-test-")
_os.environ["GEMINI_API_KEY"] = "test-key"
_os.environ["FIRSTPICK_RESULTS"] = _tempfile.mkdtemp(prefix="firstpick-test-results-")
_os.environ.pop("FIRSTPICK_TEXT_MODEL", None)
_os.environ.pop("PAYLOAD_MODEL", None)
