"""Compare packaged debug Android ONNX results with host inference on the five provided fixtures."""

import argparse
import hashlib
import json
import math
import re
import secrets
import subprocess
import time

PACKAGE = "app.phonedive"


class Emulator:
    """Only a disposable emulator already running the debug accessibility service is eligible."""

    def __init__(self, serial):
        if not re.fullmatch(r"emulator-[0-9]+", serial):
            raise ValueError("Specify an emulator serial such as emulator-5554")
        self.serial = serial
        if self.adb("shell", "getprop", "ro.kernel.qemu") != "1":
            raise RuntimeError("Refusing a non-emulator target")
        root = self.adb("shell", "run-as", PACKAGE, "pwd")
        if root not in ("/data/user/0/app.phonedive", "/data/data/app.phonedive"):
            raise RuntimeError("Expected the debug APK in the emulator's primary user")
        self.cache = root + "/cache"
        services = self.adb("shell", "settings", "get", "secure", "enabled_accessibility_services")
        if not re.search(r"app\.phonedive/(?:app\.phonedive)?\.AgentService(?:$|:)", services):
            raise RuntimeError("Enable Hey Mojo Controls in the emulator first")

    def adb(self, *args, data=None):
        result = subprocess.run(["adb", "-s", self.serial, *args], input=data, check=True,
                                capture_output=True, timeout=30)
        return result.stdout.decode("utf-8", errors="replace").strip()

    def replay(self, raw):
        token = secrets.token_hex(6)
        temp = f"{self.cache}/wake-{token}.pcm"
        try:
            # -T preserves PCM bytes. Only the generated token and a verified app-private path
            # cross into the shell. The receiver runs offline and never routes a command.
            self.adb("shell", "-T", f"run-as {PACKAGE} sh -c 'cat > {temp}'", data=raw)
            self.adb("shell", "am", "broadcast", "-a", PACKAGE + ".DEBUG", "-p", PACKAGE,
                     "--es", "wake_pcm", temp, "--es", "wake_replay_id", token)
            end = time.monotonic() + 30
            while time.monotonic() < end:
                logs = self.adb("logcat", "-d", "-v", "raw", "-e", f"replay={token}",
                                "-s", "PhoneDive:I", "*:S")
                for line in logs.splitlines():
                    if line.endswith(f" replay={token}") and "WakeWord PCM test:" in line:
                        return parse(line)
                time.sleep(0.2)
            raise TimeoutError("No reply. Check the debug APK and accessibility service.")
        finally:
            self.adb("shell", "run-as", PACKAGE, "rm", "-f", temp)


def parse(line):
    match = re.search(r"duration_ms=(\d+) peak=(\d+\.\d+) hits=(\d+) first_ms=(-?\d+) "
                      r"threshold=([0-9.Ee+-]+) command_prefix_ms=(0|80|160) replay=[0-9a-f]{12}$", line)
    if not match:
        raise RuntimeError("Android could not evaluate the fixture. Check the packaged model.")
    duration, peak, hits, first, threshold, prefix = match.groups()
    return dict(duration_ms=int(duration), peak=float(peak), hits=int(hits),
                first_ms=int(first), threshold=float(threshold), command_prefix_ms=int(prefix))


def matches(host, app):
    return (all(app[k] == host[k] for k in ("hits", "first_ms", "duration_ms", "command_prefix_ms"))
            and math.isclose(app["peak"], host["peak"], abs_tol=0.0001)
            and math.isclose(app["threshold"], host["threshold"], abs_tol=1e-7))


def run(serial):
    device = Emulator(serial)
    from evaluate import NAME, classifier, events, score_pcm, tuning
    from features import STEP_MS, frontend
    from fixtures import ASSETS, decode
    from handoff import command_prefix_ms

    model = ASSETS / NAME
    oww = frontend()
    net = classifier(model)
    threshold, cooldown = tuning(net)
    results = {}
    for name, samples in decode():
        scores = score_pcm(oww, net, samples)
        times = events(scores, threshold, cooldown)
        first = times[0] if times else -1
        prefix = command_prefix_ms(oww, net, samples, first, threshold)
        host = dict(duration_ms=len(scores) * STEP_MS, peak=float(scores.max()), hits=len(times),
                    first_ms=first, threshold=threshold, command_prefix_ms=prefix)
        app = device.replay(samples.astype("<i2", copy=False).tobytes())
        results[name] = dict(host=host, android=app, match=matches(host, app),
                             expected_hits=0 if name == "negative" else 1)
    print(json.dumps(dict(model_sha256=hashlib.sha256(model.read_bytes()).hexdigest(),
                          fixtures=results), indent=2))
    if any(not r["match"] or r["expected_hits"] != r["android"]["hits"] for r in results.values()):
        raise SystemExit("Android replay or expected hit count differed")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True, help="ADB serial of a disposable Android emulator")
    run(parser.parse_args().serial)
