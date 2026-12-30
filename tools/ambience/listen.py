"""Build a searchable offline listening page from a verified effects pack."""
import argparse
import base64
from hashlib import sha256
import json
from pathlib import Path
from zipfile import ZipFile

PAGE = """<!doctype html>
<html lang="zh-CN"><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>听墨 · 音效试听</title><style>
*{box-sizing:border-box}body{--bg:#fbf8f3;--ink:#26231e;--line:#e3dcd2;--tone:#973e29;--sub:#70665d;--tint:#f6e6db;background:var(--bg);color:var(--ink);font:16px/1.6 system-ui,"Microsoft YaHei",sans-serif;margin:0 auto;max-width:1000px;padding:32px clamp(15px,4vw,50px) 115px}
@media(prefers-color-scheme:dark){body{--bg:#201d1b;--ink:#f5ede6;--line:#53483f;--tone:#f3ac92;--sub:#c4b4a6;--tint:#4e342b}}
header{display:flex;gap:15px;align-items:center;justify-content:space-between;flex-wrap:wrap}
h1{font-size:clamp(26px,4vw,34px);letter-spacing:1px;margin:0}h1 span{font-weight:400;color:var(--tone);font-family:serif}
button,input,a{font:inherit;color:inherit}input{accent-color:var(--tone)}button{cursor:pointer;border:none;background:transparent;border-radius:15px;padding:9px 15px}
button:hover,button[aria-pressed=true]{background:var(--tint);color:var(--tone)}a{font-size:13px;color:var(--sub);text-underline-offset:4px}
input[type=search]{min-width:180px;flex:1;max-width:340px;background:transparent;border:1px solid var(--line);border-radius:16px;padding:11px 15px}
nav{display:flex;flex-wrap:wrap;gap:2px;font-size:15px;margin:20px 0 15px}
#info,small{font-size:13px;color:var(--sub)}#info{margin-bottom:10px}
article{display:grid;grid-template-columns:minmax(125px,1fr) 1.8fr 90px 75px;align-items:center;border-top:1px solid var(--line);gap:10px;padding:12px 0}
article button{display:flex;align-items:center;gap:10px;text-align:left;padding-left:6px;font-weight:600}
i{font:normal 14px system-ui;color:var(--tone);flex:none;width:34px;line-height:34px;border-radius:50%;background:var(--tint);text-align:center}
article strong{font-size:14px;font-weight:400;color:var(--sub)}article a{text-align:right;padding:6px}article[aria-current=true]{background:var(--tint)}
footer{position:fixed;bottom:0;left:0;right:0;background:var(--bg);border-top:1px solid var(--line);padding:12px 16px env(safe-area-inset-bottom,12px)}
section{display:flex;gap:12px;align-items:center;max-width:880px;margin:auto;padding-bottom:12px}
audio{flex:1;min-width:120px;max-width:100%}footer label{white-space:nowrap;font-size:14px}
@media(max-width:620px){article{grid-template-columns:1fr auto auto;gap:2px 8px;padding:9px 0}article strong{grid-column:1/4;grid-row:2;padding-left:6px;font-size:13px}nav button{font-size:14px;padding:7px 10px}header input[type=search]{max-width:none}section{flex-wrap:wrap;gap:4px}audio{flex-basis:100%;height:40px}section b{flex:1}body{padding-bottom:136px}}
</style>
<header><h1><span>听墨</span>　音效试听</h1><input id="query" type="search" placeholder="搜索音效、动作或作者" aria-label="搜索音效"></header>
<nav id="tabs" aria-label="分类"></nav>
<div id="info" aria-live="polite"></div>
<main id="items"></main>
<footer><section><b id="now">选择音效</b><label><input id="loop" type="checkbox"> 循环</label><audio id="player" controls preload="none"></audio></section></footer>
<script>
const tracks=__TRACKS__;
const byId=id=>document.getElementById(id);
const player=byId('player'),repeat=byId('loop'),list=byId('items'),tabs=byId('tabs'),query=byId('query');
const trial="合成实验",all="全部音效";
const generated=t=>t.license==='OpenAI Sound'||t.topic===trial;
const names=new Set(),duplicates=new Set();
for(const t of tracks){if(names.has(t.name))duplicates.add(t.name);names.add(t.name)}
const title=t=>duplicates.has(t.name)?t.name+' · '+t.topic:t.name;
let selected=all,current;
player.volume=.5;
function el(p,tag,text){const n=document.createElement(tag);n.textContent=text;p.append(n);return n}
function update(){for(const row of list.children){
 const playing=current?.id===row.dataset.id&&!player.paused;
 row.querySelector('i').textContent=playing?"Ⅱ":"▶";
 row.setAttribute("aria-current",playing);
}}
function play(t){if(current!==t){current=t;player.src="data:audio/mpeg;base64,"+t.data;
 byId('now').textContent=title(t);repeat.checked=player.loop=t.kind==='loop'}
 if(player.paused)player.play().catch(()=>byId('now').textContent="播放失败");else player.pause()}
function draw(){
 list.replaceChildren();
 for(const b of tabs.children)b.setAttribute('aria-pressed',b.textContent===selected);
 const q=query.value.toLowerCase().trim();
 const show=tracks.filter(t=>(selected===all?t.topic!==trial:t.topic===selected)&&[t.id,t.topic,t.category,t.author,t.name,t.license,...t.tags].join(' ').toLowerCase().includes(q));
 const count=show.filter(generated).length;
 byId('info').textContent=show.length+' 条　'+(selected===trial?'OpenAI Sound 生成，仅供比较，未收入资源包':
 [count?'OpenAI Sound '+count:'',show.length>count?'CC0 '+(show.length-count):''].filter(Boolean).join(' · '));
 for(const t of show){
 const row=el(list,'article','');row.dataset.id=t.id;
 const btn=el(row,'button','');el(btn,'i','▶');btn.append(title(t));btn.onclick=()=>play(t);
 el(row,'strong',t.tags.length?t.tags.slice(0,3).join(' · '):t.topic);
 const meta=el(row,'small',({loop:'循环',shot:'动作',music:'配乐',sting:'短音'}[t.kind]||'单次')+' '+t.seconds.toFixed(1)+' s');
 if(t.channels)meta.title=(t.channels===2?'立体声':'单声道')+' · '+t.bitrate+' kbps';
 const link=el(row,'a',generated(t)?'使用条款':'来源 ↗');link.href=t.source;link.target='_blank';link.rel='noreferrer noopener';link.title=t.author;
 }
 update()
}
for(const name of [all,...new Set(tracks.map(t=>t.topic))]){const btn=el(tabs,'button',name);btn.onclick=()=>{selected=name;query.value='';draw()}}
repeat.onchange=()=>player.loop=repeat.checked;player.onpause=player.onplay=player.onended=update;query.oninput=draw;draw();
</script></html>"""


def embed(row, audio):
    if sha256(audio).hexdigest() != row["hash"] or not row["source"].startswith("https://"):
        raise ValueError(row["id"])
    return {**row, "data": base64.b64encode(audio).decode("ascii")}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--demos", type=Path)
    args = parser.parse_args()
    rows = json.loads((args.directory / "catalog.json").read_text(encoding="utf8"))
    archives = ("TingMo-effects-v3.zip", "TingMo-effects-v2.zip", "TingMo-effects-v1.zip")
    archive = next((args.directory / name for name in archives if (args.directory / name).exists()), None)
    if archive is None:
        raise FileNotFoundError("Missing effects archive")
    with ZipFile(archive) as pack:
        items = [embed(r, pack.read(r["id"] + ".mp3")) for r in rows]
    if args.demos:
        for row in json.loads((args.demos / "demos.json").read_text(encoding="utf8")):
            if not row["id"].isalnum():
                raise ValueError("Invalid sample ID")
            items.append(embed(row, (args.demos / (row["id"] + ".mp3")).read_bytes()))
    data = json.dumps(items, ensure_ascii=False, separators=(",", ":")).replace("<", "\\u003c")
    (args.directory / "试听.html").write_text(PAGE.replace("__TRACKS__", data), encoding="utf8")
