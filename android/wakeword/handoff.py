"""Post-hoc first-word timing study, separate from the frozen detection report."""

import json
from pathlib import Path

import numpy as np

from evaluate import NAME, classifier, describe, events, hits, save, score_pcm, tuning
from features import STEP, STEP_MS, examples, frontend, sources
from sources import ASSETS, sha256

MIN_REAL_MS = 400
PREFIX_MS = (160, 80)


def _verified_prefix(oww, net, raw, hit_ms, threshold, real_scores):
    """A padded score may move a handoff boundary. It can never trigger a turn."""
    expected, cooldown = tuning(net)
    if np.float32(threshold) != np.float32(expected):
        return 0
    accepted = events(real_scores, expected, cooldown)
    if hit_ms not in accepted:
        return 0
    position = accepted.index(hit_ms)
    end = hit_ms // STEP_MS * STEP
    for duration in PREFIX_MS:
        boundary = hit_ms - duration
        if boundary < MIN_REAL_MS:
            continue
        if position and boundary - accepted[position - 1] < cooldown:
            continue
        cut = end - duration // STEP_MS * STEP
        # Only the original prefix supplies evidence. Nothing from the
        # candidate command interval or from future frames enters this pass.
        trial = np.zeros(end, dtype=np.int16)
        trial[:cut] = raw[:cut]
        # score_pcm applies the RMS activity gate. Require the very same
        # frame to pass. An earlier or later peak cannot authorize a prefix.
        if score_pcm(oww, net, trial)[-1] >= expected:
            return duration
    return 0


def command_prefix_ms(oww, net, raw, hit_ms, threshold):
    """Return 160, 80 or 0 ms for one accepted hit in uninterrupted PCM16.

    Use only samples since the latest arming or playback reset. The time
    origin is the first real sample. This helper never returns actual audio.
    """
    if (not isinstance(hit_ms, (int, np.integer)) or hit_ms % STEP_MS != 0
            or hit_ms < MIN_REAL_MS + min(PREFIX_MS) or not isinstance(raw, np.ndarray) or raw.ndim != 1
            or raw.dtype != np.int16 or hit_ms // STEP_MS > len(raw) // STEP):
        return 0
    end = hit_ms // STEP_MS * STEP
    real = score_pcm(oww, net, raw[:end])
    return _verified_prefix(oww, net, raw, int(hit_ms), threshold, real)


def timing(rows, boundary):
    counts = dict(complete=0, clipped_up_to_80_ms=0, clipped_over_80_ms=0, lost=0)
    lags = []
    for row in rows:
        t = row[boundary]
        lag = t - row["word_start_ms"]
        lags.append(lag)
        if lag <= 0:
            counts["complete"] += 1
        elif t >= row["word_end_ms"]:
            counts["lost"] += 1
        elif lag <= STEP_MS:
            counts["clipped_up_to_80_ms"] += 1
        else:
            counts["clipped_over_80_ms"] += 1
    return dict(first_word=counts, onset_to_boundary_ms=describe(lags))


def study(split, oww, net, frozen):
    threshold, cooldown = tuning(net)
    rows, misses = [], 0
    for path in sources(split):
        if path.suffix != ".npz":
            continue
        for meta, raw in examples(path):
            speaker, kind, text, scene, word, end = meta
            if kind != "command":
                continue
            scores = score_pcm(oww, net, raw)
            times, _, good = hits(meta, scores, threshold, cooldown)
            if not good:
                misses += 1
                continue
            original = times[0]
            prefix = _verified_prefix(oww, net, raw, original, threshold, scores)
            rows.append(dict(speaker=speaker, phrase=text, scene=scene,
                             keyword_end_ms=end / 16, word_start_ms=(end + word[0]) / 16,
                             word_end_ms=(end + word[1]) / 16, hit_ms=original,
                             prefix_ms=prefix, handoff_ms=original - prefix))
        print(path.name, len(rows), "cumulative command hits", flush=True)
    before, after = timing(rows, "hit_ms"), timing(rows, "handoff_ms")
    # Reproduce the original scorecard before interpreting the new boundary.
    if (frozen["positives"]["command"] != dict(hits=len(rows), misses=misses)
            or frozen["command_hits_by_first_word"] != before["first_word"]
            or frozen["first_word_onset_to_hit_ms"] != before["onset_to_boundary_ms"]):
        raise ValueError(f"{split} failed to reproduce original command timing")
    save(rows, f"handoff-{split}-details.json")
    result = dict(
        command_hits=len(rows), missed_commands=misses,
        prefix_ms_counts={str(k): sum(r["prefix_ms"] == k for r in rows) for k in (0, 80, 160)},
        trigger=before, handoff=after,
        newly_complete=sum(r["handoff_ms"] <= r["word_start_ms"] < r["hit_ms"] for r in rows),
        handoff_before_aligned_keyword_end=sum(r["handoff_ms"] < r["keyword_end_ms"] for r in rows),
    )
    if split == "test":
        result["command_fixtures"] = [r for r in rows
                                      if r["scene"] == "clean" and r["speaker"] in ("gb-90", "us-210")]
    return result


def main():
    path = ASSETS / NAME
    reference = json.loads(Path(__file__).with_name("results.json").read_text())
    digest = sha256(path)
    if any(reference[s]["sha256"] != digest for s in ("tune", "test")):
        raise ValueError("This follow-up requires the frozen classifier")
    net, oww = classifier(path), frontend()
    threshold, cooldown = tuning(net)
    result = dict(study="post-hoc command timing", sha256=digest, threshold=threshold,
                  cooldown_ms=cooldown, minimum_real_ms=MIN_REAL_MS)
    for split in ("tune", "test"):
        result[split] = study(split, oww, net, reference[split])
    save(result, "handoff.json")
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    main()
