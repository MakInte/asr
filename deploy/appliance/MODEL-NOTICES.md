# Model notices

The models artefact (`birdseye-release models`) ships these weights. Each keeps its own licence; this
notice travels with them as `models/NOTICE.md`. They run on the appliance only and are never downloaded at
runtime. Chosen in the T7.4 bake-off (`evals/models/README.md`).

## Speech to text: `stt/sherpa-onnx-nemo-parakeet-tdt-0.6b-v2-int8`

- Model: **Parakeet TDT 0.6B v2** by NVIDIA (<https://huggingface.co/nvidia/parakeet-tdt-0.6b-v2>).
- Licence: **Creative Commons Attribution 4.0 International (CC-BY-4.0)**,
  <https://creativecommons.org/licenses/by/4.0/>.
- Attribution: "Parakeet TDT 0.6B v2" © NVIDIA Corporation, used under CC-BY-4.0.
- Changes: converted to ONNX and quantised to int8 by the sherpa-onnx project (k2-fsa,
  <https://github.com/k2-fsa/sherpa-onnx>); not otherwise modified.

## Extraction and photo captions: `llm/Qwen3-VL-30B-A3B-Instruct-Q4_K_M`

- Model: **Qwen3-VL-30B-A3B-Instruct** by the Qwen team, Alibaba Cloud, in the GGUF Q4_K_M build Qwen
  publishes (<https://huggingface.co/Qwen/Qwen3-VL-30B-A3B-Instruct-GGUF>), with its vision projector
  `mmproj-Qwen3VL-30B-A3B-Instruct-F16.gguf` from the same repository (photo captions, Rscribe T7.28).
- Licence: **Apache License 2.0**, <https://www.apache.org/licenses/LICENSE-2.0>.
- Changes: none.

## Report vectors: `embed/Qwen3-Embedding-0.6B-Q8_0`

- Model: **Qwen3-Embedding-0.6B** by the Qwen team, Alibaba Cloud, in the GGUF Q8_0 build Qwen publishes
  (<https://huggingface.co/Qwen/Qwen3-Embedding-0.6B-GGUF>). Added in Rscribe T7.25 (`evals/embed/`).
- Licence: **Apache License 2.0**, <https://www.apache.org/licenses/LICENSE-2.0>.
- Changes: none.

## Not shipped

Whisper large-v3-turbo (MIT) was measured in the bake-off and is not part of the artefact.
