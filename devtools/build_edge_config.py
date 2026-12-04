#!/usr/bin/env python3
"""Build the global edge config (configs/edge) out of the diff of two refs.

    python3 devtools/build_edge_config.py [--base 28c676f8] [--edge 7f7871a] [--out DIR]
        [--base-repo DIR] [--edge-repo DIR]

The edge config is the "upstream merge channel" of the build cores: the app ships it in its assets and
seeds it into files/configs/edge, so a player can rebuild a runtime with the shared core as the edge ref
has it, on top of the base the APK's payload was staged from. It is a config folder like any other
(schema nx2a.config.v2, porter/config_store.py): manifest.json + overlay/, no profile/.

This fork's edge is CURATED, not raw: base is the v0.4.1-alpha02 tag (28c676f8) the fork's payload is
staged from, edge is the frozen upstream trunk (nx2arm branch arm, 7f7871a). The trunk's front end is
already the new one (front_android.c, no front_player.c; porter/revision.py carries no
PLAYER_API_REVISION at all), so a raw overlay would break the fork's app: the app calls 45 JNI methods
(android/app/src/main/java/com/nx/android/game/Native.kt) that only the alpha02 front end provides,
enforces PLAYER_API_REVISION 8, and keeps the cheats engine and the frame generation the trunk deleted.
EXCLUDE below names every changed path the overlay must not carry; an excluded path stays at the base
(the staged tree keeps the alpha02 file), its base ref records the base digest (or absent when the base
has no such file), and the manifest lists it under "excluded" with the reason. The self-check runs over
the CARRIED set only; the excluded paths are reported separately, by design.

What the overlay may carry is bounded by two facts of the device side:

- The payload's staging (packaging/android-apk/build_assets.py) decides which paths the phone's tool
  tree holds at all: porter/ + nxnative/ + phone_tools/ (KEEP), minus the skip tables below, the game
  profile folders (those travel with the profiles package, not the app). The filter mirrors that
  staging: an overlay path the phone does not have would read as a drift that is not one.
- The overlay mechanism itself (porter/config_store.py's OVERLAY_ROOTS) carries only nxnative/ and
  porter/ paths. phone_tools/ lands in the tree as tools/ and is symlinked into a build's stage, so a
  change there cannot be overlaid: it is reported, not carried (it needs an APK rebuild to reach the
  phone).

A file the base has and the edge deleted cannot be staged either (stage_for_build lays the overlay over
a copy of the tree; nothing deletes). Such a file stays out of the overlay and is recorded in base_refs
as exact with the base digest: the drift check then watches it, and the report names it.

The run is repeatable: the timestamps come from the edge commit, so two runs over the same refs write
the same folder. After writing, the folder is checked against the refs (base + overlay == edge, file by
file over the carried paths); a mismatch exits non-zero.
"""
import argparse
import hashlib
import json
import re
import shutil
import subprocess
import sys
import time
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent

SCHEMA = 'nx2a.config.v2'
MANIFEST = 'manifest.json'

# The staging's filter (build_assets.py's KEEP / SKIP_DIRS / TOOL_SKIP / SKIP_FILES / SKIP_SOURCES /
# suffixes / in_profile_dir), mirrored: a path the payload does not stage is a path the phone's tool
# tree does not hold, so the config neither carries it nor records a base ref for it.
TOPS = ('nxnative', 'porter', 'phone_tools')
SKIP_DIRS = {'__pycache__', '.git', '.github', '.githooks', '.claude', '.idea', '.vscode', 'probe',
             'probes', 'tests', 'devtools', 'packaging', 'docs', 'gui', 'ios', 'out', 'build',
             '.pytest_cache', 'bin', 'obj', 'dmsh_xlate_bin'}
SKIP_FILES = {'.DS_Store', 'DroidSansFallbackFull.ttf', 'OpenSans-Regular.ttf'}
SKIP_SUFFIXES = ('.pyc', '.apk', '.dmsv', '.spv', '.pdb')
PROFILE_DIR = re.compile(r'^[0-9A-F]{16}$')

# The overlay mechanism's own bound (porter/config_store.py's OVERLAY_ROOTS): only these roots may be
# carried. A changed path outside them (phone_tools/, staged as tools/) is reported, not carried.
OVERLAY_ROOTS = ('nxnative/', 'porter/')

# Changed paths the curated edge must NOT carry (base alpha02 -> edge trunk 7f7871a). Each entry is a
# path the trunk changed or added; the staged tree keeps the alpha02 file (or has none, for an added
# path), and the base ref records that. The reasons, by group:
# - jni-surface: the file defines the JNI surface the app calls (only jni_android.c defines the
#   Java_com_nx_android_game symbols, in both trees) or the front end around it
# - front-end: the trunk's new Android front end (front_android.c) and its helpers; the fork's app
#   and pause menu are the alpha02 front end (front_player.c)
# - framegen: the trunk replaced the fork's frame generation (dm_framegen.c) with LSFG
#   (gfx_vk_lsfg.c) and a new Lossless loader; the fork's drawer frame-generation page calls the old one
# - present-lsfg: the trunk's gfx_vk_present.c includes gfx_vk_lsfg.h and calls vk_lsfg_* (excluded),
#   so it cannot link in the staged tree; the alpha02 present.c stays with dm_framegen.c
# - haptics-renamed: the trunk renamed dm_haptics_android_device_player away; the kept
#   front_player.c calls it, so the alpha02 haptics backend stays
# - pause-menu: the trunk's new shared pause menu (dm/menu) and its Dear ImGui vendoring; the fork
#   keeps the alpha02 pause menu (7 tabs, cheats engine, frame generation)
# - linux-front-end: the ARM Linux front end; an Android build never compiles it (stage_for_build
#   ignores dm/linux too)
# - cheats-hooks: the trunk dropped the cheats engine's hooks (main.c no longer calls
#   dm_cheats_init, hle_nvn.c no longer calls dm_cheats_present); keeping the alpha02 files keeps
#   cheats loading and running per frame
# - revision-gate: the trunk's porter/revision.py has no PLAYER_API_REVISION line; the app enforces 8
# - porter-incompatible: every porter/ path (not just revision.py). The trunk's porter is a different
#   CLI: its `port` has no --config and no --language-preferred, and its config_store.py has none of
#   the fork's staged-build work. A staged build re-execs into the overlay's porter, so carrying any
#   porter/ file makes the build die at argparse with exit 2 before any business runs (Reverie,
#   2026-12-05). The staged build must keep the fork's porter, so the overlay carries engine code
#   only (nxnative/). Enforced by is_excluded(), not by listing every porter file here.
# - cheats-prototypes: the trunk's dm/host/dm.h dropped the dm_cheats_* declarations; the kept
#   jni_android.c calls them, and the build has -Werror=implicit-function-declaration, so the
#   alpha02 header stays (the trunk's additions there are DM_TSD_LINUX-guarded: inert on Android)
# - settings-allowlist: settings.tsv is the allowlist for DM_* env writes (dm_settings.c); the trunk
#   dropped the DM_CHEATS / DM_LSFG rows the kept front end sets, so the alpha02 table stays
# - docs-ios: documentation and the iOS-only script; not build input
EXCLUDE = frozenset({
    # jni-surface / front-end
    'nxnative/dm/android/jni_android.c',
    'nxnative/dm/android/front_android.c',
    'nxnative/dm/android/front_input.h',
    'nxnative/dm/android/locale_android.h',
    'nxnative/dm/android/keyboard_android.inc',
    'nxnative/dm/android/build.py',
    'nxnative/dm/android/apk/mkapk.py',
    'nxnative/dm/android/java/org/nx2a/ExternalActivity.java',
    'nxnative/dm/android/java/org/nx2a/GameActivity.java',
    'nxnative/dm/android/java/org/nx2a/GameFiles.java',
    # framegen / present-lsfg
    'nxnative/dm/android/gfx_vk_lsfg.c',
    'nxnative/dm/android/gfx_vk_lsfg.h',
    'nxnative/dm/android/gfx_vk_lsfg-LICENSE.txt',
    'nxnative/dm/android/lossless_dll.c',
    'nxnative/dm/android/lossless_dll.h',
    'nxnative/dm/android/gfx_vk_present.c',
    # haptics-renamed
    'nxnative/dm/android/haptics_android.c',
    # pause-menu
    'nxnative/dm/menu/dm_menu.c',
    'nxnative/dm/menu/dm_menu.h',
    'nxnative/dm/menu/dm_settings_store.c',
    'nxnative/dm/menu/dmui.c',
    'nxnative/dm/menu/dmui.h',
    'nxnative/dm/third_party/cimgui/LICENSE',
    'nxnative/dm/third_party/cimgui/README.md',
    'nxnative/dm/third_party/cimgui/backends/imgui_impl_vulkan.cpp',
    'nxnative/dm/third_party/cimgui/backends/imgui_impl_vulkan.h',
    'nxnative/dm/third_party/cimgui/cimgui.cpp',
    'nxnative/dm/third_party/cimgui/cimgui.h',
    'nxnative/dm/third_party/cimgui/dmui_impl_vulkan_shim.cpp',
    'nxnative/dm/third_party/cimgui/dmui_impl_vulkan_shim.h',
    'nxnative/dm/third_party/cimgui/imgui/LICENSE.txt',
    'nxnative/dm/third_party/cimgui/imgui/imconfig.h',
    'nxnative/dm/third_party/cimgui/imgui/imgui.cpp',
    'nxnative/dm/third_party/cimgui/imgui/imgui.h',
    'nxnative/dm/third_party/cimgui/imgui/imgui_draw.cpp',
    'nxnative/dm/third_party/cimgui/imgui/imgui_internal.h',
    'nxnative/dm/third_party/cimgui/imgui/imgui_tables.cpp',
    'nxnative/dm/third_party/cimgui/imgui/imgui_widgets.cpp',
    'nxnative/dm/third_party/cimgui/imgui/imstb_rectpack.h',
    'nxnative/dm/third_party/cimgui/imgui/imstb_textedit.h',
    'nxnative/dm/third_party/cimgui/imgui/imstb_truetype.h',
    'nxnative/dm/third_party/fusion-pixel-font/ttf/OFL-ttf.txt',
    'nxnative/dm/third_party/fusion-pixel-font/ttf/fusion-pixel-12px-proportional-zh_tw.ttf',
    # linux-front-end
    'nxnative/dm/linux/SPEC.md',
    'nxnative/dm/linux/audio_null.c',
    'nxnative/dm/linux/front_linux.c',
    'nxnative/dm/linux/include/android/hardware_buffer.h',
    'nxnative/dm/linux/include/android/native_window.h',
    'nxnative/dm/linux/lossless_dll_null.c',
    'nxnative/dm/linux/movie_ffmpeg.c',
    'nxnative/dm/linux/movie_null.c',
    'nxnative/dm/linux/observe.c',
    'nxnative/dm/linux/overlay_null.c',
    'nxnative/dm/linux/overlay_stub.c',
    'nxnative/dm/linux/perf_stub.c',
    # cheats-hooks
    'nxnative/dm/host/main.c',
    'nxnative/dm/gfx/nvn/hle_nvn.c',
    # revision-gate
    'porter/revision.py',
    # cheats-prototypes
    'nxnative/dm/host/dm.h',
    # settings-allowlist
    'nxnative/dm/settings.tsv',
    # docs-ios
    'nxnative/AGENTS.md',
    'nxnative/dm/games/README.md',
    'nxnative/dm/third_party/README.md',
    'nxnative/scripts/build_ipa_from_nsp.py',
})

_EXCLUDE_REASON_PREFIXES = (
    (('nxnative/dm/android/jni_android.c',), 'jni-surface'),
    (('nxnative/dm/android/front_android.c', 'nxnative/dm/android/front_input.h',
      'nxnative/dm/android/locale_android.h', 'nxnative/dm/android/keyboard_android.inc',
      'nxnative/dm/android/build.py', 'nxnative/dm/android/apk/mkapk.py',
      'nxnative/dm/android/java/'), 'front-end'),
    (('nxnative/dm/android/gfx_vk_lsfg', 'nxnative/dm/android/lossless_dll'), 'framegen'),
    (('nxnative/dm/android/gfx_vk_present.c',), 'present-lsfg'),
    (('nxnative/dm/android/haptics_android.c',), 'haptics-renamed'),
    (('nxnative/dm/menu/', 'nxnative/dm/third_party/cimgui/',
      'nxnative/dm/third_party/fusion-pixel-font/ttf/'), 'pause-menu'),
    (('nxnative/dm/linux/',), 'linux-front-end'),
    (('nxnative/dm/host/main.c', 'nxnative/dm/gfx/nvn/hle_nvn.c'), 'cheats-hooks'),
    (('porter/revision.py',), 'revision-gate'),
    # porter-incompatible: the trunk's porter is a different CLI (its `port` has no --config and no
    # --language-preferred, and its config_store.py has none of the fork's staged-build work), so a
    # staged build that re-execs into the overlay's porter dies at argparse with exit 2 before any
    # business runs (Reverie, 2026-12-05). The staged build must keep the fork's porter: the overlay
    # carries engine code only (nxnative/), never porter/. porter/revision.py keeps its own
    # revision-gate reason above (it is matched first).
    (('porter/',), 'porter-incompatible'),
    (('nxnative/dm/host/dm.h',), 'cheats-prototypes'),
    (('nxnative/dm/settings.tsv',), 'settings-allowlist'),
    (('nxnative/AGENTS.md', 'nxnative/dm/games/README.md',
      'nxnative/dm/third_party/README.md', 'nxnative/scripts/build_ipa_from_nsp.py'), 'docs-ios'),
)


def exclude_reason(path: str) -> str:
    """The exclusion group a path belongs to ('' when it is not excluded)"""
    for prefixes, reason in _EXCLUDE_REASON_PREFIXES:
        if any(path == p or path.startswith(p) for p in prefixes):
            return reason
    return ''


def is_excluded(path: str, exclude: frozenset) -> bool:
    """The path stays at the base: in the curated set, or under porter/ (the trunk's porter is a
    different CLI and must never ride the overlay - see porter-incompatible above)"""
    return path in exclude or path.startswith('porter/')


VERSION = re.compile(r"__version__ = '([^']+)'")


def git(repo: Path, *args: str) -> bytes:
    """git's stdout, or the build stops (a ref that does not resolve is a usage error, not a config)"""
    r = subprocess.run(['git', '-C', str(repo)] + list(args), capture_output=True)
    if r.returncode:
        raise SystemExit(f'git {" ".join(args)} failed: {r.stderr.decode(errors="replace").strip()}')
    return r.stdout


def carried(path: str) -> bool:
    """The path is one the phone's tool tree holds (the staging's filter, see the module docstring)"""
    parts = path.split('/')
    if parts[0] not in TOPS:
        return False
    if any(part in SKIP_DIRS for part in parts):
        return False
    name = parts[-1]
    if name in SKIP_FILES or name.endswith(SKIP_SUFFIXES):
        return False
    if 'games' in parts:   # a game profile folder: the profiles package carries those, not the app
        i = parts.index('games')
        if i + 1 < len(parts) and PROFILE_DIR.match(parts[i + 1]):
            return False
    return True


def tree(repo: Path, ref: str) -> dict:
    """{path: (mode, blob id)} of the carried paths at the ref"""
    out = {}
    for entry in git(repo, 'ls-tree', '-r', '-z', ref, '--', *TOPS).split(b'\0'):
        if not entry:
            continue
        meta, path = entry.split(b'\t', 1)
        mode, kind, sha = meta.decode().split(' ')
        if kind != 'blob':
            continue
        path = path.decode('utf-8', 'surrogateescape')
        if carried(path):
            out[path] = (mode, sha)
    return out


def blob(repo: Path, sha: str) -> bytes:
    return git(repo, 'cat-file', 'blob', sha)


def sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def display_ref(repo: Path, ref: str) -> str:
    """The ref's name for the manifest's texts: HEAD reads as the branch it points at (or the short hash)"""
    if ref != 'HEAD':
        return ref
    r = subprocess.run(['git', '-C', str(repo), 'symbolic-ref', '--quiet', '--short', 'HEAD'],
                       capture_output=True)
    name = r.stdout.decode().strip()
    if r.returncode == 0 and name:
        return name
    return git(repo, 'rev-parse', '--short=8', 'HEAD').decode().strip()


def edge_version(repo: Path, edge: str) -> str:
    """<porter's version at the edge ref>@<edge short hash>: what Configs.fitsApp compares the app with"""
    text = blob(repo, git(repo, 'rev-parse', f'{edge}:porter/__init__.py').decode().strip()).decode()
    m = VERSION.search(text)
    if not m:
        raise SystemExit(f'porter/__init__.py at {edge} carries no __version__')
    short = git(repo, 'rev-parse', '--short=8', edge).decode().strip()
    return f'{m.group(1)}@{short}'


def commit_stamp(repo: Path, edge: str) -> str:
    """The edge commit's time, UTC: the manifest's timestamps are the commit's, so a rerun writes the same folder"""
    epoch = int(git(repo, 'show', '-s', '--format=%ct', edge).decode().strip())
    return time.strftime('%Y-%m-%dT%H:%M:%S', time.gmtime(epoch))


def prepare_out(out: Path):
    """An empty folder to generate into: a previous generation is wiped, anything else is refused"""
    if out.exists():
        others = [p.name for p in out.iterdir() if p.name not in (MANIFEST, 'overlay')]
        if others:
            raise SystemExit(f'{out} is not a generated edge config folder (it holds {others[:3]}): '
                             'refusing to wipe it')
        shutil.rmtree(out)
    (out / 'overlay').mkdir(parents=True)


def digest_of(files: dict) -> str:
    """The config's fingerprint, the same algorithm as porter.config_store.digest_of"""
    h = hashlib.sha256()
    for path in sorted(files):
        h.update(path.encode()); h.update(b'\0'); h.update(files[path].encode()); h.update(b'\0')
    return h.hexdigest()


def generate(base_repo: Path, base: str, edge_repo: Path, edge: str, out: Path,
             skip_empty: bool = False, exclude: frozenset = EXCLUDE):
    """Write configs/edge for base..edge into [out] and return its manifest (the self-check runs last).
    skip_empty: with nothing the overlay could carry (the base IS the edge), write nothing and return None -
    an empty config would only be noise in the app's picker. [exclude] is the curated set: a changed path
    in it stays at the base (its base ref records the base digest, or absent when the base has no such
    file) and is listed in the manifest under "excluded"."""
    base_tree, edge_tree = tree(base_repo, base), tree(edge_repo, edge)
    changed = [p for p in sorted(set(base_tree) | set(edge_tree)) if base_tree.get(p) != edge_tree.get(p)]
    if skip_empty and not any(p in edge_tree and p.startswith(OVERLAY_ROOTS) for p in changed):
        # nothing the overlay could carry: a config with an empty overlay changes no build. A stale
        # generation of ours goes; a folder that is not ours stays untouched (prepare_out's rule).
        if out.exists() and not [p for p in out.iterdir() if p.name not in (MANIFEST, 'overlay')]:
            shutil.rmtree(out)
        print(f'>> no edge config: {display_ref(base_repo, base)} is {display_ref(edge_repo, edge)} '
              '(nothing the overlay could carry)')
        return None

    prepare_out(out)
    files, refs = {}, {}
    added, modified, deleted, refused, excluded = [], [], [], [], []
    for path in changed:
        mode, edge_sha = edge_tree.get(path, (None, None))
        if edge_sha is None:
            # the edge deleted it: the overlay cannot delete (stage_for_build only lays files over the
            # tree), so the file stays out of the overlay and the base ref watches the base file
            deleted.append(path)
            refs[path] = {'state': 'exact', 'digest': sha256(blob(base_repo, base_tree[path][1]))}
            continue
        if is_excluded(path, exclude):
            # the curated edge keeps the base file: the overlay must not carry the trunk's version
            excluded.append(path)
            if path in base_tree:
                refs[path] = {'state': 'exact', 'digest': sha256(blob(base_repo, base_tree[path][1]))}
            else:
                refs[path] = {'state': 'absent', 'digest': ''}
            continue
        if not path.startswith(OVERLAY_ROOTS):
            refused.append(path)   # phone_tools/: the stage symlinks tools/, an overlay may not carry it
            continue
        if mode not in ('100644', '100755'):
            raise SystemExit(f'{path}: mode {mode} cannot be carried (only regular files)')
        data = blob(edge_repo, edge_sha)
        target = out / 'overlay' / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(data)
        if mode == '100755':
            target.chmod(0o755)
        files[f'overlay/{path}'] = sha256(data)
        (added if path not in base_tree else modified).append(path)
        if path in base_tree:
            refs[path] = {'state': 'exact', 'digest': sha256(blob(base_repo, base_tree[path][1]))}
        else:
            refs[path] = {'state': 'absent', 'digest': ''}

    stamp = commit_stamp(edge_repo, edge)
    man = {'schema': SCHEMA, 'game': '', 'title': 'edge',
           'description': f'The aggressive line: new games and features land here, not fully tested '
                          f'(the shared core of {display_ref(edge_repo, edge)} '
                          f'over {display_ref(base_repo, base)}. Generated by devtools/build_edge_config.py; '
                          'regenerate to refresh.',
           'name_en': '', 'name_zh': '',
           'source': f'generated:{display_ref(base_repo, base)}..{display_ref(edge_repo, edge)}',
           'base_code_version': edge_version(edge_repo, edge),
           'created_at': stamp, 'updated_at': stamp,
           'files': files, 'base_refs': refs,
           'excluded': [{'path': p, 'reason': exclude_reason(p)} for p in sorted(excluded)]}
    (out / MANIFEST).write_text(json.dumps(man, indent=2, ensure_ascii=False) + '\n', encoding='utf-8')

    check(base_repo, base_tree, edge_repo, edge_tree, out, exclude)
    print(f'>> the edge config at {out}')
    print(f'   {display_ref(base_repo, base)}..{display_ref(edge_repo, edge)}: {len(modified)} changed, '
          f'{len(added)} added, {len(deleted)} deleted (recorded, not staged), '
          f'{len(excluded)} excluded (kept at the base), '
          f'{len(refused)} not carryable (outside nxnative/ and porter/)')
    print(f'   base {man["base_code_version"]}, digest {digest_of(files)[:16]}')
    for path in deleted:
        print(f'   deleted at the edge (the stage keeps the base file): {path}')
    for path in excluded:
        print(f'   excluded ({exclude_reason(path)}): {path}')
    for path in refused:
        print(f'   [RED] not carryable by an overlay (needs an APK rebuild): {path}')
    return man


def check(base_repo: Path, base_tree: dict, edge_repo: Path, edge_tree: dict, out: Path,
          exclude: frozenset = EXCLUDE):
    """base + overlay == edge, file by file over the carried paths (the deleted ones stay at the base,
    the excluded ones stay at the base too)"""
    man = json.loads((out / MANIFEST).read_text(encoding='utf-8'))
    files, refs = man.get('files', {}), man.get('base_refs', {})
    problems = []
    for path, (_, edge_sha) in edge_tree.items():
        target = out / 'overlay' / path
        if f'overlay/{path}' in files:
            # a carried change: the overlay holds the edge content, byte for byte
            if not target.is_file() or target.read_bytes() != blob(edge_repo, edge_sha):
                problems.append(f'{path}: the overlay does not hold the edge content')
            if path not in base_tree and refs.get(path) != {'state': 'absent', 'digest': ''}:
                problems.append(f'{path}: added at the edge, its base ref is not absent')
            if path in base_tree and refs.get(path, {}).get('digest') != sha256(blob(base_repo, base_tree[path][1])):
                problems.append(f'{path}: changed at the edge, its base ref is not the base digest')
        elif is_excluded(path, exclude):
            # the curated edge keeps the base file: the overlay must not hold it, and the base ref
            # must record the base (exact with the base digest, or absent when the base has none)
            if target.exists():
                problems.append(f'{path}: excluded from the edge but carried')
            if path in base_tree and refs.get(path, {}).get('digest') != sha256(blob(base_repo, base_tree[path][1])):
                problems.append(f'{path}: excluded, its base ref is not the base digest')
            if path not in base_tree and refs.get(path) != {'state': 'absent', 'digest': ''}:
                problems.append(f'{path}: excluded and added at the edge, its base ref is not absent')
        elif base_tree.get(path, (None, None))[1] != edge_sha:
            # changed at the edge but out of the overlay: legal only for a path the overlay may not
            # carry (phone_tools/ & co - reported, needs an APK rebuild)
            if path.startswith(OVERLAY_ROOTS):
                problems.append(f'{path}: changed at the edge but not carried')
    for rel in files:
        if not rel.startswith('overlay/') or not rel[len('overlay/'):].startswith(OVERLAY_ROOTS):
            problems.append(f'{rel}: a path the overlay may not carry')
    for path in base_tree:
        if path not in edge_tree:   # deleted at the edge: out of the overlay, watched by an exact ref
            if (out / 'overlay' / path).exists():
                problems.append(f'{path}: deleted at the edge but carried')
            if refs.get(path, {}).get('digest') != sha256(blob(base_repo, base_tree[path][1])):
                problems.append(f'{path}: deleted at the edge, its base ref is not the base digest')
    for rel, digest in files.items():
        target = out / rel
        if not target.is_file() or sha256(target.read_bytes()) != digest:
            problems.append(f'{rel}: the manifest digest does not match the file')
    if problems:
        raise SystemExit('the edge config does not add up (base + overlay != edge):\n  ' + '\n  '.join(problems))


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument('--base', default='28c676f8',
                    help="the ref the APK's payload is staged from (default: %(default)s, v0.4.1-alpha02)")
    ap.add_argument('--edge', default='7f7871a',
                    help='the ref the config carries (default: %(default)s, the frozen trunk arm)')
    ap.add_argument('--out', default=str(REPO / 'packaging/android-apk/edge-config'),
                    help='where the config folder goes (default: %(default)s)')
    ap.add_argument('--repo', default=str(REPO), help='the git checkout the refs live in (default: %(default)s)')
    ap.add_argument('--base-repo', default='',
                    help='the checkout the base ref lives in (default: --repo)')
    ap.add_argument('--edge-repo', default='',
                    help='the checkout the edge ref lives in (default: --repo)')
    ap.add_argument('--skip-empty', action='store_true',
                    help='write nothing when the diff carries no overlay file (the base is the edge)')
    a = ap.parse_args()
    base_repo = Path(a.base_repo or a.repo)
    edge_repo = Path(a.edge_repo or a.repo)
    generate(base_repo, a.base, edge_repo, a.edge, Path(a.out), skip_empty=a.skip_empty)
    return 0


if __name__ == '__main__':
    sys.exit(main())
