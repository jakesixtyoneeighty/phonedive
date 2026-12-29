"""Decode the small synthetic regression set and optionally run the deployed detector."""

import argparse
from pathlib import Path

import numpy as np
import soundfile as sf

from sources import ASSETS, WORK

FIXTURES = Path(__file__).resolve().parent / "fixtures"
PCM = WORK / "fixtures"


def generate():
    """Predetermined selection. First test voice in each bank saying 'open settings'."""
    from features import examples
    from synthesize import HARD, SPEAKERS, blocks

    FIXTURES.mkdir(exist_ok=True)
    near = {}
    for bank in ("us", "gb"):
        # Commands cycle every five speaker IDs. Choose US 210 and GB 90.
        sid = next(i for i in SPEAKERS[bank]["test"] if i % 5 == 0)
        path = next(path for speakers, path in blocks(bank, "test") if sid in speakers)
        for (speaker, kind, text, scene, word, end), audio in examples(path):
            if speaker != f"{bank}-{sid}" or scene != "clean":
                continue
            if end:
                print(bank, kind, text, "aligned end", end / 16, "ms",
                      "command first word", [(end + t) / 16 for t in word], "ms")
                sf.write(FIXTURES / f"{bank}-{kind}.flac", audio, 16000, subtype="PCM_16")
            elif text in HARD and bank == ("us", "gb")[HARD.index(text) % 2]:
                near[text] = audio
    sf.write(FIXTURES / "negative.flac", np.concatenate([near[t] for t in HARD]),
             16000, subtype="PCM_16")


def decode():
    PCM.mkdir(exist_ok=True, parents=True)
    for name in ("us-wake", "gb-wake", "us-command", "gb-command", "negative"):
        audio, rate = sf.read(FIXTURES / f"{name}.flac", dtype="int16")
        assert rate == 16000 and audio.ndim == 1
        audio.astype("<i2", copy=False).tofile(PCM / f"{name}.pcm")
        yield name, audio


def run():
    from evaluate import NAME, classifier, events, score_pcm, tuning
    from features import frontend

    oww = frontend()
    net = classifier(ASSETS / NAME)
    threshold, cooldown = tuning(net)
    failures = []
    for name, audio in decode():
        scores = score_pcm(oww, net, audio)
        times = events(scores, threshold, cooldown)
        print(f"{name:12} peak={scores.max():.6f} hits={len(times)} first_ms={times[0] if times else -1}")
        if len(times) != (0 if name == "negative" else 1):
            failures.append(name)
    if failures:
        raise SystemExit(f"Unexpected hit count in {', '.join(failures)}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--generate", action="store_true", help="Rebuild FLACs from the test corpus")
    parser.add_argument("--decode-only", action="store_true")
    args = parser.parse_args()
    if args.generate:
        generate()
    if args.decode_only:
        for name, _ in decode():
            print(PCM / f"{name}.pcm")
    else:
        run()
