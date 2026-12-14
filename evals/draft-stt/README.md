# Draft STT eval (T5.16)

`report.json` is written by `wakeword-sherpa`'s `DraftSttReplayTest`
(`./gradlew :wakeword-sherpa:test --tests '*DraftSttReplay*'` from `apps/android`). It runs every
candidate streaming model in `apps/android/models/stt` over the replay speech clips and records, per
model and condition, word error rate (overall, by voice, the three worst clips), real-time factor and
model size.

| Input | From |
|---|---|
| Models | `apps/android/tools/fetch-models.sh` (the pilot); `--stt-candidates` adds the two icefall zipformers |
| Clips | `apps/android/tools/make-kws-fixtures.sh` (macOS `say`): `evals/wakeword/audio/neg/<n>__<voice>.wav` |
| References | `evals/wakeword/neg_lines.txt`, line n is clip n |

Conditions: `clean`, and `white_noise_10db` (Gaussian noise 10 dB below each clip's voiced RMS).
WER uses `WordErrorRate` (wakeword-api): lower case, punctuation dropped, numbers compared as written.

**What it is not.** Synthetic voices, several of them novelty voices (albert, fred, junior), on a laptop
CPU. It ranks models and catches regressions (the test fails if the pilot model's WER passes 0.35 clean
or 0.75 noisy, or it runs slower than real time). Field WER and phone RTF need recordings and hardware.
The emulator run (`capture-sdk` `DraftSttOnDeviceTest`) logs load time and RTF on the host's CPU.
