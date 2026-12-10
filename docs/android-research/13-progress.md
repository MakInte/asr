# 13 — Implementation progress log

One entry per ticket, appended by whoever finishes it. Newest at the bottom. Record deviations from the plan and anything the next ticket needs to know.

| Ticket | Commit | Notes |
|---|---|---|
| T0.1 | 3973049 | Legacy code moved to `legacy/` |
| T0.2/T0.3 | 5645e66 | Gradle skeleton; Kotlin 2.4.21 (2.5 breaks Hilt); compileSdk 37.1 |
| T0.4 | e907fe6 | CI; not yet run on GitHub |
| T0.5 | 6ebbb0f | Schemas; `chunk_seq`; ReviewBundle = 09 shape + 08 review fields |
| T0.6 | 7f5374b | Hand-written Kotlin + pydantic models with conformance tests |
| T1.1 | see git log | Clocks and IDs in `core-model` (`fieldvoice.core.model`): id value classes (ULID-checked except server `ReportId`), `MonoNanos`, `FramePos`, `AudioEpoch`, `MonoClock`, hand-written `UlidGenerator` (no new dependency; monotonic within a ms and when the wall clock steps back; carries into the next ms on overflow instead of throwing). `TriggerSource` is a `typealias` of the wire `Trigger` enum, so there is one enum. `FrameTimeline`: frame↔mono from one `audio_anchor` at the nominal rate (62 500 ns/frame, exact round-trip); the drift fit stays server-side. `ClockAnchorPolicy`: periodic 60 s on mono time, plus forced anchors (session open/close, clock change, state) that reset the timer; GNSS fields only if the fix is < 10 s old; callers pass `seq`. `MonoUtcMapper`: latest-anchor rule per boot, GNSS point preferred; the server should mirror it. **`VirtualClock` lives in `core-model/src/testFixtures`** (Gradle `java-test-fixtures`); use it with `testImplementation(testFixtures(project(":core-model")))`. No Android `MonoClock` implementation yet; T1.3/T1.7 add the `SystemClock`-backed one. |
