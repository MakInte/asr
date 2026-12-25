"""Speech to text with a real local model (plan 2.1, pipeline/stt.py). The audio is synthetic: macOS `say`
(voice Samantha) reading a made-up report, resampled to 16 kHz FLAC and cut in two chunks, as the phone
sends them. The model is the small streaming Zipformer the phone ships (apps/android/models, not in git):
the tests that need it skip without it. The appliance runs Parakeet TDT through the same class."""

from __future__ import annotations

import os
from pathlib import Path

import numpy as np
import pytest
from jsonschema import Draft202012Validator
from referencing import Registry, Resource

from fieldvoice_api.pipeline.stt import SAMPLE_RATE, AudioError, SherpaEngine, Tokenizer, decode_flac, hotword_string, windows

from .conftest import SCHEMAS
from .test_reports import BUNDLE_SCHEMA

AUDIO = Path(__file__).parent / "fixtures" / "audio"
MODEL = Path(os.environ.get("FV_TEST_STT_MODEL", Path(__file__).parents[3] / "apps" / "android" / "models" / "stt" /
                            "sherpa-onnx-streaming-zipformer-en-20M-2023-02-17"))
TRANSCRIPT = Draft202012Validator({"$ref": "urn:fieldvoice:schema:review-bundle:1#/$defs/transcript"},
                                  registry=Registry().with_resource(BUNDLE_SCHEMA["$id"], Resource.from_contents(BUNDLE_SCHEMA)))
needs_model = pytest.mark.skipif(not (MODEL / "tokens.txt").exists(), reason=f"no local speech model at {MODEL}")


def chunks() -> list[bytes]:
    return [(AUDIO / f"pole-report-{i}.flac").read_bytes() for i in (1, 2)]


def test_flac_chunks_join_in_order_and_bad_audio_is_refused():
    pcm = decode_flac(chunks())
    assert pcm.dtype == np.float32 and 8.0 < len(pcm) / SAMPLE_RATE < 9.0
    with pytest.raises(AudioError, match="chunk 2 is not readable FLAC"):
        decode_flac([chunks()[0], b"fLaC" + b"x" * 64])


def test_long_audio_is_cut_in_the_quiet():
    rng = np.random.default_rng(1)
    pcm = rng.normal(0, 0.3, 70 * SAMPLE_RATE).astype(np.float32)
    pcm[22 * SAMPLE_RATE: 22 * SAMPLE_RATE + SAMPLE_RATE // 5] = 0   # a pause at 22 s
    ws = windows(pcm)
    assert ws[0][0] == 0 and ws[-1][1] == len(pcm) and all(a[1] == b[0] for a, b in zip(ws, ws[1:]))
    assert all(e - s <= 25 * SAMPLE_RATE for s, e in ws)
    assert 22 * SAMPLE_RATE <= ws[0][1] <= 22.2 * SAMPLE_RATE


@needs_model
def test_hotwords_are_spelled_in_the_models_own_tokens():
    tok = Tokenizer(MODEL / "tokens.txt")
    assert tok.encode("crossarms") == ["▁C", "RO", "S", "S", "AR", "M", "S"]
    assert hotword_string(tok, ["crossarms", "Crossarms", "pole", "§§"]) == "▁C RO S S AR M S/▁PO LE"


@needs_model
def test_a_local_model_transcribes_the_report_with_word_times():
    t = SherpaEngine(str(MODEL), mode="online", threads=2).transcribe(decode_flac(chunks()), [])
    TRANSCRIPT.validate(t.as_dict("trn_x"))
    assert "one zero zero one is leaning toward the road" in t.text and "insulators" in t.text
    words = t.segments[0].words
    assert [w.w for w in words[-3:]] == ["customers", "are", "out"]
    assert all(a.t_ms <= b.t_ms for a, b in zip(words, words[1:])) and words[-1].end_ms <= t.audio_ms
    # Rscribe T7.5: each word says how sure the model was, so the phone can underline the shaky ones.
    assert all(w.conf is not None and 0 < w.conf <= 1 for w in words)
    confs = sorted(w.conf for w in words)
    assert words[0].conf < confs[len(confs) // 2]   # it misheard the opening "pole": below the median


def test_a_words_confidence_is_its_least_likely_pieces():
    """Tokens ▁CRO SS ARMS (probabilities 0.9, 0.5, 1.0) are one word, as sure as its weakest piece."""
    import math

    from fieldvoice_api.pipeline.stt import _words

    toks, times = ["▁CRO", "SS", "ARMS", "▁OUT"], [0.0, 0.1, 0.2, 0.5]
    words = _words(toks, times, 1000, [math.log(p) for p in (0.9, 0.5, 1.0, 0.99)])
    assert [(w.w, w.conf, w.t_ms) for w in words] == [("crossarms", 0.5, 1000), ("out", 0.99, 1500)]
    assert words[0].as_dict() == {"w": "crossarms", "t_ms": 1000, "end_ms": 1500, "conf": 0.5}
    assert all(w.conf is None for w in _words(toks, times, 0))   # an engine without probabilities says nothing


@needs_model
def test_phrase_boosting_brings_out_the_orgs_words():
    """The small model hears "cross arms"; told the org stocks crossarms, it hears "crossarms"."""
    engine = SherpaEngine(str(MODEL), mode="online", threads=2, hotwords_score=4.0)
    pcm = decode_flac(chunks())
    assert "cross arms" in engine.transcribe(pcm, []).text
    assert "crossarms" in engine.transcribe(pcm, ["crossarms", "insulators"]).text


OFFLINE = Path(os.environ.get("FV_TEST_STT_OFFLINE_MODEL",
                              Path.home() / "models" / "stt" / "sherpa-onnx-nemo-parakeet-tdt-0.6b-v2-int8"))


@pytest.mark.skipif(not (OFFLINE / "tokens.txt").exists(), reason=f"no local Parakeet model at {OFFLINE}")
def test_parakeet_hears_speech_that_starts_on_the_first_sample():
    """T7.4: without leading silence Parakeet answered nothing for this clip (evals/stt clip 06)."""
    clip = Path(__file__).parents[3] / "evals" / "stt" / "clips" / "06.flac"
    t = SherpaEngine(str(OFFLINE), mode="offline", threads=2).transcribe(decode_flac([clip.read_bytes()]), [])
    assert "main and fifth street" in t.text.lower(), t.text
    first = t.segments[0].words[0]
    assert 0 <= first.t_ms < 500   # timings are the recording's, not the padded audio's
