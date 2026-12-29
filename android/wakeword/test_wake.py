"""Small, offline checks. No network, microphone or provider calls."""

import unittest

import numpy as np
import onnxruntime as ort

from evaluate import choose, events, hits, measure
from features import N, STEP, encode, frontend, training_encoder, windows
from sources import ASSETS
from synthesize import SPEAKERS, blocks


class WakeTests(unittest.TestCase):
    def test_speakers_are_disjoint(self):
        for bank, splits in SPEAKERS.items():
            speakers = [sid for ids in splits.values() for sid in ids]
            self.assertEqual(len(set(speakers)), len(speakers))
            extra = {sid for ids, _ in blocks(bank, "confusers") for sid in ids}
            self.assertTrue(extra <= set(splits["train"]))

    def test_feature_windows_match_direct_onnx(self):
        # Exercise 48-step training batch boundary, 16-step warmup and
        # RMS hangover expiration exactly 32 chunks after the last speech.
        raw = np.random.default_rng(26).integers(-1200, 1200, STEP * 23, dtype=np.int16)
        raw = np.pad(raw, (0, STEP * 33))
        oww = frontend()
        features, active = encode(oww, raw)
        fast, mask = encode(oww, raw, training_encoder())
        np.testing.assert_array_equal(active, mask)
        np.testing.assert_array_equal(np.flatnonzero(mask), np.arange(N - 1, 23 + 31))
        np.testing.assert_allclose(fast, features, atol=2e-4)
        self.assertEqual(windows(features).shape, (41, 16, 96))

        opts = ort.SessionOptions()
        opts.intra_op_num_threads = 1
        mel, emb = [
            ort.InferenceSession(str(ASSETS / file), opts, providers=["CPUExecutionProvider"])
            for file in ("melspectrogram.onnx", "embedding_model.onnx")
        ]
        history = np.ones((76, 32), np.float32)
        overlap = np.zeros(480, np.float32)
        for i, step in enumerate(raw.reshape(-1, STEP)):
            chunk = np.concatenate([overlap, step])
            overlap = chunk[-480:]
            output = mel.run(None, {"input": chunk[None]})[0]
            self.assertEqual(output.shape, (1, 1, 8, 32))
            history = np.vstack([history[8:], output[0, 0] / 10 + 2])
            frame = emb.run(None, {"input_1": history[None, :, :, None]})[0]
            self.assertEqual(frame.shape, (1, 1, 1, 96))
            np.testing.assert_allclose(frame.ravel(), features[i], atol=1e-5)

    def test_threshold_and_cooldown_are_inclusive(self):
        self.assertEqual(events(np.array([0.4, 0.5, 0.9, 0.7]), 0.5, 160), [160, 320])

    def test_zero_input_history_matches_an_explicit_silent_prefix(self):
        oww = frontend()
        raw = np.full(20 * STEP, -90, np.int16)
        actual, active = encode(oww, raw, silence_frames=N)
        expected, mask = encode(oww, np.pad(raw, (N * STEP, 0)))
        np.testing.assert_array_equal(actual, expected)
        np.testing.assert_array_equal(active, mask)
        self.assertFalse(active[:N].any())
        self.assertTrue(active[N:].all())

    def test_premature_trigger_is_not_a_success(self):
        scores = np.array([0.8] + [0] * 18 + [0.9])
        _, _, good = hits(["", "wake", "", "clean", [], 16000], scores, 0.5, 1280)
        self.assertFalse(good)

    def test_word_boundaries_background_hours_and_duplicate_hits(self):
        # Keyword ends at 1600 ms. The next word occupies 1640–1800 ms.
        command = ["gb-0", "command", "Hey Mojo turn on the light.", "clean", [640, 3200], 25600]
        streams = []
        for i in range(4):
            scores = np.zeros(40)
            scores[19 + i] = 0.9
            if i == 0:
                scores[35] = 0.9
            streams.append((command, scores))
        background = np.zeros(45000)
        background[45:49] = 0.7
        streams.append((["", "background", "example", "original", [], 0], background))
        report, _ = measure(streams, 0.5, 1280)
        self.assertEqual(report["positive_hits"], 4)
        self.assertEqual(report["duplicate_hits"], 1)
        self.assertEqual(report["command_hits_by_first_word"],
                         dict(complete=1, clipped_up_to_80_ms=1, clipped_over_80_ms=1, lost=1))
        self.assertEqual(report["background_hours"], 1.0)
        self.assertEqual(report["false_per_hour"], 1.0)
        best, _ = choose(streams)
        self.assertGreater(best["threshold"], 0.7)
        self.assertLessEqual(best["threshold"], 0.9)
        self.assertEqual(best["cooldown_ms"], 1440)


if __name__ == "__main__":
    unittest.main()
