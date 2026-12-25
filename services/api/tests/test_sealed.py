"""Content encryption at rest (plan 3.4, sealed.py)."""

from __future__ import annotations

import pytest

from fieldvoice_api.sealed import SealError, seal, unseal


def test_a_sealed_object_opens_only_with_its_org_key_and_object_key():
    blob = seal("s3cret", "org-1", "photos/org-1/A", b"image bytes")
    assert blob[:4] == b"FVC1" and b"image bytes" not in blob
    assert unseal("s3cret", "org-1", "photos/org-1/A", blob) == b"image bytes"
    assert seal("s3cret", "org-1", "photos/org-1/A", b"image bytes") != blob, "a fresh nonce each time"
    for secret, org, key in (("other", "org-1", "photos/org-1/A"), ("s3cret", "org-2", "photos/org-1/A"),
                             ("s3cret", "org-1", "photos/org-1/B")):
        with pytest.raises(SealError):
            unseal(secret, org, key, blob)
    flipped = blob[:-1] + bytes([blob[-1] ^ 1])
    with pytest.raises(SealError):
        unseal("s3cret", "org-1", "photos/org-1/A", flipped)
    with pytest.raises(SealError):
        unseal("s3cret", "org-1", "photos/org-1/A", b"plain")
