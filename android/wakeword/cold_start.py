"""Compare immediate speech with and without local zero-input priming."""

import argparse
import json
from pathlib import Path

import numpy as np

from evaluate import NAME, classifier, infer, measure, save, tuning
from features import N, STEP, encode, examples, frontend, sources
from sources import ASSETS, WORK, sha256

LEADS_MS = (0, 240, 640)


def clips(split):
    """Keep 10 ms before the first clean 10 ms segment with RMS >= 90."""
    for path in sources(split):
        if path.suffix != ".npz":
            continue
        for meta, raw in examples(path):
            if meta[3] != "clean":
                continue
            chunks = raw[:len(raw) // 160 * 160].reshape(-1, 160)
            power = np.square(chunks, dtype=np.int64).sum(axis=1)
            first = np.flatnonzero(power >= 90 * 90 * 160)[0]
            trim = max(0, int(first) - 1) * 160
            yield meta, raw[trim:], trim


def prepare(split, path):
    oww = frontend()
    rows, xs, masks = [], [], []
    for meta, raw, trim in clips(split):
        for lead in LEADS_MS:
            end = meta[-1] - trim + lead * 16 if meta[-1] else 0
            for priming in (0, N):
                audio = np.pad(raw, (lead * 16 + priming * STEP, 0))
                x, mask = encode(oww, audio)
                rows.append((lead, priming, [*meta[:-1], end], len(x)))
                xs.append(x)
                masks.append(mask)
    temp = path.with_suffix(".partial.npz")
    np.savez(temp, rows=json.dumps(rows), x=np.concatenate(xs), mask=np.concatenate(masks))
    temp.replace(path)
    print("Prepared", len(rows), "startup trials on", split)


def study(split, path, model):
    net = classifier(model)
    threshold, cooldown = tuning(net)
    groups = {}
    with np.load(path, allow_pickle=False) as data:
        cursor = 0
        x, mask = data["x"], data["mask"]
        for lead, prime, meta, length in json.loads(str(data["rows"])):
            stop = cursor + length
            scores = infer(net, x[cursor:stop], mask[cursor:stop])[prime:]
            groups.setdefault((lead, prime), []).append((meta, scores))
            cursor = stop
    results = []
    for (lead, prime), streams in sorted(groups.items()):
        report, _ = measure(streams, threshold, cooldown)
        row = dict(lead_ms=lead, silence_frames=prime, hits=report["positive_hits"],
                   misses=report["missed"], command_hits=report["positives"]["command"]["hits"],
                   first_word=report["command_hits_by_first_word"],
                   p90_lag_ms=report["end_to_first_hit_ms"].get("p90"),
                   negative_clips=sum(x["clips"] for x in report["synthetic_negatives"].values()),
                   false_triggers=sum(x["false_triggers"] for x in report["synthetic_negatives"].values()))
        results.append(row)
        print(row)
    save(dict(split=split, sha256=sha256(model), trials=results), f"startup-{split}.json")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--split", choices=["tune", "test"], default="tune")
    parser.add_argument("--prepare-only", action="store_true")
    parser.add_argument("--model", type=Path, default=ASSETS / NAME)
    args = parser.parse_args()
    cached = WORK / f"startup-{args.split}.npz"
    if not cached.exists():
        prepare(args.split, cached)
    if not args.prepare_only:
        study(args.split, cached, args.model)
