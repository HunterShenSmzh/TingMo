'use strict'
const $ = id => document.getElementById(id)
const catalog = JSON.parse($('manifest').textContent)
const tracks = catalog.tracks
const ids = new Map(tracks.map(t => [t.id, t]))
const prefix = 'tingmo.review.1.' + catalog.bundle
const labels = ['未判定','通过','需调整','淘汰','待定']
const colors = ['','#39845e','#d69740','#d56c57','#9881ba']
const kinds = {shot:'动作音效',loop:'场景循环',sting:'情绪短音',ambience:'环境音',music:'背景音乐'}
const scopes = {all:'全部声音',...kinds,person:'角色人声',originalVoice:'原版人声',sigh:'本次重录'}
const filters = {all:'全部状态',pending:'未判定',unheard:'未听完',heard:'已听完',ok:'通过',fix:'需调整',drop:'淘汰',later:'待定',notes:'有备注'}
const icons = {
  all:'M3 3h7v7H3zM14 3h7v7h-7zM3 14h7v7H3zM14 14h7v7h-7z',
  shot:'M3 10v4M7.5 6v12M12 3v18M16.5 7v10M21 10v4',
  loop:'M3 8c3 0 3-3 6-3s3 3 6 3 3-3 6-3M3 14c3 0 3-3 6-3s3 3 6 3 3-3 6-3M3 20c3 0 3-3 6-3s3 3 6 3 3-3 6-3',
  sting:'M12 2c.4 6.4 2.4 9.2 9 10-6.6.8-8.6 3.6-9 10-.4-6.4-2.4-9.2-9-10 6.6-.8 8.6-3.6 9-10ZM4 2v4M2 4h4',
  music:'M9 18V6l12-3v12M9 18a3.5 3 0 1 1-7 0 3.5 3 0 0 1 7 0M21 15a3.5 3 0 1 1-7 0 3.5 3 0 0 1 7 0',
  ambience:'M4 21c0-7 6-15 16-18 0 12-2 18-12 15M3 21l11-11',
  person:'M12 14a4 4 0 0 0 4-4V6a4 4 0 1 0-8 0v4a4 4 0 0 0 4 4ZM5 10a7 7 0 0 0 14 0M12 17v4M9 21h6',
  originalVoice:'M4 5h16v14H4zM7 12h1M10 9v6M13 7v10M16 10v4',
  sigh:'M20 7a9 9 0 1 1-3-3M20 2v5h-5M12 7v6l3 2',
  headphones:'M3 17v-5a9 9 0 0 1 18 0v5M3 13h4v7H5a2 2 0 0 1-2-2ZM21 13h-4v7h2a2 2 0 0 0 2-2Z',
  keys:'M2 5h20v14H2zM5 9h.5M9 9h.5M13 9h.5M17 9h.5M5 12h.5M9 12h.5M13 12h.5M17 12h.5M8 15h8',
  download:'M12 3v12M7 10l5 5 5-5M4 15v5h16v-5',
  folder:'M3 6a2 2 0 0 1 2-2h5l2 3h7a2 2 0 0 1 2 2v10H3zM3 10h18',
  x:'M6 6l12 12M18 6 6 18',right:'M9 6l6 6-6 6',left:'M15 6l-6 6 6 6',
  info:'M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0ZM12 11v5M12 8h.01',
  replay:'M4 9a8.5 8.5 0 1 1-.4 5M4 4v5h5',
  prev:'M6 5v14M19 5 8 12l11 7z',next:'M18 5v14M5 5l11 7-11 7z',
  play:'M7 4.5v15l12-7.5z',pause:'M6 5h4v14H6zM14 5h4v14h-4z',
  volume:'M3 9h4l5-4v14l-5-4H3zM16 8a6 6 0 0 1 0 8M19 5a10 10 0 0 1 0 14',
  mute:'M3 9h4l5-4v14l-5-4H3zM16 9l6 6M22 9l-6 6',
  repeat:'M17 2l4 4-4 4M3 11V9a3 3 0 0 1 3-3h15M7 22l-4-4 4-4M21 13v2a3 3 0 0 1-3 3H3',
  sequence:'M3 5h17M3 11h9M3 17h8M16 10l6 5-6 5z',
  undo:'M9 5l-6 6 6 6M3 11h11a6 6 0 0 1 6 6v2',
  pen:'M4 16 16 4a2 2 0 0 1 3 0l1 1a2 2 0 0 1 0 3L8 20l-5 1zM14 6l4 4',
  search:'M17 10a7 7 0 1 1-14 0 7 7 0 1 1 14 0ZM15 15l6 6',
  skip:'M5 12h14M13 6l6 6-6 6',
  ok:'M4 12l5 5L20 6',fix:'M5 4h14l-4 5 4 5H5M5 4v17',
  drop:'M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0ZM6 6l12 12',
  later:'M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0ZM12 7v5l3 2',
}
function icon(name) {
  const fill = ['play','pause','prev','next'].includes(name) ? 'currentColor' : 'none'
  return '<svg class="icon" aria-hidden="true" viewBox="0 0 24 24" stroke="currentColor" fill="'+fill+'" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="'+icons[name]+'"/></svg>'
}
document.querySelectorAll('[data-icon]').forEach(b=> b.innerHTML=icon(b.dataset.icon))
$('loop').firstElementChild.innerHTML=icon('repeat')
const groupNames = new Map()
for(const [idx,t] of tracks.entries()) {
  t.idx=idx
  t.person=/^qv_\d{3}_[mf][cjame]_[12]$/.test(t.id)
  t.sigh=t.person&&/^qv_(084|184|024)_/.test(t.id)
  t.query=[t.id,'#'+String(idx+1).padStart(4,'0'),t.cat,kinds[t.kind],t.name,t.desc,t.group,...t.tags].join(' ').toLowerCase()
  if(t.group) groupNames.set(t.group, (groupNames.get(t.group)||0)+1)
}
const media=$('audio'), list=$('list'), dlg=$('popup')
const format=n=>n.toLocaleString('en-US')
const two=n=>String(n).padStart(2,'0')
const clock=ms=>ms<10000?(ms/1000).toFixed(2)+' 秒':Math.floor(ms/60000)+':'+two(Math.floor(ms/1000)%60)
function lengthLabel(ms){
  const s=Math.round(ms/1000), m=Math.floor(s/60)
  if(m>=60) return Math.floor(m/60)+' 小时 '+m%60+' 分'
  return m ? m+' 分 '+s%60+' 秒' : s+' 秒'
}
function make(tag,cls='',value=''){
  const node=document.createElement(tag)
  node.className=cls;node.textContent=value
  return node
}
function button(body,fn,cls='btn'){
  const b=make('button',cls,body);b.onclick=fn;return b
}
let toastTimer
function tip(msg){
  clearTimeout(toastTimer)
  $('toast').textContent=msg;$('toast').hidden=false
  toastTimer=setTimeout(()=>$('toast').hidden=true,2400)
}
function read(key){
  try{return JSON.parse(localStorage.getItem(key)||'null')}catch{return null}
}
let warned=false
function write(key,value) {
  try { localStorage.setItem(key,JSON.stringify(value));return true }
  catch {
    if(!warned){
      warned=true;$('saved').classList.add('warn');$('saved').textContent='未保存'
      $('saveWarning').hidden=false;$('saveWarning').textContent='浏览器未能保存进度。离开前请用「进度管理」下载备份。'
    }
    return false
  }
}
const historyKey=prefix+'.state'
const prefs=read(historyKey)||{}
const records=new Map()
const blank=()=>({rating:0,note:'',heard:false,parts:[]})
function cleanEntry(input) {
  if(!input || ![0,1,2,3,4].includes(input.rating) || typeof input.note!=='string' ||
    input.note.length>500 || typeof input.heard!=='boolean'|| !Array.isArray(input.parts) ||
    !input.parts.every(p=>Array.isArray(p)&&p.length===2&&p.every(Number.isFinite)&&p[0]>=0&&p[1]>=p[0]&&p[1]<=3600000)) return null
  return {rating:input.rating,note:input.note,heard:input.heard,parts:input.parts}
}
for(const t of tracks) {
  records.set(t.id,cleanEntry(read(prefix+'.'+t.id))||blank())
}
const rec=t=>records.get(t.id)
let scope=Object.hasOwn(scopes,prefs.scope)?prefs.scope:'all'
let filter=Object.hasOwn(filters,prefs.filter)?prefs.filter:'all'
let topic=prefs.topic||'', search=prefs.search||''
let current=ids.get(prefs.current)||null, view=[], page=0, autoTimer, saveTimer
let ready=false, loop=!!prefs.loop, auto=!loop&&!!prefs.auto
let changeId=0, anim=0, lastSavedAt=0, resumeAt=prefs.position||0
let undoStack=[]
const pageSize=60
function state(){
  return {scope,filter,topic,search,current:current?.id||'',position:current&&!media.ended?(media.currentTime||resumeAt):0,
    volume:media.volume,muted:media.muted,advance:$('advance').checked,loop,auto}
}
function saveState(){
  if(!ready) return
  if(write(historyKey,state())&&!warned)$('saved').textContent='本机已保存'
}
function storeEntry(t) {
  write(prefix+'.'+t.id,rec(t))
}
function inScope(t,k=scope){
  return k==='all'||k===t.kind||t[k]===true
}
function matches(t,key=filter){
  const r=rec(t)
  switch(key) {
    case 'all':return true
    case 'pending':return !r.rating
    case 'unheard':return !r.heard
    case 'heard':return r.heard
    case 'notes':return !!r.note.trim()
    default:return ['','ok','fix','drop','later'][r.rating]===key
  }
}
function filtered(){
  const words=search.toLowerCase().split(/\s+/).filter(Boolean)
  return tracks.filter(t=>inScope(t)&&(!topic||topic===t.cat)&&matches(t)&&
    words.every(w=>/^#\d+$/.test(w)?+w.slice(1)===t.idx+1:t.query.includes(w)||rec(t).note.toLowerCase().includes(w)))
}
function stats(source=tracks){
  const counts=[0,0,0,0,0]
  let ms=0,heard=0,noted=0
  for(const t of source){
    const r=rec(t);counts[r.rating]++;if(r.heard)heard++
    if(r.note.trim())noted++
    ms+=t.ms
  }
  return {counts,ms,heard,noted,graded:source.length-counts[0]}
}
function progress(){
  const {counts,graded,heard}=stats()
  $('judged').textContent=format(graded)
  $('total').textContent='/ '+format(tracks.length)+' 已判定'
  $('percent').textContent=(graded===tracks.length?100:Math.floor(graded*100/tracks.length))+'%'
  $('heard').textContent='已听完 '+format(heard)+' / '+format(tracks.length)
  $('moreProgress').textContent='已判定 '+format(graded)+' · 已听完 '+format(heard)
  $('meter').replaceChildren()
  for(let k=1;k<=4;k++){
    const bar=make('i');bar.style.background=colors[k];bar.style.width=counts[k]*100/tracks.length+'%'
    $('meter').append(bar)
  }
}

for(const [s,name] of Object.entries(scopes)){
  const b=button('',()=>setScope(s),'')
  const count=format(tracks.filter(t=>inScope(t,s)).length)
  b.dataset.scope=s;b.innerHTML=icon(s);b.append(document.createTextNode(name),make('small','',count))
  $(['person','originalVoice','sigh'].includes(s)?'groups':'collections').append(b)
  $('collection').add(new Option(name+' · '+count,s))
}
for(const [k,name] of Object.entries(filters))$('filter').add(new Option(name,k))
$('advance').checked=prefs.advance!==false
$('search').value=search
media.volume=Number.isFinite(prefs.volume)?Math.min(1,Math.max(0,prefs.volume)):.6
media.muted=!!prefs.muted
function options(){
  $('collection').value=scope;$('scope').textContent=scopes[scope]
  document.querySelectorAll('[data-scope]').forEach(b=>b.setAttribute('aria-pressed',b.dataset.scope===scope))
  const categories=new Map()
  for(const t of tracks.filter(t=>inScope(t))) categories.set(t.cat,(categories.get(t.cat)||0)+1)
  $('topic').replaceChildren(new Option('全部子类',''))
  for(const [k,n] of categories)$('topic').add(new Option(k+' · '+n,k))
  if(!categories.has(topic))topic=''
  $('topic').value=topic;$('filter').value=filter;$('search').value=search
  $('topic').disabled=categories.size<2
}
function setScope(s){
  scope=s;topic='';filter='all';search=''
  options();refilter()
}
function setFilter(k,global=false){
  if(global){scope='all';topic='';search=''}
  filter=k;options();refilter()
}
$('collection').onchange=e=>setScope(e.target.value)
$('topic').onchange=e=>{topic=e.target.value;refilter()}
$('filter').onchange=e=>setFilter(e.target.value)
$('search').oninput=e=>{search=e.target.value;refilter()}
$('missed').onclick=()=>setFilter('unheard',true)
const rowNodes=new Map()
function row(t){
  const b=button('',()=>current===t?toggle():select(t,true),'row')
  b.setAttribute('aria-label',t.name+'，'+kinds[t.kind]+'，'+labels[rec(t).rating])
  b.dataset.track=t.id;b.title=t.name+' · '+t.id+(rec(t).note?'\n'+rec(t).note:'')
  const n=make('span','itemno'), name=make('span','tname'), duration=make('span','timing',clock(t.ms))
  n.textContent=t.idx+1;name.append(make('b','',t.name))
  if(rec(t).note)name.append(make('small','',rec(t).note))
  if(rec(t).heard) {
    const mark=make('i');mark.innerHTML=icon('headphones');mark.title='已听完';duration.append(mark)
  }
  const stamp=make('span','chip status'+rec(t).rating,labels[rec(t).rating])
  const kind=make('span','cell',scope==='all'?kinds[t.kind]+' · '+t.cat:t.cat)
  b.append(n,name,kind,duration,stamp)
  rowNodes.set(t.id,b)
  return b
}
function highlight(scroll=false){
  for(const [id,node] of rowNodes){
    const active=id===current?.id
    node.setAttribute('aria-current',active)
    if(active)node.firstChild.innerHTML=icon(media.paused?'play':'shot')
    else node.firstChild.textContent=ids.get(id).idx+1
    if(active&&scroll){
      const box=node.getBoundingClientRect(),bound=list.getBoundingClientRect()
      if(box.bottom>bound.bottom)list.scrollTop+=box.bottom-bound.bottom
      if(box.top<bound.top)list.scrollTop-=bound.top-box.top
    }
  }
}
function drawPage(locate=false,reset=false){
  const pos=view.indexOf(current)
  if(locate&&pos>=0)page=Math.floor(pos/pageSize)
  const pages=Math.ceil(view.length/pageSize)
  page=Math.max(0,Math.min(page,pages-1))
  const offset=page*pageSize, items=view.slice(offset,offset+pageSize)
  const scroll=reset?0:list.scrollTop
  rowNodes.clear()
  list.replaceChildren(...items.map(row))
  if(!items.length){
    const empty=make('div','empty','没有符合条件的声音。')
    empty.append(button('查看全部',()=>setScope('all'),'btn'));list.append(empty)
  }
  list.scrollTop=scroll;highlight(locate)
  const st=stats(view)
  $('scopeCount').textContent=format(view.length)+' 条 · '+lengthLabel(st.ms)
  $('summary').textContent='已判定 '+format(st.graded)+' / '+format(view.length)+'　·　已听完 '+format(st.heard)
  $('page').textContent=(pages?page+1:0)+' / '+pages
  $('before').disabled=page===0;$('after').disabled=page>=pages-1
  $('resume').disabled=st.counts[0]===0
  $('prev').disabled=!neighbor(-1);$('next').disabled=!neighbor(1)
}
$('before').onclick=()=>{page--;drawPage(false,true)}
$('after').onclick=()=>{page++;drawPage(false,true)}
function neighbor(dir,from=current){
  if(!from)return null
  const i=view.indexOf(from)
  if(i>=0)return view[i+dir]
  if(dir===1)return view.find(t=>t.idx>from.idx)
  for(let n=view.length-1;n>=0;n--)if(view[n].idx<from.idx)return view[n]
}
function refresh(){
  view=filtered()
  drawPage(true);progress();info();saveState()
}
function refilter(){
  cancelNext()
  const last=current
  view=filtered();page=0
  if(!view.includes(last))select(view[0]||null,false)
  else{drawPage(true,true);info();saveState()}
}
function step(dir){
  const next=neighbor(dir)
  if(next)select(next,true)
  else tip(dir>0?'已到当前列表末尾':'已是第一条')
}
$('prev').onclick=()=>step(-1);$('next').onclick=()=>step(1)
$('resume').onclick=()=>{
  const next=view.find(t=>t.idx>(current?.idx??-1)&&!rec(t).rating)||view.find(t=>!rec(t).rating)
  if(next)select(next,true)
}
function info(){
  const t=current
  $('title').textContent=t?.name||'当前列表为空'
  $('badge').textContent=t?kinds[t.kind]:'无匹配'
  $('category').textContent=t?.cat||''
  $('number').textContent=t?'#'+String(t.idx+1).padStart(4,'0'):'—'
  $('identity').textContent=t?.id||''
  $('complete').textContent=t&&rec(t).heard?'已听完':''
  $('context').textContent=t?[t.desc,t.tags.slice(0,4).join(' / ')].filter(Boolean).join('　·　')||
    (t.sigh?'本次重录 · 对白后的自然反应':t.person?'按人物声线匹配':t.group||t.cat):'更换筛选条件或清空搜索即可继续。'
  $('context').title=t?.tags.join(' · ')||''
  for(const k of ['note','toggle','seek','replay','details'])$(k).disabled=!t
  for(const b of $('ratings').children){
    b.disabled=!t;b.setAttribute('aria-pressed',!!t&&rec(t).rating===+b.dataset.rating)
  }
  $('noteFlag').textContent=t&&rec(t).note?'已备注':''
  $('reset').hidden=!t||!rec(t).rating
  $('undo').disabled=!undoStack.length
}
function mark(n,advance=$('advance').checked){
  if(!current)return
  cancelNext()
  const entry=rec(current), next=neighbor(1)
  if(entry.rating!==n){
    undoStack.push({id:current.id,rating:entry.rating})
    if(undoStack.length>100)undoStack.shift()
    entry.rating=n;storeEntry(current)
  }
  if(advance){
    const message=current.name+' · '+labels[n]
    view=filtered()
    const target=next&&view.includes(next)?next:neighbor(1)
    if(target){select(target,true);progress();return}
    tip(message+'，已到列表末尾')
  }
  refresh()
}
for(const [i,name] of ['ok','fix','drop','later'].entries()){
  const n=i+1,b=button('',()=>mark(n),'status'+n)
  b.dataset.rating=n;b.innerHTML=icon(name);b.append(document.createTextNode(labels[n]),make('span','key',n))
  b.setAttribute('aria-label',labels[n]);$('ratings').append(b)
}
function undo(){
  const last=undoStack.pop()
  if(!last)return
  const t=ids.get(last.id)
  rec(t).rating=last.rating;storeEntry(t)
  view=filtered()
  if(!view.includes(t)){scope='all';topic='';filter='all';search='';options();view=filtered()}
  progress();select(t,false);tip('已撤销 · '+t.name)
}
$('reset').onclick=()=>mark(0,false);$('undo').onclick=undo
$('advance').onchange=saveState
$('note').onfocus=()=>cancelNext()
$('note').oninput=()=>{
  if(!current)return
  rec(current).note=$('note').value
  storeEntry(current);cancelNext()
  $('noteFlag').textContent=rec(current).note?'已备注':''
  // A redraw on blur would replace the row under the pointer before its click.
  if(search||filter==='notes')refresh()
  else {
    const node=rowNodes.get(current.id)
    if(node){node.replaceWith(row(current));highlight()}
  }
}

function cancelNext(){
  clearTimeout(autoTimer)
}
function setModes(){
  $('loop').setAttribute('aria-pressed',loop)
  $('auto').setAttribute('aria-pressed',auto)
}
$('loop').onclick=()=>{cancelNext();loop=!loop;if(loop)auto=false;setModes();saveState()}
$('auto').onclick=()=>{cancelNext();auto=!auto;if(auto)loop=false;setModes();saveState()}
function volume(){
  $('mute').innerHTML=icon(media.muted||media.volume===0?'mute':'volume')
  $('volume').value=Math.round(media.volume*100)
  $('volume').title=media.muted?'静音':'音量 '+$('volume').value+'%'
  saveState()
}
function adjustVolume(level,muted){
  const audible=level>0&&!muted
  if(!audible&&rangesActive){capture();rangesActive=false}
  media.volume=level;media.muted=muted
  if(audible&&!rangesActive&&current&&!media.paused)select(current,true,media.currentTime)
  volume()
}
$('volume').oninput=e=>adjustVolume(Number(e.target.value)/100,false)
$('mute').onclick=()=>adjustVolume(media.volume||.5,media.volume>0&&!media.muted)
const canvas=$('wave'), ctx=canvas.getContext('2d')
let waveform=null
function resize(){
  const ratio=Math.min(2,window.devicePixelRatio||1)
  const w=canvas.width=Math.round(canvas.clientWidth*ratio)
  const h=canvas.height=Math.round(canvas.clientHeight*ratio)
  waveform=new Path2D()
  const vals=current?.wave
  if(vals){
    const n=Math.min(vals.length,Math.max(1,Math.floor(canvas.clientWidth/3)))
    const spacing=w/n
    for(let i=0;i<n;i++){
      const height=Math.max(2*ratio,h*Math.max(...vals.slice(Math.floor(i*vals.length/n),Math.floor((i+1)*vals.length/n)))/105)
      waveform.rect(i*spacing+spacing*.18,(h-height)/2,spacing*.64,height)
    }
  }
  paint()
}
function duration(){
  return Number.isFinite(media.duration)&&media.duration>0 ? media.duration : (current?.ms||0)/1000
}
function paint(){
  const total=duration(),pos=Math.min(total,media.currentTime||0)
  const pct=total?Math.min(1,pos/total):0
  $('elapsed').textContent=clock(pos*1000)
  $('duration').textContent=clock(total*1000)
  $('marker').style.left=(pct*100)+'%'
  $('seek').value=Math.round(pct*1000)
  ctx.clearRect(0,0,canvas.width,canvas.height)
  ctx.fillStyle='#a5ccc2';ctx.fill(waveform)
  if(pct>0){
    ctx.save();ctx.beginPath();ctx.rect(0,0,pct*canvas.width,canvas.height);ctx.clip()
    ctx.fillStyle='#f6bf80';ctx.fill(waveform);ctx.restore()
  }
}
new ResizeObserver(resize).observe(canvas)
function tick(){
  paint()
  if(!media.paused&&!media.ended)anim=requestAnimationFrame(tick)
}
$('seek').oninput=e=>{
  if(!current||media.readyState<1)return
  cancelNext();resumeAt=0
  media.currentTime=duration()*Number(e.target.value)/1000
  paint()
}
// Merge actual audible ranges, including partial plays across sessions. A seek to the end
// or a background autoplay muted by the reviewer must not count as a full listen.
let rangesActive=true
function capture(update=true){
  if(!current||!Number.isFinite(media.duration)||!rangesActive)return
  const r=rec(current)
  if(r.heard||!media.played.length)return
  const pieces=r.parts.slice()
  for(let i=0;i<media.played.length;i++){
    pieces.push([Math.round(media.played.start(i)*1000),Math.round(media.played.end(i)*1000)])
  }
  pieces.sort((a,b)=>a[0]-b[0])
  const merged=[]
  for(const p of pieces){
    const prev=merged.at(-1)
    if(prev&&p[0]<=prev[1]+8)prev[1]=Math.max(prev[1],p[1])
    else merged.push(p.slice())
  }
  const ms=media.duration*1000
  const played=merged.reduce((n,p)=>n+p[1]-p[0],0)
  const heard=played>=ms-Math.min(90,ms*.04)
  r.heard=heard;r.parts=heard?[]:merged
  storeEntry(current)
  if(heard&&update)refresh()
}
function captureBeforeSwitch(){
  cancelNext();cancelAnimationFrame(anim)
  media.pause()
  capture(false)
}
function select(t,playNow=false,offset=0){
  changeId++
  captureBeforeSwitch()
  current=t;resumeAt=Number.isFinite(offset)?offset:0
  $('error').hidden=true
  $('note').value=t?rec(t).note:''
  if(t)media.src='audio/'+t.id+'.mp3'
  else media.removeAttribute('src')
  rangesActive=!media.muted&&media.volume>0
  media.load()
  $('toggle').innerHTML=icon('play')
  view=filtered()
  const oldPage=page
  drawPage(true)
  if(oldPage!==page){list.scrollTop=0;highlight(true)}
  info();progress();resize();saveState()
  if(t&&playNow)play()
}
function fail(msg){
  cancelNext();$('error').textContent=msg;$('error').hidden=false
}
function play(restart=false){
  if(!current)return
  cancelNext();$('error').hidden=true
  if(restart||media.ended){resumeAt=0;media.currentTime=0}
  if(!rangesActive&&!media.muted&&media.volume>0){
    select(current,true,restart?0:media.currentTime)
    return
  }
  const token=changeId
  media.play().catch(e=>{
    if(token===changeId&&e.name!=='AbortError')fail(e.name==='NotAllowedError'?'点击播放即可开始试听':'播放失败，请检查页面旁 audio 目录下的 '+current.id+'.mp3')
  })
}
function toggle(){
  cancelNext()
  if(media.paused)play()
  else media.pause()
}
$('toggle').onclick=toggle;$('replay').onclick=()=>play(true)
media.onloadedmetadata=()=>{
  if(resumeAt>0&&resumeAt<duration())media.currentTime=resumeAt
  resumeAt=0;paint()
}
media.onplay=()=>{
  $('toggle').innerHTML=icon('pause');highlight()
  cancelAnimationFrame(anim);tick()
}
media.onpause=()=>{
  if(!media.paused)return
  cancelAnimationFrame(anim);$('toggle').innerHTML=icon('play')
  if(!media.ended){capture();saveState()}
  highlight();paint()
}
media.ontimeupdate=()=>{
  if(!media.paused&&Date.now()-lastSavedAt>1500){
    lastSavedAt=Date.now();capture();saveState()
  }
}
media.onended=()=>{
  if(!current||!media.ended)return
  capture();saveState();paint()
  if(document.activeElement===$('note')||dlg.open)return
  if(loop){play(true);return}
  if(!auto)return
  const token=changeId
  autoTimer=setTimeout(()=>{
    if(token!==changeId||dlg.open||document.activeElement===$('note'))return
    if(neighbor(1))step(1)
    else tip('已播完当前列表')
  },900)
}
function persist(){
  capture(false);saveState()
}
window.addEventListener('pagehide',persist)
document.addEventListener('visibilitychange',()=>{if(document.hidden)persist()})

function modal(title){
  cancelNext();media.pause()
  $('dialogTitle').textContent=title
  $('inside').replaceChildren()
  if(!dlg.open)dlg.showModal()
  return $('inside')
}
$('close').onclick=()=>dlg.close()
function detailLine(container,left,right){
  const row=make('div','split')
  row.append(make('span','',left),make('strong','',right));container.append(row)
}
$('details').onclick=()=>{
  if(!current)return
  const t=current,body=modal(t.name)
  body.append(make('p','',t.id+'　·　'+kinds[t.kind]+'　·　'+t.cat+'　·　'+clock(t.ms)))
  if(t.desc)body.append(make('p','',t.desc))
  if(t.tags.length)body.append(make('p','',(t.kind==='music'?'适用情绪　':'触发词　')+t.tags.join('、')))
  if(t.sigh)body.append(make('p','','本次重录，取自对白后的自然反应。'))
  if(t.group&&groupNames.get(t.group)>1){
    body.append(make('p','','同组录音'))
    for(const x of tracks.filter(k=>k.group===t.group))body.append(button(x.name,()=>{dlg.close();select(x,true)}))
  }
  const download=make('a','btn','保存此条 MP3')
  download.href='audio/'+t.id+'.mp3';download.download=t.id+'.mp3'
  body.append(make('p'),download)
}
const tag=()=>new Date().toISOString().slice(0,19).replaceAll(':','-')
function download(file,body,type){
  const url=URL.createObjectURL(new Blob([body],{type}))
  const a=document.createElement('a');a.href=url;a.download=file
  document.body.append(a);a.click();a.remove()
  setTimeout(()=>URL.revokeObjectURL(url),30000)
}
function csvField(v){
  let s=String(v)
  if(/^\s*[=+@-]/.test(s))s="'"+s
  return '"'+s.replaceAll('"','""')+'"'
}
function saveCsv(rows,name){
  const matrix=[['序号','素材编号','名称','类型','分类','时长(秒)','已听完','判定','备注','触发词或情绪','声音 SHA256']]
  for(const t of rows){
    const r=rec(t)
    matrix.push([t.idx+1,t.id,t.name,kinds[t.kind],t.cat,(t.ms/1000).toFixed(3),r.heard?'是':'否',labels[r.rating],r.note,t.tags.join('、'),t.sha])
  }
  download('听墨-'+name+'-'+tag()+'.csv','\ufeff'+matrix.map(row=>row.map(csvField).join(',')).join('\r\n'),'text/csv;charset=utf-8')
}
function showList(name,rows){
  const body=modal(name+' · '+format(rows.length)+' 条')
  const txt=make('textarea')
  txt.readOnly=true;txt.setAttribute('aria-label','试听清单文本')
  txt.value=rows.map(t=>['#'+(t.idx+1),t.id,t.name,labels[rec(t).rating],rec(t).note].filter(Boolean).join('　')).join('\n')
  const hint=make('p','','可直接复制到对话中。清单较长时建议使用 CSV。')
  body.append(hint,txt,button('复制到剪贴板',async()=>{
    try{
      await navigator.clipboard.writeText(txt.value)
      hint.textContent='已复制 '+format(rows.length)+' 条。'
    }catch{
      txt.select();hint.textContent='已选中全部清单，请按 Ctrl + C 复制。'
    }
  },'btn solid'),button('返回',()=>$('export').click()))
  txt.select()
}
$('export').onclick=()=>{
  const body=modal('导出试听清单')
  const flags=tracks.filter(t=>rec(t).rating>=2||rec(t).note.trim())
  const graded=tracks.filter(t=>rec(t).rating!==0)
  const s=stats()
  body.append(make('p','','问题清单包含需调整、淘汰、待定，以及所有写了备注的声音。CSV 可直接交给后续修订使用。'))
  for(let i=1;i<=4;i++)detailLine(body,labels[i],format(s.counts[i])+' 条')
  const choice=make('select');choice.setAttribute('aria-label','清单范围')
  const sets=[['问题清单',flags],['当前筛选',view],['所有已判定',graded],['完整音库',tracks]]
  sets.forEach(([name,rows],idx)=>{
    const opt=new Option(name+' · '+format(rows.length)+' 条',idx)
    opt.disabled=!rows.length;choice.add(opt)
  })
  choice.value=String(sets.findIndex(x=>x[1].length))
  body.append(make('p'),choice,make('p'),button('导出 CSV',()=>{
    const [name,data]=sets[+choice.value]
    saveCsv(data,name);dlg.close()
  },'btn solid'),button('查看文本',()=>showList(...sets[+choice.value])),button('备份进度',backup))
}
function backup(){
  persist()
  const entries=tracks.map(t=>({id:t.id,sha:t.sha,...rec(t)}))
  download('听墨-审听进度-'+tag()+'.json',JSON.stringify({version:1,bundle:catalog.bundle,settings:state(),entries}),'application/json')
}
function manage(){
  const body=modal('进度管理'),s=stats()
  body.append(make('p','','进度自动保存在当前浏览器。更换浏览器、移动页面或清理浏览数据前，请下载 JSON 备份。'))
  detailLine(body,'完整听过',format(s.heard)+' / '+format(tracks.length))
  detailLine(body,'已判定',format(s.graded)+' / '+format(tracks.length))
  detailLine(body,'有备注',format(s.noted)+' 条')
  body.append(make('p','','“已听完”按实际播放范围统计。跳过中间或直接拖到末尾不会算作听完。判定和备注不会修改音频。'))
  body.append(button('下载备份',backup,'btn solid'),button('恢复备份',()=>$('import').click()),
    button('查看未听完',()=>{dlg.close();setFilter('unheard',true)}))
}
$('moreProgress').onclick=manage;$('backup').onclick=manage
$('import').onchange=async e=>{
  const file=e.target.files[0];e.target.value=''
  if(!file)return
  try{
    if(file.size>10*1024*1024)throw Error()
    const data=JSON.parse(await file.text())
    if(data.version!==1||data.bundle!==catalog.bundle||!Array.isArray(data.entries)||data.entries.length!==tracks.length)throw Error()
    const next=new Map()
    for(const row of data.entries){
      const entry=cleanEntry(row)
      if(!entry||!ids.has(row.id)||ids.get(row.id).sha!==row.sha||next.has(row.id))throw Error()
      next.set(row.id,entry)
    }
    const settings=data.settings
    if(!settings||!Object.hasOwn(scopes,settings.scope)||!Object.hasOwn(filters,settings.filter)||
       typeof settings.search!=='string'||typeof settings.topic!=='string'||
       (settings.current&&!ids.has(settings.current)))throw Error()
    const count=Array.from(next.values()).filter(entry=>entry.rating).length
    const body=modal('恢复审听进度')
    body.append(make('p','','备份中有 '+format(count)+' 条判定。恢复将替换当前浏览器的判定、备注和听完记录。'))
    body.append(button('先备份当前进度',backup),button('确认恢复',()=>{
      captureBeforeSwitch();current=null
      for(const t of tracks){
        const value=next.get(t.id)
        if(JSON.stringify(rec(t))!==JSON.stringify(value)){
          records.set(t.id,value);storeEntry(t)
        }
      }
      undoStack=[];scope=settings.scope;filter=settings.filter;topic=settings.topic;search=settings.search
      auto=!!settings.auto;loop=!auto&&!!settings.loop;setModes();$('advance').checked=settings.advance!==false
      if(Number.isFinite(settings.volume))media.volume=Math.min(1,Math.max(0,settings.volume))
      media.muted=!!settings.muted
      options();view=filtered()
      select(ids.get(settings.current)||view[0]||null,false,settings.position)
      volume();dlg.close();tip(warned?'已载入，请及时备份':'已恢复审听进度')
    },'btn solid'))
  }catch{modal('无法恢复备份').append(make('p','','请选择此版本试听页导出的完整 JSON 进度备份。当前进度未更改。'))}
}
function shortcuts(){
  const body=modal('快捷键')
  for(const [key,caption] of [['空格','播放或暂停'],['R','从头重播'],['←　→','上一条 / 下一条'],['1　2　3　4','通过 / 需调整 / 淘汰 / 待定'],['Ctrl + Z','撤销上一次判定'],['N','写备注，回车结束'],['/','搜索声音'],['L','单条循环'],['?','快捷键']])detailLine(body,caption,key)
  body.append(make('p','','开启连播后，每条间隔 0.9 秒。输入备注时会暂停自动切换。'))
}
$('mobileKeys').onclick=$('keys').onclick=shortcuts
document.addEventListener('keydown',e=>{
  if(dlg.open||e.isComposing||e.altKey)return
  const key=e.key.toLowerCase(),target=e.target
  if(target.matches('input:not([type=checkbox]):not([type=range]),select,textarea')){
    if(key==='enter'||key==='escape')target.blur()
    return
  }
  if(e.ctrlKey||e.metaKey){
    if(key==='z'){e.preventDefault();undo()}
    return
  }
  if(e.repeat)return
  if(target.matches('input[type=range]')&&key.startsWith('arrow'))return
  const fn={' ':toggle,'r':()=>play(true),'arrowright':()=>step(1),'arrowleft':()=>step(-1),
    'n':()=>$('note').focus(),'/':()=>$('search').focus(),'?':shortcuts,'l':()=>$('loop').click()}[key]
  if(/^[1-4]$/.test(key)){e.preventDefault();mark(+key)}
  else if(typeof fn==='function'){e.preventDefault();fn()}
})
options();volume();setModes()
view=filtered()
ready=true
select(current||view[0]||null,false,resumeAt)
