# 06: Audio cleanup, speech-to-text, backend platform, reusable library, security, roadmap

Date: 2026-12-09. Scope: pipeline steps 2-4 of the brief (clean, transcribe, return for review), the
server that sits behind the Android app, the reusable library split, privacy, and a phased plan.
Facts are cited inline. Anything marked **[unverified]** could not be confirmed from a primary source
during this research and should be checked before it drives a decision.

## 0. What exists today (`project-alpha/server/vrec/`)

| File | What it does | Keep / change for the phone product |
|---|---|---|
| `audio.py` | ffmpeg decode of any format to 16 kHz mono float32; 16-bit WAV writer. | Keep as-is. It already accepts Opus/M4A, which the phone should upload. |
| `asr.py` | Whisper large-v3 via `mlx_whisper` (Apple silicon only). Loudness normalisation to -20 dBFS with soft-knee limiter; mixed Kannada-English `initial_prompt`; loop/hallucination detection (gzip ratio + regex); retries over temperatures and with/without prompt; drops Whisper's stock "thank you" phrases. No denoising. No word timestamps. | Keep the heuristics (they are the hard-won part). Put them behind an `AsrEngine` interface so `mlx` (Mac dev), `faster-whisper` (CUDA server) and hosted engines are interchangeable. Add word timestamps. |
| `transcribe.py` | Groups a day's WAVs into conversations by time gap, joins them, splits by pauses + speaker labels (`pipeline.Pipeline`), transcribes each clip, writes `transcript.json` / `.md`. File-system state, `fcntl` lock. | Logic moves into queue jobs; state moves from folders into Postgres + object storage. The "group by gap" step becomes unnecessary because the phone defines the session (wake word to end word). |
| `receiver.py` | Single-endpoint `PUT /upload` with shared `X-Token`, writes to disk, processes in a background thread. | Replace with an authenticated, resumable upload (tus) + job queue. |

The current pipeline already contains the most important empirical finding for audio: *level
normalisation mattered* ("quiet recordings come out garbled otherwise", `asr.py` docstring), and
nothing in the repo denoises before ASR. The evidence below says that is the right default.

---

## 1. Speech enhancement (denoising) for STT

### 1.1 Candidates

| Model | Licence | Cost / runtime | Notes |
|---|---|---|---|
| **DeepFilterNet 2/3** | MIT or Apache-2.0, "all code and model weights" ([repo](https://github.com/Rikorose/DeepFilterNet)) | RTF 0.19 single-threaded notebook CPU in the DFN3 paper ([arXiv 2305.08227](https://arxiv.org/abs/2305.08227)); a third-party ONNX export reports RTF 0.017 with 4 threads ([HF](https://huggingface.co/moonbox-dev/DeepFilterNet3-ONNX)) [third-party figure]. Rust `deep-filter` binary, LADSPA plugin, Python package. | Full-band 48 kHz. Best licence/quality/cost balance. Runs on phone CPU too (ONNX). The binary defaults to DFN2 and only takes 48 kHz WAV. |
| **RNNoise** (Xiph) | BSD-3-Clause ([repo](https://github.com/xiph/rnnoise)) | Tiny, C, AVX2/SSE4.1 paths; real-time on anything. | Old (2017 design, refreshed model format since v0.1.1). Mild suppression, fewer artefacts, weaker on non-stationary noise (rain, wind gusts). Good on-phone "monitor" denoiser. |
| **Meta `denoiser` (Demucs, DNS64)** | Weights **CC-BY-NC-4.0** ([HF mirror](https://huggingface.co/vokra/facebook-denoiser), [Qualcomm AI Hub](https://aihub.qualcomm.com/models/facebook_denoiser)) | Light, CPU real-time. | **Not usable commercially.** Exclude. |
| **SAM-Audio** (Meta, 2025) | [unverified licence] | GPU. | The 2026 study below found it *increased* Whisper WER. |
| **SpeechBrain SepFormer (WHAM! 16k enhancement)** | SpeechBrain toolkit is Apache-2.0; model-card licence **[unverified]** | Heavy (transformer separation), GPU for throughput. | 8/16 kHz. Separation-style models create artefacts that hurt ASR (see 1.2). |
| **Resemble Enhance** | MIT ([repo](https://github.com/resemble-ai/resemble-enhance)) | GPU; denoiser + generative "enhancer" (bandwidth extension). | The generative enhancer can invent content; use `--denoise_only` if at all. Playback only. |
| **NVIDIA Maxine Audio Effects (noise removal)** | Proprietary; Linux server SDK tied to NVIDIA AI Enterprise per forum/release notes ([SDK page](https://developer.nvidia.com/audio-effects-sdk), [R14 notes](https://forums.developer.nvidia.com/t/maxine-r14-release-notes-and-highlights/318615)) [licence terms unverified] | NVIDIA GPU required. | Lock-in and licence cost for a marginal gain. Not recommended. |
| **Android platform `NoiseSuppressor` / OEM processing** | Platform | Free, on-device. | Quality varies by OEM; see 1.4 for why the app should *avoid* it for the ASR stream. |

### 1.2 Does denoising help modern ASR? The evidence says usually not

- Whisper was trained on 680k hours of weakly supervised web audio; OpenAI attributes its
  robustness "to accents, background noise and technical language" to that data
  ([Whisper paper](https://cdn.openai.com/papers/whisper.pdf), [blog](https://openai.com/index/whisper/)).
  An analysis found Whisper's representation is *not* noise-invariant: it encodes the noise type and
  transcribes conditioned on it ([arXiv 2307.03183](https://arxiv.org/abs/2307.03183)). Removing noise
  with a front-end shifts the input away from what it learned.
- **"When De-noising Hurts" (Dec 2025)**: MetricGAN+ enhancement before Whisper, Parakeet,
  Gemini Flash 2.0 and Parrotlet-a on 500 medical recordings under nine noise conditions degraded ASR
  in *all* conditions and models; Whisper was the most sensitive
  ([arXiv 2512.17562](https://arxiv.org/abs/2512.17562)).
- **"When Denoising Hinders" (Mar 2026)**: SAM-Audio before Whisper raised WER/CER on noisy Bengali
  and English (relevant: an Indic language) despite better perceptual quality, and the harm grew with
  Whisper model size ([arXiv 2603.04710](https://arxiv.org/abs/2603.04710)).
- Mechanism: single-channel neural enhancement introduces *artefacts* that hurt ASR more than the
  residual noise did ([Iwamoto et al., "How bad are artifacts?", arXiv 2201.06685](https://arxiv.org/abs/2201.06685)).
  **Observation adding (OA)** - mixing the raw signal back into the enhanced one - raises the
  signal-to-artefact ratio and in their experiments beat *both* raw and enhanced input
  ([2201.06685](https://arxiv.org/abs/2201.06685); follow-up [arXiv 2311.11599](https://arxiv.org/abs/2311.11599)).
- Counterpoint: older single-channel time-domain enhancement gave >30% relative WER reductions on
  CHiME-4, mainly for GMM-HMM-era systems; the 2026 paper argues this does not carry over to large
  end-to-end models ([2603.04710](https://arxiv.org/html/2603.04710v1)).

Caveat: both 2025-26 papers are preprints with narrow test sets. Effect size depends on the
enhancer, noise type (wind and rain are non-stationary) and model. **Measure on our own audio.**

### 1.3 Recommendation

1. **Store and transcribe the raw audio.** Apply only gain/loudness normalisation (the existing
   `asr.louder` at -20 dBFS) and, optionally, a high-pass at ~80 Hz to cut wind rumble (a linear
   filter introduces no neural artefacts).
2. **Denoise for humans, not for the model.** Produce a DeepFilterNet3 copy (`playback.opus`) for
   the review screen and dashboard playback. MIT/Apache, cheap on CPU.
3. **Run a bake-off before deciding otherwise.** On the 20-clip `testset/` plus ~50 new phone/earbud
   clips with wind/rain/traffic, compare WER/CER for: raw; DFN3; OA mix `0.3*raw + 0.7*DFN3`
   (and 0.5/0.5); RNNoise. Adopt enhancement for ASR only for a noise class where it wins by a clear
   margin, and then preferably as OA. Keep the choice as a per-tenant pipeline setting.
4. **On the phone**, a cheap denoiser (RNNoise or DFN3 ONNX) is fine for the *wake-word / VAD*
   path and for live monitoring, but the uploaded track must be the unprocessed capture.
5. Never use generative enhancers (Resemble's enhancer stage, diffusion restorers) on evidence-grade
   audio: they can fabricate phonemes.

### 1.4 Capture matters more than cleanup

- Request `MediaRecorder.AudioSource.VOICE_RECOGNITION` (or `UNPROCESSED` where
  `AudioManager.getProperty(PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED)` is true). The Android CDD
  requires voice-recognition capture to have noise reduction and AGC disabled by default
  ([Android CDD 5.4](https://source.android.com/docs/compatibility/cdd)) [section number to re-check
  against the current CDD]. That gives the server a clean, un-artefacted signal.
- Classic Bluetooth headsets capture over HFP/SCO: mono, CVSD 8 kHz narrowband or mSBC 16 kHz
  wideband. Android's docs say Bluetooth Classic lowers quality when the mic is used; LE Audio (LC3)
  can capture at up to 32 kHz ([Android LE Audio overview](https://developer.android.com/develop/connectivity/bluetooth/ble-audio/overview)).
  Log the negotiated route/codec/sample rate as a `ContextEvent` per session so WER can be sliced by
  it. Expect 8 kHz CVSD sessions to be the worst; Whisper resamples everything to 16 kHz anyway.
- Upload as Opus mono 24-32 kbps (Ogg/WebM) to save data; ffmpeg in `audio.py` already decodes it.
  The claim that Opus at >=24 kbps has negligible WER impact is common but **[unverified]**; add it
  to the bake-off (WAV vs Opus 16/24/32 kbps).

---

## 2. Speech-to-text options (late 2026)

Hard requirement: **Kannada-English code-switching** (existing users), with English words kept in
Latin script as `asr.py` already does via prompt. Most headline ASR benchmarks are English/European
and say little about this.

### 2.1 Open / self-hostable models

| Model | Kannada? | Word timestamps | Licence | Notes |
|---|---|---|---|---|
| **Whisper large-v3** (current) | Yes (99 langs) but weak; FLEURS-kn zero-shot CER 18.7% per a fine-tune's model card ([BuzzASR/kannada](https://huggingface.co/BuzzASR/kannada)) [self-reported] | Yes, via cross-attention DTW (approximate) | MIT | Our tuned prompt + loop guards exist. Hallucinates on silence (already handled). |
| **Whisper large-v3-turbo** | Yes, but turbo trails large-v3 on low-resource languages (e.g. Pashto, ~15 points on one set) ([arXiv 2604.04598](https://arxiv.org/pdf/2604.04598)); drop noted for Thai/Cantonese ([write-up](https://medium.com/axinc-ai/whisper-large-v3-turbo-high-accuracy-and-fast-speech-recognition-model-be2f6af77bdc)) | Yes | MIT | ~4x faster decoder. Only worth it if the bake-off shows no Kannada loss. |
| **faster-whisper** (CTranslate2) | runtime | `word_timestamps=True`, built-in Silero VAD | MIT ([repo](https://github.com/SYSTRAN/faster-whisper)) | Recommended server runtime on NVIDIA; int8/fp16. Same weights as above. |
| **WhisperX** | runtime | Forced alignment via wav2vec2 phoneme models; a Kannada align model is not in its default set **[unverified]** | BSD-2 ([repo](https://github.com/m-bain/whisperX)) | Adds diarization (pyannote). Useful if we need tighter word times than DTW gives. |
| **whisper.cpp** | runtime | token-level timestamps | MIT ([repo](https://github.com/ggml-org/whisper.cpp)) | CPU/Metal/Vulkan; also Android (JNI). Large-v3 too slow on phones; small/base are poor on Kannada. |
| **AI4Bharat IndicConformer** (120M per-language; 600M multilingual, 22 Indic langs) | **Yes, purpose-built** ([600M card](https://huggingface.co/ai4bharat/indic-conformer-600m-multilingual), [kn 120M](https://huggingface.co/ai4bharat/indicconformer_stt_kn_hybrid_ctc_rnnt_large)) | CTC/RNNT frame timings (NeMo) | MIT ([repo](https://github.com/AI4Bharat/IndicConformerASR)) | Strong Kannada candidate; ONNX available. Code-switched English words likely come out in Kannada script **[unverified; test]**. |
| **IndicWhisper (Vistaar)** | Yes; lowest WER in 39/59 Indic benchmarks at publication ([arXiv 2305.15386](https://arxiv.org/abs/2305.15386)) | Whisper DTW | check repo licence **[unverified]** | Whisper-medium fine-tune (2023). Drop-in for our Whisper code path. |
| **Meta Omnilingual ASR** (CTC 300M-7B, LLM 300M-7B) | 1,600+ langs; Kannada presumably included **[unverified]** | CTC timings | Apache-2.0 ([blog](https://ai.meta.com/blog/omnilingual-asr-advancing-automatic-speech-recognition/), [paper](https://arxiv.org/abs/2511.09690)) | Worth one row in the bake-off; 300M CTC could even run on a phone. |
| **NVIDIA Parakeet-TDT-0.6B-v3 / Canary-1B-v2** | **No** (25 European languages) ([arXiv 2509.14128](https://arxiv.org/abs/2509.14128)) | Yes, good | CC-BY-4.0 per NGC; NVIDIA Open Model licence per another page ([NGC](https://catalog.ngc.nvidia.com/orgs/nvidia/-/collections/parakeet-tdt-0.6b/)) [conflict] | Top of the Open ASR Leaderboard for English (avg WER ~6.0-6.3 vs 7.44 for Whisper large-v3 in the Oct-2025 snapshot, [arXiv 2510.06961](https://arxiv.org/abs/2510.06961)). Use only for English-only tenants (e.g. a US utility). |
| **Kyutai STT** | **No** (en/fr 1B; en 2.6B) ([HF](https://huggingface.co/kyutai/stt-1b-en_fr)) | Yes, streaming | CC-BY-4.0 weights **[unverified]** | Streaming, 0.5 s delay. Not relevant for Kannada. |
| **Moonshine** | English-focused (v2 adds some languages; Kannada not listed **[unverified]**) | Limited | MIT ([repo](https://github.com/moonshine-ai/moonshine)) | Very small, fast on-device; good for wake/end-word or English drafts. |
| **sherpa-onnx** | runtime | per model | Apache-2.0 ([repo](https://github.com/k2-fsa/sherpa-onnx)) | The practical Android runtime: streaming + offline ASR, VAD, KWS (keyword spotting), on Android without internet ([docs](https://pub.dev/documentation/sherpa_onnx/latest/)). Runs NeMo CTC/Transducer, Whisper, Moonshine, Zipformer exports. |

Context: published Kannada WERs are high everywhere; dialectal Kannada systems "often exceed 20%"
WER and FLEURS-kn WER for a Whisper fine-tune is ~39% (CER ~10%)
([BuzzASR](https://huggingface.co/BuzzASR/kannada)). Kannada is agglutinative, so **score CER and
an entity-level metric (numbers, place names, asset IDs) as well as WER.** For this product an error
in "5 miles behind me" or a pole number matters far more than a suffix.

### 2.2 Hosted APIs

| Service | Kannada / code-mix | Word timestamps | Price (list, verify) | Notes |
|---|---|---|---|---|
| **Sarvam Saaras v4** | 22 Indic + English; `codemix` mode outputs English words in Latin and Indic words in native script; also `translit`, `translate`, `verbatim` ([docs](https://docs.sarvam.ai/api/models/saaras)) | `timestamp_granularity=word` (v4) | ~INR 30/hour (~USD 0.35) billed per second; diarization ~INR 45/hour ([pricing](https://docs.sarvam.ai/api/getting-started/pricing)) | **Best fit on paper.** Keyterm biasing (50 terms) is useful for asset names. Vendor-reported IndicVoices WER 19.3% for Saaras v3, ahead of GPT-4o-transcribe, Gemini 3 Pro, Nova-3, Scribe v2 ([Sarvam blog](https://sarvam.ai/blogs/asr)) - **vendor claim, not independently replicated**. REST 30 s limit; batch up to 2 h; realtime WebSocket. Saarika v2.5 is deprecated ([docs](https://docs.sarvam.ai/api/getting-started/models/saarika.md)). India-hosted (data-residency positive) **[unverified]**. |
| **ElevenLabs Scribe v2** | Kannada listed among ~90-100 languages ([docs](https://elevenlabs.io/docs/overview/capabilities/speech-to-text)) | Yes, word-level + diarization | USD 0.20/hour batch, 0.22/hour realtime per pricing page ([pricing](https://elevenlabs.io/pricing/api)) | Good generalist; code-switch handling for kn-en untested. |
| **Google Chirp 3** (Speech-to-Text v2) | `kn-IN` supported (Preview in some doc versions) ([docs](https://docs.cloud.google.com/speech-to-text/docs/models/chirp-3)) | Docs conflict across locales; test | GCP pricing | Has a regional Indian endpoint option **[unverified]**. |
| **Azure AI Speech** | `kn-IN` for fast transcription; "LLM Speech 09-2026" adds Kannada among 11 Indic languages ([language support](https://learn.microsoft.com/azure/ai-services/speech-service/language-support), [devblog](https://devblogs.microsoft.com/foundry/announcing-azure-ai-speech-llm-09-2026)) | Yes (fast transcription) | Azure pricing | Central India region; enterprise-friendly contracts. |
| **OpenAI `gpt-transcribe`** | Multilingual; takes a list of expected languages, prompts and keywords ([guide](https://developers.openai.com/docs/guides/speech-to-text)) | **Not documented** for gpt-transcribe; only `whisper-1` has word timestamps | per-token/minute, verify | `whisper-1`, `gpt-4o(-mini)-transcribe`, `-diarize` **shut down 2027-02-26** (same guide). Don't build on them. 25 MB limit. |
| **Deepgram Nova-3** | Kannada support **not confirmed** | Yes | ~USD 0.0043-0.0058/min (~0.26-0.35/h) ([pricing](https://deepgram.com/pricing)) | Excellent English/streaming; check language list before use. |
| **AssemblyAI** | Universal-2 covers 99 languages (Kannada not confirmed); STT-3.7 covers 32 ([models](https://www.assemblyai.com/docs/getting-started/models)) | Yes | Universal-2 USD 0.15/h; STT-3.7 USD 0.21/h ([pricing](https://www.assemblyai.com/pricing)) | Good English, speaker labels, PII redaction add-on. |

Self-host cost reference: one L4/RTX-4090-class GPU running faster-whisper large-v3 fp16/int8
transcribes many times faster than real time (the faster-whisper README reports ~13 min of audio in
about a minute on an RTX 3070 Ti for large-v2) ([README](https://github.com/SYSTRAN/faster-whisper)).
For field reports (a few minutes per worker per day), a single GPU serves hundreds of users; hosted
APIs at ~USD 0.15-0.35/hour of audio are also cheap. **Choose on accuracy and data residency, not
price.**

### 2.3 Recommendation

**(a) On-phone draft** (instant, offline, private; shown greyed until the server result arrives):

- Use **sherpa-onnx** as the single on-device speech runtime: keyword spotting for wake/end words,
  Silero VAD, and offline ASR.
- Draft model: **IndicConformer Kannada (120M, CTC head, int8 ONNX)** or **Omnilingual CTC 300M**,
  whichever wins the bake-off for kn-en on a mid-range phone (target: < 1x real time on a
  Snapdragon 7-series; [unverified, must benchmark]). For English-only tenants use Parakeet-TDT-0.6B-v3
  int8 or Moonshine via sherpa-onnx.
- Do not depend on Android's system `SpeechRecognizer` for Kannada: on-device language packs vary
  by OEM and Google app version **[unverified for kn-IN]**; offer it only as an optional fallback.
- The draft is a UX aid (and useful when offline), never the record of truth.

**(b) Server final**:

- **Default engine: self-hosted Whisper large-v3 on faster-whisper** (port `asr.py` heuristics
  unchanged; add `word_timestamps=True`) - it preserves today's tuned behaviour and keeps audio
  on-prem.
- **Run the bake-off in week 1-2** on `testset/` (+ new phone clips): Whisper large-v3, large-v3-turbo,
  IndicWhisper, IndicConformer-600M, Omnilingual, **Saaras v4 (`codemix`, word timestamps,
  keyterms)**, Scribe v2, Chirp 3. Metrics: WER, CER, numeric-entity accuracy, English-word-script
  accuracy, loop/hallucination rate, latency, cost.
- Likely outcome (to be confirmed): **Saaras v4 codemix as the primary for Kannada tenants who accept
  a hosted Indian processor; Whisper large-v3 (or IndicConformer + Whisper-ROVER) as the on-prem
  option; Parakeet for English-only tenants.** Make the engine a per-tenant setting.
- Always keep the engine name + version + parameters in the `Transcript` row so results are
  reproducible and re-runnable when a better model ships.

---

## 3. Backend architecture

### 3.1 Shape

```
 Android app ──tus (resumable)──▶ tusd ──S3 API──▶ Object store (audio, playback copies)
     │                              │ post-finish HTTP hook
     │ REST/JSON (OIDC JWT)          ▼
     ├────────────────────────▶ FastAPI "core-api" ──▶ Postgres 16 + PostGIS (+ job table)
     │◀── SSE / WebSocket ───────    │      ▲
     │◀── FCM push (wake app) ──     │      │ LISTEN/NOTIFY
                                     ▼      │
                              Workers (Procrastinate): enhance ▸ ASR ▸ align ▸ AI resolve ▸ RAG
                              (GPU node for ASR/LLM; CPU nodes for the rest)
 Dashboard (web, MapLibre GL JS) ──REST + SSE──▶ core-api      Overpass/tiles: self-hosted or cached
 Identity: Keycloak or Zitadel (OIDC), orgs ↔ realms/organizations, roles in JWT claims
```

### 3.2 Components and choices

| Concern | Choice | Why / source |
|---|---|---|
| API | **FastAPI** + Pydantic v2; OpenAPI is generated and becomes the contract for the Kotlin SDK. | Python matches the existing vrec code and ML stack. |
| Upload | **tus 1.0** protocol: [tusd](https://github.com/tus/tusd) (Go reference server) with S3 storage and an HTTP `pre-create` hook (auth + quota check in FastAPI) and `post-finish` hook (enqueue job). Client: [tus-android-client / tus-java-client](https://github.com/tus/tus-android-client) inside a WorkManager job. | tusd supports S3-compatible storage and HTTP/gRPC hooks; post-finish hooks are not retried, so the hook must only enqueue durably ([tusd hooks](https://tus.github.io/tusd/advanced-topics/hooks/), [tusd 2.0](https://tus.io/blog/2023/09/20/tusd-200)). Pure-Python alternative: [tuspyserver](https://pypi.org/project/tuspyserver/) (FastAPI router). Chunking per session is also fine: upload `chunk-0001.opus...` as separate tus uploads so a 2-hour session survives flaky field networks and the server can start ASR on early chunks. |
| Job queue | **Postgres-based: [Procrastinate](https://procrastinate.readthedocs.io/)** (or [PgQueuer](https://github.com/janbjorge/pgqueuer)). | No Redis/RabbitMQ to run; jobs enqueued in the same transaction as the DB row (no lost jobs); LISTEN/NOTIFY + `SKIP LOCKED`. Celery/RQ/Arq all need Redis; worth it only at much higher throughput. |
| Database | **Postgres 16 + PostGIS**; `geography(Point/Polygon, 4326)` for pins and uncertainty regions; `tstzrange` for session time; JSONB for vertical-specific payload validated against a JSON Schema. | Spatial queries ("open reports within 2 km of this substation"), GIST indexes, row-level security. |
| Object storage | S3 API. Dev: **MinIO** or **Garage/SeaweedFS**; prod: AWS S3 / GCS / Azure Blob or on-prem Ceph RGW. Bucket per tenant or prefix per tenant + SSE-KMS. | MinIO's community edition has moved to source-only distribution with reduced features in 2025 and its licence is AGPL-3.0 **[verify current status before choosing]**; Garage (AGPL) and SeaweedFS (Apache-2.0) are alternatives. |
| Auth + RBAC | OIDC provider (**Keycloak** or **Zitadel**, both open source, both support organisations/multi-tenancy). Roles: `field_worker`, `supervisor`, `admin`, plus `org_owner`, `auditor`, `service`. Enforce in FastAPI dependencies and **Postgres row-level security** keyed by `org_id` (set `app.org_id` per transaction). | Two-layer defence: a forgotten `WHERE org_id=` cannot leak another tenant. |
| Permissions | field_worker: create/read own sessions, confirm own transcripts. supervisor: read/annotate team sessions, dashboard, reassign. admin: users, protocols (RAG corpus), retention, engines. auditor: read-only incl. audit log. |  |
| Audit log | Append-only `audit_event` table (actor, org, action, object, before/after hash, ip, ts); insert via trigger + app; hash-chain rows (`prev_hash`) for tamper evidence; ship nightly to WORM storage (S3 Object Lock). | Needed for evidence-grade field reports. |
| Push to phone | **SSE** (`text/event-stream`) for "transcript ready / AI result ready" while the app is in the foreground (simpler than WebSockets, works through proxies, auto-reconnect); **FCM** data messages when backgrounded ([FCM docs](https://firebase.google.com/docs/cloud-messaging)). WebSocket only if we later stream audio live. | |
| AI step (brief step 5-6) | Separate worker queue `resolve` that takes a confirmed `Transcript` + `ContextEvent`s (GPS track, heading) and returns `Geometry` (point or uncertainty polygon); `answer` queue for RAG. Local LLM server (vLLM / llama.cpp server / LM Studio in dev). | Isolates GPU-heavy jobs; see other research docs for the resolver/model. |
| Map frontend | **MapLibre GL JS** (web dashboard) and **MapLibre Native Android** (phone review) with vector tiles from a self-hosted **Protomaps PMTiles** extract or [OpenFreeMap](https://openfreemap.org/); never bulk-load OSM tile servers. | Free, no API keys, offline-capable (PMTiles file on device). |
| Overlays (hospitals, prisons, substations) | Pre-extract with **Overpass** into PostGIS nightly per tenant service area, then serve as vector tiles/GeoJSON. Public Overpass instances are for light use; heavy or commercial use should self-host or pay ([OSM wiki](https://wiki.openstreetmap.org/wiki/Overpass_API), [Overpass manual](https://dev.overpass-api.de/overpass-doc/en/preface/commons.html)). US datasets (HIFLD, PHMSA) imported the same way. | Live Overpass calls from the app would be throttled and slow. |
| Observability | OpenTelemetry → Grafana/Loki/Tempo; per-job metrics (queue lag, RTF, WER on spot checks). | |

### 3.3 Session lifecycle (state machine)

`recording → uploading → uploaded → transcribing → draft_ready → (user edits) → confirmed →
resolving → resolved | needs_review → archived`. Every transition is an `audit_event` and an SSE/FCM
notification. Confirmation stores the *diff* between machine and human transcript (training data,
and a quality metric per engine).

### 3.4 Docker Compose (dev) and deploy path

```yaml
services:
  db:        { image: postgis/postgis:16-3.4, volumes: [pg:/var/lib/postgresql/data] }
  s3:        { image: minio/minio (or garage/seaweedfs), command: server /data }
  tusd:      { image: tusproject/tusd:v2, command: -s3-bucket=audio -hooks-http=http://api:8000/hooks/tus }
  idp:       { image: quay.io/keycloak/keycloak, command: start-dev }
  api:       { build: ./server, command: uvicorn core.api:app, depends_on: [db, s3, idp] }
  worker-cpu:{ build: ./server, command: procrastinate worker -q enhance,resolve,default }
  worker-gpu:{ build: ./server, command: procrastinate worker -q asr,llm, deploy: {resources: {reservations: {devices: [{capabilities: [gpu]}]}}} }
  llm:       { image: vllm/vllm-openai (or llama.cpp server) }
  dashboard: { build: ./dashboard }   # Vite + MapLibre GL JS
  tiles:     { image: protomaps/go-pmtiles, command: serve /tiles }
  caddy:     { image: caddy, ports: ["443:443"] }  # TLS, routes /files -> tusd, /api -> api
```

(Image tags illustrative; pin exact versions in the real file.) On a Mac dev box, run `worker-gpu`
natively with the existing mlx engine instead of in Docker.

Deploy path: (1) **pilot**: one VM with a GPU (or a Mac Studio on-prem for the existing users) running
the same Compose file, Caddy for TLS, nightly `pg_dump` + object-store replication; (2) **product**:
managed Postgres (with PostGIS) + managed S3 + containers on Kubernetes or a simpler PaaS
(Fly/Render/Cloud Run for CPU services), GPU workers on a separate autoscaled pool (or hosted ASR),
IaC with Terraform/OpenTofu, migrations with Alembic, CI building images per commit.

---

## 4. Library architecture for reuse across verticals

### 4.1 Core data model (vertical-agnostic)

```
Org ─< User (roles)            Org ─< Protocol (RAG docs, versioned)
Org ─< Session                 Session: id, org_id, user_id, device_id, app_id, vertical,
                                        started_at, ended_at, trigger (wake_word|button|auto),
                                        state, schema_version
Session ─< AudioChunk          seq, object_key, codec, sample_rate, route (bt_sco|le_audio|wired|builtin),
                               start_offset_ms, duration_ms, sha256
Session ─< ContextEvent        t_offset_ms (on the session's audio clock), wall_time, kind
                               (gps|heading|speed|battery|bt_route|activity|photo|tag|...),
                               payload JSONB (schema per kind), accuracy
Session ─< Transcript          engine, engine_version, params, language(s), kind (draft|final|human),
                               segments[{start_ms,end_ms,speaker,text,words[{w,start_ms,end_ms,conf}]}],
                               parent_id (human edit of a machine transcript)
Session ─< Utterance/Intent    span in a transcript, type (report|question|command), confidence
Intent  ─< Report              report_type (e.g. "utility.hazard", "construction.daily_log"),
                               payload JSONB validated by report_type schema, status, reviewer
Report  ─< Geometry            geom geography, kind (point|uncertainty_region|line), method
                               (gps_fix|relative_offset|landmark|geocode), confidence, explanation
Report  ─< Attachment          photos, playback audio clip refs
AuditEvent                      append-only
```

Key rule: **every time series is anchored to the session's audio clock** (`t_offset_ms`) *and* wall
time, so "about 5 miles behind me" spoken at 00:42 can be joined to the GPS fix and heading at 00:42.

### 4.2 Plugin points

| Plugin type | Interface (Python, server) | Examples |
|---|---|---|
| `AsrEngine` | `transcribe(audio, langs, hints) -> Transcript` | whisper-mlx, faster-whisper, saaras, scribe, parakeet |
| `Enhancer` | `process(audio) -> audio` | none, dfn3, oa_mix, rnnoise |
| `ContextSource` (Kotlin, phone) | emits `ContextEvent`s | gps, bt_route, activity recognition, OBD dongle, BLE sensor |
| `IntentClassifier` | `classify(transcript) -> [Utterance]` | rules, local LLM |
| `ReportType` | JSON Schema + extractor prompt/tooling + renderer | utility.hazard, construction.daily_log, inspection.pole |
| `SpatialResolver` ("conditionals") | `resolve(utterance, context) -> Geometry?` | relative_distance_bearing ("5 miles behind me"), near_landmark ("near a lake" via PostGIS/OSM), on_asset ("pole 1234") |
| `Answerer` | `answer(question, org_protocols) -> Answer` | local RAG |
| `Exporter` / `Sink` | `export(report)` | GeoJSON/KML (port `gpsmap.py`), CSV, webhook, ArcGIS, Procore |

Registration via Python entry points (`[project.entry-points."fieldvoice.report_types"]`) so a
vertical is an installable package, not a fork. A Claude skill per plugin type ("add a spatial
resolver", "add a report type") can scaffold the schema + code + tests from a template.

### 4.3 SDKs and schemas

- **JSON Schemas** (Draft 2020-12) in a `schemas/` package, one file per entity and per report type,
  with `$id` URLs that include a version (`.../report/utility.hazard/1.2.0.json`). Semantic versioning:
  additive = minor; breaking = major and a migration function. Both SDKs are generated/validated from
  them (Pydantic models via `datamodel-code-generator`; Kotlin via `kotlinx.serialization` classes
  generated from OpenAPI).
- **Kotlin client library** (`core-android`): recorder service (foreground service, wake/end word via
  sherpa-onnx KWS), `ContextSource` registry, local Room DB of sessions (encrypted), tus upload worker,
  SSE/FCM listener, transcript review UI components (Compose), MapLibre review map.
- **Python server library** (`core-server`): data model + Alembic migrations, FastAPI routers
  (sessions, uploads hooks, transcripts, reports, admin), Procrastinate tasks, plugin registry,
  engines. Apps import it and add routers/plugins.

### 4.4 Example: a "construction daily log" app on the platform

1. `pip install core-server construction-pack`; the pack registers `ReportType
   construction.daily_log` (schema: date, site_id, weather, crew[{trade, count, hours}],
   equipment[], deliveries[], work_completed[], delays[], safety_incidents[], photos[]),
   an extractor (LLM prompt + schema-guided JSON output), and an `on_site` resolver that snaps
   locations to the site polygon / grid lines ("east stair core, level 3").
2. Android: reuse `core-android`; the app module only supplies branding, the wake words, the list of
   context sources (GPS + photos), and a Compose form renderer generated from the schema.
3. Workers: during the day each utterance becomes a partial `Report`; at end-of-day a `merge` job
   folds them into one daily log; the supervisor confirms it on the dashboard; an `Exporter` posts it
   to the customer's PM system.
4. No change to core tables; the vertical lives in JSONB + schema + plugins.

---

## 5. Security and privacy

| Area | Recommendation |
|---|---|
| Phone at rest | Audio chunks and the session DB in app-private storage, encrypted with **Tink StreamingAead** (AES-GCM-HKDF) keyed from the Android Keystore; Room via SQLCipher or Tink-encrypted fields. Jetpack Security `EncryptedFile`/`EncryptedSharedPreferences` are deprecated; DataStore + Tink is the common replacement ([migration guide](https://proandroiddev.com/goodbye-encryptedsharedpreferences-a-2026-migration-guide-4b819b4a537a)) [third-party source]. Delete local audio after server ack (as the ESP32 receiver already does) unless the user is offline. |
| In transit | TLS 1.2+ everywhere; certificate pinning optional for managed devices; signed short-lived upload URLs/tokens per session. |
| Server at rest | Postgres on encrypted volumes; object store SSE-KMS with **per-tenant keys** (enables crypto-shredding a tenant); secrets in a vault/KMS, not env files in git. |
| Retention | Per-tenant policy objects: e.g. raw audio 30/90 days, playback copy 1 year, transcripts/reports per contract, audit log 7 years. Implement as a nightly job + S3 lifecycle rules; legal-hold flag overrides. |
| PII redaction | Two passes on transcripts: (1) deterministic regex (phone numbers, emails, Aadhaar/PAN, card numbers); (2) NER model (Microsoft **Presidio** or a local LLM) for names/addresses. Store redacted text for dashboards; keep the original only for roles with `pii:read`. Audio redaction (bleep spans) uses word timestamps - another reason to require them. Hosted ASR vendors with built-in PII redaction (AssemblyAI) exist, but redaction then happens off-prem. |
| Consent | Recording third parties: on-screen/audible indicator, tenant-configurable consent notice; India's DPDP Act 2023 and US state wiretap (two-party consent) laws apply - get legal review **[not researched in depth here]**. |
| Vendor ASR | If hosted ASR is used, a DPA, no-training/zero-retention settings, and region (India for Kannada tenants) per tenant. |

---

## 6. Phased roadmap

### Phase 0 - week 0-1: decisions by measurement
- Extend `testset/` with ~50 phone + earbud clips (BT SCO, wired, built-in; quiet, wind, rain, traffic).
- Bake-off script: engines x enhancers x codecs (Section 1.3, 2.3). Output a table; pick defaults.

### Phase 1 - MVP, weeks 1-6 (one tenant, existing Kannada users)
1. **Week 1-2**: `core-server` skeleton - Postgres/PostGIS schema (Session, AudioChunk, ContextEvent,
   Transcript, Report, Geometry, AuditEvent), FastAPI, Keycloak, tusd + MinIO, Procrastinate,
   Docker Compose. Port `asr.py` into `AsrEngine(whisper-mlx | faster-whisper)` with word timestamps.
2. **Week 2-4**: Android `core-android` - foreground recorder (`VOICE_RECOGNITION` source), button
   start/stop first (wake word comes in week 4-5), GPS ContextEvents on the audio clock, encrypted
   local store, tus upload in WorkManager, SSE/FCM for "transcript ready", review/edit/confirm screen.
3. **Week 4-5**: sherpa-onnx KWS wake/end words; DFN3 playback copy; confirm → `resolve` job with the
   simplest resolvers (current GPS fix; distance+bearing from heading); MapLibre pin/uncertainty
   circle on phone and dashboard.
4. **Week 5-6**: minimal dashboard (list + map + playback + transcript), roles field_worker/supervisor/
   admin, audit log, retention job, one-VM deploy. Exit criterion: 5 field users for 2 weeks.

### Phase 2 - pilot, months 2-4
- Hosted/alternate ASR engines per tenant (Saaras v4 etc.) chosen from bake-off; human-edit diffs feed
  a per-engine quality dashboard.
- On-phone draft ASR (sherpa-onnx + IndicConformer/Omnilingual CTC).
- RAG answers over protocols; Overpass/HIFLD overlays pre-extracted into PostGIS; more resolvers
  (near landmark, along road, asset ID).
- Report-type schemas + plugin registry formalised; first non-utility vertical (construction daily log)
  as a proof of reuse.
- PII redaction, consent flows, per-tenant KMS keys, backups/restore drill.

### Phase 3 - product, months 4-9
- Multi-tenant SaaS deploy (managed Postgres/S3, GPU pool or hosted ASR), SSO (SAML/OIDC per org),
  billing/quotas, SLA monitoring.
- Published SDKs (Kotlin on Maven, Python on PyPI), versioned JSON Schemas, Claude skills that
  scaffold new report types/resolvers, exporter marketplace (ArcGIS, Procore, webhooks).
- Fine-tune ASR on confirmed (human-corrected) transcripts per language once enough consented data
  exists (with explicit tenant opt-in).
- Security review/pen test, SOC 2 / ISO 27001 groundwork if selling to utilities.

### What to build first (order)
1. Bake-off harness (decides engine/enhancer/codec with data).
2. Data model + upload path (tus → S3 → job) - everything else hangs off it.
3. Phone recorder + context-on-audio-clock + review/confirm loop.
4. Resolver framework with 2 resolvers, map display.
5. Everything else.

---

## Unverified / open items
- Kannada on-device latency of IndicConformer/Omnilingual via sherpa-onnx on mid-range Android.
- Whether IndicConformer emits English words in Latin script on code-switched speech.
- Kannada coverage of Omnilingual ASR, Moonshine v2, Deepgram Nova-3, AssemblyAI Universal-2.
- Saaras v4 data residency/retention terms; Sarvam benchmark claims are vendor-reported.
- Licences: Kyutai weights, Parakeet v3 (CC-BY-4.0 vs NVIDIA Open Model licence), SepFormer card, IndicWhisper.
- Current MinIO community-edition status and licence.
- Opus bitrate effect on Kannada WER.
- Exact CDD section for VOICE_RECOGNITION processing requirements.
