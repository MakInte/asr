# GPU sizing (plan 2.5): method, not yet measured

**Status: no figures.** This machine has no NVIDIA GPU. Nothing below may be quoted as a result until it
has been run on the appliance hardware and the numbers written into this file with the date, the
hardware and the exact model files.

## What to find out

For one appliance (one GPU shared by Parakeet TDT 0.6B v2 and Qwen3-8B on vLLM):

1. Speech to text: real-time factor of Parakeet through sherpa-onnx (CPU and CUDA builds), per session
   and with `stt` concurrency 1, 2, 4.
2. Extraction: Qwen3-8B latency per report (p50, p95) with JSON-schema guided decoding, at the GPU
   share the Compose file gives it (`FV_LLM_GPU_SHARE`, default 0.6).
3. Together: the most sessions per hour the box finishes with the p95 time from upload to result under
   2 minutes, and what a storm surge (say 10x a normal hour) does to the `stt` and `extract` backlogs while
   `safety` still answers within a second (the queue classes of plan 0.2).
4. Memory: GPU memory of both models loaded; host memory of the worker.

## How

1. Install the appliance with `--profile ai` (deploy/README.md), the models in `FV_MODELS_DIR`.
2. Replay a recorded load: N synthetic sessions (the `evals/stt` clips, repeated and concatenated to
   realistic lengths of 10 to 90 s) uploaded by a load script at a fixed rate, rising in steps.
3. Read the figures from the server, not the script:

       fieldvoice-admin pipeline-stats [SLUG] [HOURS]

   per stage and engine: runs, failures, audio hours, p50/p95 latency and real-time factor, from
   `app.pipeline_run` (one row per stage run). Queue depth from `jobs.procrastinate_jobs`
   (`status = 'todo'` per `queue_name`); GPU memory from `nvidia-smi`.
4. Record here: date, GPU model and driver, CPU, RAM, model files (names and sha256), sherpa-onnx and
   vLLM versions, the load profile, and the table of results. Label the audio synthetic.

## Known so far (CPU only, this Mac, synthetic clips; `evals/stt/README.md`)

Streaming models on 2 CPU threads decode at 0.014 to 0.037 of real time. That is the phone's class of
model, not the appliance's, and says nothing about Parakeet or the GPU.
