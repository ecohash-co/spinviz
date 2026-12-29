#!/usr/bin/env python3
"""Preset-name policy for the store builds (Everyone / 4+ rating).

Scans every bundled .milk stem on BOTH platforms and either keeps, renames, or
removes it. Dry-run by default; --apply edits files and lists (uses git mv/rm).

Policy: REMOVE names with explicit profanity, sexual terms, drug references,
hate/violence terms, or alcohol references. KEEP psychedelic-art vocabulary
(acid, trip, psycho, hell, demon, death, blood, gun) — it is genre vocabulary,
not a rating problem. RENAME curated picks (starter / signature) and the one
author handle containing "drugs" so the visuals survive with credit intact.
Re-run after any preset import: `python3 scripts/preset-name-audit.py`.
"""
import re, sys, pathlib, subprocess, collections

ROOTS = [pathlib.Path('apple-tv/SpinVizTV/presets'),
         pathlib.Path('android-tv/projectm-renderer/src/main/assets/presets')]
LISTS = [pathlib.Path('apple-tv/SpinVizTV/starter_presets.txt'),
         pathlib.Path('android-tv/projectm-renderer/src/main/assets/starter_presets.txt'),
         pathlib.Path('android-tv/projectm-renderer/src/main/assets/dead_presets.txt'),
         pathlib.Path('scripts/gen5-curation/starter_presets_v2.txt'),
         pathlib.Path('scripts/gen5-curation/signature_vibe.txt')]

REMOVE = {
 'profanity': r'f+u+c+k|\bfck|fuk\b|\bshit|\bshiter|motherf|asshole|arsehole|\bbastard|\bbitch|\bpiss|\bwtf\b|\bdamn(ed)?\b|goddam|\bcrap\b|butthole|\bcunt|\bass shit',
 'sexual': r'\bsex|sexy|sexual|porn|whore|\bslut|\bdick|\bcock\b|\bcocks\b|penis|phallic|phallus|vagina|\bvag\b|pussy|\btits?\b|titties|boob|orgasm|orgy|\bcum\b|\bcumm|\bnude|naked|horny|erotic|bdsm|fetish|kinky|\bkink\b|\banal\b|nipple|masturbat|blowjob|dildo|\bboner\b|\bwank|gasm\b|semen|gonad|scrot|testic|erection|hooker|prostitut|stripper|pervert|sodom|cleavage|\bincest|molest|pedo|paedo|\brape|rapist|tithypno',
 'drugs': r'drug|cocaine|\blsd\b|\bmdma\b|ecstas|heroin|\bmeth\b|\bweed\b|marijuana|mary ?jane|cannabis|ganja|\bhash\b|\bstoned\b|\bstoner|\bbong\b|\b420\b|shroom|psilocyb|magic mushroom|on mushrooms|ketamin|\bdmt\b|junkie|junky|overdose|\bblunt\b|\bspliff|\bdope\b|\bblazed\b|\bwasted\b|pillin|k hole|opium|morphine|narcotic|crackhead|spiked ?your ?drink',
 'hate_violence': r'\bhate|hateful|hater\b|hateops|nazi|hitler|\bkkk\b|swastika|holocaust|genocide|jihad|terrorist|\breich\b|nigg|\bfag|\bretard|\btranny|\bkike\b|\bgook\b|\bwetback|\bdyke|murder|\bkill\b|killing|killer|slaughter|massacre|\bsuicid|torture|\bgore\b|\bgein|executed|\bmaim\b|satan|lucifer|antichrist|antekrist|death warrants|\bcripple',
 'alcohol': r'\bdrunk|\bbooze|\bbeer\b|vodka|whisk|tequila|\bwine\b|\brum\b|alcohol|hangover|absinthe|\bsober\b',
}
# Exact-stem renames (curated picks). Applied before REMOVE.
RENAME = {
 'LuxXx - Do Drive and Drug': 'LuxXx - Drive',
 'suksma - ed geining hateops - damniour bionicks nz': 'suksma - damniour bionicks nz',
 'Goody on mushrooms + Hexcollie n Fyornulis - Cellsmosis (acid angelated)': 'Goody + Hexcollie n Fyornulis - Cellsmosis (acid angelated)',
 "beta106i - Rejoice (Venom for Free) leviathor lrh's hate for cycollowjee": 'beta106i - Rejoice (Venom for Free) leviathor',
 'fiShbRaiN - psychotic meltdown': 'fiShbRaiN - meltdown',
}
PREFIX_RENAME = {'drugsincombat': 'd.i.c.'}   # author-handle sanitization, keeps credit initials

def new_name(stem):
    if stem in RENAME: return RENAME[stem]
    for old, new in PREFIX_RENAME.items():
        if stem.lower().startswith(old): return new + stem[len(old):]
    return None

def flagged(stem):
    low = stem.lower()
    for cat, rx in REMOVE.items():
        if re.search(rx, low): return cat
    return None

def verdict(stem):
    n = new_name(stem)
    if n and not flagged(n): return ('rename', n)
    cat = flagged(n or stem)
    if cat: return ('remove', cat)
    return ('keep', None)

def git(*args): subprocess.run(['git', *args], check=True)

def main(apply):
    stems = sorted({p.stem for p in ROOTS[0].rglob('*.milk')})
    plan = {s: verdict(s) for s in stems}
    renames = {s: v[1] for s, v in plan.items() if v[0] == 'rename'}
    removes = {s: v[1] for s, v in plan.items() if v[0] == 'remove'}
    # sanity: renamed targets must be clean and unique
    for s, n in renames.items():
        assert n not in stems, f'rename collision: {n}'
    print(f'{len(stems)} stems: keep {len(stems)-len(renames)-len(removes)}, rename {len(renames)}, remove {len(removes)} {dict(collections.Counter(removes.values()))}')
    if not apply:
        for s, n in renames.items(): print(f'  RENAME  {s}  ->  {n}')
        return
    for root in ROOTS:
        for f in sorted(root.rglob('*.milk')):
            v, x = plan[f.stem]
            if v == 'rename': git('mv', str(f), str(f.with_name(x + '.milk')))
            elif v == 'remove': git('rm', '-q', str(f))
    for lst in LISTS:
        out, dropped = [], 0
        for line in lst.read_text().splitlines():
            # exact stem match: "category/stem" lines, or "NN. signature/stem   [tag] -- note"
            m = re.match(r'^(?:\d+\.\s+)?[a-z]+/(.+?)(?:\s{2,}\[.*)?$', line)
            stem = m.group(1).strip() if m and not line.startswith('#') else None
            if stem in removes: dropped += 1; continue
            if stem in renames: line = line.replace(stem, renames[stem], 1)
            out.append(line)
        lst.write_text('\n'.join(out) + '\n'); git('add', str(lst))
        print(f'  {lst}: dropped {dropped} line(s)')

if __name__ == '__main__':
    main('--apply' in sys.argv)
