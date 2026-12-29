# Hey Mojo offline detector

The Android app uses a new [binary classifier](../app/src/main/assets/wakeword/hey_mojo.onnx) trained from scratch on openWakeWord speech features. It recognizes the English phrase “Hey Mojo.” No API key, server, microphone recording, cloud TTS, or accelerator is needed for the checks below. The selected assistant can still require an account and network after activation.

## Measured performance

The [evaluation report](results.json) covers a 573,932-byte ONNX graph with SHA-256 `1f291af0d917347ae4e550fd597f2ebdd0181bfa1663fb68522bdaa90f3db112`. Tests used one Apple M5 CPU thread, Python 3.11.15, ONNX Runtime 1.32.0, FFmpeg 9.0.1 and the [pinned dependencies](requirements.txt). All positive utterances were synthesized. Physical Pixel accuracy, latency, battery cost and provider transcription remain unmeasured.

| Held-out condition | Hits | Misses |
| --- | ---: | ---: |
| Clean | 77 / 86 | 9 |
| Simulated room | 71 / 86 | 15 |
| Room with competing speech | 66 / 86 | 20 |
| **Total from 43 voices** | **214 / 258** | **44** |

- Four of the 44 misses fired 251–289 ms early, outside the scoring window. No positive clip triggered twice. On successful hits the median detection was 8.41 ms before the final vowel ended. The 90th percentile was 93.48 ms after it ended. Times use the end of each 80 ms PCM chunk and exclude hardware and UI delay.
- One false trigger in 4.127311 hours of continuous recorded speech gives **0.242 false triggers per measured hour**. It occurred at 3,293.68 s in LibriSpeech `test-other`. There were none in `test-clean` or the 29-minute NASA TV interview. This small sample was replayed digitally without a microphone or loudspeaker.
- There were seven false triggers across 1,161 separate negative clips. Four were “Hey Moto,” one was “Hey Joe,” one was “Hey Bojo” and one was the synthetic assistant saying “I’m Mojo” over competing speech. There were zero in 129 trials each of “Hey Jarvis,” “Hey Google” and “Mojo” alone. The classifier alone cannot prevent a playback loop. The Android playback block must stay enabled.
- The wake-only and immediate-command subsets each had 107 hits out of 129. For immediate commands, 61 successful triggers preceded the aligned first word, 37 fell within its first 80 ms and nine came later. No successful trigger missed the entire first word. The 90th-percentile trigger delay from word onset was 72.50 ms. The following handoff study measures how much of the earlier command audio can be preserved.

The model and threshold were chosen on 31 separate tuning voices before scoring the held-out set. At 0.992 it hit 163 of 186 positives and fired on five of 837 negative clips, with zero false triggers in 5.121178 hours of tuning speech. Reducing the threshold to 0.990 added three synthetic false triggers with no extra hits. Raising it to 0.999 lost 13 hits. The longest above-threshold span was 480 ms, so the 1,280 ms cooldown floor applied.

On clean tuning clips beginning immediately, the 16 silent priming frames improved detections from 0/62 to 59/62 and immediate-command detections from 0/31 to 30/31. False triggers increased from 0/279 to 2/279. At leads of 240 and 640 ms the respective unprimed hit counts were 6 and 55. Both primed runs reached 59. These repeated timing variants are excluded from the held-out totals.

## Command handoff follow-up

After observing first-word clipping, we ran a [separate timing study](handoff_results.json) on the same command clips. This is a post-hoc analysis. The original detector, hit times, misses and false-trigger counts in [results.json](results.json) remain unchanged. The held-out clips were already examined before this change.

[WakeStream](../app/src/main/java/app/phonedive/WakeStream.kt) requires a real, accepted wake event first. It then checks whether the same frame would still meet the threshold and activity gate with the last 160 ms replaced by silence. If that fails it tries 80 ms. Each candidate must leave at least 400 ms of uninterrupted real input after arming or a reset and must respect the previous event’s cooldown. A padded check cannot start a turn. Only real samples **after** the verified cut can precede the recorder’s next unread samples. If neither check passes, the handoff begins at the original trigger. A recognizer opening its own microphone cannot use the buffered samples.

| Direct commands | Detected / attempted | Full word at trigger | Full word at handoff | Trigger p90 | Handoff p90 |
| --- | ---: | ---: | ---: | ---: | ---: |
| Tuning | 80 / 93 | 35 / 80 | 77 / 80 | +70.22 ms | −38.81 ms |
| Held-out | 107 / 129 | 61 / 107 | 105 / 107 | +72.50 ms | −42.69 ms |

The p90 columns show 90th-percentile offsets from the aligned start of the first command word. Negative values mean the audio begins earlier. Across the 107 held-out hits the handoff preserved 160 ms of earlier audio 40 times, 80 ms 60 times and none seven times. In the UK “open settings” fixture the trigger was 108.06 ms into “open.” Handoff now begins 51.94 ms before it. The two remaining estimated clips were 5.00 and 24.19 ms, both with competing speech. In 93 of 107 hits the cut preceded the keyword’s aligned vowel end, so a final wake syllable may still be audible. These timings measure sample availability. They do not verify a provider’s transcription or remove the risk of a false activation.

To reproduce this follow-up, use the packaged classifier and the same tuning and test synthesis blocks from the training workflow below. From `android/wakeword/`, run `python -B handoff.py`. The [script](handoff.py) checks the original command counts and timing, then writes `handoff.json` and per-clip details to `../build/mojo-wake/`. The [regression tests](test_handoff.py) also exercise the two checked-in command fixtures without the full corpus.

## Quick local regression

Run from `android/wakeword/` on an ARM Mac with Python 3.11 and `uv`. Keep the environment and caches under the ignored Android build directory. Create the environment once. The fixture checks need only the checked-in assets after installing the Python dependencies.

```sh
uv venv --python 3.11 ../build/mojo-wake/env
. ../build/mojo-wake/env/bin/activate
uv pip install --only-binary ':all:' -r requirements.txt
export OPENBLAS_NUM_THREADS=1 OMP_NUM_THREADS=1 VECLIB_MAXIMUM_THREADS=1
python -B -m unittest -v test_wake test_handoff test_replay_android
python -B fixtures.py
```

The runner decodes five [synthetic fixtures](fixtures/) as signed little-endian mono PCM16 at 16 kHz into `../build/mojo-wake/fixtures/` for Android and host replay. Use `python -B fixtures.py --decode-only` to skip inference. For another local file of that format, use `python -B evaluate.py --pcm ../build/mojo-wake/fixtures/us-command.pcm`. Partial final frames are ignored.

To compare the five host results with the installed debug build, use [the Android replay checker](replay_android.py) in the same environment with `adb` on your path. Start with a disposable emulator, the app idle and Hey Mojo Controls enabled. Substitute that emulator’s serial below. The checker uses temporary app-private files, refuses physical devices and leaves installations and settings unchanged.

```sh
python -B replay_android.py --serial emulator-5554
```

## Repeat the training run

Use the same shell and working directory. Install FFmpeg for extracting one TV dialogue track. Only the first step below needs network access. Downloads total about 1.5 GiB and the environment, data and intermediate results need several more GiB. No source audio is uploaded. Only ONNX assets under the Android app's assets directory enter the APK.

```sh
python -B sources.py
python -B synthesize.py
python -B features.py
python -B train.py
python -B evaluate.py --calibrate
python -B cold_start.py --model ../build/mojo-wake/hey_mojo.onnx
python -B evaluate.py --test --model ../build/mojo-wake/hey_mojo.onnx
shasum -a 256 ../build/mojo-wake/hey_mojo.onnx
```

Repeating just training and calibration from the cached training and tuning features on the same Mac produced identical SHA-256 digests for both heads, the combined candidate and the packaged classifier. This check used a separate temporary output directory. It did not repeat synthesis or use the test split for calibration. Run `cmp ../build/mojo-wake/hey_mojo.onnx ../app/src/main/assets/wakeword/hey_mojo.onnx` to compare a local export with the deployed graph.

- [Source preparation](sources.py) verifies SHA-256 before decoding. It reads FLAC members in order without unpacking archive paths, then decodes a 29-minute broadcast excerpt with FFmpeg.
- [Synthesis](synthesize.py) seeds Piper and ONNX Runtime per speaker block, varies speed, punctuation and stress, and extracts phoneme durations. The target end is the last vowel of “Mojo,” including when the next words follow immediately. The original 22.05 kHz waveform is resampled to 16 kHz. No model checkpoint or third-party training script is executed.
- [Feature extraction](features.py) randomizes level, onset and room response. A training-only optimization shares valid convolutions across adjacent windows by changing the embedding graph's outer reshapes in memory. The [unit test](test_wake.py) compares this with direct ONNX inference. Tuning, testing and Android use the unmodified graph once per frame. The mel graph clips relative to its input peak. It must receive one overlapping window at a time.
- [Training](train.py) fits two small PyTorch heads in sequence. One projects normalized speech embeddings and frame-to-frame changes. The other pools overlapping triples to tolerate small timing shifts. Both group four adjacent frames around each positive target. The loss emphasizes the most decisive frame and favors an earlier hit for immediate commands. After four epochs each starts replaying the most confusing examples from the reserved training speech. Each export is checked against 128 PyTorch predictions. The [combiner](combine.py) averages the logits before a single sigmoid and checks the resulting graph. The candidate stays under `../build/mojo-wake/`.
- [Calibration](evaluate.py) writes `sweep.json`, `tune.json` and a self-contained `hey_mojo.onnx` with threshold and timing metadata. The [startup study](cold_start.py) replays tuning phrases that begin very soon after arming. Score the held-out test set only after freezing the model. The output is `test.json` plus per-clip details in the same directory. Matching tuning and testing hashes also produce a compact `results.json`. Run `python -B evaluate.py --test` to score the packaged model.
- Synthesis and feature extraction resume completed blocks. When the recipe, source or dependency versions change, start with a fresh work directory to avoid mixing cached runs. Random seeds and package versions are pinned. Floating-point differences can still change weights across platforms. A new classifier requires fresh evaluation and a coordinated update of the validated hash, threshold and cooldown in [WakeModels.kt](../app/src/main/java/app/phonedive/WakeModels.kt) and [WakeStream.kt](../app/src/main/java/app/phonedive/WakeStream.kt). Training never overwrites app assets.

## Android contract

At baseline `015b699`, `WakeWord.kt` loaded `hey_jarvis_v0.1.onnx`. That graph took `x.1` float32 [1, 16, 96] and returned one sigmoid-based score on output `53` [1, 1]. Android waited for 16 microphone frames, used a 0.35 threshold and required more than 2,200 ms since the last hit. The new system reuses the mel and embedding graphs and ONNX Runtime 1.32.0. It replaces the learned classifier, checks the complete streaming contract and supplies the following concrete tensors on every hop.

| Step | Input | Output and state |
| --- | --- | --- |
| Capture | 16,000 Hz mono signed PCM16 | 1,280 new samples every 80 ms. Append to 480 samples of history, initialized to zero. Preserve the integer scale when casting to float32. |
| `melspectrogram.onnx` | `input` float32 [1, 1760] | `output` [1, 1, 8, 32]. Divide each value by 10 and add 2. Slide eight rows into 76 rows initialized to ones. |
| `embedding_model.onnx` | `input_1` float32 [1, 76, 32, 1] | `conv2d_19` [1, 1, 1, 96]. Retain 16 successive embeddings. |
| `hey_mojo.onnx` | `features` float32 [1, 16, 96] | `probability` float32 [1, 1]. One sigmoid score in [0, 1], with higher values favoring the target. No softmax or second sigmoid. |

Each arming begins with the feature history of 16 local zero-input frames, preserving the first 1.28 seconds of speech for classification. The synthetic frames add no time to the microphone stream. RMS of at least 90 resets a 32-frame activity counter. Lower RMS decrements it before the decision. A score at or above threshold counts when the counter is positive and the cooldown has elapsed. The offline evaluation keeps scoring to catch duplicate events. In the app, [WakeWord.kt](../app/src/main/java/app/phonedive/WakeWord.kt) stops detecting after a hit. Only command samples after a verified boundary are eligible for handoff. Assistant playback must be suppressed even when it literally speaks the wake phrase.

## Data and split boundaries

| Split | US Piper IDs | UK Piper IDs | Human speech |
| --- | --- | --- | --- |
| Train | 0–191 | 0–74 | LibriSpeech `dev-clean`, 90 seconds per speaker for mixtures, remainder for difficult negatives |
| Tune | 192–207 | 75–89 | LibriSpeech `dev-other`, 90 seconds per speaker for mixtures and the full split for continuous replay |
| Test | 208–231 | 90–108 | LibriSpeech `test-clean` and `test-other`, up to 180 seconds per speaker, plus NASA TV |

Speaker IDs are scoped to a voice model. The US training corpus for Piper was LibriSpeech's distinct `train-clean-360` through LibriTTS. No user audio is present. Each held-out voice supplies “Hey Mojo” alone and with a command, as well as five named hard negatives, two other near phrases, original dialogue and assistant language. The latter includes app prompts such as “Ready and listening” and “Close all recent apps?” voiced with Piper. Results do not characterize every Android TTS engine or live provider.

Each tuning or test utterance is evaluated in three conditions. Clean changes the level and start time. Room adds speed variation, a synthetic impulse response, band limiting and colored noise at 14–33 dB signal-to-noise ratio. Speech adds a separate speaker from that split at 7–18 dB. These variants share their underlying utterance. The false-trigger denominator includes only unmodified continuous background streams. It excludes isolated hard-negative clips, injected noise, silence padding and repeated mixtures.

The fixtures use the first test speaker in each bank whose assigned command is “open settings” (US 210 and UK 90), with each speaker's clean wake-only and immediate-command examples. The negative file alternates those voices in the order “Hey Jarvis,” “Hey Joe,” “Hey Google,” “Hey Moto,” “Mojo.” Regenerate only from the complete test corpus with `python -B fixtures.py --generate`. These smoke checks are a subset of the larger evaluation.

## How scores are counted

An activation must be the first accepted event in the clip and fall between 250 ms before and 800 ms after Piper’s aligned final vowel. This tolerates a trigger on the final syllable and penalizes very early or late triggers as misses. Count any subsequent detections as duplicates. Report the signed offset relative to the vowel end. For continuous commands, also compare with the first word’s aligned start and end. A positive delay from the start indicates possible clipping if the app transfers only unread audio. A missing word means the trigger came after its aligned end. These are waveform timing estimates. They cannot establish what a provider transcribes.

The threshold minimizes a tuning cost of one per miss, two per synthetic false trigger, 30 per background false trigger and half a point per command triggered over one 80 ms frame into the first word. The continuous speech penalty reflects the cost of opening an unintended turn. Each synthetic utterance appears in three correlated trials. Ties favor lower 90th-percentile delay from the first command word, then the threshold closest to 0.5. The cooldown covers the longest above-threshold span in a successful tuning clip plus two frames, with a lower bound of one 16-frame classifier window. The simulator continues scoring to reveal duplicates that a successful handoff would normally suppress.

The separate startup study trims each clean tuning clip to 10 ms before the first 10 ms segment with RMS at least 90. It then adds 0, 240 or 640 ms of silence, comparing direct arming with 16 local zero-input frames before the microphone opens. No artificial priming time enters the latency calculation.

## Sources and terms

The new classifier and five synthetic fixtures are intended for local, noncommercial use and regression testing in this fork. Keep the combined detector within the pretrained models’ noncommercial terms below. The fixtures exist so a contributor can compare Android and host inference without sending or collecting personal speech, building the synthesis corpus, or distributing source recordings. This project has no general repository license. No additional permission to publish, relicense or commercially distribute the new files or app is granted here.

- [David Scripka’s openWakeWord](https://github.com/dscripka/openWakeWord#license) publishes its code under Apache-2.0. Both unmodified shared ONNX files match the [v0.5.1 release](https://github.com/dscripka/openWakeWord/releases/tag/v0.5.1) byte for byte. Upstream [describes Google's original speech embedding](https://github.com/dscripka/openWakeWord#model-architecture) as Apache-2.0 and gives [CC BY-NC-SA 4.0](https://creativecommons.org/licenses/by-nc-sa/4.0/) terms for its bundled pretrained models. Observe the latter limits on the combined wake pipeline. The custom head contains freshly trained weights, with no upstream keyword classifier loaded or fine-tuned.
- [Piper](https://github.com/OHF-Voice/piper1-gpl) is a local synthesis tool under GPL-3.0-or-later. The [Rhasspy voice repository](https://huggingface.co/rhasspy/piper-voices/tree/6992629d6fdfcf57cbf19cae34e747a532a390f6) is tagged MIT. Neither the engine nor the synthesis models are packaged in the app.
- [US LibriTTS high](https://huggingface.co/rhasspy/piper-voices/blob/6992629d6fdfcf57cbf19cae34e747a532a390f6/en/en_US/libritts/high/MODEL_CARD) was trained from scratch on [LibriTTS](https://www.openslr.org/60/) by Heiga Zen et al. (2019). [UK VCTK medium](https://huggingface.co/rhasspy/piper-voices/blob/6992629d6fdfcf57cbf19cae34e747a532a390f6/en/en_GB/vctk/medium/MODEL_CARD) uses [VCTK 0.92](https://datashare.ed.ac.uk/handle/10283/3443) by Yamagishi, Veaux and MacDonald, with a [Hi-Fi TTS](https://www.openslr.org/109/) base by Bakhturina et al. (2021). These datasets carry [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/). The fixture FLACs contain locally synthesized new speech with resampling, gain and padding.
- [LibriSpeech](https://www.openslr.org/12/) by Panayotov, Chen, Povey and Khudanpur (ICASSP 2015), CC BY 4.0. Excerpts serve as speech backgrounds and negative examples. The original recordings stay outside the repository.
- NASA's [July 31, 2020 televised astronaut Q&A](https://www.nasa.gov/news-release/nasa-astronauts-in-space-to-discuss-upcoming-spacex-crew-dragon-return/), [public-domain source on Wikimedia Commons](https://commons.wikimedia.org/wiki/File:Live_Q%26A_with_NASA_Astronauts_in_Space.webm), 00:30–29:30, mono at 16 kHz. [NASA media guidelines](https://www.nasa.gov/nasa-brand-center/images-and-media/) apply. This is evaluation-only dialogue, with no logos, recordings or endorsement in the app.

## Repeatable Pixel check

Use a test phone with a matching signer and a provider authorized for voice commands. Preserve the existing installation and settings. Record device, OS, mic mode, provider, speaker distance and playback volume. Keep private data off screen. No recordings need to leave the device for keyword testing.

1. In a quiet room, turn on wake mode explicitly. Confirm the foreground mic indication. At one metre, wait two seconds after each rearm. Make 10 attempts with “Hey Mojo,” pause for the listening cue, then say “open settings.” Make 10 more without a pause. Compare the transcript with the intended command where available. Record hits, misses, duplicate activations, late cues, a missing or shortened “open” and any extra wake syllables separately. A successful action alone cannot confirm the first word reached the recognizer.
2. Without changing placement, say “Hey Jarvis,” “Hey Joe,” “Hey Google,” “Hey Moto” and “Mojo” alone five times each. Let the assistant speak a reply that includes its own name and wake phrase. Check that it cannot open another turn. Press Stop while armed, while listening and while working over another app. Confirm the mic indication clears and the next wake attempt has no effect.
3. Time at least 30 minutes of quiet-room background with no deliberate commands. Repeat the voice trials with a fixed TV dialogue program at normal listening volume. Then measure at least 30 minutes of TV alone. Count only armed time, pausing during active turns. Divide false activations by actual armed hours for each condition. Record any actual wake phrases in the program separately.
4. To check offline arming, disable connectivity on the test phone, rearm after setup, then speak the wake phrase. Look for the listening transition before any network-dependent command step. Restore the prior connectivity and app settings.
