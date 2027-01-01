"""Build the 2,027-track full v3 bundle from the reviewed v3 and approved additions."""
from hashlib import sha256
from pathlib import Path
from zipfile import ZipFile
import argparse
import io
import json
import re

from pack_reviewed import SOUND, credits, digest, put, require, sources, verify

BASE = "e96321de4770b4e7334c3a81ba649de5f3d23f6605f239ee7d892aad5c6fbf9d"
INDEX = "37fc7ea6c47f954b9a81f3fa5952a245ba357d8e65fdbec56f56654424694639"
COMPONENTS = (("ambience", 3, 14, 16), ("music", 5, 150, 224), ("effects", 7, 1863, 256))


def effects(previous, notice, table, tracks, audio):
    require(sha256(table).hexdigest() == INDEX and len(table) <= 524288, "Unapproved index")
    rows = [s.split("\t") for s in table.decode().splitlines()]
    old = [s.split("\t") for s in previous.read("effects.tsv").decode().splitlines()]
    require(len(old) == 1612 and [r[:3] for r in old] == [r[:3] for r in rows[:len(old)]],
            "Keep the original IDs, order and audio")
    origin = sources(previous.read("CREDITS.md").decode(), {r[0] for r in old})
    buf = io.BytesIO()
    with ZipFile(buf, "w") as out:
        put(out, "effects.tsv", table)
        for i, row in enumerate(rows):
            key = row[0]
            t = tracks[key]
            require(re.fullmatch("[a-z0-9_]+", key) and row[1:] == [
                t["sha"], t["kind"], t["name"], "|".join(t["tags"]), t["cat"],
                str(t["ms"]), t["desc"], t["group"]], key)
            fresh = i >= len(old)
            require(fresh == bool(t.get("fresh")), key)
            filename = key + ".mp3"
            if fresh:
                require(t["kind"] == "shot", key)
                origin[key] = (SOUND, row[3])
                data = (audio / filename).read_bytes()
            else:
                if row[3] != old[i][3]:
                    section, label = origin[key]
                    origin[key] = (section, row[3] + label.removeprefix(old[i][3]))
                data = previous.read(filename)
            require(0 < len(data) <= 10485760 and sha256(data).hexdigest() == row[1], key)
            put(out, filename, data)
        info = credits(notice, "effects", rows, origin)
        require(len(info) <= 131072, "Credits too large")
        put(out, "CREDITS.md", info)
    print("effects.tsv", INDEX, len(table), "ZIP", buf.tell())
    return buf.getvalue()


def bundle(previous, manifest, audio, output):
    require(digest(previous) == BASE, "Expected the reviewed 1,776-track v3")
    selected = json.loads(manifest.read_text(encoding="utf-8"))["tracks"]
    tracks = {t["id"]: t for t in selected}
    require(len(tracks) == len(selected) == len({t["sha"] for t in selected}) == 2027, "Selection")
    table = manifest.with_name("effects.tsv").read_bytes()
    output.mkdir(parents=True, exist_ok=True)
    result = output / "TingMo-Immersive-v3.zip"
    with ZipFile(previous) as source:
        notice = source.read("AUDIO-LICENSE.md")
        name = "TingMo-effects-v7.zip"
        with ZipFile(source.open(name)) as old:
            updated = effects(old, notice, table, tracks, audio)
        with ZipFile(result, "x") as target:
            for part in ("TingMo-ambience-v3.zip", "TingMo-music-v5.zip"):
                put(target, part, source.read(part))
            put(target, name, updated)
            put(target, "AUDIO-LICENSE.md", notice)
    verify(result, tracks, COMPONENTS)
    print(digest(result), result.stat().st_size, result.name)


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    for field in ("previous", "manifest", "audio", "output"):
        cli.add_argument(field, type=Path)
    bundle(**vars(cli.parse_args()))
