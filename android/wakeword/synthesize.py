"""Synthesize disjoint voice sets with Piper on CPU, including phoneme timing."""

import argparse
import json

import numpy as np
import onnx
import onnxruntime as ort
from piper_tts import PiperConfig, PiperVoice, SynthesisConfig
from piper_tts.patch_voice_with_alignment import add_alignment_output
from scipy.signal import resample_poly

from sources import WORK

VOICES = {"us": "en_US-libritts-high", "gb": "en_GB-vctk-medium"}
# One speaker belongs to exactly one split (including hard negatives).
SPEAKERS = {
    "us": {"train": range(192), "tune": range(192, 208), "test": range(208, 232)},
    "gb": {"train": range(75), "tune": range(75, 90), "test": range(90, 109)},
}

HARD = ("Hey Jarvis!", "Hey Joe!", "Hey Google!", "Hey Moto!", "Mojo!")
NEAR = (
    "Hey Jojo!", "Hey Mo!", "Hey Momo!", "Hey motor!", "Hey photo!", "Hey robot!",
    "Hey muchacho!", "Hey major!", "Hey Mario!", "Hey Michael!", "Hey Monica!",
    "Hey mobile!", "Hey Rosa!", "Hey Bojo!", "Hey Bo!", "Hey mother!",
    "Hey Roger!", "Hey Morgan!", "Hey module!", "Hey Max!", "Hey Logo!",
    "My mojo.", "More Joe.", "The mojo.", "No mojo.", "Okay Joe!",
    "Get your mojo back.", "Hello Mojo.", "Open Mojo.", "Say more, Joe.",
    "Hey you!", "Hi Joe.", "Come on Joe.", "Good morning!", "Let's go!",
)
# English prompts heard in the app, plus reply examples. Avoid deliberate
# repetitions of the target here. Playback muting must cover those in the app.
ASSISTANT = (
    "Ready and listening.", "Close all recent apps?", "Spoken replies muted.",
    "Voice replies enabled.", "Say yes or no.", "Say continue to resume.",
    "Say cancel to stop.", "Opening settings.", "Okay, sending it now.",
    "I'm Mojo.", "Mojo is ready.", "Do you want me to delete that message?",
)
# Original short dialogue for TV-like alternation. These are synthetic voices.
DIALOGUE = (
    "Hey Joe, where did you put my phone?", "Your brother took it to the beach.",
    "He's at the diner.", "I told you not to go.", "Welcome back to the show!",
    "That was a close call.", "It's the moment we've been waiting for.",
    "Let's go to our reporter.", "They haven't shown up yet.", "Hey, watch the road!",
    "Wait a minute, who's calling?", "He won the game in overtime.",
    "Have you seen my coat?", "Hey, move over!", "They go home tomorrow.",
)
COMMANDS = ("open settings", "stop", "turn on the light", "show the time", "call mom")


def prompts(bank, split, speaker):
    """Yield the class and phrase. Vary stress, intonation and trailing speech."""
    if split == "confusers":
        # Balance final punctuation, pauses and immediate commands across
        # minimal pairs so the head must distinguish the consonants.
        if bank == "us" and speaker >= 48:
            command = COMMANDS[speaker % len(COMMANDS)]
            yield "command", f"Hey Mojo {command}."
            yield "hard", ("Hey Moto!", "Hey Moto.", "Hey Moto!", f"Hey Moto {command}.")[speaker % 4]
            if speaker % 4 == 0:
                yield "near", ("Hey motor!", "Say more, Joe.", "Hey Momo!")[speaker // 4 % 3]
            return
        yield "hard", ("Hey Moto!", "Hey Moto.", "Hey Moto?")[speaker % 3]
        yield "hard", f"Hey Moto {COMMANDS[speaker % len(COMMANDS)]}."
        if bank == "gb":
            yield "hard", "Hey, Moto!"
            yield "hard", "Mojo open settings."
            yield "near", ("Hey Momo.", "Hey Jojo!", "Hey motor?", "Hey Logo!")[speaker % 4]
        return
    yield "wake", ("Hey Mojo!", "Hey Mojo.", "Hey Mojo?")[speaker % 3]
    if bank == "gb" or split != "train" or speaker % 3 == 0:
        yield "command", f"Hey Mojo {COMMANDS[speaker % len(COMMANDS)]}."
    if bank == "gb" and split == "train":
        yield "wake", "Hey, Mojo!"
        yield "wake", "Hey Moe Joe."
        yield "wake", "Hey Mojo"
    if bank == "gb" or split != "train":
        for phrase in HARD:
            yield "hard", phrase
        for j in range(4 if split == "train" else 2):
            yield "near", NEAR[(4 * speaker + j) % len(NEAR)]
        yield "assistant", ASSISTANT[speaker % len(ASSISTANT)]
        yield "dialogue", DIALOGUE[speaker % len(DIALOGUE)]
    else:
        yield "hard", HARD[speaker % len(HARD)]
        if speaker % 3 == 0:
            yield "near", NEAR[(speaker // 3) % len(NEAR)]
        if speaker % 5 == 0:
            yield "hard", "Hey Moto!"
        if speaker % 5 == 1:
            yield "hard", "Mojo!"


def voice_for(bank, seed):
    # Set the ONNX random stream before constructing a fresh session per block.
    ort.set_seed(seed)
    options = ort.SessionOptions()
    options.intra_op_num_threads = 1
    path = WORK / (VOICES[bank] + ".onnx")
    model = onnx.load(path)
    add_alignment_output(model)
    session = ort.InferenceSession(
        model.SerializeToString(), options, providers=["CPUExecutionProvider"]
    )
    config = PiperConfig.from_dict(json.loads(path.with_suffix(".onnx.json").read_text()))
    return PiperVoice(session, config)


def synthesize_block(bank, split, speakers, path):
    seed = 6130 + 1000 * (bank == "gb") + speakers.start + 2000 * (split == "confusers")
    rng = np.random.default_rng(seed)
    voice = voice_for(bank, seed)
    samples = []
    rows = []
    for speaker in speakers:
        for kind, text in prompts(bank, split, speaker):
            cfg = SynthesisConfig(speaker_id=speaker, length_scale=rng.uniform(0.81, 1.16))
            chunks = list(voice.synthesize(text, cfg, include_alignments=True))
            assert len(chunks) == 1 and chunks[0].sample_rate == 22050, text
            chunk = chunks[0]
            end = 0
            first_word = []
            if kind in ("wake", "command"):
                # The closing diphthong in both US /dʒoʊ/ and UK /dʒəʊ/.
                align = chunk.phoneme_alignments
                phones = [p.phoneme for p in align]
                last = phones.index("ʊ", phones.index("ʒ") + 1)

                def boundary(index):
                    return round(sum(a.num_samples for a in align[:index]) * 320 / 441)

                end = boundary(last + 1)
                if kind == "command" and split in ("tune", "test"):
                    # Offsets relative to the end of the keyword. Include
                    # stress markers to count any clipping conservatively.
                    assert phones[last + 1] == " "
                    start = last + 2
                    stop = next(i for i in range(start, len(phones))
                                if phones[i] in (" ", ".", "$"))
                    first_word = [boundary(start) - end, boundary(stop) - end]
            raw = resample_poly(chunk.audio_float_array, 320, 441)
            pcm = np.clip(np.rint(raw * 30000), -32768, 32767).astype("<i2")
            assert 0 <= end < len(pcm)
            samples.append(pcm)
            rows.append((speaker, kind, text, end, len(pcm), *first_word))
    temp = path.with_suffix(".partial.npz")
    np.savez(temp, waveform=np.concatenate(samples), metadata=json.dumps(rows))
    temp.replace(path)
    print(f"{path.name}  {len(rows)} utterances", flush=True)


def blocks(bank, split):
    if split == "confusers":
        ids = SPEAKERS[bank]["train"]
    else:
        ids = SPEAKERS[bank][split]
    for start in range(ids.start, ids.stop, 16):
        speakers = range(start, min(start + 16, ids.stop))
        yield speakers, WORK / f"{bank}-{split}-{start:03d}.npz"


def corpus(path):
    bank = path.name.split("-")[0]
    with np.load(path, allow_pickle=False) as data:
        pcm = data["waveform"]
        pos = 0
        for sid, kind, text, end, size, *word in json.loads(str(data["metadata"])):
            yield f"{bank}-{sid}", kind, text, end, pcm[pos:pos + size], word
            pos += size


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--bank", choices=VOICES, action="append")
    splits = ("train", "confusers", "tune", "test")
    parser.add_argument("--split", choices=splits, action="append")
    args = parser.parse_args()
    for bank in args.bank or VOICES:
        for split in args.split or splits:
            for speakers, path in blocks(bank, split):
                if not path.exists():
                    synthesize_block(bank, split, speakers, path)
