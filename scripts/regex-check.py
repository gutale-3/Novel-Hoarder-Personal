#!/usr/bin/env python3
"""Checks every regex in the app against ICU, the engine Android uses.

Unit tests run on Java's own engine, which accepts patterns that ICU refuses (such as `\\b?`). A refused
pattern in a class's constants stops that whole class from loading, on real phones only.
"""
import ctypes, glob, os, re, sys

lib = next((p for p in sorted(glob.glob("/usr/lib/*/libicui18n.so.*")) if re.search(r"\.so\.\d+$", p)), None)
if lib is None:
    if os.environ.get("CI"):
        sys.exit("regex-check: the ICU library is not installed")
    print("  [SKIP] regex-check: the ICU library is not installed")
    sys.exit(0)
uregex_open = getattr(ctypes.CDLL(lib), "uregex_open_" + lib.rsplit(".", 1)[1])
uregex_open.restype = ctypes.c_void_p


def refused(pattern):
    data = pattern.encode("utf-16-le")
    status = ctypes.c_int(0)
    uregex_open(ctypes.create_string_buffer(data + b"\0\0"), len(data) // 2, 0, None, ctypes.byref(status))
    return status.value > 0


ESCAPES = {"n": "\n", "t": "\t", "r": "\r", "b": "\b"}


def unescape(text):
    return re.sub(r"\\(?:u([0-9a-fA-F]{4})|(.))", lambda m: chr(int(m[1], 16)) if m[1] else ESCAPES.get(m[2], m[2]), text)


assert not refused(r"\d+") and refused(r"\b?"), "regex-check: ICU does not answer as expected"
STRING = r'(?:"""(?P<raw>.*?)"""|"(?P<plain>(?:\\.|[^"\\\n])*)")'
USES = [re.compile(r"\b(?:Regex|Pattern\.compile)\(\s*" + STRING, re.S), re.compile(STRING + r"\s*\.toRegex\(", re.S)]
checked, failures = 0, []
root = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "app", "src", "main", "java")
for path in sorted(glob.glob(root + "/**/*.kt", recursive=True)):
    source = open(path, encoding="utf-8").read()
    for use in USES:
        for m in use.finditer(source):
            text = m["raw"] if m["raw"] is not None else m["plain"]
            text = re.sub(r"\$\{[^}]*\}|(?<!\\)\$[A-Za-z]\w*", "x", text)  # values filled in while running
            pattern = text if m["raw"] is not None else unescape(text)
            checked += 1
            if refused(pattern):
                failures.append(f"{os.path.relpath(path)}:{source.count(chr(10), 0, m.start()) + 1}: {pattern}")
if failures:
    print("  [FAIL] Android refuses these patterns:")
    print("\n".join("    " + f for f in failures))
    sys.exit(1)
print(f"  [OK] Android accepts all {checked} regex patterns")
