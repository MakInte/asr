"""Numbers and asset ids as people say them (plan 2.3). Ported from the legacy prototype's number parser
(legacy/voice-recorder/server/vrec/numbers.py), English only (ADR-0001).

* `numbers("twelve hundred fifty feet")` → [1250]: spoken and written numbers, combined the way people
  say them ("twenty five" is one number, "two three" is two).
* `id_candidates("pole p one zero zero one")` → {"P1001", "1001", ...}: what an asset id in the text could
  be, normalized (`normalize_id`): spelled-out digit runs joined ("one zero zero one" → 1001, "oh" is 0),
  a letter prefix attached, and ids written as such ("P-1001").
"""

from __future__ import annotations

import re

_UNITS = {w: i for i, w in enumerate(
    "zero one two three four five six seven eight nine ten eleven twelve thirteen fourteen "
    "fifteen sixteen seventeen eighteen nineteen".split())}
_UNITS |= {w: 10 * i for i, w in enumerate("_ _ twenty thirty forty fifty sixty seventy eighty ninety".split())
           if w != "_"}
_SCALES = {"thousand": 1000, "k": 1000, "million": 10**6}
_DIGITS = {**{w: str(i) for w, i in _UNITS.items() if i < 10}, "oh": "0", "o": "0"}
_TOKEN = re.compile(r"\d+(?:,\d{3})*(?:\.\d+)?|[A-Za-z]+|[^\s]")
_WRITTEN_ID = re.compile(r"\b[A-Za-z]{0,4}[-/]?\d[\dA-Za-z-]{1,24}\b")


def _word(token: str):
    if token[0].isdigit():
        try:
            return "unit", float(token.replace(",", "")) if "." in token else int(token.replace(",", ""))
        except ValueError:
            return None
    t = token.lower()
    if t in _UNITS:
        return "unit", _UNITS[t]
    if t in ("hundred", "hundreds"):
        return "x100", 100
    if t in _SCALES:
        return "scale", _SCALES[t]
    if t == "half":
        return "unit", 0.5
    return None


def numbers(text: str) -> list[float]:
    """Every number in the text, with spoken forms combined (twelve hundred fifty -> 1250)."""
    found: list[float] = []
    total = current = last_scale = None

    def flush():
        nonlocal total, current, last_scale
        if total is not None or current is not None:
            v = (total or 0) + (current or 0)
            found.append(int(v) if float(v).is_integer() else v)
        total = current = last_scale = None

    for token in _TOKEN.findall(text):
        w = _word(token)
        if w is None:
            flush()
            continue
        kind, v = w
        if kind == "unit":
            # "two three" is two numbers; "twenty five" and "hundred fifty" are one.
            if current is not None and current % 100 and (current % 10 or v >= 10):
                flush()
            current = (current or 0) + v
        elif kind == "x100":
            current = (current or 1) * 100
        else:  # scale
            if last_scale is not None and v >= last_scale:  # "5 thousand (to) 7 thousand": two numbers
                pending, current = current, None
                flush()
                current = pending
            total = (total or 0) + (current if current is not None else 1) * v
            current = None
            last_scale = v
    flush()
    return found


def same(a: float, b: float) -> bool:
    return abs(a - b) <= 1e-6 * max(1, abs(a), abs(b))


def normalize_id(s: str) -> str:
    """How ids compare: letters and digits only, upper case ("p-1001" == "P1001")."""
    return re.sub(r"[^A-Za-z0-9]", "", s).upper()


def matches_format(pattern: str, asset_id: str) -> bool:
    """Whether an id fits the org's pattern, as written or as spoken ("P1001" fits `P-\\d{4}` as "P-1001")."""
    forms = {asset_id, normalize_id(asset_id)}
    if m := re.fullmatch(r"([A-Za-z]+)[^A-Za-z0-9]*(\d.*)", asset_id):
        forms |= {f"{m.group(1)}-{m.group(2)}", f"{m.group(1)} {m.group(2)}"}
    try:
        return any(re.fullmatch(pattern, f) for f in forms)
    except re.error:
        return True   # a bad pattern can't fail a report; the setup tool refuses them anyway


def id_candidates(text: str) -> set[str]:
    """Every normalized id the text could contain."""
    out = {normalize_id(m.group(0)) for m in _WRITTEN_ID.finditer(text)}
    tokens = _TOKEN.findall(text)
    i = 0
    while i < len(tokens):
        # Up to three spelled letters before the digits: "p one zero", "t x four oh four".
        j = i
        while j < len(tokens) and j - i < 3 and len(tokens[j]) == 1 and tokens[j].isalpha() \
                and tokens[j].lower() not in ("a", "o"):
            j += 1
        prefix = ""
        if j > i and j < len(tokens) and (tokens[j].lower() in _DIGITS or tokens[j].isdigit()):
            prefix, i = "".join(tokens[i:j]).upper(), j
        run = ""
        while i < len(tokens) and (tokens[i].lower() in _DIGITS or (tokens[i].isdigit() and len(tokens[i]) <= 6)):
            run += _DIGITS.get(tokens[i].lower(), tokens[i])
            i += 1
        if len(run) >= 2:
            out |= {run, prefix + run}
        elif not run:
            i += 1
    for n in numbers(text):
        if float(n).is_integer() and n >= 10:
            out.add(str(int(n)))
    return {c for c in out if c}
