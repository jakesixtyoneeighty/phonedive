"""Handoff can reuse an authorized suffix but cannot create a new event."""

import unittest
from unittest.mock import patch

import numpy as np
import soundfile as sf

from evaluate import NAME, classifier, events, score_pcm, tuning
from features import STEP, frontend
from fixtures import FIXTURES
from handoff import command_prefix_ms
from sources import ASSETS


class HandoffTests(unittest.TestCase):
    def setUp(self):
        self.raw = np.arange(1, 10 * STEP + 1, dtype=np.int16)

    def check(self, ms, outputs):
        with patch("handoff.tuning", return_value=(0.5, 1280)), \
             patch("handoff.score_pcm", side_effect=outputs) as score:
            duration = command_prefix_ms(None, None, self.raw, ms, 0.5)
        return duration, [call.args[2] for call in score.call_args_list]

    def test_no_padded_trigger_or_cooldown_override(self):
        real = np.zeros(7)
        duration, calls = self.check(560, [real])
        self.assertEqual((duration, len(calls)), (0, 1))
        real[-2:] = 0.9
        duration, calls = self.check(560, [real])
        self.assertEqual((duration, len(calls)), (0, 1))

    def test_short_invalid_or_missing_event(self):
        for time in (-1, 0, 400, 481, 880):
            self.assertEqual(self.check(time, []), (0, []))

    def test_candidate_must_also_clear_the_previous_hit_cooldown(self):
        self.raw = np.ones(24 * STEP, dtype=np.int16)
        scores = np.zeros(24)
        scores[6] = scores[23] = 0.8
        duration, calls = self.check(1920, [scores, scores])
        self.assertEqual((duration, len(calls)), (80, 2))
        self.assertTrue(calls[1][:23 * STEP].all())
        self.assertFalse(calls[1][23 * STEP:].any())

    def test_minimum_real_prefix_and_inclusive_threshold(self):
        event = np.array([0] * 5 + [0.5])
        duration, calls = self.check(480, [event, event])
        self.assertEqual((duration, len(calls)), (80, 2))
        np.testing.assert_array_equal(calls[1][:5 * STEP], self.raw[:5 * STEP])
        self.assertFalse(calls[1][5 * STEP:].any())

    def test_same_frame_only_and_retry_the_shorter_suffix(self):
        event = np.array([0] * 6 + [0.5])
        wrong = np.array([0] * 5 + [0.9, 0.0])
        duration, calls = self.check(560, [event, wrong, event])
        self.assertEqual(duration, 80)
        for retained, pcm in zip((7, 5, 6), calls, strict=True):
            self.assertEqual(len(pcm), 7 * STEP)
            np.testing.assert_array_equal(pcm[:retained * STEP], self.raw[:retained * STEP])
            self.assertFalse(pcm[retained * STEP:].any())
        self.assertEqual(self.check(560, [event, wrong, wrong])[0], 0)

    def test_frozen_command_fixtures(self):
        net, oww = classifier(ASSETS / NAME), frontend()
        threshold, cooldown = tuning(net)
        for bank, expected_hit in (("gb", 2240), ("us", 2160)):
            raw, rate = sf.read(FIXTURES / f"{bank}-command.flac", dtype="int16")
            self.assertEqual(rate, 16000)
            self.assertEqual(events(score_pcm(oww, net, raw), threshold, cooldown), [expected_hit])
            self.assertEqual(command_prefix_ms(oww, net, raw, expected_hit, threshold), 160)


if __name__ == "__main__":
    unittest.main()
