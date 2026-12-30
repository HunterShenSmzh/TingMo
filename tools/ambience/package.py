"""Assemble the two optional offline ZIPs from approved, final MP3s."""

import argparse
import hashlib
from pathlib import Path
import re
import zipfile


ROOT = Path(__file__).resolve().parents[2]
CATALOG = ROOT / "app/src/main/java/cn/tingmo/app/immersion/SoundCatalog.kt"


def build(group: str, source: Path, destination: Path, pins: dict[str, str]) -> None:
    tracks = {}
    for path in sorted(source.glob("*.mp3")):
        data = path.read_bytes()
        if hashlib.sha256(data).hexdigest() != pins.get(path.stem):
            raise ValueError(f"Unapproved audio: {path.name}")
        tracks[path.name] = data
    if set(tracks) != {f"{key}.mp3" for key in pins}:
        raise ValueError(f"Incomplete {group} pack")
    credits = (ROOT / "docs" / f"{group}-credits.md").read_text(encoding="utf-8")
    tracks["CREDITS.md"] = credits.split("## 复现", 1)[0].rstrip().encode("utf-8") + b"\n"
    archive = destination / f"TingMo-{group}-v1.zip"
    with zipfile.ZipFile(archive, "w") as bundle:
        for name, data in tracks.items():
            info = zipfile.ZipInfo(name)
            info.create_system = 3
            info.external_attr = 0o100644 << 16
            bundle.writestr(info, data)
    print(archive.name, archive.stat().st_size, hashlib.sha256(archive.read_bytes()).hexdigest())


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("ambience", type=Path)
    parser.add_argument("music", type=Path)
    parser.add_argument("destination", type=Path)
    args = parser.parse_args()
    args.destination.mkdir(parents=True, exist_ok=True)
    catalog = CATALOG.read_text(encoding="utf-8")
    hashes = dict(re.findall(r'"(\w+)"\s+to\s+"([0-9a-f]{64})"', catalog))
    groups = {"ambience": "rain window_rain sea wind forest night", "music": "calm tense tender"}
    for name, ids in groups.items():
        build(name, getattr(args, name), args.destination, {k: hashes[k] for k in ids.split()})
