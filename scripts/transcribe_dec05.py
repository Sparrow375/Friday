"""
Batch-transcribe all Dec 05 captured WAV clips (`dataset/college_capture_dec05/`)
using PyTorch CUDA (`openai/whisper-base.en` FP16 on RTX 5060 Ti) into a single
timestamped Markdown transcript (`output/dec05_full_transcript.md`).
"""

from __future__ import annotations

import re
import time
import wave
from pathlib import Path

import numpy as np
import torch
from transformers import AutoModelForSpeechSeq2Seq, AutoProcessor

SRC_DIR = Path("dataset/college_capture_dec05")
OUT_MD = Path("output/dec05_full_transcript.md")
MODEL_ID = "openai/whisper-base.en"
BATCH_SIZE = 24
MIN_SPEECH_RMS = 0.004

HALLUCINATION_EXACT = {
    "thank you", "thank you.", "thanks for watching", "thanks for watching.",
    "you", "bye", "bye.", "silence", "music", "applause", ""
}


def load_audio_ac_norm(path: Path) -> tuple[np.ndarray, float, float]:
    with wave.open(str(path), "rb") as wf:
        raw = np.frombuffer(wf.readframes(wf.getnframes()), dtype=np.int16).astype(np.float32) / 32768.0
    sr = 16000
    dur = len(raw) / sr
    ac = raw - raw.mean()
    rms = float(np.sqrt(np.mean(ac**2)) + 1e-8)
    # Soft RMS boost matching FridayService preprocessing
    gain = min(14.0, 0.09 / rms) if rms > 0.001 else 1.0
    norm = np.clip(ac * gain, -1.0, 1.0)
    peak = float(np.max(np.abs(norm)))
    if peak > 0.85:
        norm = np.where(np.abs(norm) > 0.85, np.sign(norm) * (0.85 + 0.14 * np.tanh((np.abs(norm) - 0.85) / 0.15)), norm)
    return norm.astype(np.float32), rms, dur


def clean_whisper_text(text: str) -> str:
    t = re.sub(r"\[.*?\]|\(.*?\)|♪", "", text).strip()
    t = re.sub(r"\s+", " ", t)
    # Collapse 3+ identical short phrases (e.g., "Thank you. Thank you. Thank you.")
    t = re.sub(r"(?i)(\b\w+(?:\s+\w+){0,3}[.!?]?)(?:\s+\1){2,}", r"\1 (x repeat)", t)
    low = t.lower().strip(".!? ")
    if low in HALLUCINATION_EXACT or low.startswith("thanks for watching") or low.startswith("subtitles by"):
        return ""
    return t


def parse_timestamp(name: str) -> tuple[str, str]:
    # bg_20261205_110540[_partial].wav OR fp_trigger_20261205_111650_719_s0_94_r0_0479.wav
    m_fp = re.match(r"fp_trigger_20261205_(\d{2})(\d{2})(\d{2})_(\d{3})_s(\d+_\d+)_", name)
    if m_fp:
        ts = f"{m_fp.group(1)}:{m_fp.group(2)}:{m_fp.group(3)}.{m_fp.group(4)}"
        sc = m_fp.group(5).replace("_", ".")
        return ts, f"FP_TRIGGER (score={sc})"
    m_bg = re.match(r"bg_20261205_(\d{2})(\d{2})(\d{2})", name)
    if m_bg:
        ts = f"{m_bg.group(1)}:{m_bg.group(2)}:{m_bg.group(3)}"
        return ts, "AMBIENT_15S"
    return name, "CLIP"


def main() -> None:
    device = "cuda" if torch.cuda.is_available() else "cpu"
    dtype = torch.float16 if device == "cuda" else torch.float32
    print(f"Loading {MODEL_ID} on {device} ({dtype})...", flush=True)

    processor = AutoProcessor.from_pretrained(MODEL_ID)
    model = AutoModelForSpeechSeq2Seq.from_pretrained(MODEL_ID, dtype=dtype).to(device)
    model.eval()

    wavs = sorted(SRC_DIR.glob("*.wav"), key=lambda p: parse_timestamp(p.name)[0])
    print(f"Found {len(wavs)} Dec 05 clips. Transcribing in batches of {BATCH_SIZE}...", flush=True)

    items = []
    t0 = time.time()
    total_done = 0

    # Pre-filter silence and batch GPU forward passes
    pending_audio = []
    pending_meta = []

    def flush_batch() -> None:
        if not pending_audio:
            return
        inputs = processor.feature_extractor(
            pending_audio, sampling_rate=16000, return_tensors="pt"
        )
        feats = inputs.input_features.to(device=device, dtype=dtype)
        with torch.no_grad():
            gen_ids = model.generate(
                feats,
                max_new_tokens=96,
                num_beams=1,
                do_sample=False,
                no_repeat_ngram_size=3,
            )
        decoded = processor.tokenizer.batch_decode(gen_ids, skip_special_tokens=True)
        for meta, raw_txt in zip(pending_meta, decoded):
            ts, kind, rms, dur, name = meta
            txt = clean_whisper_text(raw_txt)
            items.append((ts, kind, rms, dur, name, txt))
        pending_audio.clear()
        pending_meta.clear()

    for idx, p in enumerate(wavs, 1):
        ts, kind = parse_timestamp(p.name)
        audio, rms, dur = load_audio_ac_norm(p)
        if rms < MIN_SPEECH_RMS and kind == "AMBIENT_15S":
            items.append((ts, kind, rms, dur, p.name, ""))
            continue
        pending_audio.append(audio)
        pending_meta.append((ts, kind, rms, dur, p.name))
        if len(pending_audio) >= BATCH_SIZE:
            flush_batch()
            total_done = idx
            if total_done % (BATCH_SIZE * 5) == 0 or total_done == len(wavs):
                print(f"  Progress: {total_done}/{len(wavs)} ({time.time() - t0:.1f}s)", flush=True)

    flush_batch()
    items.sort(key=lambda r: r[0])

    OUT_MD.parent.mkdir(parents=True, exist_ok=True)
    non_empty = sum(1 for r in items if r[5])
    fp_items = [r for r in items if r[1].startswith("FP_TRIGGER")]

    with open(OUT_MD, "w", encoding="utf-8") as out:
        out.write("# Dec 05 Full College Audio Transcript\n\n")
        out.write(f"- **Total Clips**: `{len(items)}` (`{len(fp_items)}` false-trigger slices + `{len(items) - len(fp_items)}` 15s ambient clips)\n")
        out.write(f"- **Clips With Recognized Speech**: `{non_empty}`\n")
        out.write(f"- **Model**: `{MODEL_ID}` (`{device}`, elapsed `{time.time() - t0:.1f}s`)\n\n")
        out.write("---\n\n")

        current_hour = ""
        for ts, kind, rms, dur, name, txt in items:
            hr = ts[:2]
            if hr != current_hour:
                current_hour = hr
                out.write(f"\n## {hr}:00 Hour\n\n")
            tag = f"**[{kind}]**" if kind.startswith("FP_TRIGGER") else f"[{kind}]"
            display = txt if txt else "*(noise / no clear English speech)*"
            out.write(f"- `{ts}` {tag} `(rms={rms:.4f}, {dur:.1f}s)`: {display}\n")

    print(f"Done in {time.time() - t0:.1f}s -> wrote {OUT_MD} ({non_empty}/{len(items)} clips with speech).", flush=True)


if __name__ == "__main__":
    main()
