"""Build the optional scene / action library from locally reviewed CC0 sources.

python tools/ambience/effects.py input-root output-directory
Each thematic input directory contains catalog.json and its source recordings.
FFmpeg and Python 3.10+ are required. No network or model calls.
"""
import argparse
import array
import hashlib
import json
import math
from pathlib import Path
import re
import subprocess
import zipfile

GROUPS = {"wuxia": "古风与修仙", "scifi": "科幻与机械", "modern": "近现代生活", "nature": "自然与异兽"}
RATE = 44100
FF = ["ffmpeg", "-nostdin", "-v", "error", "-xerror", "-threads", "1", "-filter_threads", "1"]
PCM = ["-ar", str(RATE), "-ac", "1", "-f", "f32le"]


def digest(data):
    return hashlib.sha256(data).hexdigest()


def ffmpeg(args, data=None):
    return subprocess.run(FF + args, input=data, stdout=subprocess.PIPE, check=True).stdout


def render(path, row, work):
    start = float(row.get("start") or 0)
    loop = row["kind"] == "loop"
    limit = 40 if loop else 7
    duration = min(limit, float(row.get("end") or (start + limit)) - start)
    assert 0 < duration <= limit and start >= 0
    sound = ffmpeg(["-ss", str(start), "-i", str(path), "-t", str(duration)] + PCM + ["-"])
    samples = array.array("f", sound)
    peak = max(map(abs, samples))
    assert math.isfinite(peak) and peak > 0.0001
    if loop:
        # Equal-power crossfade into the beginning, then start after the crossfade.
        n = min(RATE, len(samples) // 9)
        for j in range(n):
            phase = j / n * math.pi / 2
            samples[j - n] = samples[j - n] * math.cos(phase) + samples[j] * math.sin(phase)
        samples = samples[n:]
    else:
        # Keep the attack, removing only unusable lead-in and long trailing silence.
        first = next(i for i, v in enumerate(samples) if abs(v) > peak * .01)
        last = next(i for i, v in enumerate(reversed(samples)) if abs(v) > peak * .005)
        samples = samples[max(0, first - 440):len(samples) - max(0, last - 2205)]
        n = min(40, len(samples) // 12)
        for i in range(n):
            samples[i] *= i / n
        n = min(1323, len(samples) // 8)
        for i in range(n):
            samples[-1 - i] *= i / n
    assert len(samples) > RATE * .04
    rms = math.sqrt(sum(v*v for v in samples) / len(samples))
    gain = min(.72/max(map(abs, samples)), .076/rms)
    # A seekable destination lets the encoder write gapless delay and padding.
    target = work / (row["id"] + ".mp3")
    for _ in range(3):
        ffmpeg(PCM + ["-i", "-", "-af", f"volume={gain:.8f}", "-map_metadata", "-1",
                     "-codec:a", "libmp3lame", "-b:a", "96k", "-write_xing", "1",
                     "-id3v2_version", "0", "-y", str(target)], samples.tobytes())
        check = array.array("f", ffmpeg(["-i", str(target)] + PCM + ["-"]))
        measured = max(map(abs, check))
        if measured <= .89:
            break
        gain *= .80 / measured
    assert .001 < measured < .9 and abs(len(check) - len(samples)) <= 96, row["id"]
    data = target.read_bytes()
    return data, len(check) / RATE, digest(sound)


def build(src, dest):
    dest.mkdir(parents=True, exist_ok=True)
    work = src / "rendered"
    work.mkdir(exist_ok=True)
    rows = []
    ids, sources, decoded, encoded, phrases = set(), set(), set(), set(), set()
    for topic, name in GROUPS.items():
        folder = src / topic
        catalog = json.loads((folder / "catalog.json").read_text(encoding="utf-8-sig"))
        for r in catalog:
            key = r["id"]
            assert re.fullmatch(r"[a-z]{2}_[a-z0-9_]{1,48}", key) and key not in ids
            assert r["kind"] in ("shot", "loop") and r["license"] == "CC0-1.0"
            assert r["source"].startswith("https://") and r["author"] and r["title"]
            path = (folder / r["file"]).resolve()
            assert path.is_relative_to(folder.resolve())
            original = digest(path.read_bytes())
            if original in sources:
                print("Duplicate original", key)
                continue
            cache = work / (key + ".json")
            output = work / (key + ".mp3")
            stamp = digest(Path(__file__).read_bytes() + str([original, r.get("start"), r.get("end"), r["kind"]]).encode())
            saved = json.loads(cache.read_text()) if cache.exists() else {}
            if saved.get("stamp") == stamp and output.exists() and digest(output.read_bytes()) == saved["hash"]:
                data, seconds, pcm = output.read_bytes(), saved["seconds"], saved["pcm"]
            else:
                data, seconds, pcm = render(path, r, work)
                cache.write_text(json.dumps(dict(hash=digest(data), stamp=stamp, seconds=seconds, pcm=pcm)))
            if pcm in decoded or digest(data) in encoded:
                print("Duplicate audio", key)
                continue
            tags = []
            for tag in r["tags"]:
                tag = tag.strip()
                if tag in phrases or len(tag) < 2:
                    continue
                assert not re.search(r"[\t\r\n|]", tag)
                tags.append(tag)
                phrases.add(tag)
            if not tags:
                print("Duplicate usage", key)
                continue
            ids.add(key)
            sources.add(original)
            decoded.add(pcm)
            encoded.add(digest(data))
            rows.append({**r, "tags":tags, "topic":name, "seconds":round(seconds,2), "sourceSha256":original, "hash":digest(data)})
    assert 100 <= len(rows) <= 300
    index = "".join("\t".join((r["id"],r["hash"],r["kind"],r["name"],"|".join(r["tags"]))) + "\n" for r in rows).encode()
    notes = "# 听墨 · 场景与动作\n\n按原作页面的 CC0 1.0 声明选用。部分音效由原作者合成。选段、均衡音量、淡化和转码后收录。\n\n"
    notes += "[CC0 1.0](https://creativecommons.org/publicdomain/zero/1.0/)\n\n"
    for r in rows:
        notes += f"- {r['name']} · {r['id']}.mp3 · {r['author']} · [{r['title']}]({r['source']}) · {r['sourceFile']}\n"
    assert len(notes.encode()) <= 131072
    archive = dest / "TingMo-effects-v1.zip"
    with zipfile.ZipFile(archive, "w") as bundle:
        def add(name, data):
            info = zipfile.ZipInfo(name)
            info.create_system = 3
            info.external_attr = 0o100644 << 16
            bundle.writestr(info, data)
        add("effects.tsv", index)
        for row in rows:
            name = row["id"]+".mp3"
            add(name, (work/name).read_bytes())
        add("CREDITS.md", notes.encode())
    assert archive.stat().st_size <= 12*1024**2
    (dest/"音效来源.md").write_text(notes, encoding="utf8")
    export = [{k:v for k,v in r.items() if k in ("id","name","kind","tags","title","author","source","sourceFile","topic","seconds","hash","sourceSha256","license","synthetic","collection","start","end")} for r in rows]
    (dest/"catalog.json").write_text(json.dumps(export, ensure_ascii=False, indent=2),encoding="utf8")
    print("catalog SHA-256",digest(index))
    print(len(ids),"tracks",sum(r["kind"]=="loop" for r in rows),"loops",len(phrases),"phrases",archive.stat().st_size,"bytes")
    for name in GROUPS.values():
        print(name,sum(r["topic"]==name for r in rows))


if __name__ == "__main__":
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("src", type=Path)
    ap.add_argument("dest", type=Path)
    args = ap.parse_args()
    build(args.src, args.dest)
