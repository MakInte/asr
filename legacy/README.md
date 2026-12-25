# Legacy (frozen)

The prototype that came before the Android app. Kept for reference and for importing old data; nothing outside `legacy/` may import from it.

| Folder | What it is |
|---|---|
| `voice-recorder/` | ESP32-S3 wearable recorder firmware and the `vrec` Mac batch pipeline (Whisper, diarisation, LM Studio, maps) |
| `project-alpha/` | The same, plus an LC76G GPS and a live device tracker |
| `testset/` | The 20-clip Kannada-English ASR evaluation set tooling |

The product moved to an Android app for the US market ([ADR-0001](../docs/adr/0001-us-only-english-pilot.md)). Parts worth keeping (the number parser, evidence checks against the transcript, map writers, the receiver's store-then-reply behaviour) are ported into `packages/fieldvoice-core` rather than imported from here.
