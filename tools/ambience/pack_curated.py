"""Build additive, deterministic sound packs from the last release and curated local stems."""

import argparse
import hashlib
import json
import re
import shutil
import subprocess
import zipfile
from collections import Counter
from pathlib import Path

BASE = {"effects": "TingMo-effects-v4.zip", "music": "TingMo-music-v3.zip"}
NEXT = {"effects": "TingMo-effects-v5.zip", "music": "TingMo-music-v4.zip"}
AMBIENCE = "TingMo-ambience-v2.zip"
SOUNDS = {
    "弹珠滚动": "硬质光滑珠子，非石块",
    "碎石滚落": "松散石块沿坡滚落",
    "碎石": "砂石破碎散落",
    "铁门": "金属门推开",
    "拍案而起": "手掌重击桌面",
    "茶杯落桌": "小瓷杯轻碰桌面",
    "抽刀": "短刃从鞘中抽出",
    "飞剑弹开": "金属受击反弹",
    "挥剑破空": "剑刃掠风，无撞击",
    "双刃相击": "钢刃相撞，清脆金属声",
    "倒水": "近处液体注入容器",
    "甲胄响动": "金属甲片随身移动",
    "枪响": "单发",
    "步枪点射": "短促点射",
    "铁链响动": "锁链轻晃，非拖行",
    "巨剑坠地": "重刃撞地",
    "重剑坠地": "大剑刺入地面",
    "低频冲击": "沉闷低频，非爆炸",
    "酒馆喧声": "室内酒馆，多人交谈",
    "广场人群": "室外人群远声",
    "重甲行军": "古代军阵，铠甲脚步",
    "远爆": "远景爆炸，闷响",
    "长剑出鞘": "剑刃滑出金属摩擦",
    "剑气掠耳": "剑风近身擦过",
    "门轴吱呀": "老旧铰链摩擦",
    "耳光脆响": "掌击面部",
    "怪物咆哮": "巨兽低吼带回响",
}

# Keep short, concrete action aliases. "准备" alone is intentionally treated as unrealized
# by the offline reader, even though it can also mean preparing a meal.
MORE_TERMS = {
    "qb_e123": ["厨房正忙着做早餐"],
    "wx_parry": ["两把剑撞在一起"],
    "qc_100": ["重物砸在地上", "庞然大物轰然倒地", "巨物倒地"],
    "qg_039": ["扫码付款", "扫码支付", "扫了码付了款"],
    "qh_090": ["防空警笛长鸣"],
}

# The offline reader triggers literally. These phrases must identify a game or interface
# event, not e.g. a locked door that “无法使用”, a paper map, or a discussion of levels.
INTERFACE_TERMS = {
    "qg_001": ["升了一级", "等级提升到了", "等级提升了", "升级提示响起"],
    "qg_002": ["拾取了道具", "捡取道具", "拾取了装备"],
    "qg_003": ["打开背包界面", "调出物品栏", "点开了背包"],
    "qg_004": ["操作无效", "系统提示无法使用", "弹出错误提示"],
    "qg_005": ["点击接受任务", "接取了任务", "系统发布任务"],
    "qg_006": ["弹出任务完成", "任务已完成", "任务完成提示"],
    "qg_007": ["任务已更新", "任务目标更新"],
    "qg_008": ["任务超时", "任务已过期"],
    "qg_011": ["点击穿戴", "装备上了新", "穿戴成功"],
    "qg_012": ["装备强化成功", "强化等级提高"],
    "qg_014": ["合成成功", "道具合成完毕"],
    "qg_018": ["关闭面板", "关掉弹窗", "关闭对话框"],
    "qg_022": ["进入中毒状态", "中毒图标亮起"],
    "qg_024": ["移除负面状态", "负面状态解除"],
    "qg_026": ["技能冷却中", "技能还在冷却"],
    "qg_030": ["打开小地图", "调出地图"],
    "qg_031": ["标记地图位置", "标记坐标"],
    "qg_033": ["传送倒计时", "传送读条"],
    "qg_034": ["进入副本", "进入地下城副本"],
    "qg_035": ["收到组队邀请", "发来组队邀请"],
    "qg_038": ["交易窗口关闭", "交易成功提示"],
    "qg_044": ["服务器连接中断", "与服务器失去连接"],
    "qg_045": ["掉落了一件装备", "掉落物品"],
    "qg_049": ["十连抽", "连续抽卡"],
}


def digest(data):
    return hashlib.sha256(data).hexdigest()


def put(archive, name, content):
    info = zipfile.ZipInfo(name)
    info.create_system = 3
    info.external_attr = 0o100644 << 16
    archive.writestr(info, content)


def source_rows(root):
    for group in ["impact", "battle", "beds", "music"]:
        folder = root / group
        for item in json.loads((folder / "manifest.json").read_text(encoding="utf-8-sig")):
            key = item["id"]
            assert re.fullmatch(r"(?:bg_q|q[cfbwhgvt])_[a-z0-9_]{1,45}", key), key
            yield item, folder / (key + ".mp3")


def describe(name, tags, category):
    if name in SOUNDS:
        return SOUNDS[name]
    # These are reviewed search aliases, never inferred dialogue or a fabricated acoustic property.
    return next((word for word in tags if 3 <= len(word) <= 12 and name not in word), category)


def mp3_duration(path):
    raw = subprocess.check_output([
        "ffmpeg", "-v", "error", "-xerror", "-threads", "1", "-i", str(path),
        "-f", "s16le", "-ar", "48000", "-ac", "2", "-c:a", "pcm_s16le", "-threads", "1", "-",
    ])
    return round(len(raw) / 192)


def build(kind, base, entries, target):
    index = kind + ".tsv"
    music = kind == "music"
    used = set()
    rows, files = [], {}
    groups = {i["family"]: i["description"] for i, _ in entries if i["id"].startswith("qv_")}
    with zipfile.ZipFile(base / BASE[kind]) as archive:
        for row in archive.read(index).decode().splitlines():
            fields = row.split("\t")
            key, sha = fields[:2]
            files[key] = archive.read(key + ".mp3")
            assert digest(files[key]) == sha
            if not music:
                _, _, _, name, tags, category, _ = fields
                original = tags.split("|")
                fields[4] = "|".join(dict.fromkeys(original + MORE_TERMS.get(key, [])))
                used.update(fields[4].split("|"))
                group = name if name in groups else ""
                fields += [groups.get(name) or describe(name, tags.split("|"), category), group]
            rows.append(fields)
        credits = archive.read("CREDITS.md") if "CREDITS.md" in archive.namelist() else b""
    for item, path in entries:
        if (item["kind"] == "music") != music:
            continue
        key, name = item["id"], item["name"].strip()
        assert key not in files and 1 <= len(name) <= 32
        data = path.read_bytes()
        if item.get("sha256"):
            assert digest(data) == item["sha256"]
        files[key] = data
        fields = [key, digest(data)]
        category = item["category"].strip()
        tags = list(dict.fromkeys(s.strip() for s in item["tags"] if 2 <= len(s.strip()) <= 64))
        if music:
            duration = int(item["seconds"])
            assert 5 <= duration <= 240
            fields += [name, "、".join(tags[:4]) or category, str(duration), category]
        else:
            ms = item.get("durationMs") or mp3_duration(path)
            assert 1 <= ms <= 120000
            group = item.get("family", "") if item["kind"] == "shot" else ""
            # Only interchangeable takes receive a shared non-empty group.
            if not key.startswith("qv_") and group:
                group = category[:8] + "·" + group[:15]
            terms = dict.fromkeys(INTERFACE_TERMS.get(key, tags) + MORE_TERMS.get(key, []))
            words = [t for t in terms if t not in used and t != "厨房准备早餐"]
            if not words and not group and name not in used:
                words = [name]
            assert words or group, (key, name, tags)
            used.update(words)
            info = SOUNDS.get(name, item["description"].strip())
            assert 1 <= len(info) <= 48 and "|" not in info
            fields += [item["kind"], name, "|".join(words), category, str(ms), info, group]
        assert all(not re.search(r"[\t\r\n]", v) for v in fields)
        rows.append(fields)
    assert len(set(row[1] for row in rows)) == len(rows)
    if music:
        assert len({r[2] for r in rows}) == len(rows)
    else:
        counts = Counter(r[2] for r in rows)
        print(counts, "alternate groups", sum(n > 1 for n in Counter(r[8] for r in rows if r[8]).values()))
        assert counts["shot"] >= 1500 and counts["loop"] >= 186 and counts["sting"] >= 120
    encoded = "".join("\t".join(r) + "\n" for r in rows).encode()
    assert len(encoded) <= 512 * 1024
    notice = "\n\n本版追加的原创素材使用 OpenAI Sound 生成，经选段、剪辑和音量调整。\nhttps://openai.com/policies/terms-of-use/\n"
    credits += notice.encode()
    assert len(credits) <= (65536 if music else 131072)
    output = target / NEXT[kind]
    with zipfile.ZipFile(output, "w") as archive:
        put(archive, index, encoded)
        for key, data in files.items():
            assert 0 < len(data) <= 10 * 1024 * 1024
            put(archive, key + ".mp3", data)
        put(archive, "CREDITS.md", credits)
    with zipfile.ZipFile(output) as archive:
        assert archive.testzip() is None
    assert output.stat().st_size <= (224 if music else 256) * 1024 * 1024
    print(kind, len(rows), len(encoded), digest(encoded), output.stat().st_size, flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for key in ("base", "sources", "target"):
        parser.add_argument(key, type=Path)
    args = parser.parse_args()
    entries = list(source_rows(args.sources))
    args.target.mkdir(parents=True, exist_ok=True)
    assert args.base.resolve() != args.target.resolve()
    for kind in NEXT:
        build(kind, args.base, entries, args.target)
    shutil.copyfile(args.base / AMBIENCE, args.target / AMBIENCE)
    with (args.target / "SHA256SUMS.txt").open("w", encoding="utf-8", newline="\n") as sums:
        for filename in [AMBIENCE, *NEXT.values()]:
            sums.write(digest((args.target / filename).read_bytes()) + "  " + filename + "\n")


if __name__ == "__main__":
    main()
