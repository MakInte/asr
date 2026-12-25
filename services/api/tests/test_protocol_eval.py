"""`fieldvoice-protocol-eval` (Rscribe T7.26) on the shipped synthetic guides and cases, with fake models."""

from __future__ import annotations

import asyncio

from fieldvoice_api.pipeline import protocol_eval as pe

from .test_embed import HashEmbedder


class FirstSentence:
    """Quotes c1's first sentence word for word, and one sentence that is in no guide."""
    model = "first-sentence"

    def _refs(self, found):
        first = found[0].text.split(". ")[0]
        return [{"chunk": "c1", "quote": first}, {"chunk": "c2", "quote": "Always wear a blue helmet on Tuesdays."}]

    async def cite(self, report, found):
        return self._refs(found)

    async def ask(self, question, found):
        return "An answer.", self._refs(found)


def test_the_shipped_set_loads_and_every_expected_section_exists():
    guides = pe.load_guides(pe.REPO / "evals" / "protocols" / "guides")
    cases = pe.load_cases(pe.REPO / "evals" / "protocols" / "cases.jsonl")
    paths = [c.section_path for g in guides for c in g["chunks"]]
    assert {g["id"] for g in guides} == {"storm-patrol-safety", "vegetation-crews"}
    for case in cases:
        for e in case["expect"]:
            assert any(pe.in_expected(p, [e]) for p in paths), (case["id"], e)
    assert sum(1 for c in cases if not c["expect"]) >= 3          # out-of-scope questions
    assert pe.query_of(cases[0]).endswith("Hazard: wire down. Equipment: conductor.")


def test_run_scores_retrieval_and_the_check():
    guides = pe.load_guides(pe.REPO / "evals" / "protocols" / "guides")
    cases = pe.load_cases(pe.REPO / "evals" / "protocols" / "cases.jsonl")
    out = asyncio.run(pe.run(HashEmbedder(), FirstSentence(), guides, cases, k=8))
    r, m = out["retrieval"], out["model"]
    assert r["cases"] == len([c for c in cases if c["expect"]]) and 0 <= r["hit@1"] <= r["hit@3"] <= r["hit@8"] <= 1
    assert m["quotes"] == 2 * len(cases) and m["kept"] == len(cases)
    assert m["quote_validity_before_check"] == 0.5               # the made-up quote is always dropped
    assert m["literal_after_check"] == 1.0
    assert m["out_of_scope_refused"] == 0.0                      # this citer answers everything
    without = asyncio.run(pe.run(HashEmbedder(), None, guides, cases[:2], k=3))
    assert "model" not in without and without["retrieval"]["cases"] == 2
