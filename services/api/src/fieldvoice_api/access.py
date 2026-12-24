"""Who may do what (plan phase 0.5, SRV-SEC-3, T6.4): permission role × work function × territory.

`PERMISSIONS` is the one table of actions. It is provisional: 14 Q1 / D6 (which roles exist and what each
may do) is open, so it uses the five roles the server knows today (`dispatcher` added by T7.35). When the pilot utility confirms its
table, change it here and nowhere else.

* The role comes from the token (`Principal.roles`).
* A rule may require one of some work functions (`Rule.work_functions`); a user's work functions come from
  `app.user_access` (`load`).
* Territory is not checked here: it is row-level (migration 0018's RESTRICTIVE policies), so a user
  restricted to some territories never even reads a fault or report outside them. `Access.territory_ids`
  says which, for responses that need to tell the client.
"""

from __future__ import annotations

from collections.abc import Callable
from dataclasses import dataclass, replace
from datetime import datetime

from fastapi import Depends, Request

from . import audit
from .auth import KNOWN_ROLES, READ
from .db import Principal
from .deps import require
from .problems import ApiError

ALL_ROLES = frozenset(KNOWN_ROLES)
OPERATORS = frozenset({"field_worker", "supervisor", "admin"})
MANAGERS = frozenset({"supervisor", "admin"})
OVERSIGHT = frozenset({"supervisor", "admin", "auditor"})
#: Who uses the console (auth.WEB_ROLES): oversight plus the dispatcher, for what a dispatcher needs to see.
CONSOLE = OVERSIGHT | {"dispatcher"}
#: Who works the live picture: recommendations, roster, messages (Rscribe plan T7.13-T7.17).
DISPATCH = frozenset({"dispatcher", "supervisor", "admin"})


@dataclass(frozen=True)
class Rule:
    roles: frozenset[str]
    #: None: any work function, or none. Otherwise the user needs one of these.
    work_functions: frozenset[str] | None = None


#: action → who may. Provisional (module doc). Fault moves are `fault.move.<status>`.
PERMISSIONS: dict[str, Rule] = {
    "fault.file": Rule(ALL_ROLES),
    "fault.read": Rule(ALL_ROLES),
    "fault.move.assigned": Rule(MANAGERS),
    "fault.move.in_progress": Rule(OPERATORS),
    "fault.move.remediated": Rule(OPERATORS),
    "fault.move.verified": Rule(MANAGERS),
    "fault.move.cancelled": Rule(MANAGERS),
    "fault.move.duplicate": Rule(OPERATORS),
    "fault.link": Rule(OPERATORS | DISPATCH),            # T7.21: link faults, confirm or reject, split groups
    "fault.reopen": Rule(MANAGERS),                      # remediated → in_progress: a QA/QC call
    "fault.cancel_own_reported": Rule(frozenset({"field_worker"})),
    "report.revise_others": Rule(MANAGERS),             # 09 R5: the author, or a supervisor
    "events.dashboard": Rule(CONSOLE),
    "access.manage": Rule(frozenset({"admin"})),
    "data.import": Rule(frozenset({"admin"})),
    "asset.read": Rule(ALL_ROLES),
    "critical_load.read": Rule(ALL_ROLES),               # restricted rows: RLS, migration 0020
    "setup.read": Rule(ALL_ROLES),                       # the catalogue the phone syncs
    "setup.manage": Rule(frozenset({"admin"})),          # the setup tool (plan 1.6)
    "transcript.correct": Rule(OPERATORS),               # plan 2.4: own sessions, or a supervisor's/admin's any
    "transcript.correct_others": Rule(MANAGERS),
    "accuracy.read": Rule(OVERSIGHT),
    "accuracy.manage": Rule(frozenset({"admin"})),
    "crew_alert.create": Rule(OPERATORS),                # plan 3.1
    "crew_alert.read": Rule(ALL_ROLES),
    "crew_alert.clear": Rule(OPERATORS),
    "user.read": Rule(CONSOLE),                          # plan 3.3: who can be put on a crew
    "storm.read": Rule(ALL_ROLES),
    "storm.manage": Rule(MANAGERS),
    "licence.read": Rule(ALL_ROLES),    # plan 6.6: the licence banner
    "drill.manage": Rule(MANAGERS),
    "device.read": Rule(OVERSIGHT),     # T8.19: the org's phones, revoked and wiped ones included
    "device.manage": Rule(frozenset({"admin"})),   # revoke, order a wipe; step-up (revocation.py)     # plan 6.8: make a storm drill and read its result
    "crew.read": Rule(ALL_ROLES),
    "crew.manage": Rule(MANAGERS),
    "work_order.read": Rule(ALL_ROLES),                  # field workers: their own crew's only
    "work_order.read_all": Rule(CONSOLE),
    "work_order.manage": Rule(MANAGERS),                 # create, assign, ETR, priority, cancel
    "work_order.progress": Rule(OPERATORS),              # in_progress, complete, ETR (APP-GDE-2): the assigned crew
    "photo.upload": Rule(OPERATORS),                     # plan 3.4
    "photo.read": Rule(ALL_ROLES),
    "sign_off.create": Rule(OPERATORS),                  # plan 3.5
    "sign_off.read": Rule(ALL_ROLES),
    "guide.read": Rule(ALL_ROLES),                       # plan 3.6
    "guide.manage": Rule(MANAGERS),
    "guest.manage": Rule(MANAGERS),                      # plan 3.7: enrolment codes, storm guests
    "briefing.read": Rule(ALL_ROLES),
    "triage.read": Rule(CONSOLE),                        # plan 4.1, 4.5: the queue and priority scores
    "patrol.read": Rule(ALL_ROLES),                      # plan 4.3, 4.8
    "patrol.manage": Rule(MANAGERS),
    "report.read": Rule(ALL_ROLES),                      # plan 4.2: field workers see their own (RLS)
    "audio.play": Rule(OVERSIGHT),                       # plan 4.2: every playback is audited
    "kpi.read": Rule(OVERSIGHT),                         # plan 4.7, 4.8: storm KPIs, roll-ups, fleet health
    "summary.read": Rule(OVERSIGHT),                     # plan 5.1: faults by area and by user
    "export.read": Rule(ALL_ROLES),                      # plan 5.2: rows by RLS, columns by role
    "layer.read": Rule(ALL_ROLES),                       # plan 4.6: the map's layer catalogue
    "weather.read": Rule(ALL_ROLES),
    "weather.import": Rule(MANAGERS),                    # weather only from a manual upload
    "customer_count.read": Rule(OVERSIGHT),
    "gis_key.manage": Rule(OVERSIGHT),                   # plan 5.2: own keys for desktop GIS (OGC API)
    "gis_key.manage_all": Rule(frozenset({"admin"})),    # see and revoke anyone's
    "web_key.register": Rule(CONSOLE),                   # T7.35 B1: the console's browser keys (auth.WEB_ROLES)
    "web_key.manage_all": Rule(frozenset({"admin"})),    # see and revoke anyone's
    "audit.read": Rule(frozenset({"admin", "auditor"})),  # plan 5.4: checkpoints, anchor files, SIEM export
    "evidence.export": Rule(OVERSIGHT),                  # plan 5.3: a work order's evidence pack (audio included)
    "trail.export": Rule(OVERSIGHT),                     # T7.34: where people were; not for territory-limited users
    "break_glass.request": Rule(ALL_ROLES),              # plan 5.5: ask for a role for a while; see own requests
    "break_glass.read_all": Rule(frozenset({"admin", "auditor"})),
    "break_glass.decide": Rule(frozenset({"admin"})),    # never the requester; step-up (breakglass.py)
    "retention.read": Rule(frozenset({"admin", "auditor"})),  # plan 5.5: rules, deletion receipts, legal holds
    "retention.manage": Rule(frozenset({"admin"})),      # step-up; not by a break-glass grant
    # Rscribe (T7.35): granted now so the console can show them; the routes come with their tickets.
    "feed.read": Rule(CONSOLE),                          # T7.14 live feed
    "feed.audio": Rule(MANAGERS),                        # T7.14: a feed item's audio (dispatch who may play it)
    "analysis.read": Rule(CONSOLE),                      # T7.23 hotspots, density (the report analysis page)
    "roster.read": Rule(DISPATCH),                       # T7.13 roster and stats
    "recommend.read": Rule(DISPATCH),                    # T7.19 who should go, what to tell whom
    "message.send": Rule(frozenset({"dispatcher", "supervisor"})),  # T7.16 TTS messages to scouters
    "message.read": Rule(CONSOLE),                       # T7.16: messages are evidence; auditors read them
}

#: Actions a break-glass grant never gives: they need the role itself (breakglass.refuse_break_glass and the
#: checks in webkeys.py). `GET /me` leaves them out of `break_glass_permissions`.
NOT_BY_BREAK_GLASS = frozenset({"break_glass.decide", "retention.manage", "web_key.register", "web_key.manage_all"})


@dataclass(frozen=True)
class Access:
    work_functions: frozenset[str] = frozenset()
    territory_ids: tuple[str, ...] | None = None   # None: unrestricted
    expires_at: datetime | None = None


UNRESTRICTED = Access()


def allows(roles: tuple[str, ...] | frozenset[str], action: str, work_functions: frozenset[str] = frozenset()) -> bool:
    """Whether a caller with `roles` and `work_functions` may do `action`. Unknown actions: no."""
    rule = PERMISSIONS.get(action)
    if rule is None or not rule.roles & set(roles):
        return False
    return rule.work_functions is None or bool(rule.work_functions & work_functions)


def needs_work_function(action: str) -> bool:
    rule = PERMISSIONS.get(action)
    return rule is not None and rule.work_functions is not None


async def load(conn, p: Principal) -> Access:
    """The caller's work functions and territories. An expired assignment (a storm guest's) is refused."""
    row = await (await conn.execute(
        "SELECT work_functions, territory_ids, expires_at, expires_at <= now() AS expired "
        "FROM app.user_access WHERE user_id = %s", (p.user_id,))).fetchone()
    if row is None:
        return UNRESTRICTED
    if row["expired"]:
        raise ApiError(403, "access_expired", "this account's access has ended")
    return Access(frozenset(row["work_functions"]),
                  tuple(row["territory_ids"]) if row["territory_ids"] is not None else None, row["expires_at"])


def permit(action: str, *scopes: str, base: Callable | None = None) -> Callable:
    """A route dependency: the caller (as `require`) if their role, work function and assignment allow
    `action`; 403 otherwise. Rows outside their territories stay invisible to them anyway (RLS).
    `base`: another credential dependency in place of `require` (the OGC routes' `giskeys.gis_or_token`)."""
    base = base or require(*(scopes or (READ,)))

    async def dep(request: Request, p: Principal = Depends(base)) -> Principal:
        if not PERMISSIONS.get(action, Rule(frozenset())).roles & set(p.roles):
            p = await break_glass(request, p, action)
        async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
            access = await load(conn, p)
        if not allows(p.roles, action, access.work_functions):
            raise ApiError(403, "forbidden", f"{action} needs another work function")
        request.state.access = access
        return p

    dep.accepted_scopes = base.accepted_scopes  # type: ignore[attr-defined]  # test_contract reads it
    return dep


async def break_glass(request: Request, p: Principal, action: str) -> Principal:
    """The caller's role can't do `action`: a live break-glass grant of a role that can (plan 5.5,
    breakglass.py) lets them, and this use is an audit event in its own transaction (kept even if the
    request then fails). No grant: 403. A GIS key never uses one."""
    roles = sorted(PERMISSIONS.get(action, Rule(frozenset())).roles)
    grant = None
    if roles and p.gis_key_id is None:
        async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
            grant = await (await conn.execute(
                """SELECT id, role FROM app.break_glass
                   WHERE requested_by = %s AND approved AND revoked_at IS NULL AND now() < expires_at
                     AND role = ANY(%s) ORDER BY expires_at DESC LIMIT 1""", (p.user_id, roles))).fetchone()
            if grant is not None:
                await audit.record(conn, p.org_id, str(p.user_id), "break_glass.used", grant["id"],
                                   {"role": grant["role"], "action": action, "method": request.method,
                                    "path": request.url.path}, request.state.request_id)
    if grant is None:
        raise ApiError(403, "forbidden", f"your role can't do {action}")
    return replace(p, roles=(*p.roles, grant["role"]), break_glass=grant["id"])
