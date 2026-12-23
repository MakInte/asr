# Rscribe demo: a wind-storm drill (T8.18)

A 25-minute demo of the whole Rscribe flow, played as a storm drill so nothing in it counts as real work:

**record → verify → feed → recommend → message → link → hotspot**

Everything is synthetic: the town, the storm, the guide and the people. The drill's storm event is an exercise.
Real KPIs, exports, OGC feeds and summaries leave it out, and every screen shows the exercise banner.

| File | What it is |
|---|---|
| [`schemas/examples/drill-demo.json`](../../schemas/examples/drill-demo.json) | The drill scenario: two crews, four scouters, ten calls |
| [`storm-safety-guide.md`](storm-safety-guide.md) | The guide the demo org uploads, so reports link to its sections |
| [`services/api/tests/test_demo.py`](../../services/api/tests/test_demo.py) | The dry run: the scenario through the real API, checking every step below |

## The story

A wind storm hits the east side of a small town. Four scouters in two crews patrol their feeders.

- Wires come down around Maple Street and Fifth Street, and a transformer catches fire there. That makes a
  cluster.
- Two lone faults are far off: one on County Road 12 and one on Oak Lane.
- A second scouter reports the same Maple Street wire.
- One scouter's outage count is misheard and corrected.

| Part | Crew | Calls |
|---|---|---|
| `east-1` | East crew (lead) | maple-wire, fifth-fire, oak-fire |
| `east-2` | East crew | maple-tree, alley-line, maple-out |
| `west-1` | West crew (lead) | west-lean, county-wire |
| `west-2` | West crew | school-wire, church-wire |

## Before the day

1. **The appliance** runs the release with the `ai` profile, so speech-to-text, extraction and retrieval are
   the real models. Run `birdseye preflight` and fix anything it reports.
2. **People.** In Keycloak, create four scouter accounts, one dispatcher and one supervisor in the demo org.
   Nobody cast in the drill may be on a real storm's crew or a standing crew.
3. **Phones.** Enroll four phones (or fewer, see "With fewer phones" below) and sign each one in as its scouter.
   Each phone reads dispatch messages aloud with its own voice.
4. **The guide.** As the supervisor, go to Guides and upload `storm-safety-guide.md` (`createGuide`, then
   `putGuideFile`). Wait until its version shows as indexed.
5. **The server-side dry run.** On a development checkout, this plays the same scenario through the real API
   with scripted speech and fake retrieval models:
   ```
   cd services/api && uv run pytest -q tests/test_demo.py
   ```
   It must pass. If it fails, the demo would fail at the same step.
6. **A rehearsal on the appliance.** Run the whole drill once, end it, and check its result (see the last
   step). Then start a fresh drill for the audience.

## Start the drill

As the supervisor, go to Storm → Drills → Create (`createDrill`):

1. Paste `drill-demo.json`. The page checks it against `schemas/drill-scenario.schema.json`.
2. Cast each part to its scouter.
3. Create it. The server makes the storm event `DRILL: Rscribe demo: wind storm on the east side`, the two
   crews, and their patrol zones.
4. Print each part's script from the drill's page (`getDrillScript`): when to speak, where to stand, and what
   to say. The phone app shows the drill in the shift briefing but has no script screen yet, so the scouters
   read from paper.

Open the dispatcher's console on the projector: the operations map, with the live feed beside it.

## Timeline

Times are from the start of the drill, as in the scenario's `at_s`. A presenter may go faster: the drill
matches each scouter's reports to their calls in order, not by the clock.

| Time | Who | What they say | What to show |
|---|---|---|---|
| 0:00 | presenter | — | The empty map, the exercise banner, the two patrol zones, the roster with four scouters available |
| 2:00 | east-1 | "Wire down across Maple Street, it is sparking and people are standing nearby." | **Record**, **verify**, **feed**, **recommend**, **message**, **link**: see the steps below |
| 4:00 | east-2 | "Tree on the line on Maple Street, the wire is down and arcing." | A second critical fault next to the first |
| 6:00 | west-1 | "Pole leaning about ten degrees toward the road, wires still up." | A medium report: no fault, accepted once checked |
| 8:00 | east-1 | "The transformer on Maple and Fifth is on fire, there is smoke." | Fire: the guide's section 2.2 on the report |
| 10:00 | west-2 | "Another wire down on Fifth Street behind the school, it is sparking." | The cluster grows |
| 12:00 | east-2 | "Line down in the alley off Maple, still energized on the ground." | |
| 14:00 | west-1 | "Wire down on County Road twelve, sparking in the ditch." | The suggestion ranks west-1 first: the nearest scouter, not the nearest crew lead |
| 16:00 | west-2 | "Wire down across Maple Street by the church, it is arcing." | **Link**: the possible duplicate |
| 18:00 | east-1 | "Smoke from a pole top fire on Oak Lane." | A lone fault far off |
| 20:00 | east-2 | "No power on the whole block on Maple, about forty customers out." | **Verify** with a correction |
| 22:00 | presenter | — | **Hotspot**: the analysis page |
| 24:00 | presenter | — | The drill's result, then end the drill |

## The steps

### Record (2:00)

east-1 holds the record button or says the wake phrase and speaks the line, standing at the script's point.
The phone records with the track and sends the audio to the appliance.

Say: *"Nothing left the building. Speech-to-text and the AI run on this server."*

### Verify (2:00, and again at 20:00)

The appliance transcribes, and the phone shows the words to check. A safety hazard ("sparking") doesn't wait:
the fault is on every map at once, and the report is made again when the check comes.

At 20:00 comes the check that matters. If the phone heard "fourteen customers", east-2 taps the word and
fixes it to "forty". If it heard right, east-2 shows the edit anyway on another word. The report then says
`customers_out: 40` and "verified".

Say: *"The scouter checks the words before anything reads them. The model never sees a transcript nobody
checked, unless the wait runs out, and then the report says it was unverified."*

### Feed (2:00 onward)

The live feed (dispatchers' home) fills as calls come in, newest first:

- `report_submitted` for each report;
- `transcript_verified` (the 20:00 one shows one edit);
- `dispatch_suggested` for each high or critical fault;
- `link_suggested` at 16:00;
- `message_sent` once the dispatcher sends a message.

Filter it to critical to show a dispatcher's view in a busy storm.

### Recommend (2:00)

A `dispatch_suggested` item appears seconds after the Maple wire is filed: "3 scouters could take this wire
down: …". Open it (`getRecommendation`). east-1, who found it, is first. Each candidate shows the drive time
and the reasons. Drive times are marked "approximate" unless OSRM routing is imported.

Say: *"It suggests; it never sends or assigns anything by itself."*

### Message (2:00)

From the suggestion, press **Message** on east-1. The composer opens with the fault and the suggestion
attached. Send, as urgent:

> Stay with the wire on Maple and keep people 35 feet back.

east-1's phone speaks it with the phone's own voice (no network voice), and the message's receipts go from
delivered to spoken to acknowledged. The suggestion now lists the message it led to.

### Link (2:00 and 16:00)

- **To the guide:** open the Maple wire's report. Its protocols panel cites *Storm patrol safety › 2 Hazards ›
  2.1 Downed conductors*, quoting "Keep everyone at least 35 feet back…", with a link to that place in the
  guide. Every quote is checked against the guide's text; a quote the model made up is dropped.
- **To the same fault:** at 16:00, west-2 reports the Maple wire again from 25 feet away. The feed shows
  `link_suggested`: a possible duplicate, with the distance and "same hazard type". Open the fault and
  **Confirm**. The second fault is marked a duplicate of the first and joins its group: one fault, two reports, each
  keeping its own evidence.

### Hotspot (22:00)

Go to Analysis → Hotspots and choose the drill's storm. The cells around Maple and Fifth are hot (Getis-Ord
Gi*, with a permutation p-value). The faults on County Road 12 and Oak Lane are not hot. Switch to density to
show the same cluster as a heat map.

Say: *"This is the same analysis a planner runs after a real storm, to see where to harden the feeder."*

### The result and the end (24:00)

Open the drill's result (`getDrillResult`). For each call it shows what was expected and what the pipeline
made of it: hazard, severity, fault, and the suggestion's ranking and who to tell. The totals should read
10 calls, 10 played, 10 ok. The "result fingerprint" is the same for any run that went the same way.

End the drill by closing its storm event. Its data stays as exercise data and never enters real figures.

## With fewer phones

- **One phone:** cast every part to a different user anyway, because a user plays one part. Sign the phone in
  as each scouter in turn before their calls. The drill matches reports to calls per user, in order, so the
  order of calls across parts doesn't matter.
- **Recorded clips:** a scenario call may name a `clip`, but the phone app doesn't play clips yet. On a noisy
  show floor, play a recording of the line from a speaker held next to the phone.

## If something goes wrong

| What happens | What to do |
|---|---|
| A call's words come out wrong | Correct them on the check screen. That is the verify step, so say so |
| No `dispatch_suggested` item | Suggestions are made only for high or critical faults. Check that the worker container is running (`docker compose ps` in the appliance directory) |
| No protocols on a report | The guide isn't indexed yet, or the embedding model isn't up. Use `POST /protocols/ask` to show retrieval live |
| No duplicate suggestion at 16:00 | The two points are more than `duplicate_distance_ft` (150 ft by default) apart. Stand closer |
| The hotspot page is empty | It reads the last 30 days unless a storm is chosen. Choose the drill's storm |
| A phone can't be cast | 409 `in_real_crew`: take that person off their standing crew, or cast someone else |

## What the dry run checks

`test_demo.py` plays the ten calls in order through the real API and pipeline (speech scripted with the
scenario's words; maple-out misheard as "fourteen" and corrected). It checks:

- the correction reaches the report;
- the feed's items;
- the Maple wire's ranking (east-1 first);
- a message from that suggestion reaching east-1's phone, with its receipt;
- the guide's downed-conductor section cited with a quote that is really in the guide;
- the duplicate link suggested and confirmed;
- the cluster's cells hot and the lone faults' cells not;
- the drill's own result all ok.

The dry run does not check the phones, the real models' accuracy or the dashboard, which the rehearsal
covers. The real models' figures are in `evals/`.
