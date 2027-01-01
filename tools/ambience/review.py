"""Build the local, resumable reviewer from TingMo's signed-off v3 archive.

python tools/ambience/review.py path/to/TingMo-Immersive-v3.zip .local/review-190
The output includes private audio copies; keep it outside published builds.
"""
import argparse
import array
import concurrent.futures
from hashlib import sha256
import json
import math
from pathlib import Path
import re
import subprocess
import sys
from zipfile import ZipFile

HERE = Path(__file__).resolve().parent
APP = HERE.parents[1] / 'app/src/main/java/cn/tingmo/app/immersion'
SOURCES = [
    ('effects', 'TingMo-effects-v7.zip'),
    ('ambience', 'TingMo-ambience-v3.zip'),
    ('music', 'TingMo-music-v5.zip'),
]
BARS = 176


def digest(path):
    h = sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 128), b''):
            h.update(chunk)
    return h.hexdigest()


def ambient_names():
    timeline = (APP / 'SceneTimeline.kt').read_text(encoding='utf8')
    names = dict(re.findall(r'"(\w+)" to "([^"]+)"', timeline.split('internal val scoreNames')[0]))
    catalog = (APP / 'SoundCatalog.kt').read_text(encoding='utf8')
    tags = {key: re.findall(r'"([^"]+)"', terms) for key, terms in
            re.findall(r'"(\w+)" to listOf\((.+?)\)', catalog)}
    return names, tags


def unpack(path, media):
    names, ambient_tags = ambient_names()
    reactions = (APP / 'ReactionVoices.kt').read_text(encoding='utf8')
    originals = dict(re.findall(r'"(\w+)" to "(\d{3})"', reactions.split('internal val reactionTake')[0]))
    all_tracks = {}
    with ZipFile(path) as bundle:
        for kind, archive in SOURCES:
            with bundle.open(archive) as source, ZipFile(source) as z:
                rows = z.read(kind + '.tsv').decode('utf8').splitlines()
                remaining = [i for i in z.namelist() if i.endswith('.mp3')]
                if len(rows) != len(remaining) or len(set(remaining)) != len(remaining):
                    raise ValueError(archive)
                for row in rows:
                    key, pin, *fields = row.split('\t')
                    if not re.fullmatch(r'[a-z][a-z0-9_]{0,56}', key) or key in all_tracks:
                        raise ValueError(f'Invalid or duplicate audio id: {key}')
                    desc, group = '', ''
                    if kind == 'effects':
                        role, name, terms, category, _, desc, group = fields
                        tags = terms.split('|') if terms else []
                    elif kind == 'music':
                        name, mood, _, category = fields
                        role, tags = 'music', mood.split('、')
                    else:
                        name, category, role, tags = names[key], '基础环境', 'ambience', ambient_tags[key]
                    if role not in ('shot', 'loop', 'sting', 'ambience', 'music'):
                        raise ValueError(role)
                    target = media / (key + '.mp3')
                    if target.exists():
                        if digest(target) != pin:
                            raise ValueError(f'Changed audio {key}. Generate into a new directory.')
                    else:
                        data = z.read(target.name)
                        if sha256(data).hexdigest() != pin:
                            raise ValueError(key)
                        with target.open('xb') as f:
                            f.write(data)
                    all_tracks[key] = dict(id=key, sha=pin, name=name, kind=role, cat=category,
                                           tags=tags, desc=desc if desc != name else '', group=group)
    for key in originals.keys() & all_tracks.keys():
        all_tracks[key]['originalVoice'] = True
    return list(all_tracks.values())


def analyze(item):
    track, media = item
    path = media / (track['id'] + '.mp3')
    raw = subprocess.check_output(['ffmpeg', '-nostdin', '-loglevel', 'error', '-xerror',
                                   '-threads', '1', '-filter_threads', '1', '-i', str(path),
                                   '-vn', '-ac', '2', '-ar', '16000', '-threads', '1', '-f', 's16le', '-'],
                                  timeout=45)
    samples = array.array('h', raw)
    if sys.byteorder == 'big':
        samples.byteswap()
    if len(samples) < BARS or len(samples) % 2:
        raise ValueError(path.name)
    # The graphic uses the louder channel in each bin; the original MP3 is never normalized.
    n = len(samples)
    bins = [samples[i*n//BARS:(i+1)*n//BARS] for i in range(BARS)]
    peaks = [max(-min(part), max(part)) for part in bins]
    top = max(1, max(peaks))
    wave = [round(100 * math.sqrt(x / top)) for x in peaks]
    return dict(track, ms=round(n / 32), wave=wave)


def index(archive, output, workers):
    pin = digest(archive)
    code = (APP / 'SoundPacks.kt').read_text(encoding='utf8')
    if f'const val BUNDLE_SHA = "{pin}"' not in code:
        raise ValueError("Choose the current full resource bundle for this checkout")
    media = output / 'audio'
    media.mkdir(exist_ok=True, parents=True)
    cache = output / 'waveforms.json'
    previous = {}
    if cache.exists():
        prev = json.loads(cache.read_text(encoding='utf8'))
        if prev['bundle'] != pin:
            raise ValueError('Use a separate review directory for each resource release.')
        previous = {x['sha']: x for x in prev['tracks'] if len(x['wave']) == BARS}
    tracks = unpack(archive, media)
    missing = []
    for t in tracks:
        if t['sha'] in previous:
            t.update({k: previous[t['sha']][k] for k in ('ms', 'wave')})
        else:
            missing.append(t)
    print(f'Checked {len(tracks)} recordings. Decoding {len(missing)} waveforms.', flush=True)
    with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as pool:
        for i, item in enumerate(pool.map(analyze, ((t, media) for t in missing)), 1):
            missing[i-1].update(item)
            if i % 200 == 0:
                print(f'Analyzed {i} / {len(missing)}', flush=True)
    result = dict(bundle=pin, tracks=tracks)
    data = json.dumps(result, ensure_ascii=False, separators=(',', ':'))
    cache.write_text(data, encoding='utf8')
    print(f'{len(tracks)} tracks; {sum(t["ms"] for t in tracks)/3600000:.3f} hours', flush=True)
    return data


def render(output, data):
    page = (HERE / 'review.html').read_text(encoding='utf8')
    page = page.replace('__REVIEW_CSS__', (HERE / 'review.css').read_text(encoding='utf8'))
    page = page.replace('__REVIEW_SCRIPT__', (HERE / 'review.js').read_text(encoding='utf8'))
    page = page.replace('__CATALOG__', data.replace('<', '\\u003c'))
    (output / '试听.html').write_text(page, encoding='utf8')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('archive', type=Path)
    parser.add_argument('output', type=Path)
    parser.add_argument('--workers', type=int, choices=(1, 2, 3, 4), default=2)
    parser.add_argument('--index-only', action='store_true')
    args = parser.parse_args()
    data = index(args.archive, args.output, args.workers)
    if not args.index_only:
        render(args.output, data)
