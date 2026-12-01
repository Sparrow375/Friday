#!/usr/bin/env python3
"""
Project Friday - Real-World Wake-Word False-Positive Stress Test
Tests the deployed PhoneticWakeWordNetV2 (output/pendant_wakeword_model.pth)
across real unseen audio datasets:
  1. People chatter & crowds (DEMAND cafeteria/restaurant/station/square/meeting/hallway/office + multi-speaker babble)
  2. Chaotic environments & transients (DEMAND traffic/kitchen/metro/bus/washing + ESC-50 + MUSAN noise)
  3. Music across genres & vocals (GTZAN)
  4. Continuous human talking (LibriSpeech test.other + test.clean + Speech-on-Music/Chaos)

Evaluates BOTH:
  - Raw 80ms sliding-window CNN + exact firmware confirmation rules (no VAD block)
  - Full pendant firmware simulator (16ms DC-removed AC RMS VAD + 80ms CNN + multi-frame confirm + 4s cooldown)
"""

import io
import os
import sys
import json
import time
import wave
import random
from pathlib import Path
from collections import defaultdict

os.environ["HF_HUB_DISABLE_SYMLINKS_WARNING"] = "1"

import av
import numpy as np
import torch
from concurrent.futures import ThreadPoolExecutor
from huggingface_hub import HfApi, hf_hub_download
from datasets import load_dataset, Audio

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
from scripts.train_pendant_wakeword import (
    PhoneticWakeWordNetV2,
    extract_log_mel_spectrogram,
    mix_at_snr,
    SAMPLE_RATE,
    TOTAL_SAMPLES,
)

MODEL_PATH = Path("output/pendant_wakeword_model.pth")
CACHE_DIR = Path("output/realworld_eval_cache")
CACHE_DIR.mkdir(parents=True, exist_ok=True)
REPORT_PATH = Path("output/realworld_fp_report.json")

random.seed(1234)
np.random.seed(1234)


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


def load_or_fetch_suite():
    """
    Fetches and caches a local 16kHz WAV suite under output/realworld_eval_cache/
    organized by category. Returns dict[group_name] -> list[(clip_name, float32_array)].
    """
    suite = defaultdict(list)
    api = HfApi()

    # 1. DEMAND Real-World Acoustic Environments (ch01 only to avoid multi-mic duplication)
    demand_envs = {
        "chatter_demand_cafeteria": ("data/benchmark_test/PCAFETER/", 40),
        "chatter_demand_restaurant": ("data/feature_scorer_train/PRESTO/", 40),
        "chatter_demand_station": ("data/feature_scorer_train/PSTATION/", 40),
        "chatter_demand_square": ("data/feature_scorer_train/SPSQUARE/", 40),
        "chatter_demand_meeting": ("data/feature_scorer_train/OMEETING/", 40),
        "chatter_demand_hallway": ("data/benchmark_test/OHALLWAY/", 40),
        "chatter_demand_office": ("data/scorer_val/OOFFICE/", 40),
        "chaos_demand_traffic": ("data/benchmark_test/STRAFFIC/", 40),
        "chaos_demand_metro": ("data/feature_scorer_train/TMETRO/", 30),
        "chaos_demand_bus": ("data/scorer_val/TBUS/", 30),
        "chaos_demand_kitchen": ("data/feature_scorer_train/DKITCHEN/", 30),
        "chaos_demand_washing": ("data/feature_scorer_train/DWASHING/", 30),
    }

    demand_cache_marker = CACHE_DIR / "_demand_ready.flag"
    if not demand_cache_marker.exists():
        print("[Fetch] Listing SPARCO-project/benchmark_DEMAND_noise...", flush=True)
        all_demand = api.list_repo_files("SPARCO-project/benchmark_DEMAND_noise", repo_type="dataset")
        jobs = []
        for grp, (prefix, limit) in demand_envs.items():
            files = sorted([f for f in all_demand if f.startswith(prefix) and f.endswith(".wav")])[:limit]
            out_dir = CACHE_DIR / grp
            out_dir.mkdir(parents=True, exist_ok=True)
            for f in files:
                out_p = out_dir / Path(f).name
                if not out_p.exists():
                    jobs.append((f, out_p))

        print(f"  Downloading {len(jobs)} remaining DEMAND wav files in parallel...", flush=True)
        def _dl_demand(item):
            repo_f, out_p = item
            local_p = hf_hub_download("SPARCO-project/benchmark_DEMAND_noise", repo_f, repo_type="dataset")
            arr = load_wav_16k(Path(local_p))
            save_wav_16k(out_p, arr)

        with ThreadPoolExecutor(max_workers=12) as ex:
            list(ex.map(_dl_demand, jobs))
        demand_cache_marker.write_text("ok")
        print("  DEMAND download complete.", flush=True)

    for grp in demand_envs:
        for p in sorted((CACHE_DIR / grp).glob("*.wav")):
            suite[grp].append((p.name, load_wav_16k(p)))

    # 2. MUSAN Noise (free-sound + sound-bible)
    musan_dir = CACHE_DIR / "chaos_musan_noise"
    musan_marker = CACHE_DIR / "_musan_ready.flag"
    if not musan_marker.exists():
        print("[Fetch] Downloading FluidInference/musan noise sample...", flush=True)
        all_musan = api.list_repo_files("FluidInference/musan", repo_type="dataset")
        noise_files = sorted([f for f in all_musan if f.startswith("noise/") and f.endswith(".wav")])
        random.Random(42).shuffle(noise_files)
        chosen = noise_files[:100]
        musan_dir.mkdir(parents=True, exist_ok=True)
        jobs = [(f, musan_dir / Path(f).name) for f in chosen if not (musan_dir / Path(f).name).exists()]
        def _dl_musan(item):
            repo_f, out_p = item
            lp = hf_hub_download("FluidInference/musan", repo_f, repo_type="dataset")
            arr = load_wav_16k(Path(lp))
            if len(arr) > 20 * SAMPLE_RATE:
                arr = arr[: 20 * SAMPLE_RATE]
            save_wav_16k(out_p, arr)
        with ThreadPoolExecutor(max_workers=12) as ex:
            list(ex.map(_dl_musan, jobs))
        musan_marker.write_text("ok")
        print(f"  Cached {len(chosen)} clips -> chaos_musan_noise", flush=True)

    for p in sorted(musan_dir.glob("*.wav")):
        suite["chaos_musan_noise"].append((p.name, load_wav_16k(p)))

    # 3. ESC-50 Real Environmental Sounds (via streaming)
    esc_dir = CACHE_DIR / "chaos_esc50"
    esc_marker = CACHE_DIR / "_esc50_ready.flag"
    if not esc_marker.exists():
        print("[Fetch] Streaming 250 diverse clips from ashraq/esc50...", flush=True)
        esc_dir.mkdir(parents=True, exist_ok=True)
        ds = load_dataset("ashraq/esc50", split="train", streaming=True).cast_column("audio", Audio(decode=False))
        saved = 0
        for idx, row in enumerate(ds):
            if idx % 4 != 0:
                continue
            arr = decode_audio_bytes(row["audio"]["bytes"])
            if len(arr) < TOTAL_SAMPLES:
                continue
            cat = str(row.get("category", "unknown")).replace(" ", "_")
            save_wav_16k(esc_dir / f"esc50_{saved:04d}_{cat}.wav", arr)
            saved += 1
            if saved >= 250:
                break
        esc_marker.write_text("ok")
        print(f"  Cached {saved} clips -> chaos_esc50", flush=True)

    for p in sorted(esc_dir.glob("*.wav")):
        suite["chaos_esc50"].append((p.name, load_wav_16k(p)))

    # 4. GTZAN Real Music (diverse genres via streaming stride)
    gtzan_dir = CACHE_DIR / "music_gtzan"
    gtzan_marker = CACHE_DIR / "_gtzan_ready.flag"
    if not gtzan_marker.exists():
        print("[Fetch] Streaming 45 tracks across genres from sanchit-gandhi/gtzan...", flush=True)
        gtzan_dir.mkdir(parents=True, exist_ok=True)
        ds = load_dataset("sanchit-gandhi/gtzan", split="train", streaming=True).cast_column("audio", Audio(decode=False))
        # GTZAN has 1000 tracks (100 per genre across 10 genres). Sample every 20th track to hit all genres!
        saved = 0
        for idx, row in enumerate(ds):
            if idx % 20 != 0:
                continue
            arr = decode_audio_bytes(row["audio"]["bytes"])
            if len(arr) < TOTAL_SAMPLES:
                continue
            genre = str(row.get("genre", idx // 100))
            save_wav_16k(gtzan_dir / f"gtzan_{saved:04d}_g{genre}.wav", arr)
            saved += 1
            if saved >= 45:
                break
        gtzan_marker.write_text("ok")
        print(f"  Cached {saved} tracks -> music_gtzan", flush=True)

    for p in sorted(gtzan_dir.glob("*.wav")):
        suite["music_gtzan"].append((p.name, load_wav_16k(p)))

    # 5. LibriSpeech test.other (noisy/challenging human talking) & test.clean (clear talking)
    for ls_cfg, grp_name, target_n in [
        ("other", "talking_librispeech_other", 120),
        ("clean", "talking_librispeech_clean", 100),
    ]:
        ls_dir = CACHE_DIR / grp_name
        ls_marker = CACHE_DIR / f"_{grp_name}_ready.flag"
        if not ls_marker.exists():
            print(f"[Fetch] Streaming {target_n} utterances from openslr/librispeech_asr ({ls_cfg})...", flush=True)
            ls_dir.mkdir(parents=True, exist_ok=True)
            ds = load_dataset("openslr/librispeech_asr", ls_cfg, split="test", streaming=True).cast_column("audio", Audio(decode=False))
            saved = 0
            for idx, row in enumerate(ds):
                arr = decode_audio_bytes(row["audio"]["bytes"])
                if len(arr) < TOTAL_SAMPLES:
                    continue
                spk = str(row.get("speaker_id", "spk"))
                save_wav_16k(ls_dir / f"ls_{ls_cfg}_{saved:04d}_spk{spk}.wav", arr)
                saved += 1
                if saved >= target_n:
                    break
            ls_marker.write_text("ok")
            print(f"  Cached {saved} utterances -> {grp_name}", flush=True)

        for p in sorted(ls_dir.glob("*.wav")):
            suite[grp_name].append((p.name, load_wav_16k(p)))

    # 6. Realistic Composite Stress Streams:
    #    - Multi-speaker crowd babble (3-4 speakers overlapping + cafeteria background)
    #    - Chaotic Speech + Loud Music (-3 to +6 dB SNR)
    sp_pool = [a for _, a in suite["talking_librispeech_other"]] + [a for _, a in suite["talking_librispeech_clean"]]
    cafe_pool = [a for _, a in suite["chatter_demand_cafeteria"]] + [a for _, a in suite["chatter_demand_restaurant"]]
    music_pool = [a for _, a in suite["music_gtzan"]]

    rng = random.Random(99)
    if sp_pool and cafe_pool:
        babble_clips = []
        for i in range(60):
            dur = 4 * SAMPLE_RATE
            mix = np.zeros(dur, dtype=np.float32)
            for _ in range(rng.randint(3, 4)):
                s = rng.choice(sp_pool)
                if len(s) >= dur:
                    st = rng.randint(0, len(s) - dur)
                    seg = s[st : st + dur]
                else:
                    pad_l = rng.randint(0, dur - len(s))
                    seg = np.pad(s, (pad_l, dur - len(s) - pad_l))
                mix += seg * rng.uniform(0.4, 0.9)
            bg = rng.choice(cafe_pool)
            mix = mix_at_snr(mix, bg, rng.uniform(-2.0, 8.0))
            babble_clips.append((f"synth_babble_{i:03d}.wav", mix))
        suite["chatter_multispeaker_babble"] = babble_clips

    if sp_pool and music_pool:
        sp_mus_clips = []
        for i in range(60):
            s = rng.choice(sp_pool)
            m = rng.choice(music_pool)
            mixed = mix_at_snr(s, m, rng.uniform(-3.0, 8.0))
            sp_mus_clips.append((f"synth_speech_on_music_{i:03d}.wav", mixed))
        suite["chaos_speech_on_music"] = sp_mus_clips

    return suite


def evaluate_raw_sliding_windows(model, device, clips, gain_scale=1.0):
    """
    Evaluates every 80ms (1280-sample) window across each clip WITHOUT VAD blocking,
    checking the exact firmware multi-frame confirmation rule:
      - Path 1: 2 consecutive frames >= 0.90 AND avg >= 0.92
      - Path 2: 3 consecutive frames >= 0.82 AND latest >= 0.85
    Also records single-frame spikes >= 0.75, >= 0.85, >= 0.90 and top offending clips.
    """
    total_sec = 0.0
    total_windows = 0
    gated_active_windows = 0
    single_75 = 0
    single_85 = 0
    single_90 = 0
    fw_rule_triggers = 0  # non-overlapping (with 4s = 50-step cooldown)
    max_score = 0.0
    offenders = []

    for name, audio in clips:
        sig = np.clip(audio * gain_scale, -1.0, 1.0).astype(np.float32)
        if len(sig) < TOTAL_SAMPLES:
            sig = np.pad(sig, (0, TOTAL_SAMPLES - len(sig)))
        total_sec += len(sig) / SAMPLE_RATE

        specs = []
        win_indices = []
        for idx, st in enumerate(range(0, len(sig) - TOTAL_SAMPLES + 1, 1280)):
            total_windows += 1
            win = sig[st : st + TOTAL_SAMPLES]
            feat = extract_log_mel_spectrogram(win, check_gates=True)
            if feat is not None:
                specs.append(feat)
                win_indices.append(idx)

        if not specs:
            continue

        gated_active_windows += len(specs)
        batch = torch.tensor(np.array(specs, dtype=np.float32)).unsqueeze(1).to(device)
        with torch.no_grad():
            scores_active = torch.sigmoid(model(batch).squeeze(1)).cpu().numpy()

        # Reconstruct full 80ms timeline (0.0 where amplitude/variance gate rejected)
        n_steps = (len(sig) - TOTAL_SAMPLES) // 1280 + 1
        timeline = np.zeros(n_steps, dtype=np.float32)
        for w_i, sc in zip(win_indices, scores_active):
            timeline[w_i] = sc

        clip_max = float(np.max(timeline))
        if clip_max > max_score:
            max_score = clip_max

        s75 = int(np.sum(timeline >= 0.75))
        s85 = int(np.sum(timeline >= 0.85))
        s90 = int(np.sum(timeline >= 0.90))
        single_75 += s75
        single_85 += s85
        single_90 += s90

        # Exact firmware multi-frame confirmation + 4s cooldown (50 steps @ 80ms)
        clip_fw_trigs = 0
        cooldown_until = -1
        prev = 0.0
        prev_prev = 0.0
        trig_times = []
        for step_i, conf in enumerate(timeline):
            if step_i < cooldown_until:
                prev = 0.0
                prev_prev = 0.0
                continue
            trig = False
            if conf >= 0.90 and prev >= 0.90 and 0.5 * (conf + prev) >= 0.92:
                trig = True
            elif conf >= 0.85 and prev >= 0.82 and prev_prev >= 0.82:
                trig = True

            prev_prev = prev
            prev = float(conf)

            if trig:
                clip_fw_trigs += 1
                fw_rule_triggers += 1
                trig_times.append(round(step_i * 0.08, 2))
                cooldown_until = step_i + 50
                prev = 0.0
                prev_prev = 0.0

        if clip_fw_trigs > 0 or clip_max >= 0.80:
            offenders.append({
                "clip": name,
                "fw_triggers": clip_fw_trigs,
                "trig_sec": trig_times,
                "max_score": round(clip_max, 4),
                "single_85": s85,
                "single_75": s75,
            })

    offenders.sort(key=lambda x: (-x["fw_triggers"], -x["max_score"]))
    return {
        "clips": len(clips),
        "duration_sec": round(total_sec, 1),
        "total_windows": total_windows,
        "gated_active_windows": gated_active_windows,
        "fw_triggers": fw_rule_triggers,
        "single_90": single_90,
        "single_85": single_85,
        "single_75": single_75,
        "max_score": round(max_score, 4),
        "top_offenders": offenders[:10],
    }


def simulate_firmware_stream(model, device, clips, target_rms_adc=None):
    """
    Exact simulation of xiao_friday_pendant.ino loop:
      - Concatenates clips in a group into one continuous stream (with 0.5s ambient gap)
      - Optionally scales stream so median active RMS matches realistic pendant mic level
      - Runs 16ms (256-sample) frame AC RMS VAD + 80ms (every 5 frames) CNN + multi-frame confirm + 4s cooldown.
    """
    gap = np.zeros(8000, dtype=np.float32)
    pieces = []
    for _, a in clips:
        pieces.append(a)
        pieces.append(gap)
    stream = np.concatenate(pieces)
    if target_rms_adc is not None:
        cur_rms_adc = float(np.sqrt(np.mean(stream**2)) * 32768.0)
        if cur_rms_adc > 1.0:
            stream = np.clip(stream * (target_rms_adc / cur_rms_adc), -1.0, 1.0).astype(np.float32)

    stream_int16 = stream * 32768.0
    background_rms = 60.0
    speech_active_frames = 0
    prev_conf = 0.0
    prev_prev_conf = 0.0
    cooldown_frames = 0

    vad_active_evals = 0
    fw_triggers = 0
    max_score = 0.0
    trigger_timestamps = []

    pending_specs = []
    pending_meta = []

    # Step 1: Collect VAD-gated windows identically to firmware
    # Note: In firmware, if a trigger fires, cooldown skips next 250 frames (4s).
    # We run CNN lazily per 5-frame step sequentially only when VAD is active.
    num_frames = (len(stream_int16) - 24000) // 256
    # First 94 frames (~1.5s) calibrate background_rms
    for f_idx in range(min(94, num_frames)):
        frame = stream_int16[f_idx * 256 : (f_idx + 1) * 256]
        frame_ac = frame - np.mean(frame)
        rms = float(np.sqrt(np.mean(frame_ac**2)))
        if f_idx >= 32:
            background_rms = min(300.0, background_rms * 0.92 + rms * 0.08)

    step_counter = 0
    for f_idx in range(94, num_frames):
        if cooldown_frames > 0:
            cooldown_frames -= 1
            prev_conf = 0.0
            prev_prev_conf = 0.0
            continue

        frame = stream_int16[f_idx * 256 : (f_idx + 1) * 256]
        frame_ac = frame - np.mean(frame)
        rms = float(np.sqrt(np.mean(frame_ac**2)))

        speech_thresh = max(background_rms * 1.35 + 15.0, 110.0)
        if rms >= speech_thresh:
            speech_active_frames = 20
        elif speech_active_frames > 0:
            speech_active_frames -= 1
        else:
            background_rms = min(300.0, max(25.0, background_rms * 0.985 + rms * 0.015))
            prev_conf = 0.0
            prev_prev_conf = 0.0

        step_counter += 1
        if speech_active_frames > 0 and step_counter >= 5:
            step_counter = 0
            end_sample = (f_idx + 1) * 256
            win_float = stream[end_sample - TOTAL_SAMPLES : end_sample]
            feat = extract_log_mel_spectrogram(win_float, check_gates=True)
            vad_active_evals += 1
            if feat is None:
                conf = 0.0
            else:
                with torch.no_grad():
                    t = torch.tensor(feat, device=device).unsqueeze(0).unsqueeze(0)
                    conf = float(torch.sigmoid(model(t).squeeze(1)).item())

            if conf > max_score:
                max_score = conf

            trig = False
            if conf >= 0.90 and prev_conf >= 0.90 and 0.5 * (conf + prev_conf) >= 0.92:
                trig = True
            elif conf >= 0.85 and prev_conf >= 0.82 and prev_prev_conf >= 0.82:
                trig = True

            prev_prev_conf = prev_conf
            prev_conf = conf

            if trig:
                fw_triggers += 1
                trigger_timestamps.append(round(end_sample / SAMPLE_RATE, 2))
                speech_active_frames = 0
                prev_conf = 0.0
                prev_prev_conf = 0.0
                cooldown_frames = 250  # 4000ms / 16ms

    return {
        "stream_sec": round(len(stream) / SAMPLE_RATE, 1),
        "vad_active_evals": vad_active_evals,
        "fw_triggers": fw_triggers,
        "max_score": round(max_score, 4),
        "trigger_timestamps_sec": trigger_timestamps[:15],
    }


def main():
    print("===================================================================", flush=True)
    print("  Project Friday - Real-World Wake-Word False-Positive Stress Test ", flush=True)
    print("===================================================================", flush=True)

    if not MODEL_PATH.exists():
        print(f"ERROR: {MODEL_PATH} not found.")
        sys.exit(1)

    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    print(f"Compute device: {device}", flush=True)

    model = PhoneticWakeWordNetV2().to(device)
    model.load_state_dict(torch.load(MODEL_PATH, map_location=device, weights_only=True))
    model.eval()

    t0 = time.time()
    suite = load_or_fetch_suite()
    print(f"\nLoaded {len(suite)} real-world audio categories in {time.time() - t0:.1f}s.\n", flush=True)

    results = {}
    total_dur = 0.0
    total_raw_fw_trigs = 0
    total_sim_fw_trigs = 0

    print("=== PART 1: Un-Gated 80ms Sliding-Window + Multi-Frame Confirmation Rule ===", flush=True)
    print(f"{'Category':<30} | {'Dur(s)':>7} | {'Win':>6} | {'FW_Trig':>7} | {'S>=.85':>6} | {'S>=.75':>6} | {'MaxSc':>6}", flush=True)
    print("-" * 85, flush=True)

    for grp in sorted(suite.keys()):
        clips = suite[grp]
        raw_res = evaluate_raw_sliding_windows(model, device, clips, gain_scale=1.0)
        total_dur += raw_res["duration_sec"]
        total_raw_fw_trigs += raw_res["fw_triggers"]
        print(
            f"{grp:<30} | {raw_res['duration_sec']:7.1f} | {raw_res['total_windows']:6d} | "
            f"{raw_res['fw_triggers']:7d} | {raw_res['single_85']:6d} | {raw_res['single_75']:6d} | "
            f"{raw_res['max_score']:6.4f}",
            flush=True,
        )
        results[grp] = {"raw_sliding": raw_res}

    print("-" * 85, flush=True)
    print(f"TOTAL UN-GATED: {total_dur/60.0:.1f} min audio | FW_Triggers={total_raw_fw_trigs}\n", flush=True)

    print("=== PART 2: Full Firmware Simulator (16ms AC VAD + 80ms CNN + 4s Cooldown) ===", flush=True)
    print(f"{'Category':<30} | {'Stream(s)':>9} | {'VAD_Eval':>8} | {'Sim_Trig':>8} | {'MaxSc':>6}", flush=True)
    print("-" * 75, flush=True)
    for grp in sorted(suite.keys()):
        clips = suite[grp]
        # Test at realistic wearable chest-mic RMS (~350 ADC, loud environment)
        sim_res = simulate_firmware_stream(model, device, clips, target_rms_adc=350.0)
        total_sim_fw_trigs += sim_res["fw_triggers"]
        results[grp]["fw_sim_350adc"] = sim_res
        print(
            f"{grp:<30} | {sim_res['stream_sec']:9.1f} | {sim_res['vad_active_evals']:8d} | "
            f"{sim_res['fw_triggers']:8d} | {sim_res['max_score']:6.4f}",
            flush=True,
        )
    print("-" * 75, flush=True)
    print(f"TOTAL FIRMWARE SIM (350 ADC): Sim_Triggers={total_sim_fw_trigs}\n", flush=True)

    print("=== TOP OFFENDING CLIPS (FW Triggers or Score >= 0.80) ===", flush=True)
    for grp in sorted(results.keys()):
        offs = results[grp]["raw_sliding"]["top_offenders"]
        if offs:
            print(f"\n[{grp}]", flush=True)
            for o in offs[:5]:
                print(f"  - {o['clip']}: FW_Trig={o['fw_triggers']} (t={o['trig_sec']}), Max={o['max_score']}, S>=0.85={o['single_85']}, S>=0.75={o['single_75']}", flush=True)

    REPORT_PATH.write_text(json.dumps(results, indent=2))
    print(f"\nSaved detailed report to: {REPORT_PATH}", flush=True)


if __name__ == "__main__":
    main()
