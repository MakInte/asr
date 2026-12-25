#!/usr/bin/env python3
"""Writes `cases/v*.json`: each hand-written base case (`cases/b*.json`) as speech recognition might
hand it over. The expected fields stay those of the base case: the extractor has to recover them.

    python3 evals/extract/make_variants.py

What changes, the same way on every run (the random choices are seeded by the case id):
* lower case, no sentence punctuation, as streaming recognisers give it;
* written ids spoken: "P-1043" becomes "p one oh four three" or "p ten forty three";
* one or two confusions recognisers make on this vocabulary (`CONFUSIONS`), where the words occur;
* sometimes a filler word ("uh", "um") between two words.

Re-run it after changing a base case, and commit the output: CI reads the files, it doesn't make them.
Standard library only.
"""

from __future__ import annotations

import json
import random
import re
from pathlib import Path

HERE = Path(__file__).resolve().parent
CASES = HERE / "cases"

#: (written, as heard). Each keeps the meaning a person would still get; none changes a number.
CONFUSIONS = (
    ("pole", "poll"), ("pole", "pull"), ("transformer", "trans former"), ("crossarm", "cross arm"),
    ("arcing", "arking"), ("energized", "energize"), ("feeder", "feed her"), ("cutout", "cut out"),
    ("leaking", "leakin"), ("customers", "costumers"), ("insulators", "insulator's"), ("recloser", "re closer"),
    ("sparking", "sparkin"), ("leaning", "leanin"), ("streetlight", "street light"),
    ("de-energized", "de energized"), ("limb", "lim"), ("circuit", "circus"), ("regulator", "regular"),
)
ONES = "zero one two three four five six seven eight nine".split()
TEENS = "ten eleven twelve thirteen fourteen fifteen sixteen seventeen eighteen nineteen".split()
TENS = "_ _ twenty thirty forty fifty sixty seventy eighty ninety".split()


def two(d: str) -> str:
    """Two digits as a pair is said: "43" forty three, "04" oh four, "10" ten."""
    a, b = int(d[0]), int(d[1])
    if a == 0:
        return f"oh {ONES[b]}"
    if a == 1:
        return TEENS[b]
    return TENS[a] + ("" if b == 0 else f" {ONES[b]}")


def spoken_digits(digits: str, rng: random.Random) -> str:
    if len(digits) == 4 and rng.random() < 0.5:
        if digits.endswith("00") and digits[0] != "0":
            return f"{two(digits[:2])} hundred"
        return f"{two(digits[:2])} {two(digits[2:])}"
    return " ".join("oh" if c == "0" else ONES[int(c)] for c in digits)


def spoken_ids(text: str, rng: random.Random) -> str:
    return re.sub(r"\b([A-Z])-(\d{2,5})\b", lambda m: f"{m.group(1).lower()} {spoken_digits(m.group(2), rng)}", text)


def variant(base: dict) -> dict:
    rng = random.Random(base["id"])
    text = spoken_ids(base["text"], rng)
    text = re.sub(r"[.,!?;:]", "", text.lower())
    applied = []
    options = [c for c in CONFUSIONS if re.search(rf"\b{re.escape(c[0])}\b", text) and c[0] != c[1]]
    for written, heard in rng.sample(options, k=min(len(options), rng.choice((1, 2)))):
        text = re.sub(rf"\b{re.escape(written)}\b", heard, text, count=1)
        applied.append(f"{written}>{heard}")
    if rng.random() < 0.4:
        words = text.split()
        at = rng.randrange(1, len(words))
        words.insert(at, rng.choice(("uh", "um")))
        text = " ".join(words)
        applied.append("filler")
    return {"id": "v" + base["id"][1:], "vocab": base["vocab"], "text": " ".join(text.split()),
            "expected": base["expected"], "tags": ["stt_errors", *applied], "variant_of": base["id"]}


def main() -> int:
    bases = sorted(CASES.glob("b*.json"))
    for p in bases:
        v = variant(json.loads(p.read_text()))
        (CASES / f"{v['id']}.json").write_text(json.dumps(v, indent=2) + "\n")
    print(f"make_variants: {len(bases)} variants written")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
