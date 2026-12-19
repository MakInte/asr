"""The asset register (plan phase 1.2–1.3, SRV-DM-3/5): hierarchy queries over `app.asset`.

Assets form a tree through `parent_id`: substation → circuit → span → pole or equipment. A fault names
the asset it is on (`hazard_flag.asset_id`), so "every open fault on a circuit" is every open fault on the
circuit or anything below it.
"""

from __future__ import annotations

# Not yet closed out: `remediated` still waits for someone to verify it.
OPEN_STATUSES = ["reported", "assigned", "in_progress", "remediated"]

OPEN_FAULTS_UNDER_SQL = """
SELECT f.id, f.hazard_type, f.severity, f.status, f.asset_id, s.depth
FROM app.asset_subtree(%s) s
JOIN app.hazard_flag f ON f.org_id = (SELECT app.current_org()) AND f.asset_id = s.id
WHERE f.status = ANY (%s)
ORDER BY s.depth, f.created_at, f.id"""


async def open_faults_under(conn, asset_id: str) -> list[dict]:
    """Open faults on `asset_id` or any asset below it, nearest first. Needs the caller's org context."""
    cur = await conn.execute(OPEN_FAULTS_UNDER_SQL, (asset_id, OPEN_STATUSES))
    return list(await cur.fetchall())
