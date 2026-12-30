"""Build the optional ambience files from verified CC0 recordings.

Supply the six numbered MP3s listed in docs/ambience-credits.md.
Python 3.10+, FFmpeg with libmp3lame. No credentials or network access.
"""

import argparse
import array
import hashlib
import json
import math
import subprocess
import sys
from pathlib import Path

RATE = 44100
FADE = 4
TARGET = 10 ** (-22 / 20)
# Freesound ID, HQ preview SHA-256, start and length in seconds, filter cutoffs in Hz.
SOURCES = {
    "rain": (
        "640655", "f5e4d1958e192762dc35e535e79afd30755986e18e7edabade998d84d446e6b9",
        9, 45, 80, 7800,
    ),
    "window_rain": (
        "243781", "e75938ab97541cf681fd3bf27acf5de4215c6b22eea88b1d03050eb1e8d28e71",
        10, 45, 85, 4200,
    ),
    "sea": (
        "578524", "fd505dbd43cb1c3508f884279bf5d3e060bb14f2bc3d9b4cce334eb7a75b5d7f",
        15, 45, 80, 7200,
    ),
    "wind": (
        "751473", "94d8015169027ae21efdb88c7ed54b410cd516f9d59a9b6ac9cba0d073ae6def",
        108, 33, 110, 4800,
    ),
    "forest": (
        "488328", "c330a07c96a03bcb72a40bdcce4676f55a3d5ade9c4c70afb8f13eaf2bcc341f",
        91, 45, 250, 8800,
    ),
    "night": (
        "746366", "8049cd5c78832ca5351281d2f95e4347c4eb051400110152861130b3992e6337",
        1, 39, 370, 6800,
    ),
}
FFMPEG = ["ffmpeg", "-nostdin", "-v", "error", "-threads", "1"]
PCM = ["-ar", str(RATE), "-ac", "1", "-f", "f32le"]


def rms(samples):
    return math.sqrt(sum(x * x for x in samples) / len(samples))


def decode(path, args=()):
    return array.array("f", subprocess.check_output(
        [*FFMPEG, "-i", str(path), *args, *PCM, "-"]
    ))


def check_seam(key, audio):
    # Compare the loop jump with ordinary adjacent samples near the boundary.
    step = abs(audio[0] - audio[-1])
    window = RATE // 5
    nearby = max(
        abs(x - y)
        for section in (audio[:window], audio[-window:])
        for x, y in zip(section, section[1:])
    )
    # Reject gaps or a level change exceeding 8 dB in the nearest 10 ms.
    edge = RATE // 100
    levels = (rms(audio[:edge]), rms(audio[-edge:]))
    if step > nearby or not min(levels) or max(levels) > min(levels) * 10 ** (8 / 20):
        raise ValueError(f"{key}: inspect loop boundary")


def prepare(folder, key):
    number, digest, start, seconds, high, low = SOURCES[key]
    path = folder / (number + ".mp3")
    if hashlib.sha256(path.read_bytes()).hexdigest() != digest:
        raise ValueError(f"{key}: check recording version and license")
    frames = seconds * RATE
    overlap = FADE * RATE
    audio = decode(path, [
        "-ss", str(start), "-t", str(seconds + FADE),
        "-af", f"highpass=f={high},lowpass=f={low}",
    ])
    if len(audio) != frames + overlap:
        raise ValueError(f"{key}: source too short")
    # The middle is uncut. Blend the excess tail back into the first four
    # seconds using equal power so there is no level dip at the loop point.
    for i in range(overlap):
        angle = math.pi * i / (2 * overlap)
        audio[i] = audio[i + frames] * math.cos(angle) + audio[i] * math.sin(angle)
    del audio[frames:]
    level = rms(audio)
    if not level:
        raise ValueError(f"{key}: silent track")
    scale = TARGET / level
    # Soft-limit transients without clipping sharp raindrops or waves.
    return array.array("f", (0.65 * math.tanh(x * scale / 0.65) for x in audio))


def make_track(source, dest, key):
    audio = prepare(source, key)
    if key == "window_rain":
        # Add a quiet, filtered outdoor bed behind the individual window hits.
        outside = prepare(source, "rain")
        smooth = 0.0
        for value in outside[-100:]:
            smooth += 0.28 * (value - smooth)
        for i, value in enumerate(outside):
            smooth += 0.28 * (value - smooth)
            audio[i] += 1.45 * smooth
    out = dest / (key + ".mp3")
    gain = TARGET / rms(audio)
    subprocess.run([
        *FFMPEG, *PCM, "-i", "pipe:0", "-af", f"volume={gain:.7f}",
        "-map_metadata", "-1", "-id3v2_version", "0", "-write_xing", "1",
        "-codec:a", "libmp3lame", "-b:a", "96k", "-n", str(out),
    ], input=audio.tobytes(), check=True)
    decoded = decode(out)
    level = 20 * math.log10(rms(decoded))
    peak = max(map(abs, decoded))
    size = out.stat().st_size
    if len(decoded) != len(audio) or abs(level + 22) > 1 or peak >= 0.95 or size >= 2_000_000:
        raise ValueError(f"{key}: check duration, level or size")
    check_seam(key, decoded)
    return {
        "id": key, "file": out.name, "bytes": size,
        "sha256": hashlib.sha256(out.read_bytes()).hexdigest(),
        "seconds": len(decoded) / RATE, "rmsDbfs": round(level, 2),
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("sources", type=Path)
    parser.add_argument("output", type=Path, help="Empty output folder")
    args = parser.parse_args()
    if sys.byteorder != "little":
        parser.error("Requires a little-endian system")
    dest = args.output / "pack"
    dest.mkdir(parents=True, exist_ok=True)
    if any(dest.iterdir()) or (args.output / "manifest.json").exists():
        parser.error("Select a new output folder")
    tracks = []
    for key in SOURCES:
        track = make_track(args.sources, dest, key)
        print(track, flush=True)
        tracks.append(track)
    (args.output / "manifest.json").write_text(
        json.dumps(tracks, indent=2) + "\n", encoding="utf-8"
    )


if __name__ == "__main__":
    main()
