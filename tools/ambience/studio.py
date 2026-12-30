"""Build the optional stereo effects pack. Keep source recordings and private sessions outside the repo.

python tools/ambience/studio.py <cc0-root> <sound-root> <output-dir>
Inputs are reviewed catalogs. Each Sound row selects one event from a stereo WAV.
"""
import argparse
import array
import io
import json
import math
import re
import wave
import zipfile
from pathlib import Path

from effects import GROUPS, digest, ffmpeg

TOPICS = {"dao": "仙术与法宝", "star": "星际与未来", "realm": "奇幻与日常", "qa": "城邦与军阵"}
TERMS = "https://openai.com/policies/terms-of-use/"
RATE = 48000
ENCODER_VERSION = 1


def pcm(path, start=0, length=45):
    # WAV keeps the source channel layout. Never duplicate a mono recording to simulate stereo.
    data = ffmpeg(["-ss", str(start), "-i", str(path), "-t", str(length),
                   "-map", "0:a:0", "-map_metadata", "-1", "-ar", str(RATE),
                   "-c:a", "pcm_s16le", "-f", "wav", "-"])
    with wave.open(io.BytesIO(data)) as w:
        if w.getnchannels() not in (1, 2):
            raise ValueError("Unsupported channel count")
        return w.getnchannels(), w.readframes(w.getnframes())


def trim(raw, ch, loop):
    samples = array.array("h", raw)
    peak = max(map(abs, samples))
    if peak < 5:
        raise ValueError("Empty recording")
    frames = len(samples) // ch
    if loop:
        # Equal power overlap. Apply exactly the same timing to both channels.
        n = min(RATE, frames // 9)
        for j in range(n):
            phase = j / n * math.pi / 2
            for c in range(ch):
                a = j * ch + c
                b = a - n * ch
                val = samples[b] * math.cos(phase) + samples[a] * math.sin(phase)
                samples[b] = max(-32768, min(32767, round(val)))
        samples = samples[n * ch:]
    else:
        first = next(i for i, v in enumerate(samples) if abs(v) > peak * .01) // ch
        last = next(i for i, v in enumerate(reversed(samples)) if abs(v) > peak * .005) // ch
        samples = samples[max(0, first - 720) * ch:(frames - max(0, last - 3400)) * ch]
        for edge, duration in ((1, 48), (-1, 1680)):
            n = min(duration, len(samples) // ch // 9)
            for j in range(n * ch):
                i = j if edge == 1 else -1 - j
                samples[i] = round(samples[i] * (j // ch) / n)
    if len(samples) < RATE * ch * .055:
        raise ValueError("Empty cut")
    return samples


def quiet_boundary(samples, channels):
    # MP3 padding can turn a continuous low note into a click at the wrap.
    # Rotate both channels to the same quiet crossing, then taper just 1 ms.
    frames = len(samples) // channels
    window = min(RATE // 20, frames // 4)
    def energy(frame):
        point = frame * channels
        return sum(v * v for v in samples[point - channels:point + channels])

    point = min(range(1, window), key=energy) * channels
    samples = samples[point:] + samples[:point]
    width = min(RATE // 1000, window)
    for frame in range(width):
        gain = .5 - .5 * math.cos(math.pi * frame / width)
        for channel in range(channels):
            offset = frame * channels + channel
            samples[offset] = round(samples[offset] * gain)
            samples[-1 - offset] = round(samples[-1 - offset] * gain)
    return samples


def encode(row, path, target, start, length, *, balance_loop=False, quiet_seam=False):
    ch, raw = pcm(path, start, length)
    if row["license"] != "CC0-1.0":
        if ch != 2 or len(raw) < (length - .025) * RATE * ch * 2:
            raise ValueError(f"Check stereo source or cut boundaries for {row['id']}")
    samples = trim(raw, ch, row["kind"] == "loop")
    if quiet_seam and row["kind"] == "loop":
        samples = quiet_boundary(samples, ch)
    rms = math.sqrt(sum(v * v for v in samples) / len(samples))
    gain = min(22938 / max(map(abs, samples)), 2490 / rms)
    # A single crackle or drop can otherwise make the entire bed inaudible.
    # Limit only the louder transients and compensate for lookahead latency.
    limit = balance_loop and row["kind"] == "loop" and gain * rms < 1400
    if limit:
        gain = min(gain * 9, 1400 / rms)
    bitrate = 256 if ch == 2 else 160
    ceiling = .70
    for _ in range(3):
        filters = f"volume={gain:.8f}"
        if limit:
            filters += f",alimiter=limit={ceiling:.8f}:attack=3:release=48:level=0:latency=1"
        ffmpeg(["-f", "s16le", "-ar", str(RATE), "-ac", str(ch), "-i", "-",
                "-af", filters, "-map_metadata", "-1", "-c:a", "libmp3lame",
                "-b:a", f"{bitrate}k", "-write_xing", "1", "-id3v2_version", "0",
                "-y", str(target)], samples.tobytes())
        actual, data = pcm(target)
        peak = max(map(abs, array.array("h", data)))
        if peak < 29300:
            break
        ceiling *= 26000 / peak
        gain *= 26000 / peak
    if actual != ch or abs(len(data) // 2 - len(samples)) > 96 or not 30 < peak < 29300:
        raise ValueError(f"Channel, duration or peak check failed for {row['id']}")
    return dict(channels=ch, bitrate=bitrate, seconds=round(len(data) / (RATE * 2 * ch), 3),
                pcm=digest(raw), hash=digest(target.read_bytes()))


def process(folder, row, work):
    key = row["id"]
    if not re.fullmatch(r"(?:wx|md|sf|nt|dx|sx|rx|ax)_[a-z0-9_]{1,48}", key):
        raise ValueError(key)
    path = (folder / row["file"]).resolve()
    if not path.is_relative_to(folder.resolve()):
        raise ValueError(key)
    raw_hash = digest(path.read_bytes())
    start = float(row.get("start") or 0)
    limit = 40 if row["kind"] == "loop" else 10
    length = min(limit, float(row.get("end") or (start + limit)) - start)
    if not 0 < length <= limit or start < 0 or row["kind"] not in ("shot", "loop"):
        raise ValueError(key)
    stamp = [ENCODER_VERSION, raw_hash, start, length, row["kind"], row["license"]]
    cache = work / (key + ".json")
    output = work / (key + ".mp3")
    saved = json.loads(cache.read_text()) if cache.exists() else {}
    if saved.get("stamp") != stamp or not output.exists() or digest(output.read_bytes()) != saved["hash"]:
        saved = dict(stamp=stamp, **encode(row, path, output, start, length))
        cache.write_text(json.dumps(saved))
    return {**row, **saved, "sourceSha256": raw_hash}


def collect(base, sound, work, groups=(), review=None):
    review = review or {}
    rows = []
    seen_ids, decoded, encoded, phrases = set(), set(), set(), set()
    for group, topic in {**GROUPS, **TOPICS}.items():
        if groups and group not in groups:
            continue
        cc0 = group in GROUPS
        folder = (base if cc0 else sound) / group
        catalog = json.loads((folder / "catalog.json").read_text(encoding="utf-8-sig"))
        for row in catalog:
            key = row["id"]
            if key in review.get("omit", []):
                continue
            if cc0:
                if (row.get("license") != "CC0-1.0" or not row["source"].startswith("https://")
                        or not row["author"] or not row["title"]):
                    raise ValueError(key)
            else:
                row.update(source=TERMS, license="OpenAI Sound", synthetic=True, author="OpenAI Sound")
            if key in seen_ids or not re.fullmatch(r"[^\n\r\t]{1,32}", row["name"]):
                raise ValueError(key)
            item = process(folder, row, work)
            if item["pcm"] in decoded or item["hash"] in encoded:
                raise ValueError("Duplicate sound " + key)
            tags = []
            for phrase in review.get("tags", {}).get(key, row["tags"]):
                phrase = phrase.strip()
                if phrase in phrases or len(phrase) < 2:
                    continue
                if len(phrase) > 64 or re.search(r"[\t\r\n|]", phrase):
                    raise ValueError(key)
                tags.append(phrase)
                phrases.add(phrase)
            if not tags:
                raise ValueError("No distinct phrase " + key)
            seen_ids.add(key)
            decoded.add(item["pcm"])
            encoded.add(item["hash"])
            rows.append(dict(item, tags=tags, topic=topic))
        print(group, len(catalog), "verified", flush=True)
    return rows


def package(rows, work, dest):
    if not 1 <= len(rows) <= 600:
        raise ValueError("Unexpected number of effects")
    index = "".join("\t".join((r["id"], r["hash"], r["kind"], r["name"], "|".join(r["tags"])))
                    + "\n" for r in rows).encode()
    notes = "# 听墨 · 场景与动作\n\n"
    notes += "## 开放录音\n\n以下录音按来源页的 [CC0 1.0](https://creativecommons.org/publicdomain/zero/1.0/) 声明选用。部分来自作者的合成作品。收录时做了裁切、淡化、音量调整和转码。\n\n"
    for r in rows:
        if r["license"] == "CC0-1.0":
            notes += f"- {r['name']} · {r['id']}.mp3 · {r['author']} · [{r['title']}]({r['source']}) · {r['sourceFile']}\n"
    notes += f"\n## 合成音效\n\n以下素材使用 OpenAI Sound 生成，经选段和后期处理。上面的 CC0 声明不适用于这些素材。[使用条款]({TERMS})\n\n"
    for r in rows:
        if r["license"] != "CC0-1.0":
            notes += f"- {r['name']} · {r['id']}.mp3 · {r['topic']}\n"
    if len(index) > 262144 or len(notes.encode()) > 131072:
        raise ValueError("Pack metadata too large")
    dest.mkdir(parents=True, exist_ok=True)
    archive = dest / "TingMo-effects-v2.zip"
    with zipfile.ZipFile(archive, "w") as bundle:
        def add(name, data):
            info = zipfile.ZipInfo(name)
            info.create_system = 3
            info.external_attr = 0o100644 << 16
            bundle.writestr(info, data)
        add("effects.tsv", index)
        for row in rows:
            name = row["id"] + ".mp3"
            data = (work / name).read_bytes()
            if len(data) > 2 * 1024**2 or digest(data) != row["hash"]:
                raise ValueError(name)
            add(name, data)
        add("CREDITS.md", notes.encode())
    if archive.stat().st_size > 96 * 1024**2:
        raise ValueError("Pack too large")
    (dest / "音效来源.md").write_text(notes, encoding="utf8")
    fields = ("id", "name", "kind", "category", "tags", "title", "author", "source", "topic",
              "seconds", "hash", "license", "channels", "bitrate")
    public = [{k: r[k] for k in fields if k in r} for r in rows]
    (dest / "catalog.json").write_text(json.dumps(public, ensure_ascii=False, indent=2), encoding="utf8")
    print("catalog SHA-256", digest(index), len(index), "bytes")
    print(len(rows), "tracks", sum(r["kind"] == "loop" for r in rows), "loops",
          sum(len(r["tags"]) for r in rows), "phrases", sum(r["channels"] == 2 for r in rows),
          "stereo", archive.stat().st_size, "bytes")


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("cc0", type=Path)
    cli.add_argument("sound", type=Path)
    cli.add_argument("dest", type=Path)
    cli.add_argument("--review", type=Path, help="JSON with omitted IDs and reviewed tags by ID")
    args = cli.parse_args()
    cache = args.sound / "rendered"
    cache.mkdir(exist_ok=True)
    review = json.loads(args.review.read_text(encoding="utf-8-sig")) if args.review else {}
    package(collect(args.cc0, args.sound, cache, review=review), cache, args.dest)
