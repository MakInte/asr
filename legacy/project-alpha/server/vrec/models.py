"""Downloads the offline speech models (about 35 MB) on first use."""

import tarfile
import urllib.request
from pathlib import Path

RELEASES = "https://github.com/k2-fsa/sherpa-onnx/releases/download"

VAD = "silero_vad.onnx"
SEGMENTATION = "sherpa-onnx-pyannote-segmentation-3-0/model.onnx"
EMBEDDING = "wespeaker_en_voxceleb_resnet34_LM.onnx"

_SOURCES = {
    VAD: f"{RELEASES}/asr-models/silero_vad.onnx",
    SEGMENTATION: f"{RELEASES}/speaker-segmentation-models/sherpa-onnx-pyannote-segmentation-3-0.tar.bz2",
    EMBEDDING: f"{RELEASES}/speaker-recongition-models/wespeaker_en_voxceleb_resnet34_LM.onnx",
}


def ensure(models_dir: Path) -> dict[str, Path]:
    models_dir.mkdir(parents=True, exist_ok=True)
    paths = {}
    for name, url in _SOURCES.items():
        target = models_dir / name
        if not target.exists():
            print(f"Downloading {url.rsplit('/', 1)[-1]} ...")
            if url.endswith(".tar.bz2"):
                archive = models_dir / url.rsplit("/", 1)[-1]
                urllib.request.urlretrieve(url, archive)
                with tarfile.open(archive) as tar:
                    tar.extractall(models_dir, filter="data")
                archive.unlink()
            else:
                partial = target.with_suffix(".part")
                urllib.request.urlretrieve(url, partial)
                partial.rename(target)
        paths[name] = target
    return paths
