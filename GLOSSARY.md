# Glossary

Canonical terms for Rscribe (Android app, server, dashboard). Code, packages and the appliance CLI keep the older names `fieldvoice` and `birdseye`; only what people read says Rscribe.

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

**Scouter**
A `field_worker` whose work function is `patrol`: they drive the network looking for faults and report what they see. Repair crews are field workers too, but not scouters.
_Avoid:_ patroller, inspector, worker (when the patrol role is meant).

**Verification**
The scouter's check of a Session's transcript on the phone before extraction runs. Urgent Sessions skip it and are verified afterwards; one left unverified past the org's timeout is extracted from the raw transcript and marked `unverified`.
_Avoid:_ approval, review (review is the dispatcher's).

**Dispatch message**
A short message from a dispatcher to one or more scouters, read aloud on the phone with an offline voice when the scouter isn't busy. It can ask the scouter to go somewhere.
_Avoid:_ ask-the-worker, push, alert (alerts are crew alerts).

**Link**
A recorded relation between two Reports, either `duplicate` (the same fault reported twice) or `related` (different faults with a common cause). Suggested by the server, confirmed by a person.
_Avoid:_ merge, match.

**Group**
The set of Reports joined by Links, shown and handled as one fault on the dashboard.
_Avoid:_ cluster (a cluster is a map rendering), incident.
