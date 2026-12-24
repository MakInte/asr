# Sizing (plan 2.5, Rscribe T8.16)

How many reports an appliance handles, and whether 95% are on the map within 5 minutes of upload (SRV-TRI-2).

**Status:** measured on a Mac on 2026-12-23. **No NVIDIA figures yet**: that half needs a GPU server. Don't quote
these numbers for one.

## Results: M5 Pro Mac, 18 cores, 48 GB

Synthetic speech (the `evals/stt` clips joined into reports of 2 to 15 clips, about 10 to 90 s), 10% marked urgent,
one organization, one uploading device. Times run from finalize to the first located report, on the server's clock.

| Set-up | Rate | Reports | p50 | p95 | Max | Within 5 min |
|---|---|---|---|---|---|---|
| Worker native, one extraction at a time (default) | 12/min | 24 | 5.4 s | 6.8 s | 7.2 s | 100% |
| Worker native, one extraction at a time (default) | 30/min | 40 | 37 s | 60 s | 62 s | 100% |
| Worker native, two extractions at a time | 30/min | 40 | 21 s | 26 s | 27 s | 100% |
| Worker in Docker Desktop's VM (2 CPUs, 3.8 GB) | 1/min | 12 | 9.2 s | 240 s | 353 s | 92% |
| Worker in Docker Desktop's VM (2 CPUs, 3.8 GB) | 2/min | 16 | 8.8 s | 314 s | 319 s | 88% |

- **The target is met** at both rates when the worker has the memory it needs, and missed when it doesn't.
- **Urgent reports** were on the map just before their upload finished: the fast path files them when the session
  opens.
- **Extraction is the limit.** Default settings, both native runs:

  | Stage | p50 | p95 | Share of audio length |
  |---|---|---|---|
  | Speech to text (8 threads, CPU) | 1.2 s | 2.1 s | 0.033 |
  | Extraction (VL-30B, Metal) | 3.3 s | 4.3 s | 0.093 |

  One at a time it finished 17 reports a minute. Above that rate the queue grows: 39 were waiting at the peak of the
  30/min run.
- **Two extractions at a time** (`fieldvoice-worker stt,extract=2`; `llama-server` already has two slots) took longer
  each (p50 4.6 s, p95 7.4 s) but finished 26 a minute. It is not the default: two jobs on the same report at once
  haven't been tested.
- **Memory:** `llama-server` with VL-30B and its vision projector 20.4 GB. Speech to text alone peaks at 1.8 GB,
  the same for 23 s and 68 s of audio.

### Docker Desktop's default VM is too small

The stack needs about 3 GB of the VM's 3.8 GB, and the worker's 1.8 GB peak doesn't fit in what is left. The kernel
killed the worker again and again (exit 137), and each job it was running waited 2 to 3 minutes to be requeued. That is
the whole of the slow tail above; the median was unaffected. Nothing was lost, but some jobs took 5 attempts. **Give
the VM at least 8 GB and 4 CPUs** (a recommendation, not measured here: the VM couldn't be resized for this run).

### Limits of these figures

- Short bursts (2 minutes or less of sending), not a storm lasting hours.
- Synthetic speech, and few enough reports that p95 rests on two or three of them.
- The native worker is a test arrangement: the shipped one runs in Docker, so it would be slower than this in a
  VM with fewer cores.
- Photo captions were off, and nobody was using the dashboard.

## Versions

llama.cpp 1.2.0 (build 13368, 7b923e60a), sherpa-onnx 2.0.3, Docker 29.5.2.
`llama-server -c 16384 -np 2 -ngl 99 --image-max-tokens 1024 --jinja --offline`.

| File | SHA-256 |
|---|---|
| Qwen3VL-30B-A3B-Instruct-Q4_K_M.gguf | `87bb374d849f80ebdfabb304189fac9e0bd35a0f74506e6a59c51b206cbe863b` |
| mmproj-Qwen3VL-30B-A3B-Instruct-F16.gguf | `cae72cf123cc9e08d553cd5a5055d6d3cf0f82652aa41c3e4aa424cda9a26f7f` |
| Qwen3-Embedding-0.6B-Q8_0.gguf | `06507c7b42688469c4e7298b0a1e16deff06caf291cf0a5b278c308249c3e439` |
| parakeet-tdt-0.6b-v2-int8 encoder | `92a10bd9c23936ea0566c29f963bc57c2a5df4261b6a8921c39abea66557ca8b` |
| parakeet-tdt-0.6b-v2-int8 decoder | `4d097bae3bac5c96018d5293ba39f1b657296102b142affda40378f38b020f41` |
| parakeet-tdt-0.6b-v2-int8 joiner | `77a29f3e5ac7d37074e0af465391b80f314015d5b97f0f90c6c7767f1d56f428` |

## How to run it

On a test stack only, never one with real reports: it turns on password sign-in and files made-up reports.

1. Start the stack with the AI profile (deploy/README.md), `FV_PIPELINE=true` and `FV_STUB_REPORTS=false`.
2. `deploy/dev-cli.sh on`, and set `verify_required` off for the org, or every report waits for the scouter's check.
3. Run the load, one rate at a time, letting the queue empty in between:

       cd services/api
       uv run python ../../evals/gpu-sizing/loadgen.py --rate 12 --sessions 24 --clips 2-15 --out run-12pm.json

   The first run stops and prints the command that allows its test device.
4. Stage times: `fieldvoice-admin pipeline-stats SLUG HOURS`. Queue depth: `jobs.procrastinate_jobs`, `status = 'todo'`
   per `queue_name`. Memory: `docker stats`, and `nvidia-smi` on a GPU server.
5. `deploy/dev-cli.sh off`.

Results files are in `mac-2026-12-23/`; `server-times.txt` there has the times in the table. In the two Docker files (`docker-*.json`) ignore `on_map_after_upload_s` and
the summary: the script then only began watching for results after the last upload, which overstated them. The table
above uses the server's timestamps for every run.

## Still to measure

On an NVIDIA server with at least 32 GB of GPU memory: the same rates with `--profile ai`, GPU memory with all models
loaded, speech to text on CUDA against CPU, and a surge of an hour or more.
