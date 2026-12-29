"""Calibrate on reserved speakers or score a frozen model on unseen audio."""

import argparse
import json
from collections import Counter
from pathlib import Path

import numpy as np
import onnx
import onnxruntime as ort

from features import N, SILENCE_FRAMES, STEP_MS, encode, frontend, load, windows
from sources import ASSETS, WORK, sha256

NAME = "hey_mojo.onnx"


def classifier(path):
    opts = ort.SessionOptions()
    opts.intra_op_num_threads = 1
    net = ort.InferenceSession(str(path), opts, providers=["CPUExecutionProvider"])
    (x,), (y,) = net.get_inputs(), net.get_outputs()
    if (x.shape != [1, N, 96] or y.shape != [1, 1] or not x.type == y.type == "tensor(float)"
            or x.name != "features" or y.name != "probability"):
        raise ValueError("Unexpected classifier interface")
    return net


def tuning(net):
    meta = net.get_modelmeta().custom_metadata_map
    if (meta["phrase"] != "Hey Mojo" or meta["frame_ms"] != str(STEP_MS)
            or int(meta["silence_frames"]) != SILENCE_FRAMES):
        raise ValueError("A different keyword or streaming schedule was supplied")
    threshold, cooldown = float(meta["threshold"]), int(meta["cooldown_ms"])
    if not (0 < threshold <= 1 and cooldown >= STEP_MS and cooldown % STEP_MS == 0):
        raise ValueError("Invalid detector settings")
    return threshold, cooldown


def infer(net, features, active):
    scores = np.zeros(len(features), np.float32)
    if len(scores) < N:
        return scores
    x = windows(features)
    for i in np.flatnonzero(active):
        scores[i] = net.run(None, {"features": x[i-N+1:i-N+2]})[0][0, 0]
    if not np.all((scores >= 0) & (scores <= 1)):
        raise ValueError("Classifier did not return probabilities")
    return scores


def score_pcm(oww, net, raw):
    """Discard the synthetic prefix from the real microphone timeline."""
    x, active = encode(oww, raw, silence_frames=SILENCE_FRAMES)
    return infer(net, x, active)[SILENCE_FRAMES:]


def events(scores, threshold, cooldown_ms):
    accepted = []
    for i in np.flatnonzero(scores >= threshold):
        t = int(i + 1) * STEP_MS
        if not accepted or t - accepted[-1] >= cooldown_ms:
            accepted.append(t)
    return accepted


def hits(meta, scores, threshold, cooldown_ms):
    times = events(scores, threshold, cooldown_ms)
    lag = times[0] - meta[-1] / 16 if times else None
    # A trigger far outside the wake word counts as a miss even on a positive.
    good = lag is not None and -250 <= lag <= 800
    return times, lag, good


def choose(streams):
    """Select on tuning speakers. Trade off misses, false triggers and word loss."""
    rows = []
    thresholds = [i / 100 for i in range(5, 100, 5)]
    thresholds.extend([0.96, 0.97, 0.975, 0.98, 0.985, 0.99, 0.992, 0.994, 0.996, 0.998, 0.999, 0.9995])
    for threshold in thresholds:
        miss = accidental = background = late = 0
        spans, lags, word_lags = [], [], []
        for meta, scores in streams:
            times, lag, good = hits(meta, scores, threshold, N * STEP_MS)
            if meta[-1]:
                if good:
                    above = np.flatnonzero(scores >= threshold)
                    spans.append(int(above[-1] - above[0]) * STEP_MS)
                    lags.append(lag)
                    if meta[1] == "command":
                        word_lags.append(lag - meta[-2][0] / 16)
                        late += int(word_lags[-1] > STEP_MS)
                else:
                    miss += 1
            elif meta[1] == "background":
                background += len(times)
            else:
                accidental += len(times)
        if not spans:
            continue
        # Cover the longest cluster of positive frames plus two hops of jitter.
        cooldown = max(N * STEP_MS, max(spans) + 2 * STEP_MS)
        # Three correlated versions of each synthetic prompt contribute
        # to the clip count. Continuous background events carry more weight.
        cost = miss + 2 * accidental + 30 * background + 0.5 * late
        rows.append(dict(threshold=threshold, cooldown_ms=cooldown, cost=cost,
                         misses=miss, late_commands=late,
                         false_clips=accidental, false_background=background,
                         p90_lag_ms=round(float(np.percentile(lags, 90)), 1),
                         p90_word_lag_ms=describe(word_lags).get("p90"),
                         max_span_ms=max(spans)))
    if not rows:
        raise ValueError("No true detections on the tuning speakers")
    best = min(rows, key=lambda r: (r["cost"],
                                    r["p90_word_lag_ms"] if r["p90_word_lag_ms"] is not None else np.inf,
                                    abs(r["threshold"] - 0.5)))
    return best, rows


def describe(values, digits=2):
    if not values:
        return {}
    return dict(zip(("min", "p50", "p90", "p95", "max"),
                    np.round(np.percentile(values, [0, 50, 90, 95, 100]), digits).tolist()))


def measure(streams, threshold, cooldown):
    speakers, passes, misses = set(), Counter(), Counter()
    negatives, false, background = Counter(), Counter(), {}
    lags, command_lags, peaks, neg_peaks, details = [], [], [], [], []
    duplicates = out_of_window = 0
    word_lags = []
    alignment = dict(complete=0, clipped_up_to_80_ms=0, clipped_over_80_ms=0, lost=0)
    for meta, scores in streams:
        sid, kind, text, scene, word, end = meta
        times, lag, good = hits(meta, scores, threshold, cooldown)
        peak = float(scores.max(initial=0))
        details.append(dict(speaker=sid, prompt=text, scene=scene, end_ms=end / 16,
                            times_ms=times, peak=round(peak, 7), kind=kind))
        if kind == "command":
            assert 0 <= word[0] < word[1]
            details[-1]["first_word_ms"] = [(end + t) / 16 for t in word]
        if sid:
            speakers.add(sid)
        if end:
            peaks.append(peak)
            for group in ("all", kind, scene, sid.split("-")[0]):
                (passes if good else misses)[group] += 1
            duplicates += max(0, len(times) - 1)
            out_of_window += int(bool(times) and not good)
            if good:
                lags.append(lag)
                if kind == "command":
                    command_lags.append(lag)
                    delta = lag - word[0] / 16
                    word_lags.append(delta)
                    if delta <= 0:
                        alignment["complete"] += 1
                    elif lag >= word[1] / 16:
                        alignment["lost"] += 1
                    elif delta <= STEP_MS:
                        alignment["clipped_up_to_80_ms"] += 1
                    else:
                        alignment["clipped_over_80_ms"] += 1
        elif kind == "background":
            background[text] = dict(seconds=len(scores) * STEP_MS / 1000,
                                    false_triggers=len(times), peak=round(peak, 7))
        else:
            neg_peaks.append(peak)
            key = text if kind == "hard" else kind
            negatives[key] += 1
            false[key] += len(times)
    duration = sum(x["seconds"] for x in background.values()) / 3600
    count = sum(x["false_triggers"] for x in background.values())
    report = dict(
        speakers=len(speakers), positive_hits=passes["all"], missed=misses["all"],
        duplicate_hits=duplicates, hits_outside_target=out_of_window,
        positives={k: {"hits": passes[k], "misses": misses[k]} for k in sorted(passes.keys() | misses.keys())},
        synthetic_negatives={k: {"clips": negatives[k], "false_triggers": false[k]} for k in sorted(negatives)},
        end_to_first_hit_ms=describe(lags), continuous_command_lag_ms=describe(command_lags),
        first_word_onset_to_hit_ms=describe(word_lags),
        command_hits_by_first_word=alignment,
        positive_peak=describe(peaks, 7), negative_peak=describe(neg_peaks, 7),
        background=background, background_hours=round(duration, 6),
        background_false_triggers=count, false_per_hour=round(count / duration, 6) if duration else None,
    )
    return report, details


def save(data, name):
    text = json.dumps(data, indent=2, sort_keys=True, ensure_ascii=False) + "\n"
    (WORK / name).write_text(text)


def summarize(test):
    """Bundle the frozen test result with comparable tuning operating points."""
    tune_path = WORK / "tune.json"
    sweep_path = WORK / "sweep.json"
    if not tune_path.exists() or not sweep_path.exists():
        return
    tune = json.loads(tune_path.read_text())
    if test["sha256"] != tune["sha256"]:
        return
    sweep = json.loads(sweep_path.read_text())
    points = {0.5, 0.9, 0.95, 0.99, 0.999, test["threshold"]}
    result = dict(tune=tune, test=test, tuning_sample=[s for s in sweep if s["threshold"] in points])
    startup_path = WORK / "startup-tune.json"
    if startup_path.exists():
        startup = json.loads(startup_path.read_text())
        if startup["sha256"] == test["sha256"]:
            result["startup_tune"] = startup["trials"]
    save(result, "results.json")


def calibrate(candidate, streams):
    best, sweep = choose(streams)
    save(sweep, "sweep.json")
    print("Selected", best)
    model = onnx.load(candidate)
    metadata = {"phrase": "Hey Mojo", "threshold": str(best["threshold"]),
                "cooldown_ms": str(best["cooldown_ms"]), "frame_ms": str(STEP_MS),
                "silence_frames": str(SILENCE_FRAMES)}
    onnx.helper.set_model_props(model, metadata)
    onnx.checker.check_model(model, full_check=True)
    onnx.save(model, WORK / NAME)
    return WORK / NAME, best["threshold"], best["cooldown_ms"]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--calibrate", action="store_true")
    mode.add_argument("--test", action="store_true")
    mode.add_argument("--pcm", type=Path, help="16 kHz mono signed little-endian PCM16")
    parser.add_argument("--model", type=Path)
    args = parser.parse_args()
    path = args.model or (WORK / "candidate.onnx" if args.calibrate else ASSETS / NAME)
    net = classifier(path)
    if not args.calibrate:
        threshold, cooldown = tuning(net)
    if args.pcm:
        raw = np.memmap(args.pcm, mode="r", dtype="<i2")
        scores = score_pcm(frontend(), net, raw)
        times = events(scores, threshold, cooldown)
        print(f"{len(scores)} frames, peak {scores.max(initial=0):.7f}, hit times in ms {times}")
        return
    split = "tune" if args.calibrate else "test"
    streams = [(meta, infer(net, x, active)[SILENCE_FRAMES:]) for meta, x, active in load(split)]
    if args.calibrate:
        path, threshold, cooldown = calibrate(path, streams)
    report, details = measure(streams, threshold, cooldown)
    report.update(split=split, threshold=threshold, cooldown_ms=cooldown,
                  silence_frames=SILENCE_FRAMES, sha256=sha256(path))
    save(report, f"{split}.json")
    save(details, f"{split}-details.json")
    if args.test:
        summarize(report)
    print(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()
