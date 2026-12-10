"""Finds the numbers in Kannada, English or mixed text, so amounts an LLM reports can be
checked against what was actually transcribed.

    numbers("ಹನ್ನೆರಡು ನೂರ ಐವತ್ತು bags")   -> [1250]
    numbers("ಒಂದು ಸಾವಿರದ ಇನ್ನೂರ ಐವತ್ತು")   -> [1250]
    numbers("ಎರಡೂವರೆ ಲಕ್ಷ")                 -> [250000.0]
    numbers("1.5 lakh, 20 bags")            -> [150000.0, 20]
"""

import re

# Kannada stems, matched at the start of a word so endings (ು, ದ, ರ, ...) don't matter.
_UNITS_KN = {
    "ಒಂದ": 1, "ಒಂದು": 1, "ಎರಡ": 2, "ಮೂರ": 3, "ನಾಲ್ಕ": 4, "ನಾಕ": 4, "ಐದ": 5, "ಆರು": 6,
    "ಏಳ": 7, "ಎಳು": 7, "ಎಂಟ": 8, "ಒಂಬತ್ತ": 9, "ಒಂಭತ್ತ": 9, "ಹತ್ತ": 10, "ಹನ್ನೊಂದ": 11, "ಹನ್ನುಂದ": 11, "ಹನ್ನೆರಡ": 12, "ಹನ್ನೆರ": 12,
    "ಹದಿಮೂರ": 13, "ಹದಿನಾಲ್ಕ": 14, "ಹದಿನೈದ": 15, "ಹದಿನಾರ": 16, "ಹದಿನೇಳ": 17,
    "ಹದಿನೆಂಟ": 18, "ಹತ್ತೊಂಬತ್ತ": 19, "ಇಪ್ಪತ್": 20, "ಮೂವತ್": 30, "ನಲವತ್": 40,
    "ನಲ್ವತ್": 40, "ಐವತ್": 50, "ಅರವತ್": 60, "ಎಪ್ಪತ್": 70, "ಎಂಬತ್": 80, "ತೊಂಬತ್": 90,
}
# Endings that add a unit to a ten: ಇಪ್ಪತ್ತೈದು = 25.
_TEN_ENDINGS = {"ೊಂದ": 1, "ೆರಡ": 2, "ಮೂರ": 3, "ನಾಲ್ಕ": 4, "ೈದ": 5, "ಾರ": 6, "ೇಳ": 7, "ೆಂಟ": 8,
                "ೊಂಬತ್ತ": 9}
_HUNDREDS_KN = {
    "ಇನ್ನೂರ": 200, "ಮುನ್ನೂರ": 300, "ನಾನೂರ": 400, "ನಾನ್ನೂರ": 400, "ಐನೂರ": 500,
    "ಆರುನೂರ": 600, "ಆರ್ನೂರ": 600, "ಏಳುನೂರ": 700, "ಏಳ್ನೂರ": 700, "ಎಂಟುನೂರ": 800,
    "ಎಂಟ್ನೂರ": 800, "ಒಂಬೈನೂರ": 900, "ಒಂಬತ್ನೂರ": 900,
}
# Speech recognition often writes ಸಾವಿರ as ಸಾವರ.
_SCALES_KN = {"ಸಾವಿರ": 1000, "ಸಾವ್ರ": 1000, "ಸಾವರ": 1000, "ಸಾವಿರಿ": 1000, "ಲಕ್ಷ": 100000, "ಲಕ್ಷಾ": 100000, "ಕೋಟಿ": 10**7}

_UNITS_EN = {w: i for i, w in enumerate(
    "zero one two three four five six seven eight nine ten eleven twelve thirteen fourteen "
    "fifteen sixteen seventeen eighteen nineteen".split())}
_UNITS_EN |= {w: 10 * i for i, w in enumerate("_ _ twenty thirty forty fifty sixty seventy eighty ninety".split()) if w != "_"}
_SCALES_EN = {"thousand": 1000, "k": 1000, "lakh": 100000, "lakhs": 100000, "lac": 100000,
              "lacs": 100000, "crore": 10**7, "crores": 10**7, "million": 10**6}

_KN_DIGITS = str.maketrans("೦೧೨೩೪೫೬೭೮೯", "0123456789")
# Numbers (1,250 / 1.5), Kannada words (vowel signs aren't \w), other words, punctuation.
_TOKEN = re.compile(r"\d+(?:,\d{2,3})*(?:\.\d+)?|[ಀ-೿]+|[^\W\d_]+|[^\s]", re.UNICODE)


def _kannada(word: str):
    """(kind, value) for a Kannada number word, or None. kind: unit | hundred | x100 | scale."""
    half = 0.5 if word.endswith(("ೂವರೆ", "ವರೆ")) else 0  # ಎರಡೂವರೆ = 2.5
    for stems, kind in ((_HUNDREDS_KN, "unit"), (_SCALES_KN, "scale")):
        for stem in sorted(stems, key=len, reverse=True):
            if word.startswith(stem):
                return kind, stems[stem]
    if word.startswith("ನೂರ"):
        return "x100", 100
    for stem in sorted(_UNITS_KN, key=len, reverse=True):
        if word.startswith(stem):
            v = _UNITS_KN[stem]
            rest = word[len(stem):]
            if v >= 20 and v % 10 == 0:
                rest = rest[1:] if rest.startswith("ತ") else rest  # ಇಪ್ಪತ್|ತೈದು
                for end, u in _TEN_ENDINGS.items():
                    if rest.startswith(end):
                        v += u
                        break
            elif stem in ("ಆರು",) and rest:
                return None  # ಆರು only as a whole word; ಆರಂಭ etc. aren't numbers
            return "unit", v + half
    if word in ("ಅರ್ಧ", "ಅರ್ದ"):
        return "unit", 0.5
    return None


def _word(token: str):
    if token[0].isdigit():
        try:
            return "unit", float(token.replace(",", "")) if "." in token else int(token.replace(",", ""))
        except ValueError:
            return None
    t = token.lower()
    if t in _UNITS_EN:
        return "unit", _UNITS_EN[t]
    if t in ("hundred", "hundreds"):
        return "x100", 100
    if t in _SCALES_EN:
        return "scale", _SCALES_EN[t]
    if t == "half":
        return "unit", 0.5
    if "ಀ" <= token[0] <= "೿":
        return _kannada(token)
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

    for token in _TOKEN.findall(text.translate(_KN_DIGITS)):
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
