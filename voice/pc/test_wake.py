"""python3 -m pytest-free check: python3 test_wake.py (needs no audio libs)."""
import importlib.util, sys, types
for mod in ("numpy", "vosk", "faster_whisper"):
    sys.modules.setdefault(mod, types.SimpleNamespace(WhisperModel=None))
spec = importlib.util.spec_from_file_location("fl", __file__.replace("test_wake.py", "friday_listen.py"))
fl = importlib.util.module_from_spec(spec); spec.loader.exec_module(fl)
rx = fl.wake_regex("friday")
cases = {
    "Friday, are you here?": "are you here?",
    "Hey Friday what's on my agenda today?": "what's on my agenda today?",
    "Friday": "",
    "Friday.": "",
    "okay, Fri-day. Plan my week": "Plan my week",
    "Fadi Ayuhi.": "Ayuhi.",
    "The meeting is on Friday afternoon.": None,
    "I fried it yesterday.": None,
    "Why are you here?": None,
    "Fridays are long": "are long",
}
bad = [(k, fl.split_wake(k, rx), v) for k, v in cases.items() if fl.split_wake(k, rx) != v]
print("ok" if not bad else bad); sys.exit(1 if bad else 0)
