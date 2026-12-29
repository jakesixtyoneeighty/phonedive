"""Replay the Android window schedule through openWakeWord's ONNX front end."""

import argparse
import json

import numpy as np
import onnx
import onnxruntime as ort
from openwakeword.utils import AudioFeatures
from scipy.signal import butter, fftconvolve, resample_poly, sosfilt

from sources import ASSETS, SHARED, WORK, verify
from synthesize import VOICES, blocks, corpus

RATE = 16000
STEP = 1280
STEP_MS = 80
N = 16
SILENCE_FRAMES = N
BACKGROUND = {"train": ["dev-clean", "dev-clean-rest"], "tune": ["dev-other", "dev-other-rest"],
              "test": ["test-clean", "test-other", "nasa"]}


def frontend():
    for name, digest in SHARED.items():
        verify(ASSETS / name, digest)
    return AudioFeatures(str(ASSETS / "melspectrogram.onnx"),
                         str(ASSETS / "embedding_model.onnx"),
                         inference_framework="onnx", ncpu=1, device="cpu")


def training_encoder():
    """Share convolution work across adjacent training frames on a CPU.

    All time convolutions are valid and the net stride is eight. Relaxing
    the outer reshapes in RAM makes the same filters slide over more than
    76 rows. Calibration and evaluation use the original graph per step.
    """
    model = onnx.load(ASSETS / "embedding_model.onnx")
    graph = model.graph
    for node, order in [(graph.node[0], [0, 3, 1, 2]), (graph.node[-1], [0, 2, 3, 1])]:
        assert node.op_type == "Reshape"
        node.CopyFrom(onnx.helper.make_node("Transpose", [node.input[0]], list(node.output), perm=order))
    del graph.value_info[:]
    for item in list(graph.initializer):
        if item.name.startswith("new_shape"):
            graph.initializer.remove(item)
    graph.input[0].type.tensor_type.shape.dim[1].dim_param = "mel_frames"
    graph.output[0].type.tensor_type.shape.dim[1].dim_param = "steps"
    onnx.checker.check_model(model, full_check=True)
    opts = ort.SessionOptions()
    opts.intra_op_num_threads = 1
    return ort.InferenceSession(model.SerializeToString(), opts, providers=["CPUExecutionProvider"])


def encode(oww, raw, fast=None, silence_frames=0):
    """One new independent stream, exactly like WakeStream.accept()."""
    n = len(raw) // STEP + silence_frames
    zero = np.zeros(STEP + 480, np.int16)
    stride = 48 if fast is not None else 1
    history = np.ones((1, 68 + 8 * stride, 32, 1), np.float32)
    features = np.empty((n, 96), np.float32)
    active = np.zeros(n, bool)
    remaining = 0
    for start in range(0, n, stride):
        stop = min(start + stride, n)
        for i in range(start, stop):
            index = i - silence_frames
            if index < 0:
                chunk = zero
            elif index == 0:
                chunk = np.pad(raw[:STEP], (480, 0))
            else:
                chunk = raw[index * STEP - 480:(index + 1) * STEP]
            power = np.square(chunk[480:], dtype=np.int64).sum()
            remaining = 32 if power >= 90 * 90 * STEP else max(0, remaining - 1)
            # The released mel graph clips at a global peak - 80 dB. Batching
            # unrelated 1760-sample windows would change the quieter examples.
            mel = oww._get_melspectrogram(chunk)
            assert mel.shape == (8, 32)
            row = 68 + 8 * (i - start)
            history[0, row:row + 8, :, 0] = mel
            active[i] = i >= N - 1 and remaining > 0
        if fast is None:
            features[start] = oww._get_embeddings_from_melspec(history)
        else:
            batch = history[:, :8 * (stop - start) + 68]
            features[start:stop] = fast.run(None, {"input_1": batch})[0][0, :, 0, :]
        history[:, :68] = history[:, -68:]
    if not np.isfinite(features).all():
        raise ValueError("Invalid embedding")
    return features, active


def windows(features):
    # Window index 0 ends after processing the first 16 chunks (1280 ms).
    return np.lib.stride_tricks.sliding_window_view(features, N, axis=0).transpose(0, 2, 1)


def mix(pcm, end, first_word, scenario, background, rng):
    """Vary level, time, bandwidth, early reflections, room tail and noise."""
    voice = pcm.astype(np.float32)
    speed = 100
    if scenario != "clean":
        speed = int(rng.integers(91, 110))
        voice = resample_poly(voice, speed, 100)
        end = round(end * speed / 100)
        impulse = rng.normal(size=6400) * np.exp(-np.arange(6400) / rng.uniform(340, 1600))
        impulse *= rng.uniform(0.12, 0.56) / np.linalg.norm(impulse)
        impulse[0] = 1
        impulse[rng.integers(90, 550)] = rng.uniform(0.10, 0.41)
        voice = fftconvolve(voice, impulse)
        band = [rng.uniform(60, 290), rng.uniform(3300, 7450)]
        voice = sosfilt(butter(2, band, fs=RATE, btype="bandpass", output="sos"), voice)
    voice *= 10 ** rng.uniform(2.75, 3.65) / rms(voice)
    lead = int(rng.integers(21600, 30000))
    signal = np.pad(voice, (lead, 14400))
    if scenario != "clean":
        noise = rng.standard_normal(len(signal))
        noise = sosfilt(butter(1, rng.uniform(350, 7000), fs=RATE, output="sos"), noise)
        signal += noise * rms(voice) * 10 ** (-rng.uniform(14, 33) / 20) / rms(noise)
    if scenario == "speech":
        idx = rng.integers(0, len(background) - len(signal))
        other = background[idx:idx + len(signal)].astype(np.float32)
        signal += other * rms(voice) * 10 ** (-rng.uniform(7, 18) / 20) / rms(other)
    word = [round(offset * speed / 100) for offset in first_word]
    return np.clip(np.rint(signal), -32768, 32767).astype("<i2"), word, (lead + end if end else 0)


def rms(x):
    return max(1e-6, float(np.sqrt(np.mean(np.square(x)))))


def examples(path):
    bank, split, start = path.stem.split("-")
    confuser = split == "confusers"
    rng = np.random.default_rng(7361 + int(start) + 1000 * (bank == "gb") + 2000 * confuser)
    if confuser:
        split = "train"
    background = np.memmap(WORK / (BACKGROUND[split][0] + ".pcm"), mode="r", dtype="<i2")
    for sid, kind, text, end, pcm, first_word in corpus(path):
        scenarios = ["clean", "room", "speech"]
        if confuser:
            scenarios.append("speech")
        elif split == "train":
            scenarios = scenarios * 2 if end else ["clean", rng.choice(["room", "speech"])]
        for scenario in scenarios:
            mixed, word, target = mix(pcm, end, first_word, scenario, background, rng)
            yield (sid, kind, text, str(scenario), word, target), mixed


def sources(split, banks=None):
    if not banks:
        for name in BACKGROUND[split]:
            yield WORK / (name + ".pcm")
    for bank in banks or VOICES:
        for _, path in blocks(bank, split):
            yield path
        if split == "train":
            for _, path in blocks(bank, "confusers"):
                yield path


def cache(path):
    return WORK / f"features-{path.stem}.npz"


def prepare(oww, path, fast=None):
    if path.suffix == ".pcm":
        specs = [(("", "background", path.stem, "original", [], 0), np.memmap(path, mode="r", dtype="<i2"))]
    else:
        specs = examples(path)
    rows, features, masks = [], [], []
    prime = 0 if fast is not None else SILENCE_FRAMES
    for meta, pcm in specs:
        frames, active = encode(oww, pcm, fast, prime)
        rows.append((*meta, len(frames)))
        features.append(frames)
        masks.append(active)
    dest = cache(path)
    temp = dest.with_suffix(".partial.npz")
    np.savez(temp, x=features[0] if len(features) == 1 else np.concatenate(features), active=np.concatenate(masks),
             rows=json.dumps(rows), silence_frames=prime)
    temp.replace(dest)
    print(dest.name, len(rows), "streams,", sum(len(x) for x in features), "frames", flush=True)


def load(split):
    for path in sources(split):
        with np.load(cache(path), allow_pickle=False) as data:
            if int(data.get("silence_frames", 0)) != (0 if split == "train" else SILENCE_FRAMES):
                raise ValueError(f"Regenerate stale features for {path.name}")
            x, active = data["x"], data["active"]
            pos = 0
            for *meta, length in json.loads(str(data["rows"])):
                yield meta, x[pos:pos + length], active[pos:pos + length]
                pos += length


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--split", choices=BACKGROUND, action="append")
    parser.add_argument("--bank", choices=VOICES, action="append")
    args = parser.parse_args()
    model = frontend()
    for split in args.split or BACKGROUND:
        trainer = training_encoder() if split == "train" else None
        for path in sources(split, args.bank):
            if not cache(path).exists():
                prepare(model, path, trainer)
