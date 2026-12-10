"""Report confirmations and revisions. No reports exist in this slice, so every id is 404;
the stub report endpoint (plan 13 T4.1) replaces these handlers."""

from __future__ import annotations

from typing import Annotated

from fastapi import APIRouter, Depends, Path

from .auth import READ
from .db import Principal
from .deps import require
from .problems import not_found

router = APIRouter(tags=["reports"])
Rid = Annotated[str, Path(min_length=1, max_length=64)]


@router.post("/reports/{rid}/confirmations", operation_id="confirmReport")
async def confirm_report(rid: Rid, p: Principal = Depends(require(READ))):
    raise not_found("no such report")


@router.post("/reports/{rid}/revisions", operation_id="reviseReport")
async def revise_report(rid: Rid, p: Principal = Depends(require(READ))):
    raise not_found("no such report")
