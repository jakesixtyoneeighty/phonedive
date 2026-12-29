"""Fit a compact binary classifier on frozen openWakeWord speech features."""

import tempfile

import numpy as np
import onnx
import onnxruntime as ort
import torch
from torch import nn

from combine import combine
from features import N, STEP, load
from sources import WORK

GROUP = 4
BATCH = 128
BACKGROUND_GROUPS = 4096


class Changes(nn.Module):
    """Project adjacent embeddings and their changes into one keyword score."""

    def __init__(self, data):
        super().__init__()
        self.register_buffer("offset", data.mean(dim=0))
        self.register_buffer("scale", data.std(dim=0).clamp_min(0.1))
        self.layers = nn.Sequential(
            nn.Linear(192, 48), nn.LayerNorm(48), nn.SiLU(),
            nn.Flatten(), nn.Dropout(0.16),
            nn.Linear((N - 1) * 48, 96), nn.LayerNorm(96), nn.SiLU(),
            nn.Dropout(0.12), nn.Linear(96, 1),
        )

    def forward(self, features):
        u = (features - self.offset) / self.scale
        adjacent = torch.cat([u[:, 1:], u[:, 1:] - u[:, :-1]], dim=-1)
        return self.layers(adjacent)


class Pooled(nn.Module):
    """Pool overlapping triples so the second head tolerates small timing shifts."""

    def __init__(self, data):
        super().__init__()
        self.register_buffer("offset", data.mean(dim=0))
        self.register_buffer("scale", data.std(dim=0).clamp_min(0.1))
        self.local = nn.Sequential(nn.Linear(288, 64), nn.LayerNorm(64), nn.SiLU())
        self.layers = nn.Sequential(
            nn.Flatten(), nn.Dropout(0.16),
            nn.Linear(7 * 64, 96), nn.LayerNorm(96), nn.SiLU(),
            nn.Dropout(0.12), nn.Linear(96, 1),
        )

    def forward(self, features):
        u = (features - self.offset) / self.scale
        adjacent = torch.cat([u[:, :-2], u[:, 1:-1], u[:, 2:]], dim=-1)
        local = self.local(adjacent).reshape(-1, 7, 2, 64)
        return self.layers(local.amax(dim=2))


def training_windows(lead_ms):
    """Store each embedding once. A group shares a label across four hops."""
    starts, labels = [], []
    offset = 0
    with tempfile.TemporaryFile(dir=WORK) as file:
        for meta, x, active in load("train"):
            end = meta[-1]
            usable = np.flatnonzero(active)
            file.write(memoryview(x))
            if meta[2] == "dev-clean-rest":
                # Reserve these windows for discovering difficult background
                # speech. The tuning and test speakers are never read here.
                usable = usable[:len(usable) // GROUP * GROUP]
                background = (usable + offset - N + 1).reshape(-1, GROUP)
            else:
                if end:
                    lag_ms = ((usable + 1) * STEP - end) / 16
                    usable = usable[(lag_ms >= -lead_ms) & (lag_ms < 320 - lead_ms)]
                    assert len(usable) == GROUP
                else:
                    usable = usable[::2]
                    usable = usable[:len(usable) // GROUP * GROUP]
                starts.append((usable + offset - N + 1).reshape(-1, GROUP))
                labels.append(np.full(len(usable) // GROUP, bool(end), np.float32))
            offset += len(x)
        file.flush()
        data = np.memmap(file, mode="r+", dtype=np.float32, shape=(offset, 96))
    return (torch.from_numpy(data), torch.from_numpy(np.concatenate(starts)),
            torch.from_numpy(np.concatenate(labels)).reshape(-1, 1), torch.from_numpy(background))


@torch.inference_mode()
def difficult_examples(model, x, background):
    """Replay training speech and retain groups with the highest scores."""
    model.eval()
    peaks = []
    for ids in background.split(BATCH):
        scores = model(x[ids.flatten()]).reshape(-1, GROUP)
        peaks.append(scores.amax(dim=1))
    order = torch.argsort(torch.cat(peaks), descending=True, stable=True)
    model.train()
    return background[order[:BACKGROUND_GROUPS]].clone()


def export(net, samples, path):
    model = nn.Sequential(net, nn.Sigmoid()).eval()
    with torch.inference_mode():
        torch.onnx.export(model, (samples[:1],), path, input_names=["features"],
                          output_names=["probability"], opset_version=17,
                          dynamo=False, external_data=False)
        onnx.checker.check_model(str(path), full_check=True)
        opts = ort.SessionOptions()
        opts.intra_op_num_threads = 1
        session = ort.InferenceSession(str(path), opts, providers=["CPUExecutionProvider"])
        actual = [session.run(None, {"features": x[None].numpy()})[0][0] for x in samples]
        np.testing.assert_allclose(actual, model(samples).numpy(), atol=2e-5, rtol=2e-5)
        print("Export verified", path.name, path.stat().st_size, "bytes")


def train(head, *, seed, lead_ms, jitter, frame_weight, dest):
    torch.manual_seed(seed)
    torch.set_num_threads(1)
    data, primary, target, background = training_windows(lead_ms)
    x = data.unfold(0, N, 1).transpose(1, 2)
    size = len(primary) + BACKGROUND_GROUPS
    target = torch.cat([target, torch.zeros((BACKGROUND_GROUPS, 1))])
    print("Train", size * GROUP, "windows per epoch,", int(target.sum()), "positive groups")
    model = head(data)
    epochs = 18
    optimizer = torch.optim.AdamW(model.parameters(), weight_decay=0.005)
    schedule = torch.optim.lr_scheduler.OneCycleLR(
        optimizer, max_lr=0.0025, epochs=epochs,
        steps_per_epoch=(size + BATCH - 1) // BATCH, pct_start=0.12,
    )
    loss_fn = nn.BCEWithLogitsLoss()
    # Favor a decisive frame before the first command word. Requiring every
    # overlapping frame to fire gives ambiguous prefixes the same weight.
    delay_penalty = torch.tensor([[0.0, 0.0, 0.8, 2.0]])
    for epoch in range(epochs):
        if epoch < 4:
            extra = background[torch.randperm(len(background))[:BACKGROUND_GROUPS]]
        elif epoch in (4, 9, 14):
            extra = difficult_examples(model, x, background)
        starts = torch.cat([primary, extra])
        running_loss = 0.0
        for ids in torch.randperm(size).split(BATCH):
            batch = x[starts[ids].flatten()]
            logits = model(batch + jitter * torch.randn_like(batch)).reshape(-1, GROUP)
            y = target[ids]
            peak = (logits - y * delay_penalty).amax(dim=1, keepdim=True)
            loss = loss_fn(peak, y) + frame_weight * loss_fn(logits, y.expand_as(logits))
            optimizer.zero_grad(set_to_none=True)
            loss.backward()
            optimizer.step()
            schedule.step()
            running_loss += loss.item() * len(ids)
        print(f"Epoch {epoch + 1:2}   loss {running_loss / size:.6f}", flush=True)
    examples = x[starts[torch.randperm(size)[:32]].flatten()]
    export(model, examples, dest)


def fit(output):
    output.mkdir(parents=True, exist_ok=True)
    change = output / "change.onnx"
    pool = output / "pool.onnx"
    train(Changes, seed=6148, lead_ms=160, jitter=0.4, frame_weight=0.35, dest=change)
    train(Pooled, seed=4128, lead_ms=180, jitter=0.34, frame_weight=0.6, dest=pool)
    combine(change, pool, output / "candidate.onnx")


if __name__ == "__main__":
    fit(WORK)
