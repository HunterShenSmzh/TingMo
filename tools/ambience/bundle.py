"""Build the single importable v2 ZIP from the pinned v1 packs and reviewed Sound takes.

python tools/ambience/bundle.py previous-packs replacement-mp3 TingMo-Immersive-v2.zip
Existing chapters reference track IDs. Preserve all IDs, cues, families and ordering.
"""
import argparse
import hashlib
import io
import shutil
import zipfile
from pathlib import Path

from pack_curated import put
from studio import RATE, pcm

ROOT = Path(__file__).resolve().parents[2]
# The source inventory below applies only to these exact, reviewed archives.
PACKS = {
    "ambience": (2, 3, 16, "fb19f979b52cb8c57cca8a23921730d63f7c761d168b97b6f412a3776dc6caa6"),
    "music": (4, 5, 224, "8137e421e337de1c5dd029cd2040f6276b50f2b9c6222412f796692e974c34f1"),
    "effects": (5, 6, 256, "a4e05c5e021e8fc05748333db510811d262fa58406933a142eb8cad041b38e41"),
}
SCENES = dict(rain="户外小雨", window_rain="窗边听雨", sea="海浪", wind="风吹树叶",
              forest="林间鸟鸣", night="夏夜虫鸣")


def sha256(stream):
    digest = hashlib.sha256()
    for chunk in iter(lambda: stream.read(1024 * 1024), b""):
        digest.update(chunk)
    return digest.hexdigest()


def affected(direct, layers):
    """Also replace mixes containing a replaced track, even through another mix."""
    result = set(direct)
    while True:
        more = {key for key, refs in layers.items() if result.intersection(refs)} - result
        if not more:
            return result
        result.update(more)


def inventory(kind, rows, text):
    ids = {row[0] for row in rows}
    labels = dict(SCENES)
    procedural = set()
    layers = {}
    for line in text.splitlines():
        if not line.startswith("- "):
            continue
        fields = line[2:].split(" · ")
        key = fields[0]
        if key not in ids:
            continue
        labels[key] = fields[1]
        if fields[-1] == "原创程序拟音":
            procedural.add(key)
        if fields[-1].startswith("引用 "):
            layers[key] = fields[-1][3:].split(",")
    if kind == "effects":
        recordings = text.split("## 开放录音", 1)[1].split("## 合成音效", 1)[0]
        direct = {line.split(" · ")[1].removesuffix(".mp3")
                  for line in recordings.splitlines() if line.startswith("- ")}
        labels.update({r[0]: r[3] for r in rows})
    elif kind == "ambience":
        direct = set(SCENES)
    else:
        direct = set()
        labels.update({r[0]: r[2] for r in rows})
    replaced = affected(direct, layers)
    retained = {key: refs for key, refs in layers.items() if key not in replaced}
    counts = {
        "ambience": (14, 6, 6, 6, 0),
        "effects": (1836, 157, 173, 516, 4),
        "music": (150, 0, 0, 0, 0),
    }
    if (len(ids), len(direct), len(replaced), len(procedural), len(retained)) != counts[kind]:
        raise ValueError(f"Unexpected source inventory for {kind}")
    if not replaced <= ids or any(set(refs) - ids for refs in layers.values()):
        raise ValueError(f"Unknown source for {kind}")
    return labels, procedural, retained, replaced


def credits(kind, rows, labels, procedural, retained, terms):
    title = {"ambience": "环境音", "effects": "场景与动作", "music": "背景音乐"}[kind]
    # A subpack may be extracted and shared on its own. Keep the terms with it.
    lines = [terms.decode().rstrip(), "", f"## {title}来源 · {len(rows)} 条", "",
             "编号对应同名 MP3。以下按制作方式列出来源。"]
    names = {}
    for key, *_ in rows:
        group = "OpenAI Sound"
        if key in procedural:
            group = "听墨程序拟音"
        if key in retained:
            group = "听墨程序拟音与分层混音"
        name = f"- {key} · {labels[key]}"
        if key in retained:
            name += " · 引用 " + ", ".join(retained[key])
        names.setdefault(group, []).append(name)
    for group, items in names.items():
        lines.extend(["", f"### {group} · {len(items)} 条", "", *items])
    data = ("\n".join(lines) + "\n").encode()
    if len(data) > (131072 if kind == "effects" else 65536):
        raise ValueError(f"Credits too large for {kind}")
    return data


def rebuild(source, kind, media, terms, seen):
    index = kind + ".tsv"
    rows = [line.split("\t") for line in source.read(index).decode().splitlines()]
    labels, procedural, retained, replaced = inventory(kind, rows, source.read("CREDITS.md").decode())
    old_hashes = {row[1] for row in rows}
    updates = {}
    for row in rows:
        key = row[0]
        if key not in replaced:
            continue
        path = media / (key + ".mp3")
        data = path.read_bytes()
        # Bare MPEG-1 Layer III, 256 kbps, 48 kHz, stereo. Exclude ID3 metadata.
        if (len(data) < 128 or data[:2] != b"\xff\xfb" or data[2] & 0xfc != 0xd4
                or data[3] >> 6 == 3 or data[-128:-125] == b"TAG"):
            raise ValueError(f"Unexpected replacement format: {key}")
        channels, samples = pcm(path)
        millis = round(len(samples) * 1000 / (2 * channels * RATE))
        digest = hashlib.sha256(data).hexdigest()
        if channels != 2 or not 55 <= millis < 45000 or digest in old_hashes:
            raise ValueError(f"Invalid or reused audio for {key}")
        row[1] = digest
        if kind == "effects":
            row[6] = str(millis)
        updates[key] = data
    table = "".join("\t".join(row) + "\n" for row in rows).encode()
    if len(table) > 512 * 1024:
        raise ValueError(f"Oversize index for {kind}")
    # A seekable buffer keeps the sizes in the local ZIP headers. Android reads
    # STORED entries sequentially and cannot use trailing data descriptors.
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w") as archive:
        put(archive, index, table)
        for key, digest, *_ in rows:
            name = key + ".mp3"
            data = updates[key] if key in updates else source.read(name)
            if not 0 < len(data) <= 10 * 1024 * 1024 or digest in seen or hashlib.sha256(data).hexdigest() != digest:
                raise ValueError(f"Invalid or duplicate file: {name}")
            seen.add(digest)
            put(archive, name, data)
        put(archive, "CREDITS.md", credits(kind, rows, labels, procedural, retained, terms))
    print(index, hashlib.sha256(table).hexdigest(), len(updates), "replaced", flush=True)
    return buffer


def bundle(previous, media, output):
    terms = (ROOT / "AUDIO-LICENSE.md").read_text(encoding="utf-8").encode()
    if not 0 < len(terms) <= 65536:
        raise ValueError("Invalid audio license document size")
    seen = set()
    expected = {}
    for kind, (before, _, _, digest) in PACKS.items():
        with (previous / f"TingMo-{kind}-v{before}.zip").open("rb") as src:
            if sha256(src) != digest:
                raise ValueError(f"Unrecognized v1 input: {kind}")
    if output.exists():
        raise FileExistsError(output)
    # Leave no partial release file when a take is missing or validation fails.
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w") as target:
        for kind, (before, after, limit, _) in PACKS.items():
            name = f"TingMo-{kind}-v{after}.zip"
            with zipfile.ZipFile(previous / f"TingMo-{kind}-v{before}.zip") as old:
                with rebuild(old, kind, media, terms, seen) as staged:
                    if staged.tell() > limit * 1024 * 1024:
                        raise ValueError(f"Oversize archive: {name}")
                    staged.seek(0)
                    expected[name] = sha256(staged)
                    staged.seek(0)
                    info = zipfile.ZipInfo(name)
                    info.create_system = 3
                    info.external_attr = 0o100644 << 16
                    with target.open(info, "w") as dest:
                        shutil.copyfileobj(staged, dest, 1024 * 1024)
        put(target, "AUDIO-LICENSE.md", terms)
        expected["AUDIO-LICENSE.md"] = hashlib.sha256(terms).hexdigest()
    with zipfile.ZipFile(buffer) as result:
        for name, digest in expected.items():
            with result.open(name) as src:
                if sha256(src) != digest:
                    raise ValueError(f"Bad bundled entry: {name}")
    buffer.seek(0)
    with output.open("xb") as dest:
        shutil.copyfileobj(buffer, dest, 1024 * 1024)
    with output.open("rb") as src:
        print(sha256(src), output.name, sep="  ")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for arg in ("previous", "media", "output"):
        parser.add_argument(arg, type=Path)
    args = parser.parse_args()
    bundle(args.previous, args.media, args.output)
