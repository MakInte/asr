# Photo caption eval (Rscribe T7.28)

What the vision model (`fv:caption`, `captions.py`) makes of real field photos: 14 freely licensed Wikimedia
Commons photos of utility equipment, with and without storm damage. Every photo's title, author, licence and
page are in `cases.jsonl`. The photos aren't committed; `./fetch.sh` downloads them into `images/` and checks
each one against the sha256 its labels were written for.

    ./fetch.sh
    cd ../../services/api && uv run fieldvoice-caption-eval --url http://127.0.0.1:8080/v1 --pid <llama-server pid>

The labels were made by a person looking at each photo:

* `equipment`: what is plainly in frame. `equipment_ok`: also there or arguable, such as a far-off pole or
  three-phase hardware that could be cutouts or a regulator.
* `damage`: what the photo is about. Naming any one of these tags counts as a hit; an undamaged photo has
  `["none_visible"]`. `damage_ok`: damage arguably there too, so naming it isn't a false alarm.

## Results (2026-12-23, Apple M5 Pro 48 GB, llama.cpp build 13368)

Qwen3-VL-30B-A3B-Instruct Q4_K_M with `mmproj-Qwen3VL-30B-A3B-Instruct-F16.gguf`, `--image-max-tokens 1024`,
`-c 16384 -np 2`, temperature 0, photos 1280 px wide.

| prompt | damaged photos hit | clean photos kept clean | false damage tags | equipment recall / precision | p50 / p95 |
|---|---|---|---|---|---|
| v1: tag list only | 5 / 10 | 4 / 4 | 3 | 0.81 / 0.89 | 3.1 / 3.7 s |
| v2: + what each tag means | 10 / 10 | 3 / 4 | 12 | 0.89 / 0.89 | 2.9 / 3.2 s |
| **v3: + "only what it plainly shows" (shipped)** | **10 / 10** | **3 / 4** | **5** | **0.83 / 0.89** | **2.8 / 3.3 s** |

`result.json` is the v3 run.

* **v1 tags disagreed with v1's own captions.** A caption would say "flooded road" or "leaning" while the tags
  said `none_visible`. Saying what each tag means fixed that, but v2 then over-tagged: five tags on one wire fire.
  v3 keeps v2's hits with fewer extras.
* **These numbers are optimistic.** The prompt was tuned twice on these same 14 photos; there was no held-out set.
* **What v3 still gets wrong:**
  * An undamaged pole in dense brush (c08) is tagged `vegetation_contact`.
  * `tree_on_line` is tagged where there are only felled trees near the line (c07, c09).
  * `other_damage` and `vegetation_contact` are added to a leaning pole (c01).
  * It names a `transformer` on poles that have none; this is the most common equipment mistake.
  * Captions describe the scene well. The strongest signal is the caption text, which is what search reads.
* **Memory:** 20.5 GB resident with the projector after the run, against 19.4 GB for the same server without it
  (`-c 16384 -np 2`). The projector file is 1.08 GB. That is within the AI budget of a 48 GB machine.
* **Latency:** about 3 s a photo. The job runs in the extract queue, after the photo is stored. Nobody waits on
  it.

Nothing reads these tags to decide anything (severity, routing, fault state). They are shown as machine-made,
next to the photo.

## Licences

Each photo keeps its own licence (CC BY 2.0, CC BY 2.5, CC BY 4.0, CC BY-SA 4.0 or public domain, per
`cases.jsonl`). None is copied into this repository; `fetch.sh` downloads them from Commons.
