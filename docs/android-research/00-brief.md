# Shared brief (input given to every research agent)

Repo: /Users/ovation/Projects/asr (branch `android-app`). Existing work:
- `voice-recorder/` and `project-alpha/`: ESP32-S3 wearable recorder firmware (C, ESP-IDF) + a Python
  "vrec" Mac server (`*/server/vrec/`): Drive/HTTP upload receiver, Whisper large-v3 (mlx) Kannada-English
  ASR, speaker diarization/naming, local LM Studio translation/summary, amount extraction, GPS logs ->
  KML/GPX/GeoJSON/OSM map. Project Alpha adds an LC76G GPS and live position reports to a "device tracker".
- `testset/`: 20-clip ASR evaluation set tooling.
The ESP32 was a prototype. The product is moving to an **Android phone app** used with **ordinary
earphones/earbuds that business people wear** (Bluetooth or wired headset mic).

Target pipeline (user's words, condensed):
1. Hands-free: a wake word starts recording; an end word stops it. While recording, the app logs
   location, time and other context, all time-aligned to the audio.
2. Audio is cleaned (denoise rain/wind/ambient, make speech crisp) for STT.
3. Sent to a server -> speech-to-text.
4. Transcript returned to the phone for review/confirmation.
5. Once confirmed -> server AI processing. Example: "an electrical transformer broke down about 5 miles
   behind me", "a tree fell on some wires about 10 feet from me, near a lake" -> resolve to a map pin,
   or if not resolvable, an uncertainty region ("cloud") on a map. Model candidate:
   https://github.com/NandhaKishorM/laya
6. If the utterance is a question -> answer with a local LLM + RAG over user-written protocols.
7. Generalise as a reusable **library** so custom tools can be built: utilities field crews, construction
   daily logs, anyone with busy hands whose manager needs the big picture (dashboard).
Wanted: a framework + Claude skills so new "conditionals" (new kinds of spatial/relative references,
new report types) can be added easily.
Known gaps (from a Copilot audit): no backend/dashboard app, no RBAC, no critical-load overlays
(hospitals/prisons via Overpass), no HIFLD/PHMSA data, no inspection payload schema, no Docker stack.

Write findings as Markdown. Be concrete, cite sources (URLs) for factual claims about APIs, licences,
hardware, OS restrictions. Date today: 2026-12-09. Prefer primary sources (Android developer docs,
vendor docs, GitHub repos). Mark anything you could not verify.
