"""Package only reviewed reaction takes. The previous release supplies all existing tracks.

python pack_reactions.py prepare reviewed-wavs work
python pack_reactions.py bundle TingMo-Immersive-v2.zip work final-ids.txt output-directory
"""
import argparse
import array
import hashlib
import json
import math
import re
import shutil
import subprocess
import tempfile
import wave
import zipfile
from pathlib import Path

EXPECTED = "0cd228a57541a36278fc2bf5bf7cf7d6b64c61851bc91582adf1740a47f2ba33"
LABELS = dict(zip("004 015 021 022 023 024 025 031 032 033 034 035 063 084 184".split(),
                  "惊叫一声 喉头轻咽 惊喘一声 倒吸凉气 深吸一口气 释然呼气 奔跑气喘 掩嘴轻咳 清嗓子 压住喷嚏 吸鼻子 哽咽气声 低头嗅闻 无奈叹息 疲惫长叹".split()))
AGES = dict(zip("cjame", ["儿童", "少年", "青年", "中年", "老年"]))
SIGNS = {"m": "男", "f": "女"}
TAKE = re.compile(r"qv_([0-9]{3})_([mf])([cjame])_([12])")
EXTRA = {
    "qf_f084": "叹了口气|叹气道|叹息道|叹了声气|叹息了一声|叹了一声|长叹一声|长叹了口气|长叹了一口气|叹口气|叹着气|叹了一大口气|轻叹一声",
    "qf_f024": "松了一口气|松了口气|舒了一口气|缓缓呼气",
    "qf_f023": "深吸了口气|深吸一口气息",
    "qf_f031": "轻咳一声|咳了一声|干咳一声",
    "qf_f032": "清了清嗓|清了下嗓子",
    "qf_f034": "吸了吸鼻|吸了下鼻子",
    "qg_x4": "惊叫一声|惊叫了一声|短促地惊叫",
}


def digest(path):
    result = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1048576), b""):
            result.update(chunk)
    return result.hexdigest()


def label(key):
    match = TAKE.fullmatch(key)
    if not match or match[1] not in LABELS:
        raise ValueError(key)
    return f"{LABELS[match[1]]}·{AGES[match[3]]}{SIGNS[match[2]]}声·{match[4]}"


def levels(data):
    values = array.array("h", data)
    peak = max(map(abs, values))
    if peak == 0:
        raise ValueError("Silent clip")
    rms = math.sqrt(sum(v * v for v in values) / len(values))
    return 20 * math.log10(peak / 32768), 20 * math.log10(rms / 32768)


def prepare(src, work):
    work.mkdir(parents=True, exist_ok=True)
    for file in sorted(src.glob("qv_*.wav")):
        key = file.stem
        label(key)
        meta = work / (key + ".json")
        out = work / (key + ".mp3")
        original = digest(file)
        if meta.exists():
            row = json.loads(meta.read_text())
            if row["original"] != original or row["sha"] != digest(out):
                raise ValueError(f"Changed input or output: {key}. Use a fresh directory.")
            continue
        with wave.open(str(file)) as f:
            if f.getsampwidth() != 2 or f.getframerate() != 48000 or f.getnchannels() not in (1, 2):
                raise ValueError(file.name)
            frames = f.getnframes()
            ms = round(frames / 48)
            if not 80 <= ms <= 6000:
                raise ValueError(file.name)
            peak, rms = levels(f.readframes(frames))
        # Quiet breaths should remain underneath speech, even after the in-app effects fader.
        quiet = key.split("_")[1] in {"015", "022", "023", "024", "034", "063"}
        gain = min(-4.5 - peak, (-27 if quiet else -24) - rms, 40)
        # A short cosine fade protects the cut without changing the speed or pitch of a take.
        filters = f"volume={gain:.3f}dB,afade=t=in:d=0.004:curve=hsin,afade=t=out:st={(ms-12)/1000}:d=0.012:curve=hsin"
        cmd = ["ffmpeg", "-nostdin", "-v", "error", "-n", "-threads", "1"]
        subprocess.run(cmd + ["-i", str(file), "-af", filters, "-map_metadata", "-1", "-codec:a",
                              "libmp3lame", "-q:a", "2", "-threads", "1", str(out)], check=True)
        pcm = subprocess.check_output(cmd + ["-i", str(out), "-ac", "1", "-ar", "48000", "-f", "s16le", "-"])
        p, r = levels(pcm)
        if abs(len(pcm) // 2 - frames) > 1152 or p >= -0.1:
            raise ValueError(f"Clipped or incomplete: {key}")
        meta.write_text(json.dumps(dict(original=original, sha=digest(out), ms=ms, peak=round(p, 2),
                                        rms=round(r, 2), gain=round(gain, 2))), encoding="utf-8")


def put(archive, name, content):
    info = zipfile.ZipInfo(name)
    info.create_system = 3
    info.external_attr = 0o100644 << 16
    archive.writestr(info, content)


def bundle(previous, work, approved, output):
    if digest(previous) != EXPECTED:
        raise ValueError("Use the signed-off v2 source archive")
    ids = sorted(approved.read_text(encoding="utf-8-sig").split())
    if not ids or len(ids) != len(set(ids)):
        raise ValueError("Expected unique reviewed IDs")
    output.mkdir(parents=True, exist_ok=True)
    combined = output / "TingMo-Immersive-v3.zip"
    # The Android installer reads three components from one archive. Keep the effects
    # component seekable while writing so even stored entries have known sizes.
    with (zipfile.ZipFile(previous) as src, src.open("TingMo-effects-v6.zip") as previous_effects,
          zipfile.ZipFile(previous_effects) as old, tempfile.TemporaryFile(dir=output) as effects):
        rows = [line.split("\t") for line in old.read("effects.tsv").decode().splitlines()]
        existing = {tag for row in rows for tag in row[4].split("|")}
        for row in rows:
            for term in EXTRA.get(row[0], "").split("|"):
                if term and term not in existing:
                    row[4] += "|" + term
                    existing.add(term)
        hashes = {row[1] for row in rows}
        credits = [old.read("CREDITS.md").decode().rstrip(),
                   f"\n### v7 新增 · OpenAI Sound 人物反应 · {len(ids)} 条\n",
                   "按动作与角色资料分组。叹息和释然呼气取自整句表演后的自然反应，已去除对白。经听审、裁切、音量调整、淡入淡出及 MP3 转码。旧编号保留，补充了部分动作触发词。\n"]
        for key in ids:
            name = label(key)
            row = json.loads((work / (key + ".json")).read_text())
            if row["sha"] != digest(work / (key + ".mp3")) or row["sha"] in hashes:
                raise ValueError(f"Duplicate or changed take: {key}")
            hashes.add(row["sha"])
            rows.append([key, row["sha"], "shot", name, "", "人物反应", str(row["ms"]), name, key.rsplit("_", 1)[0]])
            credits.append(f"- {key} · {name}")
        index = "".join("\t".join(row) + "\n" for row in rows).encode()
        credit = ("\n".join(credits) + "\n").encode()
        if len(index) > 524288 or len(credit) > 131072 or len(rows) > 2400:
            raise ValueError("Android index bounds")
        with zipfile.ZipFile(effects, "w") as target:
            put(target, "effects.tsv", index)
            for key, pin, *_ in rows:
                name = key + ".mp3"
                data = (work / name).read_bytes() if key in ids else old.read(name)
                if hashlib.sha256(data).hexdigest() != pin:
                    raise ValueError(key)
                put(target, name, data)
            put(target, "CREDITS.md", credit)
        if effects.tell() > 256 * 1024 * 1024:
            raise ValueError("Effects pack too large")
        with zipfile.ZipFile(effects) as component:
            if component.testzip() is not None:
                raise ValueError("Invalid effect recording")
        effects.seek(0)
        with zipfile.ZipFile(combined, "x") as target:
            for name in ("TingMo-ambience-v3.zip", "TingMo-music-v5.zip"):
                info = zipfile.ZipInfo(name)
                info.create_system = 3
                info.external_attr = 0o100644 << 16
                with src.open(name) as inp, target.open(info, "w") as dst:
                    shutil.copyfileobj(inp, dst, 1048576)
            # Match the published header on every build host, including Linux.
            component_info = zipfile.ZipInfo("TingMo-effects-v7.zip")
            component_info.create_system = 0
            component_info.external_attr = 0o600 << 16
            with target.open(component_info, "w") as dst:
                shutil.copyfileobj(effects, dst, 1048576)
            put(target, "AUDIO-LICENSE.md", src.read("AUDIO-LICENSE.md"))
    with zipfile.ZipFile(combined) as archive:
        if archive.testzip() is not None:
            raise ValueError(combined.name)
    print(digest(combined), combined.name)
    print(hashlib.sha256(index).hexdigest(), "effects.tsv", len(rows), len(index))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_subparsers(required=True)
    for action, params in [(prepare, ("src", "work")), (bundle, ("previous", "work", "approved", "output"))]:
        command = mode.add_parser(action.__name__)
        command.set_defaults(run=action)
        for arg in params:
            command.add_argument(arg, type=Path)
    options = vars(parser.parse_args())
    options.pop("run")(**options)
