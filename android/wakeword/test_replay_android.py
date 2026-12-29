import unittest
from unittest.mock import patch

from replay_android import Emulator, matches, parse


class ReplayTest(unittest.TestCase):
    @patch("replay_android.subprocess.run")
    def test_physical_serial_never_calls_adb(self, call):
        with self.assertRaises(ValueError):
            Emulator("usb-device")
        call.assert_not_called()

    @patch.object(Emulator, "adb", return_value="0")
    def test_checks_emulator_before_writing(self, adb):
        with self.assertRaises(RuntimeError):
            Emulator("emulator-5554")
        adb.assert_called_once_with("shell", "getprop", "ro.kernel.qemu")

    def test_scores_allow_rounding_but_events_must_match_exactly(self):
        row = parse("duration_ms=2720 peak=0.880092 hits=1 first_ms=1600 threshold=0.8 command_prefix_ms=160 replay=abcdef012345")
        self.assertTrue(matches(row, dict(row, peak=0.8800919)))
        for key, value in [("hits", 0), ("peak", 0.2), ("first_ms", 1520), ("threshold", 0.9), ("command_prefix_ms", 80)]:
            self.assertFalse(matches(row, dict(row, **{key: value})))
        with self.assertRaises(RuntimeError):
            parse("PCM test failed (IllegalArgumentException) replay=abcdef012345")
