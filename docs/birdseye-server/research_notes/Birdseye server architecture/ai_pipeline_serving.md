# Serving the STT + AI extraction pipeline for Birdseye (on-prem or customer cloud)

Research date: 2026-12-17. Scope: US English only. Facts I fetched in this session have a link. Items marked **[unverified]** come from my background knowledge or a snippet I could not open, and need checking before anyone cites them. All sizing numbers are my own **inferences** built from the cited throughputs.

---

## 1. Which English STT models are best for noisy field speech (2025–2026)?

### Takeaway
On public benchmarks, NVIDIA's FastConformer models (Parakeet TDT 0.6B v2/v3, Canary 1B v2) match or beat Whisper large-v3 on accuracy. They are also 5–50× faster, carry a commercial-friendly CC-BY-4.0 licence (confirmed for Parakeet v2), and support decode-time phrase boosting that needs no retraining. Whisper large-v3 / turbo is still the safer choice for long-form robustness and has the larger ecosystem. Neither has been measured on storm-field audio. Birdseye must build its own noisy test set and run a head-to-head before picking.

### Cited Findings
- On the Open ASR Leaderboard (paper arXiv 2510.06961), average WER / RTFx: Parakeet TDT 0.6B v2 = 6.05 / 3386; Parakeet TDT 0.6B v3 = 6.32 / 3333; Canary 1B v2 = 7.15 / 749; Whisper large-v3 = 7.44 / 145.5; Canary-Qwen-2.5B = 5.63 / 418 (best WER in an earlier snapshot). Numbers shift between paper versions and hardware. — [Open ASR Leaderboard paper v3/v4](https://arxiv.org/html/2510.06961v3); [search summary of tables](https://arxiv.org/html/2510.06961v4)
- HF blog (21 Nov 2025): Canary-Qwen-2.5B, Granite-Speech-3.3-8B and Phi-4-Multimodal have the lowest WER, but their LLM decoders are slower. CTC/TDT decoders give "10–100× faster throughput" with "slightly higher error rates". On the long-form track, Whisper large-v3 is the best open model (WER 6.43, RTFx 68.6). Parakeet CTC 1.1B scores WER 6.68 at RTFx 2794. Closed-source systems "still edge out open ones" on long-form. — [HF blog, Open ASR Leaderboard trends](https://huggingface.co/blog/open-asr-leaderboard)
- Parakeet TDT 0.6B v2 model card (released 1 May 2025, CC-BY-4.0, commercial use OK). Per-dataset WER: AMI 11.16, Earnings-22 11.15, GigaSpeech 9.74, LS-clean 1.69, LS-other 3.19, SPGI 2.17, TEDLIUM 3.38, VoxPopuli 5.95. Noise robustness, MUSAN noise/music, average WER: clean 6.05 → 10 dB SNR 6.95 → 5 dB 8.23 → 0 dB 11.88 → −5 dB 20.26. Telephony (8 kHz μ-law) adds only 4.1% relative. Outputs punctuation, capitalisation and word timestamps. Handles up to 24 min in a single pass. Tested on A10, A100, A30, H100, L4, L40, T4 and V100. — [nvidia/parakeet-tdt-0.6b-v2](https://huggingface.co/nvidia/parakeet-tdt-0.6b-v2)
- The Canary-1B-v2 / Parakeet-TDT-0.6B-v3 paper (Sep 2025) describes both as efficient multilingual ASR/AST models. Its claim that Canary-1B-v2 runs "≈7–10× faster" than the comparison models came from a search snippet. — [arXiv 2509.14128](https://arxiv.org/pdf/2509.14128)
- An independent L4 benchmark by E2E Networks (27 Mar 2026, LibriSpeech, 100 samples) measured Whisper large-v3-turbo at WER 8.9% (8.1% with beam 4), throughput 34–41× real time, about 2.1–2.3 GB VRAM. Parakeet TDT 0.6B v3 reached 80× at batch 1 and 239× at batch 8, using about 5.2 GB. Nemotron-speech-streaming-en-0.6b (cache-aware streaming RNNT) reached 87× at batch 1 and 259× at batch 8, using 1.7–2.8 GB. The authors warn that NeMo WER here is inflated 2–3 points absolute by normalisation, so their Parakeet WER (15.7%) does not compare with the leaderboard figure. — [E2E Networks L4 benchmark](https://www.e2enetworks.com/blog/benchmarking-asr-models-nvidia-l4-parakeet-whisper-nemotron.md)
- Distil-large-v3 on YouTube-Commons long-form scores WER 13.5 with faster-whisper vs 14.8 with transformers. This is the only distil number I found. — [faster-whisper README](https://github.com/SYSTRAN/faster-whisper)
- **[unverified]** Licences: Whisper (all sizes) is MIT. Canary-1B-v2 and Parakeet v3 are CC-BY-4.0. Canary-Qwen-2.5B is CC-BY-4.0. Granite-Speech is Apache-2.0. Moonshine (Useful Sensors) is MIT for English. Kyutai STT is CC-BY-4.0 weights + MIT/Apache code. I confirmed only Parakeet v2 in this session.
- **[unverified, from background knowledge]** Whisper has a documented tendency to "hallucinate" text on silence and non-speech noise (Koenecke et al., "Careless Whisper", FAccT 2024). This matters for windy or quiet clips and for the "verify every number" rule. Transducer/CTC models (Parakeet) tend to drop words instead of inventing them.

### Inferences
- **Primary candidate: Parakeet TDT 0.6B v2** (English-only, best leaderboard WER of the fast models, CC-BY-4.0). Phrase boosting comes for free (see §5). **Challenger: Whisper large-v3-turbo** via faster-whisper. Both should go through the same field-noise eval. Canary-Qwen-2.5B could be an offline "second opinion" or accuracy ceiling. It is ~8× slower than Parakeet, but still fast enough for small volumes.
- The Parakeet noise curve (6.05 → 8.23 WER at 5 dB SNR) suggests the ≥90% word-accuracy target (WER ≤10%) is plausible down to about 5 dB SNR on read/conversational speech. Wind buffeting and radio squelch are not MUSAN-like, so this is **not** evidence for storm audio.
- The leaderboard does not measure number or entity accuracy. Birdseye needs its own metric for "pole ID / quantity exact match". This fits the existing advice not to denoise before STT: evaluate the raw audio.

### Gaps
- I found no published CHiME-style or outdoor/wind/radio WER for Parakeet vs Whisper in 2025–2026. The only noise data found is the Parakeet MUSAN table.
- I found no benchmark of number/alphanumeric-ID accuracy (e.g., "pole 4471-B") for any model.
- I did not verify Moonshine or Kyutai accuracy, licences or throughput. Neither appears in the HF blog summary.

---

## 2. Serving engines and throughput: CPU vs GPU, audio-hours per hour

### Takeaway
One 24 GB-class GPU (L4 / A10 / RTX 4000–5000 Ada) transcribes roughly **35–40 audio-hours per hour with Whisper turbo**, or **80–240 audio-hours per hour with Parakeet**, using about 2–5 GB VRAM. That leaves room for an 8B LLM on the same card. CPU-only works for a small co-op with a mid-size Whisper or with Parakeet via ONNX. However, large Whisper models on CPU give thin storm-day headroom.

### Cited Findings
- faster-whisper (CTranslate2, MIT licence), 13 min of audio, RTX 3070 Ti, large-v2, beam 5:
  - openai/whisper fp16: 2m23s
  - faster-whisper fp16: 1m03s (~12× real time)
  - faster-whisper batch_size=8 fp16: 17 s (~46×), 6.1 GB
  - faster-whisper int8 batch 8: 16 s, 4.5 GB
  - whisper.cpp with flash attention: 1m05s

  — [faster-whisper README](https://github.com/SYSTRAN/faster-whisper)
- CPU (i7-12700K, 8 threads), Whisper *small*, same 13 min clip:
  - faster-whisper int8: 1m42s (~7.6×)
  - faster-whisper int8 batch 8: 51 s (~15×)
  - whisper.cpp fp32: 2m05s
  - whisper.cpp + OpenVINO: 1m45s

  The README has no CPU numbers for large or turbo models. — [faster-whisper README](https://github.com/SYSTRAN/faster-whisper)
- `BatchedInferencePipeline` is a drop-in batched mode, and VAD filtering is on by default in batched mode. — [faster-whisper README](https://github.com/SYSTRAN/faster-whisper)
- On the L4 (E2E, Mar 2026), Whisper turbo throughput peaks at batch 4 (41×) and falls at larger batches (36× at batch 32). INT8 at batch 1 is *slower* (15.7×) on L4 in that HF-transformers stack. Parakeet energy is 0.21 Wh per audio-hour vs Whisper's 1.6 Wh. — [E2E Networks](https://www.e2enetworks.com/blog/benchmarking-asr-models-nvidia-l4-parakeet-whisper-nemotron.md)
- Third-party turbo figures conflict: "~2.8× real time on L4 fp16" (Vexascribe), "~30× at INT8" (Spheron) and "~46×" (FunASR, PyTorch). FunASR's benchmark calls Whisper "impractical on CPU for production". — Search summary citing [Vexascribe](https://vexascribe.com/whisper-large-v3-vs-turbo), [Spheron](https://www.spheron.network/blog/faster-whisper-gpu-cloud-production-deployment-guide/), [FunASR benchmark](https://modelscope.github.io/FunASR/benchmark.html) (not opened; treat as low-confidence)
- NVIDIA AI Enterprise, which you need for production Riva/NIM support, costs $4,500 per GPU per year, $18,000 for 5 years, or $22,500 perpetual with 5 years of support. In the cloud it is $1 per GPU-hour on top of the instance. — [NVIDIA AI Enterprise pricing guide](https://docs.nvidia.com/ai-enterprise/planning-resource/licensing-guide/latest/pricing.html) (via search summary)

### Inferences
- **Engine choice:**
  - Whisper → faster-whisper (MIT, batched, int8 on CPU).
  - Parakeet/Canary → NeMo in a plain Python worker, or an ONNX export (sherpa-onnx already ships Parakeet ONNX models [unverified], and the phone already uses sherpa-onnx). This avoids paying $4,500 per GPU per year for Riva/NIM, which matters for co-ops.
  - Triton/Riva only pays off at hosted scale, and only if you want NVIDIA support.
- **Batch, not streaming:** reports are uploaded as complete files, and the SLA is 5 minutes. Batch-transcribe whole clips, grouping a few clips per GPU call (batch 4–8). The streaming Nemotron model is not needed server-side.
- **CPU estimate [inference]:** turbo has about 3.3× the parameters of *small* but only 4 decoder layers. On an 8-core desktop CPU, faster-whisper int8 turbo plausibly runs at ~3–6× real time. Parakeet 0.6B via ONNX on CPU is likely faster still (non-autoregressive). **Measure this on target hardware.**
- **Apple Silicon:** no measured numbers were found in this session. whisper.cpp and MLX are the usual paths [unverified].

### Gaps
- I found no first-party faster-whisper turbo benchmark on L4, A10 or RTX Ada, and no CPU benchmark for large-v3/turbo or for Parakeet ONNX.
- I found no vLLM-for-Whisper throughput numbers.
- I found no Apple Silicon (M-series) measurements.

---

## 3. Hosted STT options inside utility data boundaries

### Takeaway
Both **AWS Transcribe (GovCloud)** and **Azure AI Speech (Azure Government: US Gov Arizona / Virginia)** offer batch transcription in government regions. Commercial-region list prices are around **$0.36–$1.44 per audio hour** for AWS (conflicting sources). Neither offers Parakeet-class control over phrase boosting, and GovCloud price sheets were not retrievable.

### Cited Findings
- Amazon Transcribe GovCloud: both GovCloud regions support batch and streaming. The free tier excludes GovCloud. Billing is per second. Standard features include custom vocabularies, vocabulary filtering and diarisation. Custom Language Models (trained on domain text) cost extra and only on jobs that use them. — [AWS Transcribe pricing](https://aws.amazon.com/transcribe/pricing/); [Transcribe endpoints/quotas](https://docs.aws.amazon.com/general/latest/gr/transcribe.html)
- The AWS pricing page examples (US East, fetched Dec 2026) use **batch $0.006/min and streaming $0.01/min**. Medical costs about $0.075/min. A third-party page (4 Nov 2026) instead lists tiers of $0.015/min (first 250k min), $0.0102 and $0.0078. It also refers to an older $0.024/min rate without explaining it. **Conflict: confirm in the AWS calculator for us-gov-west-1.** — [AWS Transcribe pricing](https://aws.amazon.com/transcribe/pricing/); [Activepieces, 2026](https://www.activepieces.com/blog/aws-transcribe-pricing-batch-streaming-rates-2026.md)
- Azure AI Speech sovereign clouds: US Gov Arizona and US Gov Virginia, F0/S0 tiers. Speech to text and batch transcription are listed (snippet partly mixed with Azure China content). Endpoints live under `*.azure.us`. Batch is billed per audio hour. Dollar amounts did not render. — [Azure Speech sovereign clouds](https://learn.microsoft.com/en-us/azure/ai-services/speech-service/sovereign-clouds); [Azure Speech pricing](https://azure.microsoft.com/en-us/pricing/details/speech/)
- **[unverified]** AWS GovCloud is FedRAMP High, and AWS offers a BAA. Transcribe allows opting out of AI-service content use via an AWS Organizations "AI services opt-out" policy. Azure Speech does not use customer audio for training unless you opt into data logging. Google Cloud Speech is offered in Assured Workloads (FedRAMP High) but has no separate Gov region.

### Inferences
- At $0.006–$0.024/min, a co-op storm day of about 17 audio hours (see sizing) costs **$6–$25 per day** in hosted STT. That is cheaper than any GPU for low volumes. The catch is that it requires the utility to have, or accept, a GovCloud/Azure Gov tenancy and to accept vendor-controlled models (no Parakeet boosting, limited shadow mode).
- Recommend hosted STT as an **adapter option** behind the same worker interface, not the default. Self-hosted open models keep audio on-prem and allow fine-tuning.

### Gaps
- I found no GovCloud- or Azure Gov-specific per-minute prices. Gov regions are often priced above commercial ones [unverified].
- I did not fetch BAA or data-use terms in this session.
- Google's government offering was not researched.

---

## 4. Small LLMs for schema-constrained extraction: serving and hosted alternatives

### Takeaway
An 8B-class open model (Qwen3-8B, Llama 3.1-8B, Mistral/Ministral 8B) served by **vLLM with xgrammar JSON-schema decoding** on one 24 GB GPU gives roughly 850–950 output tokens/s aggregate (A10, FP16). That covers thousands of short extractions per hour. Constrained decoding adds little overhead in vLLM V1. GovCloud Bedrock and Azure OpenAI Government both now host frontier models with FedRAMP High if a customer prefers a hosted model.

### Cited Findings
- TrueFoundry GuideLLM sweep on one **A10 24 GB, FP16, vLLM**: Qwen3-8B 851 tok/s and Llama 3.1-8B 947 tok/s, both with 0 errors. Llama peaked at 1,181 tok/s at concurrency 256, but 87% of requests timed out at concurrency 128. Copies of the article are inconsistent. — [TrueFoundry vLLM benchmark](https://www.truefoundry.com/blog/vllm-benchmark) (search summary; not opened)
- Structured outputs in vLLM V1 (from 0.8.5): time-per-output-token is "only marginally higher" than unconstrained output (Red Hat, Jun 2025, vendor-authored). Default backend selection is "auto" (xgrammar/guidance). One forum report says xgrammar can add CPU–GPU sync overhead on an RTX 4090. — [Red Hat Developer](https://developers.redhat.com/articles/2025/06/03/structured-outputs-vllm-guiding-ai-responses); [vLLM forum](https://discuss.vllm.ai/t/general-questions-on-structured-output-backend/1444); [vLLM structured decoding intro](https://vllm.ai/blog/struct-decode-intro)
- The XGrammar paper reports "nearly zero overhead" in TPOT (measured on MLC-LLM). It notes that older vLLM and llama.cpp grammar engines had slower preprocessing and per-token processing. — [XGrammar arXiv 2411.15100](https://arxiv.org/pdf/2411.15100)
- JSONSchemaBench evaluates six constrained-decoding frameworks on 10k real schemas (efficiency, coverage, quality). — [arXiv 2501.10868](https://arxiv.org/html/2501.10868v3)
- AWS Bedrock in GovCloud:
  - May 2025: Claude 3.5 Sonnet, Claude 3 Haiku and Llama 3 8B/70B approved for FedRAMP High and DoD IL4/5.
  - GovCloud docs later list Claude Sonnet 4.5 and 3.7 Sonnet.
  - June 2026: OpenAI GPT-5.4, GPT-OSS 20B/120B and NVIDIA Nemotron approved for FedRAMP High and IL4/5.

  — [AWS What's New May 2025](https://aws.amazon.com/about-aws/whats-new/2025/05/amazon-bedrock-models-fedramp-high-dod-il-4-5-govcloud); [AWS What's New Jun 2026](https://aws.amazon.com/about-aws/whats-new/2026/06/addl-bedrock-model-fedramp-il-5-govcloud/); [Bedrock in GovCloud docs](https://docs.aws.amazon.com/govcloud-us/latest/UserGuide/govcloud-bedrock.html)
- Azure OpenAI in Azure Government:
  - FedRAMP High authorisation since Aug 2024 (GPT-4o).
  - gpt-4.1 and gpt-4.1-mini are available, retiring 2027-10-14. gpt-5.1 retires 2027-05-15.
  - A Sep 2026 Azure Gov blog announces GPT-5.6 models in Foundry for Azure Government.

  — [Azure OpenAI in Azure Government](https://learn.microsoft.com/en-us/azure/ai-services/openai/azure-government); [Gov retirement schedule](https://learn.microsoft.com/en-us/azure/foundry/openai/concepts/model-retirement-schedule-gov); [Azure Gov blog Sep 2026](https://devblogs.microsoft.com/azuregov/advancing-ai-innovation-in-azure-government/); [FedRAMP High announcement Aug 2024](https://devblogs.microsoft.com/azuregov/azure-openai-fedramp-high-for-government)
- **[unverified]**
  - llama.cpp supports GBNF grammars and JSON-schema→grammar conversion. Ollama exposes a `format` JSON-schema option built on it. SGLang uses xgrammar by default.
  - Licences: Qwen3 is Apache-2.0. Gemma has its own terms of use. The Llama 3.x community licence adds a 700M-MAU clause and attribution. Phi-4 is MIT. Mistral Small 3.x is Apache-2.0.

### Inferences
- **Recommended default:** Qwen3-8B (Apache-2.0) or a 4B variant in FP8/AWQ, on vLLM, with `response_format: json_schema`. Qwen3-4B may be enough for short transcripts. Decide on the extraction-F1 eval, not on vibes. For CPU-only co-op installs: llama.cpp with a GBNF/JSON-schema grammar, using Qwen3-4B Q4, at a few tokens/s per core group [inference]. That is slow but acceptable for a 5-minute SLA at co-op volume. **Measure this.**
- Schema constraint guarantees *shape*, not *truth*. Keep the planned deterministic verifier: every number and asset ID in the JSON must appear, after normalisation, in the transcript. Otherwise flag it for review.
- Load per report [inference]: about 1.5k prompt tokens (system + schema + transcript) and about 300 output tokens. At about 900 tok/s, one A10/L4 produces about 3 extractions/s, or about 10k per hour. One GPU is enough for both scenarios below.

### Gaps
- I found no measured L4 or RTX Ada numbers for 8B models in vLLM, and no CPU llama.cpp throughput numbers for 4B/8B models.
- I found no published extraction-accuracy comparison of small models on field-report-like schemas.
- Bedrock GovCloud per-token prices were not retrieved.

---

## 5. Contextual biasing, custom vocabulary and fine-tuning with small data

### Takeaway
NeMo's **GPU-PB phrase boosting** (TurboBias, Aug 2025) works on Parakeet/Canary at decode time with no retraining. It roughly **doubles key-phrase recall** (e.g., 27%→76% on RNN-T beam), cuts WER 2–3 points, scales to 20k phrases, and costs only 2–5% speed. This is the best fit for per-utility street names and equipment terms. For Whisper, the options are prompt or hotword priming, or LoRA fine-tuning. Small-data LoRA shows large gains in other domains.

### Cited Findings
- TurboBias / GPU-PB (arXiv 2508.07014v2, 12 Aug 2025). Tests use a 108M FastConformer trained on 24k h English, on the CSTalks dataset:
  - CTC greedy: recall 21→50%, WER 13.7→11.9
  - CTC beam: recall 21→77%, WER 13.8→10.2
  - RNN-T beam: recall 29→76%, WER 12.8→9.6
  - Canary (AED) beam: recall 37→73%, WER 12.5→10.2
  - Precision stays at 90–94%.
  - Growing the list from 200 to 20k phrases moved F-score only from 81.1% to 78.4%.
  - Speed overhead is about 2–5% RTFx.

  — [TurboBias arXiv 2508.07014](https://arxiv.org/html/2508.07014v2)
- NeMo word-boosting docs:
  - Covers CTC, RNN-T/TDT and AED.
  - Works with greedy and beam decoding, including CUDA graphs.
  - Per-stream/per-utterance phrases go through a `biasing_request` manifest field (greedy transducer decoding).
  - Recommended depth_scaling: 2.0 for CTC/TDT, 1.0 for Canary.
  - Earlier parakeet-tdt-v2 versions needed key phrases capitalised in advance.
  - Config keys differ between versions (`key_phrases_file` vs `key_phrase_items_list`).

  — [NeMo Word Boosting docs](https://docs.nvidia.com/nemo/speech/latest/asr/asr_customization/word_boosting.html); [3.0.0 docs](https://docs.nvidia.com/nemo/speech/3.0.0/asr/asr_customization/word_boosting.html)
- AWS Transcribe includes custom vocabularies in standard pricing. Custom Language Models, trained on domain text, cost extra. — [AWS Transcribe pricing](https://aws.amazon.com/transcribe/pricing/)
- Small-data LoRA on Whisper large-v2 (Nepali finance) cut WER 67% relative vs zero-shot. About 100 utterances halved WER, with gains plateauing near 300. This came from a search snippet and the arXiv ID looks unusual, so **verify before citing.** — [arXiv 2609.01737](https://arxiv.org/pdf/2609.01737)
- **[unverified]** faster-whisper exposes `initial_prompt` and a `hotwords` parameter (prompt-based priming, not true shallow fusion). Its effect is weaker and less predictable than GPU-PB.

### Inferences
- **Vocabulary strategy:**
  1. For each utility, build a phrase list from its GIS: street names, feeder/substation names, equipment terms and crew jargon. Pass it per request via GPU-PB (Parakeet) or as AWS custom vocabulary (hosted).
  2. Do **not** try to boost raw pole numbers. Number strings are better recovered by spoken-number normalisation, followed by a fuzzy match against the utility's pole/asset table in the geo engine, within the reported area.
  3. Feed the "lessons learned" correction pairs into (a) phrase-list growth (cheap, weekly) and (b) periodic LoRA/fine-tuning once several hundred corrected utterances exist.
- The phone's sherpa-onnx draft can serve as a cheap "hint". However, it should not prime the server model, because errors would propagate.

### Gaps
- I found no published results for phrase boosting on alphanumeric IDs.
- I found no small-data fine-tuning results for Parakeet in English field noise.
- The Whisper `hotwords` effect size is unmeasured.

---

## 6. Pipeline design: queues, hot-swap, shadow mode, evaluation, GPU sharing

### Takeaway
Use a queue-driven, batch pipeline: upload → object store → job queue → STT worker → LLM-extract worker → deterministic verifier and geo engine → map. Every stage writes versioned artefacts. Shadow mode is simply a second consumer on the same queue. STT (2–5 GB) and an 8B LLM (about 16 GB FP16, or about 8–10 GB in FP8/AWQ) fit together on one 24 GB GPU.

### Cited Findings
- VRAM figures (E2E, L4): Whisper turbo uses 2.1–2.4 GB, Parakeet v3 uses 5.2 GB (batch 1–8), Nemotron streaming uses 1.7–2.8 GB. — [E2E Networks](https://www.e2enetworks.com/blog/benchmarking-asr-models-nvidia-l4-parakeet-whisper-nemotron.md)
- vLLM handles concurrency poorly past saturation: 87% timeouts at 128 concurrent on A10 for Llama 8B. Admission control is needed. — [TrueFoundry](https://www.truefoundry.com/blog/vllm-benchmark) (search summary)

### Inferences (design recommendations, not sourced facts)
- **Queue:** Postgres-backed queue (e.g., SKIP LOCKED / pg-boss / River) for co-op installs, to avoid running a broker. Redis Streams or SQS (GovCloud) for hosted. Jobs are idempotent and keyed by recording hash.
- **Workers:**
  - One STT worker process holds the model and pulls up to N clips, then batches them (batch 4–8).
  - vLLM runs as a separate process with `--gpu-memory-utilization ~0.6` so STT has room.
  - Cap LLM concurrency (e.g., 32) at the client.
- **Hot-swap and shadow mode:**
  - Models are referenced by immutable IDs (`stt:parakeet-tdt-0.6b-v2@sha`, plus phrase-list version).
  - The shadow worker consumes a copy of each job, writes results tagged `shadow=true`, and never publishes to the map.
  - Promotion is a config flip after the regression gate passes.
- **Regression gate:** a frozen field-noise test set with references. Metrics:
  - WER, normalised with an English normaliser
  - Entity metrics: pole-ID exact match, quantity/distance exact match with units, hazard/condition field F1
  - Verifier-flag rate
  - p95 end-to-end latency

  Block promotion if any metric regresses beyond a threshold.
- **Lessons-learned loop:** store (audio, AI transcript, worker-corrected transcript, AI JSON, corrected JSON). Use it to compute production WER and entity F1 drift, mine new phrases, and build fine-tune sets.
- **Burst handling:** the queue absorbs the spike, and the 5-minute SLA becomes "queue depth / throughput < 5 min". Autoscale GPU workers in the hosted deployment. For the co-op, size for peak-hour arrival, or degrade to the on-device draft plus a later refined pass.

### Gaps
- I found no published reference architectures for shadow-mode ASR specifically. The design above is my synthesis.

---

## 7. Sizing table (peak storm day), with costs

### Takeaway
A **single 24 GB GPU server** covers a 50-crew co-op's peak with about 5–10× headroom. A **hosted region for 20 utilities** needs about 2–4 L4-class GPUs at peak (Parakeet), or 4–6 (Whisper turbo), plus 1–2 for the LLM. Hosted STT APIs are cheaper for small volumes but give up model control.

### Assumptions [inference, adjust with real data]
- Average report is 60–90 s of audio.
- Co-op, 50 crews: about 20 reports per crew on a storm day, so ~1,000 reports ≈ 17–25 audio-hours per day. Peak hour is about 30% of the day: ~300 reports ≈ 5–8 audio-hours in that hour.
- Hosted region, 20 utilities (mix of co-ops and a mid-size utility): ~20,000 reports per day. Peak hour ~4,000 reports ≈ 70–100 audio-hours.
- Per-GPU throughput (cited §2):
  - Whisper turbo: ~35–40× real time (≈ 35–40 audio-h/h)
  - Parakeet TDT: 80× (batch 1) to ~240× (batch 8)

  Use 50% of benchmark as a realistic production figure (VAD, I/O, short clips).
- LLM: ~300 output tokens per report, ~900 tok/s per 24 GB GPU (A10, 8B FP16).

| Scenario | Peak audio load | STT compute (inference) | LLM compute (inference) | Suggested hardware | Rough cost notes |
|---|---|---|---|---|---|
| Co-op, 50 crews, **CPU-only** | 5–8 audio-h in peak hour | Needs ≥8–16× real time. Whisper small int8 batched ≈15× on 8 cores (cited). Turbo/Parakeet on CPU unmeasured. | 300 reports/h × 300 tok ≈ 25 tok/s needed. A 4B Q4 model on CPU is plausible but unmeasured. | 1 server, 16–32 cores, 64 GB RAM | Hardware price not researched. Risky at peak. Fallback: publish the phone draft first, refine later. |
| Co-op, 50 crews, **1 GPU** | 5–8 audio-h/h | Parakeet ≈40–120 audio-h/h at 50% derate, or Whisper turbo ≈18–20 audio-h/h. Both give ≥2.5× headroom. | 300 reports/h is about 1% of one GPU's capacity. | 1 server + 1× L4 / RTX 4000 Ada / A10 (24 GB), STT + vLLM shared | GPU price not researched. No NVAIE needed if using NeMo/ONNX directly (NVAIE would add $4,500 per year — [NVIDIA](https://docs.nvidia.com/ai-enterprise/planning-resource/licensing-guide/latest/pricing.html)). |
| Co-op, **hosted STT** (AWS GovCloud) | ~1,000–1,500 audio-min/day | Managed | Bedrock GovCloud model, or a small on-prem LLM | — | $0.006–$0.024/min → **~$6–$36 per storm day** (commercial-region list; GovCloud price unverified) |
| Hosted region, 20 utilities, **self-hosted** | 70–100 audio-h/h | Parakeet: 1–3 GPUs. Whisper turbo: 4–6 GPUs. | 4,000 reports/h × 300 tok ≈ 333 tok/s, so 1 GPU (2 for redundancy) | 3–6× L4/A10 nodes (in GovCloud/Azure Gov or a colo), autoscaled | Cloud GPU hourly rates not researched. Add NVAIE at $1/GPU-h if using NIM/Riva ([NVIDIA](https://docs.nvidia.com/ai-enterprise/planning-resource/licensing-guide/latest/pricing.html)). |
| Hosted region, **hosted STT** | ~4,000–6,000 audio-min in peak hour; ~25k–30k min/day | Managed | Bedrock/Azure OpenAI Gov | — | ~$150–$720 per peak day at $0.006–$0.024/min (unverified for Gov regions) |

### Inferences
- **Recommendation:**
  - Ship one container set (STT worker + vLLM + verifier/geo) that runs on one 24 GB GPU box for co-ops, and scales horizontally for hosted.
  - Default to Parakeet TDT 0.6B v2 with GPU-PB phrase lists, and keep Whisper turbo as a shadow challenger.
  - Use Qwen3-8B (or 4B) with vLLM JSON-schema decoding.
  - Offer AWS Transcribe GovCloud / Bedrock GovCloud as an adapter for customers who already run GovCloud and lack hardware.
- For two developers, avoid Triton/Riva/NIM at first: there is licence cost and ops surface. Plain Python workers with NeMo/faster-whisper plus vLLM is the smallest stack.

### Gaps
- GPU and server prices (L4, RTX 4000/5000 Ada, A10), and GovCloud/Azure Gov GPU instance hourly rates, were not researched in this session.
- I found no real Birdseye or utility data on reports per crew per storm day. The load assumptions above are guesses.
- I found no measured CPU throughput for turbo, Parakeet or 4B–8B LLMs. This is the most important benchmark to run before promising CPU-only co-op installs.
