# Glossary

Canonical terms for the field-voice product (Android app, server, dashboard).

**Shift**
The period between a worker's visible "Start shift" and "Stop shift" during which the app listens for a trigger. A Shift contains many Sessions.
_Avoid:_ listening session, duty.

**Session**
One capture, from a trigger to its end, kept on one clock. It is the unit that gets uploaded and interpreted. Belongs to exactly one Shift.
_Avoid:_ recording (as a noun), clip, take.

**Recording**
The state a Session is in while audio is being kept. It is never a noun for the captured thing.

**Report**
The server's interpretation of a Session: typed fields, severity, location and status. A Session has at most one Report, and an answer to a spoken question is also a Report.
_Avoid:_ ticket, incident.

**Revision**
A worker's or reviewer's correction to a Report (a field, a word or the location). Kept as history, never overwritten.
_Avoid:_ edit, fix.

**Tool**
One vertical's configuration of the phone app: trigger phrases, the Report types offered and extra context to collect (for example, a utilities field crew).
_Avoid:_ flavour, variant.

**Pack**
The server-side bundle that gives one vertical its Report types, spatial phrases, map data and exporters.
_Avoid:_ plugin set, module.

**Audio epoch**
One unbroken run of microphone capture with its own time anchors. A restart of the microphone starts a new epoch.

**Pre-roll**
Audio from just before the trigger that is kept with the Session (never more than 2 s).
