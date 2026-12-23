"""`GET /me`: who the caller is and what they may do (Rscribe plan T7.35 B2, FUR §2 and §9 B2).

The console builds its menus and buttons from this, not from a role list of its own, so a change to
`access.PERMISSIONS` reaches it without a console release. Any signed-in user may call it.

* `roles`: the token's roles. `break_glass`: the caller's live approved grants (plan 5.5) with their
  expiry; `break_glass_permissions` the actions those grants add, without those a grant never gives
  (`access.NOT_BY_BREAK_GLASS`). The console shows the banner of FUR §7.18 while there is one.
* `permissions`: every action the caller's own roles and work functions allow.
* `territories`: null when unrestricted, else the territories the caller sees (rows outside them are
  invisible anyway, by RLS).
* `access_expires_at`: a storm guest's end of access; null for everyone else.
* `credential`: how this request was signed: `device` (an enrolled phone's DPoP key), `web_key` (a
  browser's, T7.35 B1) or `bearer` (an org that allows bearer tokens).
"""

from __future__ import annotations

from typing import Any

from fastapi import APIRouter, Depends, Request
from fastapi.responses import JSONResponse

from . import access
from .access import NOT_BY_BREAK_GLASS, PERMISSIONS, allows
from .auth import READ
from .db import Principal
from .deps import require

router = APIRouter(tags=["access"])


def iso(v) -> str | None:
    return v.isoformat() if v else None


@router.get("/me", operation_id="getMe")
async def get_me(request: Request, p: Principal = Depends(require(READ))):
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        acc = await access.load(conn, p)
        org = await (await conn.execute("SELECT id, slug, name FROM app.org WHERE id = %s", (p.org_id,))).fetchone()
        user = await (await conn.execute("SELECT id, display_name FROM app.app_user WHERE id = %s",
                                         (p.user_id,))).fetchone()
        grants = await (await conn.execute(
            """SELECT id, role, expires_at FROM app.break_glass
               WHERE requested_by = %s AND approved AND revoked_at IS NULL AND now() < expires_at
               ORDER BY expires_at DESC""", (p.user_id,))).fetchall()
        territories = None
        if acc.territory_ids is not None:
            territories = [{"id": r["id"], "name": r["name"]} for r in await (await conn.execute(
                "SELECT id, name FROM app.territory WHERE id = ANY(%s) ORDER BY name, id",
                (list(acc.territory_ids),))).fetchall()]
    own = sorted(a for a in PERMISSIONS if allows(p.roles, a, acc.work_functions))
    granted_roles = (*p.roles, *(g["role"] for g in grants))
    extra = sorted(a for a in PERMISSIONS if a not in own and a not in NOT_BY_BREAK_GLASS
                   and allows(granted_roles, a, acc.work_functions))
    body: dict[str, Any] = {
        "org": {"id": str(org["id"]), "slug": org["slug"], "name": org["name"]},
        "user": {"id": str(user["id"]), "display_name": user["display_name"]},
        "roles": list(p.roles),
        "break_glass": [{"id": g["id"], "role": g["role"], "expires_at": iso(g["expires_at"])} for g in grants],
        "permissions": own,
        "break_glass_permissions": extra,
        "work_functions": sorted(acc.work_functions),
        "territories": territories,
        "access_expires_at": iso(acc.expires_at),
        "credential": "web_key" if p.web_key_id else ("device" if p.jkt else "bearer"),
        "web_key_id": p.web_key_id,
        "signed_in_at": p.auth_time,
    }
    return JSONResponse(body, headers={"Cache-Control": "no-store"})
