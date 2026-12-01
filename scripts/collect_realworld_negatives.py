#!/usr/bin/env python3
"""
Project Friday - Collect Strictly Disjoint Real-World Negative Wake-Word Samples
Downloads and slices 1.5s (24,000-sample @ 16kHz) negative WAV clips into
dataset/pendant_wakeword/negative/ with prefixes:
  - rw_chatter_*.wav : DEMAND people chatter/crowds (PRESTO, PSTATION, SPSQUARE, OMEETING, DLIVING)
  - rw_chaos_*.wav   : DEMAND chaos (TMETRO, DKITCHEN, DWASHING, TCAR) + MUSAN noise + ESC-50
  - rw_music_*.wav   : GTZAN multi-genre music (10 genres)
  - rw_speech_*.wav  : LibriSpeech train.clean.100 diverse human speakers

Zero-Leakage Guarantees:
  - Excludes ALL filenames present in output/realworld_eval_cache/
  - Excludes DEMAND environments held out for eval (PCAFETER, OHALLWAY, OOFFICE, TBUS, STRAFFIC)
  - Uses idx % 4 != 0 for ESC-50 (eval uses idx % 4 == 0)
  - Uses idx % 20 != 0 for GTZAN (eval uses idx % 20 == 0)
  - Uses train.clean.100 for LibriSpeech (eval uses test.clean & test.other)
"""

import io
import os
import sys
import wave
import random
from pathlib import Path
from concurrent.futures import ThreadPoolExecutor

os.environ["HF_HUB_DISABLE_SYMLINKS_WARNING"] = "1"

import av
import numpy as np
from huggingface_hub import HfApi, hf_hub_download
from datasets import load_dataset, Audio

SAMPLE_RATE = 16000
TARGET_SAMPLES = 24000  # 1.5s
NEG_DIR = Path("dataset/pendant_wakeword/negative")
EVAL_CACHE_DIR = Path("output/realworld_eval_cache")

random.seed(2026)
np.random.seed(2026)


def decode_audio_bytes(raw_bytes: bytes, target_sr: int = SAMPLE_RATE) -> np.ndarray:
    container = av.open(io.BytesIO(raw_bytes))
    resampler = av.audio.resampler.AudioResampler(format="fltp", layout="mono", rate=target_sr)
    chunks = []
    for frame in container.decode(audio=0):
        for rf in resampler.resample(frame):
            chunks.append(rf.to_ndarray()[0])
    if not chunks:
        return np.zeros(0, dtype=np.float32)
    arr = np.concatenate(chunks).astype(np.float32)
    return (arr - np.mean(arr)).astype(np.float32)


def load_wav_16k(path: Path) -> np.ndarray:
    with wave.open(str(path), "rb") as wf:
        ch = wf.getnchannels()
        sw = wf.getsampwidth()
        sr = wf.getframerate()
        raw = wf.readframes(wf.getnframes())
    if sw == 2:
        arr = np.frombuffer(raw, dtype=np.int16).astype(np.float32) / 32768.0
    elif sw == 1:
        arr = (np.frombuffer(raw, dtype=np.uint8).astype(np.float32) - 128.0) / 128.0
    else:
        arr = np.frombuffer(raw, dtype=np.int32).astype(np.float32) / 2147483648.0
    if ch > 1:
        arr = arr.reshape(-1, ch).mean(axis=1)
    if sr != SAMPLE_RATE:
        from math import gcd
        from scipy.signal import resample_poly
        g = gcd(SAMPLE_RATE, sr)
        arr = resample_poly(arr, SAMPLE_RATE // g, sr // g).astype(np.float32)
    return (arr - np.mean(arr)).astype(np.float32)


def save_wav_16k(path: Path, samples: np.ndarray):
    path.parent.mkdir(parents=True, exist_ok=True)
    pcm = (np.clip(samples, -1.0, 1.0) * 32767.0).astype(np.int16)
    with wave.open(str(path), "wb") as wf:
        wf.setnchannels(1)
        wf.setsampwidth(2)
        wf.setframerate(SAMPLE_RATE)
        wf.writeframes(pcm.tobytes())


def extract_windows(samples: np.ndarray, max_windows: int = 2) -> list[np.ndarray]:
    """Extracts up to max_windows distinct 1.5s windows with non-trivial AC energy."""
    if len(samples) < TARGET_SAMPLES:
        padded = np.pad(samples, (0, TARGET_SAMPLES - len(samples)))
        ac = padded - np.mean(padded)
        if np.max(np.abs(ac)) * 32768.0 >= 150.0:
            return [ac.astype(np.float32)]
        return []

    if len(samples) == TARGET_SAMPLES:
        ac = samples - np.mean(samples)
        return [ac.astype(np.float32)] if np.max(np.abs(ac)) * 32768.0 >= 150.0 else []

    # Candidate non-overlapping or spaced start offsets
    candidates = list(range(0, len(samples) - TARGET_SAMPLES + 1, TARGET_SAMPLES))
    if len(candidates) > max_windows:
        # Spread evenly across the track
        idxs = np.linspace(0, len(candidates) - 1, max_windows, dtype=int)
        candidates = [candidates[i] for i in idxs]

    out = []
    for st in candidates:
        w = samples[st : st + TARGET_SAMPLES]
        ac = w - np.mean(w)
        if np.max(np.abs(ac)) * 32768.0 >= 150.0:
            out.append(ac.astype(np.float32))
    return out


def get_eval_excluded_names() -> set[str]:
    excluded = set()
    if EVAL_CACHE_DIR.exists():
        for p in EVAL_CACHE_DIR.rglob("*.wav"):
            excluded.add(p.name)
    return excluded


def main():
    NEG_DIR.mkdir(parents=True, exist_ok=True)
    excluded_names = get_eval_excluded_names()
    print(f"Excluding {len(excluded_names)} filenames present in eval cache for zero leakage.", flush=True)

    api = HfApi()

    # 1. DEMAND Chatter & Chaos (disjoint files from feature_scorer_train only!)
    chatter_envs = [
        "data/feature_scorer_train/PRESTO/",
        "data/feature_scorer_train/PSTATION/",
        "data/feature_scorer_train/SPSQUARE/",
        "data/feature_scorer_train/OMEETING/",
        "data/feature_scorer_train/DLIVING/",
    ]
    chaos_envs = [
        "data/feature_scorer_train/TMETRO/",
        "data/feature_scorer_train/DKITCHEN/",
        "data/feature_scorer_train/DWASHING/",
        "data/feature_scorer_train/TCAR/",
        "data/feature_scorer_train/NFIELD/",
    ]

    all_demand = api.list_repo_files("SPARCO-project/benchmark_DEMAND_noise", repo_type="dataset")

    def download_and_slice_demand(prefixes, out_prefix, max_per_env=35):
        jobs = []
        for pref in prefixes:
            cands = [
                f for f in sorted(all_demand)
                if f.startswith(pref) and f.endswith(".wav") and Path(f).name not in excluded_names
            ]
            # Pick ch01 first; if fewer than max_per_env remain, also allow ch05/ch09 (different mic positions in same env)
            ch01 = [f for f in cands if "_ch01_" in f]
            chosen = ch01[:max_per_env]
            if len(chosen) < max_per_env:
                extra = [f for f in cands if "_ch05_" in f][: max_per_env - len(chosen)]
                chosen.extend(extra)
            jobs.extend(chosen)

        print(f"Downloading {len(jobs)} DEMAND files for {out_prefix}...", flush=True)

        def _fetch(repo_f):
            lp = hf_hub_download("SPARCO-project/benchmark_DEMAND_noise", repo_f, repo_type="dataset")
            return Path(repo_f).stem, load_wav_16k(Path(lp))

        saved = 0
        with ThreadPoolExecutor(max_workers=12) as ex:
            for stem, arr in ex.map(_fetch, jobs):
                for w_i, win in enumerate(extract_windows(arr, max_windows=2)):
                    out_p = NEG_DIR / f"{out_prefix}_{saved:04d}_{stem}_{w_i}.wav"
                    save_wav_16k(out_p, win)
                    saved += 1
        print(f"  Saved {saved} clips -> {out_prefix}_*.wav", flush=True)
        return saved

    existing_chatter = list(NEG_DIR.glob("rw_chatter_*.wav"))
    if len(existing_chatter) < 100:
        download_and_slice_demand(chatter_envs, "rw_chatter", max_per_env=35)
    else:
        print(f"Skipping rw_chatter (already {len(existing_chatter)} clips)", flush=True)

    # 2. DEMAND Chaos + MUSAN Noise + ESC-50 -> rw_chaos_*
    existing_chaos = list(NEG_DIR.glob("rw_chaos_*.wav"))
    if len(existing_chaos) < 200:
        chaos_idx = download_and_slice_demand(chaos_envs, "rw_chaos_d", max_per_env=25)

        print("Downloading disjoint FluidInference/musan noise files...", flush=True)
        all_musan = api.list_repo_files("FluidInference/musan", repo_type="dataset")
        musan_cands = [
            f for f in sorted(all_musan)
            if f.startswith("noise/") and f.endswith(".wav") and Path(f).name not in excluded_names
        ]
        random.Random(2026).shuffle(musan_cands)
        musan_chosen = musan_cands[:150]

        def _fetch_musan(repo_f):
            lp = hf_hub_download("FluidInference/musan", repo_f, repo_type="dataset")
            return Path(repo_f).stem, load_wav_16k(Path(lp))

        m_saved = 0
        with ThreadPoolExecutor(max_workers=12) as ex:
            for stem, arr in ex.map(_fetch_musan, musan_chosen):
                for w_i, win in enumerate(extract_windows(arr, max_windows=2)):
                    save_wav_16k(NEG_DIR / f"rw_chaos_m_{m_saved:04d}_{w_i}.wav", win)
                    m_saved += 1
        print(f"  Saved {m_saved} MUSAN clips -> rw_chaos_m_*.wav", flush=True)

        print("Streaming disjoint ashraq/esc50 clips (idx % 4 != 0)...", flush=True)
        ds_esc = load_dataset("ashraq/esc50", split="train", streaming=True).cast_column("audio", Audio(decode=False))
        e_saved = 0
        priority_cats = {"train", "clock_alarm", "church_bells", "siren", "car_horn", "laughing", "coughing", "clapping", "crying_baby", "footsteps", "glass_breaking", "keyboard_typing", "dog"}
        for idx, row in enumerate(ds_esc):
            if idx % 4 == 0:
                continue  # Strictly held out for eval!
            cat = str(row.get("category", "unknown")).replace(" ", "_")
            if (cat not in priority_cats) and (idx % 3 != 1):
                continue
            arr = decode_audio_bytes(row["audio"]["bytes"])
            wins = extract_windows(arr, max_windows=2 if cat in priority_cats else 1)
            for w_i, win in enumerate(wins):
                save_wav_16k(NEG_DIR / f"rw_chaos_e_{e_saved:04d}_{cat}_{w_i}.wav", win)
                e_saved += 1
            if e_saved >= 260:
                break
        print(f"  Saved {e_saved} ESC-50 clips -> rw_chaos_e_*.wav", flush=True)
    else:
        print(f"Skipping rw_chaos (already {len(existing_chaos)} clips)", flush=True)

    # 3. GTZAN Disjoint Music (idx % 20 != 0)
    existing_music = list(NEG_DIR.glob("rw_music_*.wav"))
    if len(existing_music) < 150:
        print("Streaming disjoint sanchit-gandhi/gtzan music tracks (idx % 20 != 0)...", flush=True)
        ds_gtz = load_dataset("sanchit-gandhi/gtzan", split="train", streaming=True).cast_column("audio", Audio(decode=False))
        mu_saved = 0
        tracks_seen = 0
        for idx, row in enumerate(ds_gtz):
            if idx % 20 == 0 or (idx % 7 != 1):
                continue
            arr = decode_audio_bytes(row["audio"]["bytes"])
            genre = str(row.get("genre", idx // 100))
            wins = extract_windows(arr, max_windows=3)
            for w_i, win in enumerate(wins):
                save_wav_16k(NEG_DIR / f"rw_music_{mu_saved:04d}_g{genre}_{w_i}.wav", win)
                mu_saved += 1
            tracks_seen += 1
            if tracks_seen % 20 == 0:
                print(f"  GTZAN progress: {tracks_seen} tracks -> {mu_saved} clips", flush=True)
            if mu_saved >= 390:
                break
        print(f"  Saved {mu_saved} GTZAN music clips -> rw_music_*.wav", flush=True)
    else:
        print(f"Skipping rw_music (already {len(existing_music)} clips)", flush=True)

    # 4. LibriSpeech train.clean.100 (disjoint from test.clean & test.other)
    existing_speech = list(NEG_DIR.glob("rw_speech_*.wav"))
    if len(existing_speech) < 150:
        print("Streaming 300 utterances from openslr/librispeech_asr (train.clean.100)...", flush=True)
        ds_ls = load_dataset("openslr/librispeech_asr", "clean", split="train.100", streaming=True).cast_column("audio", Audio(decode=False))
        sp_saved = 0
        utt_seen = 0
        for idx, row in enumerate(ds_ls):
            arr = decode_audio_bytes(row["audio"]["bytes"])
            spk = str(row.get("speaker_id", "spk"))
            wins = extract_windows(arr, max_windows=2)
            for w_i, win in enumerate(wins):
                save_wav_16k(NEG_DIR / f"rw_speech_{sp_saved:04d}_spk{spk}_{w_i}.wav", win)
                sp_saved += 1
            utt_seen += 1
            if sp_saved >= 400 or utt_seen >= 320:
                break
        print(f"  Saved {sp_saved} LibriSpeech speech clips -> rw_speech_*.wav", flush=True)
    else:
        print(f"Skipping rw_speech (already {len(existing_speech)} clips)", flush=True)

    print("\nReal-world negative collection complete!", flush=True)


if __name__ == "__main__":
    main()
