"""Fetch public speech data and verify each source before decoding on this CPU."""

import hashlib
import io
import subprocess
import tarfile
from collections import Counter
from contextlib import nullcontext
from pathlib import Path

import soundfile as sf

WORK = Path(__file__).resolve().parents[1] / "build" / "mojo-wake"
ASSETS = Path(__file__).resolve().parents[1] / "app" / "src" / "main" / "assets" / "wakeword"
SHARED = {
    "melspectrogram.onnx": "ba2b0e0f8b7b875369a2c89cb13360ff53bac436f2895cced9f479fa65eb176f",
    "embedding_model.onnx": "70d164290c1d095d1d4ee149bc5e00543250a7316b59f31d056cff7bd3075c1f",
}
PIPER = "https://huggingface.co/rhasspy/piper-voices/resolve/6992629d6fdfcf57cbf19cae34e747a532a390f6/en"
VOICES = {
    "en_US/libritts/high/en_US-libritts-high.onnx": "9127a559e11603f10b366d1a20ac7426826081dbc521de4c2420c57728d73f0f",
    "en_US/libritts/high/en_US-libritts-high.onnx.json": "2efdc6d7f954588b8180132cbd9b8001933fdd00932c92bc92fd0d2028a9eb3d",
    "en_GB/vctk/medium/en_GB-vctk-medium.onnx": "fc3d92d266b1a6c03af2a38215e0eee430ca7fb360f641d7c3dcb17c7670c0f3",
    "en_GB/vctk/medium/en_GB-vctk-medium.onnx.json": "8cc5a7678bf893c35cb6fde5d0812fb7e2b63e1eef54db250afd525277471f2d",
}
LIBRI = "https://openslr.trmal.net/resources/12"
ARCHIVES = {
    "dev-clean": "76f87d090650617fca0cac8f88b9416e0ebf80350acb97b343a85fa903728ab3",
    "dev-other": "12661c48e8c3fe1de2c1caa4c3e135193bfb1811584f11f569dd12645aa84365",
    "test-clean": "39fde525e59672dc6d1551919b1478f724438a95aa55f874b576be21967e6c23",
    "test-other": "d09c181bba5cf717b3dee7d4d592af11a3ee3a09e08ae025c5506f6ebe961c29",
}
NASA = ("https://upload.wikimedia.org/wikipedia/commons/transcoded/2/2a/"
        "Live_Q%26A_with_NASA_Astronauts_in_Space.webm/"
        "Live_Q%26A_with_NASA_Astronauts_in_Space.webm.240p.vp9.webm")


def sha256(path):
    with path.open("rb") as src:
        return hashlib.file_digest(src, "sha256").hexdigest()


def verify(path, expected):
    if sha256(path) != expected:
        raise ValueError(f"Unexpected SHA-256 for {path.name}. Check the source before use.")


def fetch(url, name, checksum):
    target = WORK / name
    if target.exists():
        verify(target, checksum)
    else:
        temp = target.with_suffix(".part")
        subprocess.run(["curl", "-fsSL", "--proto", "=https", "--retry", "3",
                        "--output", temp, url], check=True)
        verify(temp, checksum)
        temp.replace(target)
    return target


def decode_speech(split, path):
    # Keep contiguous excerpts per speaker in archive order. Do not extract
    # filenames from third-party archives or write untrusted destination paths.
    limit = 16000 * (90 if split.startswith("dev") else 180)
    used = Counter()
    temp = WORK / f"{split}.partial"
    # Keep the rest of each dev archive independent of the mixtures for
    # training and calibrating against several hours of continuous speech.
    rest = WORK / f"{split}-rest.partial"
    extra = rest.open("wb") if split.startswith("dev") else nullcontext()
    with extra as tail, tarfile.open(path, "r|gz") as archive, temp.open("wb") as out:
        for entry in archive:
            if not entry.isfile() or not entry.name.endswith(".flac"):
                continue
            speaker = entry.name.split("/")[2]
            if used[speaker] >= limit and tail is None:
                continue
            with archive.extractfile(entry) as raw:
                audio, rate = sf.read(io.BytesIO(raw.read()), dtype="int16")
            assert audio.ndim == 1 and rate == 16000
            take = audio[:limit - used[speaker]]
            out.write(take.astype("<i2", copy=False).tobytes())
            used[speaker] += len(take)
            if tail is not None:
                tail.write(audio[len(take):].astype("<i2", copy=False).tobytes())
    print(split, len(used), "speakers,", sum(used.values()) / 16000, "seconds")
    temp.replace(WORK / f"{split}.pcm")
    if split.startswith("dev"):
        print(split, "remaining speech,", rest.stat().st_size / 32000, "seconds")
        rest.replace(WORK / f"{split}-rest.pcm")


def main():
    WORK.mkdir(exist_ok=True, parents=True)
    for name, checksum in SHARED.items():
        verify(ASSETS / name, checksum)
    for name, checksum in VOICES.items():
        fetch(f"{PIPER}/{name}", Path(name).name, checksum)
    for split, digest in ARCHIVES.items():
        name = f"{split}.tar.gz"
        path = fetch(f"{LIBRI}/{name}", name, digest)
        decode_speech(split, path)
    tv = fetch(NASA, "nasa-qa.webm", "6e536d9240dfac7f9bd1d8dfa7af46e03ba402ad6d012b6a92f5ea6491751d15")
    subprocess.run(["ffmpeg", "-v", "error", "-nostdin", "-y", "-ss", "30", "-i", tv,
                    "-t", "1740", "-vn", "-ac", "1", "-ar", "16000", "-f", "s16le",
                    WORK / "nasa.pcm"], check=True)


if __name__ == "__main__":
    main()
