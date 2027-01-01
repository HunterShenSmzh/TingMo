"""Rebuild the single v3 ZIP from the previous v3, an approved selection and its audio/ directory."""
from collections import defaultdict
from hashlib import sha256
from pathlib import Path
from zipfile import ZipFile
import argparse
import io
import json
import re

from pack_reactions import digest, put

BASE = "be369984ecb7feafc32eac3ad3d6c0ddf91dde835bc9d5149666d104d6733888"
COMPONENTS = (("ambience", 3, 14, 16), ("music", 5, 150, 224), ("effects", 7, 1612, 256))
# Only these three edits retain the original recording's source classification.
EDITS = {"bd_record", "sf_rotor", "qb_e144"}
SOUND = "OpenAI Sound"


def require(ok, error):
    if not ok:
        raise ValueError(error)


def sources(text, ids):
    result = {}
    section = None
    for line in text.splitlines():
        if line.startswith("### "):
            section = SOUND if SOUND in line else line[4:].split(" · ")[0]
        if line.startswith("- "):
            key, _, label = line[2:].partition(" · ")
            if key in ids:
                require(section and label and key not in result, key)
                result[key] = (section, label)
    require(ids == result.keys(), "Incomplete credits")
    return result


def credits(license_text, kind, rows, origin):
    title = "环境音" if kind == "ambience" else "场景与动作"
    lines = [license_text.decode().rstrip(), "", f"## {title}来源 · {len(rows)} 条", ""]
    groups = defaultdict(list)
    for key, *_ in rows:
        section, label = origin[key]
        groups[section].append(f"- {key} · {label}")
    for section, labels in groups.items():
        lines.extend([f"### {section} · {len(labels)} 条", "", *labels, ""])
    print(kind, {section: len(labels) for section, labels in groups.items()})
    return "\n".join(lines).encode()


def review(selection):
    data = json.loads(selection.read_text(encoding="utf-8"))
    tracks = {x["id"]: x for x in data["tracks"]}
    excluded = set(data["exclude"])
    require(data["bundle"] == BASE and not data["pending"], "Review not final")
    require(len(tracks) == len(data["tracks"]) == 1776 and
            len({t["sha"] for t in tracks.values()}) == len(tracks), "Invalid selection")
    require(len(excluded) == len(data["exclude"]) == 350 and not excluded.intersection(tracks),
            "Conflicting exclusions")
    return tracks, excluded


def bundle(previous, selection, output):
    tracks, excluded = review(selection)
    require(digest(previous) == BASE, "Use the reviewed source revision of v3")
    modified = set()
    seen = set()
    components = {}
    with ZipFile(previous) as original:
        notice = original.read("AUDIO-LICENSE.md")
        for kind, version, count, limit in COMPONENTS:
            name = f"TingMo-{kind}-v{version}.zip"
            index = kind + ".tsv"
            with ZipFile(original.open(name)) as z:
                rows = [s.split("\t") for s in z.read(index).decode().splitlines()]
                ids = {r[0] for r in rows}
                require(len(ids) == len(rows) and seen.isdisjoint(ids), index)
                seen.update(ids)
                rows = [row for row in rows if row[0] in tracks]
                require(len(rows) == count, index)
                if kind == "music":
                    require(all(tracks[r[0]]["sha"] == r[1] for r in rows), "Music must match")
                    components[name] = original.read(name)
                    continue
                origin = sources(z.read("CREDITS.md").decode(), ids)
                for row in rows:
                    key, pin = row[:2]
                    t = tracks[key]
                    require(t["kind"] == (row[2] if kind == "effects" else kind), key)
                    if t["sha"] == pin:
                        continue
                    modified.add(key)
                    require(re.fullmatch("[a-z0-9_]+", key) and 1 <= t["ms"] <= 120000, key)
                    row[1] = t["sha"]
                    if kind == "effects":
                        row[6] = str(t["ms"])
                    if key not in EDITS:
                        origin[key] = (SOUND, origin[key][1].split(" · ")[0])
                table = "".join("\t".join(r) + "\n" for r in rows).encode()
                info = credits(notice, kind, rows, origin)
                require(len(table) <= 524288 and len(info) <= (131072 if kind == "effects" else 65536), name)
                buf = io.BytesIO()
                with ZipFile(buf, "w") as target:
                    put(target, index, table)
                    for key, pin, *_ in rows:
                        filename = key + ".mp3"
                        audio = ((selection.parent / "audio" / filename).read_bytes()
                                 if key in modified else z.read(filename))
                        require(0 < len(audio) <= 10485760 and sha256(audio).hexdigest() == pin, key)
                        put(target, filename, audio)
                    put(target, "CREDITS.md", info)
                require(buf.tell() <= limit * 1048576, name)
                components[name] = buf.getvalue()
                print(index, sha256(table).hexdigest(), len(table), "ZIP", buf.tell())
    require(seen == tracks.keys() | excluded and len(modified) == 692 and EDITS <= modified, "Not fully reconciled")
    output.mkdir(parents=True, exist_ok=True)
    result = output / "TingMo-Immersive-v3.zip"
    with ZipFile(result, "x") as archive:
        for name, content in components.items():
            put(archive, name, content)
        put(archive, "AUDIO-LICENSE.md", notice)
    verify(result, tracks)
    print(digest(result), result.stat().st_size, result.name)


def verify(path, tracks, components=COMPONENTS):
    actual = {}
    with ZipFile(path) as archive:
        names = [f"TingMo-{k}-v{version}.zip" for k, version, *_ in components]
        require(archive.namelist() == names + ["AUDIO-LICENSE.md"], "Unexpected bundle contents")
        require(0 < len(archive.read("AUDIO-LICENSE.md")) <= 65536, "Notice")
        for name, (kind, _, count, limit) in zip(names, components):
            require(archive.getinfo(name).file_size <= limit * 1048576, name)
            with ZipFile(io.BytesIO(archive.read(name))) as z:
                index = kind + ".tsv"
                rows = [line.split("\t") for line in z.read(index).decode().splitlines()]
                keys = {r[0] for r in rows}
                require(len(keys) == len(rows) == count and keys.isdisjoint(actual), index)
                require(z.namelist()[0] == index and len(z.namelist()) == count + 2 and
                        {k+".mp3" for k in keys} | {index, "CREDITS.md"} == set(z.namelist()), name)
                sources(z.read("CREDITS.md").decode(), keys)
                for key, pin, *_ in rows:
                    actual[key] = sha256(z.read(key + ".mp3")).hexdigest()
                    require(actual[key] == pin, key)
    require(actual == {k: t["sha"] for k, t in tracks.items()}, "Audio does not match selection")


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    for field in ("previous", "selection", "output"):
        cli.add_argument(field, type=Path)
    bundle(**vars(cli.parse_args()))
