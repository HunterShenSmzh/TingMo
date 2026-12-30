"""Bundle the approved 682-track expansion with the three previous offline packs.

Usage: python tools/ambience/pack_expanded.py <previous> <expansion> <destination>

The source ZIPs are never unpacked on disk. MP3s are copied without transcoding.
The printed index digests are the pins used by the Android importer.
"""

import argparse
import csv
import hashlib
import io
from pathlib import Path
import zipfile


PREVIOUS = {
    "ambience": (1, "ccc23d519fdf63731e702fa503c8f2387702fd90db13cc565a513a57380bef2d"),
    "music": (2, "42635f33d9340355ecdbccc5ac0ce4156f318bb61086f188eca9de4cefee0466"),
    "effects": (3, "e743d073bc791ee6638a1503f84a59171cd3c641f6157800fbe191f7c77699d3"),
}
EXPANSION = "0603ee289c8313de53a24a5b99e995bbdea9c87fc12b7b8a74fdb0b52375a6c0"
AMBIENCE = "rain window_rain sea wind forest night".split()
GROUPS = {"基础环境": "ambience", "配乐": "music", "动作": "effects",
          "场景循环": "effects", "情绪短音": "effects"}
EFFECT_KIND = {"场景循环": "loop", "动作": "shot", "情绪短音": "sting"}
EFFECT_CATEGORY = {
    "wx": "古风与武侠", "md": "现代生活", "sf": "科幻与机械", "nt": "环境与自然",
    "dx": "仙术与法宝", "sx": "星际与未来", "rx": "奇幻与日常", "ax": "城邦与军阵",
    "mx": "情绪短音", "nx": "环境与自然", "ux": "城市与起居", "lx": "现代生活",
}
MUSIC_CATEGORY = {"me": "古风与武侠", "mb": "战斗与追逐", "ml": "都市与日常"}
TRACKS = {"ambience": 14, "music": 95, "effects": 1184}
MAX_MIB = {"ambience": 12, "music": 120, "effects": 128}


def digest(data):
    return hashlib.sha256(data).hexdigest()


def check(test, label):
    if not test:
        raise ValueError(label)


def duration_ms(data):
    """Read gapless duration from the 48 kHz MPEG-1 Layer III masters' Info frames."""
    info = data.index(b"Info", 0, 120)
    check(data[info + 4:info + 8] == b"\x00\x00\x00\x0f", "Unexpected MP3 header")
    frames = int.from_bytes(data[info + 8:info + 12], "big")
    padding = int.from_bytes(data[info + 141:info + 144], "big")
    samples = frames * 1152 - (padding >> 12) - (padding & 4095)
    return round(samples / 48)


def previous_rows(group, old):
    if group == "ambience":
        return [[key, digest(old.read(key + ".mp3"))] for key in AMBIENCE]
    rows = []
    for line in old.read(group + ".tsv").decode().splitlines():
        row = line.split("\t")
        key = row[0]
        if group == "effects":
            row += [EFFECT_CATEGORY[key.split("_")[0]], str(duration_ms(old.read(key + ".mp3")))]
        else:
            family = key.split("_")[1] if key.startswith("bg_") else ""
            row.append(MUSIC_CATEGORY.get(family, "通用配乐"))
        rows.append(row)
    return rows


def extra_row(row):
    kind, name = row["类型"], row["名称"]
    fields = [row["编号"], row["MP3_SHA256"]]
    context, category = row["建议情境或动作"], row["分类"]
    ms = round(float(row["时长秒"]) * 1000)
    if kind == "配乐":
        fields += [name, context.replace("｜", "、"), str(round(ms / 1000)), category]
    elif kind in EFFECT_KIND:
        fields += [EFFECT_KIND[kind], name, context.replace("｜", "|"), category, str(ms)]
    return fields


def credits(old, extra):
    lines = [
        old.read("CREDITS.md").decode().rstrip(), "", "## 本版新增素材", "",
        "新增素材保留 48 kHz 双声道 MP3。程序源码许可不涵盖音频。"
        "下表按素材列出来源，其中 [OpenAI Sound](https://openai.com/policies/terms-of-use/) "
        "表示由该服务独立生成。",
    ]
    if any(row["引用旧库编号"] for row in extra.values()):
        lines.append("分层混音引用的音源编号对应上方旧版来源表。")
    lines.append("")
    for row in extra.values():
        ref = row["引用旧库编号"]
        source = row["来源"].split("，")[0]
        lines.append(f"- {row['编号']} · {row['名称']} · {source}" + (f" · 引用 {ref}" if ref else ""))
    return ("\n".join(lines) + "\n").encode()


def emit(archive, name, data):
    info = zipfile.ZipInfo(name)
    info.create_system = 3
    info.external_attr = 0o100644 << 16
    archive.writestr(info, data)


def build(group, old, source, extra, output):
    rows = previous_rows(group, old) + [extra_row(row) for row in extra.values()]
    check(len(rows) == len({r[0] for r in rows}) == TRACKS[group], "Invalid " + group)
    index = "".join("\t".join(row) + "\n" for row in rows).encode()
    check(len(index) <= 256 * 1024, "Oversized index")
    with zipfile.ZipFile(output, "w") as archive:
        emit(archive, group + ".tsv", index)
        for key, expected, *_ in rows:
            filename = key + ".mp3"
            if key in extra:
                row = extra[key]
                data = source.read(row["MP3位置"])
                # All new masters are 320 kbps, 48 kHz joint stereo.
                check(data[:3] == bytes.fromhex("fffbe4") and data[3] >> 6 == 1, key)
                check(abs(duration_ms(data) - float(row["时长秒"]) * 1000) <= 1, key)
            else:
                data = old.read(filename)
            check(0 < len(data) <= 2 * 1024 * 1024 and digest(data) == expected, key)
            emit(archive, filename, data)
        emit(archive, "CREDITS.md", credits(old, extra))
    check(output.stat().st_size <= MAX_MIB[group] * 1024 * 1024, "Oversized package")
    with zipfile.ZipFile(output) as written:
        check(written.testzip() is None and len(written.namelist()) == len(rows) + 2, output.name)
    print(output.name, len(rows), output.stat().st_size, "index", len(index), digest(index))


def main(previous, expansion, destination):
    table = (expansion / "音频目录.tsv").read_bytes()
    check(digest(table) == EXPANSION, "Unexpected expansion index")
    additions = list(csv.DictReader(io.StringIO(table.decode("utf-8-sig")), delimiter="\t"))
    check(len(additions) == len({r["编号"] for r in additions}) == 682, "Incomplete expansion")
    destination.mkdir(parents=True, exist_ok=True)
    checksums = []
    with zipfile.ZipFile(expansion / "听墨新增音频-682条-MP3.zip") as source:
        for group, (version, pin) in PREVIOUS.items():
            raw = (previous / f"TingMo-{group}-v{version}.zip").read_bytes()
            check(digest(raw) == pin, "Unexpected previous " + group)
            extra = {r["编号"]: r for r in additions if GROUPS[r["类型"]] == group}
            output = destination / f"TingMo-{group}-v{version + 1}.zip"
            with zipfile.ZipFile(io.BytesIO(raw)) as old:
                build(group, old, source, extra, output)
            checksums.append(f"{digest(output.read_bytes())}  {output.name}\n")
    (destination / "SHA256SUMS.txt").write_bytes("".join(checksums).encode())


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("previous", type=Path)
    parser.add_argument("expansion", type=Path)
    parser.add_argument("destination", type=Path)
    main(**vars(parser.parse_args()))
