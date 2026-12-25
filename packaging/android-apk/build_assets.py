#!/usr/bin/env python3
"""Assemble the phone app's payload: the rootfs, the toolchain, the tool's tree and the Python modules.

The app unpacks this on its first start. The rootfs comes from the nixport payload (the supply channel's release:
the patched glibc, Python and the rest of the runtime), the toolchain from Google's NDK and an ARM64 LLVM, and the
tool's own tree from this repository.

    python3 build_assets.py --out <dir> --apk-out <dir> [--payload <file>] [--toolchain <dir>] [--wheels <dir>]
                            [--edge-config <dir>]

--out is the working tree: the tool's tree is staged there, and the scripts that build the C# tools and the
driver's hooks add their own files to it afterwards (--finalize packs it again). --apk-out is what the Gradle
build takes as the app's assets:

    <apk>/payload.tar.gz   the environment in one archive: rootfs/ and tool/ (the tool's tree, the compiler, the
                           .NET runtime) and agent/ (the assistant's engine). The permissions travel with the
                           files: the APK's assets carry none.
    <apk>/payload-stamp    the archive's SHA-256: the app compares it with the one the environment was built with
    <apk>/drivers/         the Vulkan driver the app ships (Mesa's Turnip), unpacked by the app itself
    <apk>/manifest.json    what is in there and what it is for
"""
import argparse, gzip, hashlib, importlib.util, json, os, re, shutil, subprocess, sys, tarfile, urllib.error, urllib.request
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent.parent
# What the app needs from the repository: the pipeline and the engine. The desktop app's GUI (PySide6), the probes,
# the tests and the documentation are not on the phone.
KEEP = ['porter', 'nxnative']
SKIP_DIRS = {'__pycache__', '.git', '.github', '.githooks', '.claude', '.idea', '.vscode', 'probes', 'tests', 'devtools',
             'packaging', 'docs', 'gui', 'ios', 'out', 'build', '.pytest_cache'}
# The tool's own tree holds what a local build left behind (nx_extract's bin/ and obj/): the phone does not need it.
# The build tools have bin directories of their own (the toolchain's clang/bin, its bin/glslc): they are part of the
# tools, so only the tool's tree is stripped of them.
TOOL_SKIP = SKIP_DIRS | {'bin', 'obj'}
SKIP_FILES = {'.DS_Store'}
# The two fonts the shared font is built from (dm/tools/cjk_font.py): the phone never rebuilds it, so the built font
# and the license texts travel and the sources do not (4.25 MB of sources for 3.16 MB of built font).
SKIP_SOURCES = {'DroidSansFallbackFull.ttf', 'OpenSans-Regular.ttf'}
# The Python modules the porter needs on the phone (the desktop GUI's PySide6 is not among them).
MODULES = ['lz4', 'capstone', 'pillow', 'fonttools', 'pyyaml', 'pycryptodome', 'backports.zstd']
# The NuGet packages the C# tools need (nx_extract reads the NCAs): the phone restores them from its own folder.
NUGET = [('LibHac', '0.19.0')]
# A game profile folder (dm/games/<title ID>): the app does not carry the profiles (the player imports them)
PROFILE_DIR = re.compile(r'^[0-9A-F]{16}$')


def copy_tree(src: Path, dst: Path, skip=SKIP_DIRS):
    """Copies a tree, leaving out what the phone does not need"""
    for p in sorted(src.rglob('*')):
        rel = p.relative_to(src)
        if any(part in skip for part in rel.parts): continue
        if in_profile_dir(rel): continue   # the game profiles: the player imports them (porter profiles import), the app does not carry them
        if p.name in SKIP_FILES or p.name in SKIP_SOURCES or p.name.endswith(('.pyc', '.apk', '.dmsv', '.spv', '.pdb')): continue   # the debug symbols carry the build machine's paths
        target = dst / rel
        if p.is_dir():
            target.mkdir(parents=True, exist_ok=True)
        elif p.is_file():
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(p, target)
            if p.suffix == '.py': target.chmod(0o644)
        elif p.is_symlink():
            target.parent.mkdir(parents=True, exist_ok=True)
            link = os.readlink(p)
            if not target.exists(): target.symlink_to(link)


def in_profile_dir(rel: Path):
    """The path is inside a game profile folder (dm/games/<title ID>/): the profiles are not carried by the app.

    The player imports them instead (porter profiles import): the profile folders are half a gigabyte of shader tables, and the app's
    update would copy them again with every release. The tools that read a profile (game.py, the shader tools, the host build) find the
    imported ones through DM_GAMES_DIR.
    """
    parts = rel.parts
    if 'games' not in parts: return False
    return bool(PROFILE_DIR.match(parts[parts.index('games') + 1])) if parts.index('games') + 1 < len(parts) else False


def profiles_out(cache: Path):
    """Where the game profiles package goes: beside the assets, not in them"""
    d = cache / 'profiles'
    d.mkdir(parents=True, exist_ok=True)
    return d


def cut_profiles(games: Path, out: Path):
    """Cuts the game profiles package and returns (its manifest, the package's path).

    The package is the app's second artifact: the app carries only the manifest (the package's name, its digest
    and its revision), so the player can tell whether the package they imported is the one this build made.
    """
    spec = importlib.util.spec_from_file_location('profiles_zip', REPO / 'devtools/profiles_zip.py')
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    manifest, path = mod.cut(games, out / f'nx2arm-profiles-r{mod.PROFILES_REVISION}-{mod.PROFILES_COMMIT[:8]}.zip')
    mod.write_manifest(manifest, out / 'profiles.json')
    print(f'   {manifest["count"]} game profile(s), {manifest["size"] / 2**20:.1f} MB, sha256 {manifest["sha256"][:16]}')
    return manifest, path


def nuget_packages(target: Path, cache: Path = None):
    """The NuGet packages the tools need, as a local source: the phone has no network, and a restore that
    waits for a name server that never answers looks like a build that never ends.
    A copy in the cache is used when there is one: the download needs the network."""
    print('>> the NuGet packages (the phone builds offline)')
    packages = target / 'packages'
    packages.mkdir(parents=True, exist_ok=True)
    for name, version in NUGET:
        f = packages / f'{name.lower()}.{version}.nupkg'
        if not f.exists():
            local = (cache / f.name) if cache else None
            if local and local.exists():
                shutil.copy2(local, f)
            else:
                url = f'https://www.nuget.org/api/v2/package/{name}/{version}'
                with urllib.request.urlopen(url) as r, open(f, 'wb') as out:
                    shutil.copyfileobj(r, out, 1 << 20)
        print(f'   {f.name}')
    # the restore looks here and nowhere else: no name server, no timeout
    (target / 'NuGet.config').write_text(
        '<?xml version="1.0" encoding="utf-8"?>\n<configuration>\n  <packageSources>\n    <clear />\n'
        '    <add key="local" value="packages" />\n  </packageSources>\n</configuration>\n', encoding='utf-8')
    return target


def wheels(target: Path, cache: Path = None):
    """The Python modules, as the aarch64 wheels for the rootfs's Python (3.13).
    A copy in the cache is used when there is one: the download needs the network."""
    if target.exists(): return target
    if cache and cache.exists():
        print(f'>> the Python modules (from {cache})')
        shutil.copytree(cache, target)
        return target
    print('>> the Python modules (aarch64 wheels for Python 3.13)')
    tmp = Path(str(target) + '.tmp')
    shutil.rmtree(tmp, ignore_errors=True); tmp.mkdir(parents=True)
    names = []
    for m in MODULES:
        r = subprocess.run([sys.executable, '-m', 'pip', 'download', '--only-binary=:all:', '--no-deps',
                            '--platform', 'manylinux2014_aarch64', '--python-version', '3.13', '--implementation', 'cp',
                            '-d', str(tmp), m], capture_output=True, text=True)
        if r.returncode: raise SystemExit(f'pip download {m} failed:\n{r.stdout}\n{r.stderr}')
        names.append(m)
    for wheel in tmp.glob('*.whl'):
        import zipfile
        with zipfile.ZipFile(wheel) as z: z.extractall(target)
        print(f'   {wheel.name}')
    shutil.rmtree(tmp, ignore_errors=True)
    return target


# The programs outside the rootfs that the closure needs: the build tools and the C# tools. They are Linux
# binaries too, and the libraries they want are the rootfs's.
ROOTFS_EXT = ['toolchain/clang/bin/clang', 'toolchain/clang/bin/ld.lld', 'toolchain/clang/bin/llvm-strip',
              'toolchain/bin/glslc', 'tool/nxnative/dm/gfx/tools/dmsh_xlate_bin/dmsh_xlate',
              'tool/tools/nx_extract/nx_extract', 'tool/tools/dmsh_xlate/dmsh_xlate']


def payload_rootfs(payload: Path, out: Path, assets: Path):
    """The rootfs out of the payload: the release gives a tarball with the rootfs inside.

    The rootfs is a whole Debian userland (a gigabyte unpacked) and the porter runs a small part of it: the
    software renderer, the video codecs, the X11 stack and the locales are never loaded. It is trimmed to the
    closure of the programs that are started (rootfs_trim.py) before it goes into the app."""
    print(f'>> the rootfs out of {payload.name}')
    # the name matters: the build expands an asset called *.tar.gz, and the app wants the stream as it is
    target = out / 'rootfs.pkg'
    if target.exists(): return target
    trimmed = out / 'rootfs-trim.tar'
    cmd = [sys.executable, str(Path(__file__).resolve().parent / 'rootfs_trim.py'),
           '--rootfs', str(payload), '--out', str(trimmed), '--ext-dir', str(assets),
           '--ext-search', 'toolchain/lib']
    for e in ROOTFS_EXT:
        cmd += ['--ext', e]
    subprocess.run(cmd, check=True)
    import gzip
    with trimmed.open('rb') as src, gzip.open(target, 'wb', compresslevel=6) as f:
        shutil.copyfileobj(src, f, 1 << 20)
    trimmed.unlink()
    return target


DOTNET_MAJOR = 10
DOTNET_INDEX = f'https://builds.dotnet.microsoft.com/dotnet/release-metadata/{DOTNET_MAJOR}.0/releases.json'


# The Vulkan driver the app ships, so that a player has one without a network: Mesa's Turnip for the Adreno 8xx,
# from the release v39 of StevenMXZ's Adreno-Tools-Drivers. An archive and not the library: the library is 8.4 MB and
# the APK does not compress a .so, while the archive is 2.5 MB (a zip of a zip does not shrink either, but it is a
# quarter of the size). The app unpacks it into its own folder when it starts.
DRIVER_NAME = 'Turnip_Gen8_V39.zip'
DRIVER_URL = f'https://github.com/StevenMXZ/Adreno-Tools-Drivers/releases/download/v39/{DRIVER_NAME}'
DRIVER_SHA256 = '572e415c11b636ea2a4c4968c60a9b24e459302549c8ea38e814dbd07e40654d'


def driver_archive(cache: Path, out: Path):
    """The Vulkan driver the app ships, fetched once and kept in the cache (the download needs the network).
    The checksum is pinned: the archive is a binary the app hands to the phone's graphics driver."""
    target = out / DRIVER_NAME
    local = cache / DRIVER_NAME
    if not (local.exists() and hashlib.sha256(local.read_bytes()).hexdigest() == DRIVER_SHA256):
        print(f'>> the Vulkan driver ({DRIVER_NAME})')
        req = urllib.request.Request(DRIVER_URL, headers={'User-Agent': 'nx2android-android-apk'})
        part = local.with_suffix('.part')
        with urllib.request.urlopen(req, timeout=120) as r, open(part, 'wb') as f:
            shutil.copyfileobj(r, f, 1 << 20)
        part.replace(local)
    got = hashlib.sha256(local.read_bytes()).hexdigest()
    if got != DRIVER_SHA256:
        local.unlink(missing_ok=True)
        raise SystemExit(f'android-apk: the driver archive is not the one we pinned ({got})')
    out.mkdir(parents=True, exist_ok=True)
    shutil.copy2(local, target)
    print(f'   {DRIVER_NAME} ({target.stat().st_size / 2**20:.1f} MB)')
    return target


# The assistant's engine (Pi): the version and compatibility contract live in engine-versions.json.
ENGINE_REPO = 'https://github.com/NixPort/pi-respack'
ENGINE_PACKAGE = re.compile(r'pi-agent-r[A-Za-z0-9._-]+\.zip')
ENGINE_VERSIONS = Path(__file__).with_name('engine-versions.json')


class EngineCompatibilityError(SystemExit):
    pass


def fetch_body(url: str) -> str:
    """A page's body (the asset list is a small one)"""
    req = urllib.request.Request(url, headers={'User-Agent': 'nx2android-android-apk'})
    with urllib.request.urlopen(req, timeout=60) as r:
        return r.read().decode('utf-8', 'replace')


def engine_release():
    """The newest release's tag and the engine package it carries"""
    api = f'https://api.github.com/repos/NixPort/pi-respack/releases/latest'
    headers = {'User-Agent': 'nx2android-android-apk', 'Accept': 'application/vnd.github+json'}
    token = os.environ.get('GH_TOKEN', '').strip() or os.environ.get('GITHUB_TOKEN', '').strip()
    if token:
        headers['Authorization'] = f'Bearer {token}'
    else:
        print('::warning::GH_TOKEN is not set; GitHub API requests use the unauthenticated rate limit', file=sys.stderr)
    req = urllib.request.Request(api, headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            release = json.loads(r.read())
    except urllib.error.HTTPError as error:
        remaining = error.headers.get('X-RateLimit-Remaining', 'unknown')
        reset = error.headers.get('X-RateLimit-Reset', 'unknown')
        raise RuntimeError(f'GitHub releases API returned {error.code} ({error.reason}); '
                           f'rate-limit remaining={remaining}, reset={reset}, authenticated={bool(token)}') from error
    tag = str(release.get('tag_name', ''))
    names = [str(a.get('name', '')) for a in release.get('assets', [])]
    packages = [name for name in names if ENGINE_PACKAGE.fullmatch(name)]
    if not tag or not packages:
        raise RuntimeError('no engine package in the latest release')
    return tag, packages[0]


def pinned_engine_release(pin: dict) -> tuple[str, str]:
    """The release tag and package name for the pinned engine version."""
    expected = str(pin.get('version', '')).strip()
    name = f'pi-agent-{expected}.zip'
    if not expected or not ENGINE_PACKAGE.fullmatch(name):
        raise SystemExit(f'android-apk: engine pin {expected!r} is not a release version')
    tag = str(pin.get('tag', '')).strip()
    if not tag:
        tag = f'v{expected[1:]}' if expected.startswith('r') else f'v{expected}'
    return tag, name


def track_latest_enabled(track_latest: bool | None = None) -> bool:
    """Development tracking is opt-in through an explicit switch or environment variable."""
    if track_latest is None:
        return os.environ.get('NX2A_ENGINE_TRACK_LATEST') == '1'
    return bool(track_latest)


def engine_package(cache: Path, track_latest: bool | None = None) -> Path:
    """Use the manifest's pinned engine, unless explicitly asked to track latest."""
    versions = json.loads(ENGINE_VERSIONS.read_text(encoding='utf-8'))
    track_latest = track_latest_enabled(track_latest)
    folder = cache / 'pi-respack'
    folder.mkdir(parents=True, exist_ok=True)
    if track_latest:
        try:
            latest = engine_release()
        except Exception as e:
            raise SystemExit(f'android-apk: latest-engine tracking failed: {e}')
        if latest is None:
            raise SystemExit('android-apk: latest-engine tracking found no release asset')
        tag, name = latest
    else:
        tag, name = pinned_engine_release(versions['engine'])
    target = folder / name
    if not target.exists():
        print(f'>> the assistant\'s engine ({name})')
        url = f'{ENGINE_REPO}/releases/download/{tag}/{name}'
        req = urllib.request.Request(url, headers={'User-Agent': 'nx2android-android-apk'})
        part = target.with_suffix('.part')
        with urllib.request.urlopen(req, timeout=300) as r, open(part, 'wb') as f:
            shutil.copyfileobj(r, f, 1 << 20)
        part.replace(target)
    if not track_latest and versions['engine'].get('archiveSha256') and hashlib.sha256(target.read_bytes()).hexdigest() != versions['engine']['archiveSha256']:
        raise SystemExit(f'android-apk: pinned engine archive hash mismatch: {target.name}')
    return target


def check_engine_compatibility(manifest: dict, archive) -> None:
    """Fail closed on the RPC, extension, and JSONL contracts consumed by Android."""
    contract = json.loads(ENGINE_VERSIONS.read_text(encoding='utf-8'))['compatibility']
    sources = {
        'PiAgentChat.kt': REPO / 'android/app/src/main/java/com/nx/android/agent/env/PiAgentChat.kt',
        'PiSessionCatalog.kt': REPO / 'android/app/src/main/java/com/nx/android/agent/env/PiSessionCatalog.kt',
        'AgentSessionStore.kt': REPO / 'android/app/src/main/java/com/nx/android/agent/runtime/AgentSessionStore.kt',
    }
    try:
        app = sources['PiAgentChat.kt'].read_text(encoding='utf-8')
        catalog = sources['PiSessionCatalog.kt'].read_text(encoding='utf-8')
        session = sources['AgentSessionStore.kt'].read_text(encoding='utf-8')
    except OSError as error:
        raise EngineCompatibilityError(f'android-apk: engine compatibility check failed: cannot read Android contract source: {error}')
    for token in list(contract.get('rpcCommands', [])) + list(contract.get('rpcEvents', [])):
        if f'"{token}"' not in app:
            raise EngineCompatibilityError(f'android-apk: engine compatibility check failed: app RPC contract lacks {token}')
    if 'session_info' not in catalog or 'parentSession' not in catalog or '"jsonl"' not in catalog or '".jsonl"' not in session:
        raise EngineCompatibilityError('android-apk: engine compatibility check failed: Android JSONL session contract changed')
    try:
        engine = archive.read('pi')
    except KeyError:
        raise EngineCompatibilityError('android-apk: engine compatibility check failed: engine archive lacks pi binary')
    rpc_engine_tokens = contract.get('rpcEngineTokens')
    session_engine_tokens = contract.get('sessionEngineTokens')
    if rpc_engine_tokens is None or session_engine_tokens is None:
        raise EngineCompatibilityError(
            'android-apk: engine compatibility check failed: engine-versions.json lacks rpcEngineTokens or sessionEngineTokens')
    for token in list(rpc_engine_tokens) + list(session_engine_tokens):
        if token.encode('utf-8') not in engine:
            raise EngineCompatibilityError(f'android-apk: engine compatibility check failed: engine binary lacks {token}')
    extensions = manifest.get('extensions', [])
    required_extensions = list(contract.get('extensions', []))
    missing = set(required_extensions) - set(extensions)
    if missing:
        raise EngineCompatibilityError(f"android-apk: engine compatibility check failed: missing extensions {', '.join(sorted(missing))}")
    names = set(archive.namelist())
    for extension in required_extensions:
        if not any(name.startswith(f'extensions/{extension}/') for name in names):
            raise EngineCompatibilityError(f'android-apk: engine compatibility check failed: extension files missing: {extension}')
        if not any(name == f'extensions/{extension}/index.js' for name in names):
            raise EngineCompatibilityError(f'android-apk: engine compatibility check failed: extension entry point missing: {extension}')
    for path, tokens in contract.get('extensionTokens', {}).items():
        if path not in names or not all(token.encode('utf-8') in archive.read(path) for token in tokens):
            raise EngineCompatibilityError(f'android-apk: engine compatibility check failed: extension contract changed: {path}')


def material_files(root: Path, paths: list[str]) -> list[tuple[str, Path]]:
    """The material files covered by one version, keyed by their repository-relative path."""
    files = []
    for rel in paths:
        path = root / rel
        if path.is_dir():
            files.extend((item.relative_to(root).as_posix(), item) for item in path.rglob('*') if item.is_file())
        elif path.is_file():
            files.append((rel, path))
        else:
            raise SystemExit(f'android-apk: material source is missing: {rel}')
    return sorted(files, key=lambda item: item[0])


def material_digest(root: Path, paths: list[str]) -> str:
    """SHA-256 over sorted relative paths and file contents, independent for each material set."""
    digest = hashlib.sha256()
    for rel, path in material_files(root, paths):
        digest.update(rel.encode('utf-8'))
        digest.update(b'\0')
        digest.update(path.read_bytes())
        digest.update(b'\0')
    return digest.hexdigest()


def check_material_versions(root: Path | None = None) -> None:
    """The prompt, Skills and knowledge-base versions are pinned independently in engine-versions.json."""
    root = root or (REPO / 'android/app/src/main/assets/nx2a')
    versions = json.loads(ENGINE_VERSIONS.read_text(encoding='utf-8'))
    for key, label in (('prompts', 'prompts'), ('skills', 'Skills'), ('knowledgeBase', 'knowledge base')):
        item = versions.get(key)
        if not isinstance(item, dict) or not item.get('version') or not item.get('paths') or not item.get('sha256'):
            raise SystemExit(f'android-apk: engine-versions.json lacks a complete {key} version entry')
        digest = material_digest(root, item['paths'])
        if digest != item['sha256']:
            raise SystemExit(
                f"android-apk: {label} version {item['version']} does not match the staged sources "
                f"(expected {item['sha256']}, got {digest})")
        print(f"   {label} {item['version']} ({digest[:16]})")


# The app's own version (android/app/build.gradle.kts) and the one an engine package asks for: the shape the
# app reads (0.4.0-alpha03). Numbers, not strings: "0.10" is newer than "0.9".
VERSION = re.compile(r'^v?(\d+)\.(\d+)\.(\d+)(?:-([a-z]+)(\d+))?$', re.IGNORECASE)
LEGACY_VERSION = re.compile(r'^v?(\d+)\.(\d+)-android(?:\.\d+)?$', re.IGNORECASE)
STAGES = {'alpha': 0, 'beta': 1, 'rc': 2, '': 3}


def parse_version(text: str):
    """A version as the app reads it: the base, the stage's place, the stage's number. None when it is unreadable."""
    t = text.strip()
    m = VERSION.match(t)
    if m:
        stage = (m.group(4) or '').lower()
        if stage not in STAGES: return None
        return (int(m.group(1)), int(m.group(2)), int(m.group(3)), STAGES[stage], int(m.group(5) or 0))
    m = LEGACY_VERSION.match(t)
    if m:
        return (int(m.group(1)), int(m.group(2)), 0, STAGES['alpha'], 1)
    return None


def app_version() -> str:
    """The version of the app this build makes"""
    text = (REPO / 'android/app/build.gradle.kts').read_text(encoding='utf-8')
    m = re.search(r'versionName\s*=\s*"([^"]+)"', text)
    return m.group(1) if m else ''


# The engine's sub-agent extension (@tintinweb/pi-subagents) and the wait path of its get_subagent_result
# tool: that wait has no end, and the tool's own answer tells the model to use it ("Use wait: true or check
# back later"). A session that asks for the result of a running agent is then held for as long as that agent
# runs: the player cannot talk to the assistant meanwhile, and every step the agent takes shows up as a tool
# call of that session. A session that started at 22:03 on 2026-11-25 sat in that wait for 38 minutes.
#
# The wait goes, and the tool answers at once: the agent keeps running, and its summary is posted into the
# conversation when it is done - the flow the engine was built for (the completion notification), with the
# wait as the alternative. The tool serves top-level agents only (the engine's own guard above the wait says
# so); a nested agent's own tools are a different implementation, in another file, and are left alone.
#
# The patch is an edit of the engine's own file, so it has to stop the build when the file does not look the
# way this expects: an engine that changed under it would ship the old behaviour silently.
SUBAGENT_PATCHES = (
    (
        '            wait: Type.Optional(Type.Boolean({\n'
        '                description: "If true, wait for the agent to complete before returning. Default: false.",\n'
        '            })),\n',
        '',
    ),
    (
        '            // Wait for completion if requested. Cancellation stops only this tool\n'
        '            // call; the background agent keeps running and remains unconsumed so its\n'
        '            // completion notification can still be delivered.\n'
        '            // Queued agents have no promise yet (it\'s created when the queue starts\n'
        '            // them), so poll until they leave the queue, then await like a running one.\n'
        '            if (params.wait && (record.status === "running" || record.status === "queued")) {\n'
        '                while (record.status === "queued") {\n'
        '                    await abortable(new Promise((resolve) => setTimeout(resolve, QUEUE_WAIT_POLL_MS)), signal);\n'
        '                }\n'
        '                if (record.promise)\n'
        '                    await abortable(record.promise, signal);\n'
        '            }\n',
        '            // nx2a: there is no wait here. This tool answers at once, so a session that asks\n'
        '            // for the result of a running agent gets its status instead of being held until the\n'
        '            // agent is done - the player could not talk to the assistant meanwhile, and every step\n'
        '            // the agent took showed up as a tool call of that session. The agent keeps running,\n'
        '            // and its summary is posted into the conversation when it is done.\n',
    ),
    (
        '                output += "Agent is still running. Use wait: true or check back later.";',
        '                output += "Agent is still running. Do not wait for it: answer with what you have and end your turn - its summary is posted into this conversation when it is done.";',
    ),
)


def patch_engine_subagents(runtime: Path) -> None:
    """The engine's sub-agent extension: get_subagent_result must not hold a session.

    See SUBAGENT_PATCHES for what the wait does and why it goes. Every patch has to match exactly
    once: a file that moved under this stops the build instead of shipping the old behaviour."""
    path = runtime / 'extensions' / 'pi-subagents' / 'dist' / 'index.js'
    if not path.is_file():
        raise SystemExit('android-apk: the engine carries no sub-agent extension (pi-subagents is missing)')
    text = path.read_text(encoding='utf-8')
    for old, new in SUBAGENT_PATCHES:
        found = text.count(old)
        if found != 1:
            raise SystemExit(
                'android-apk: the engine\'s sub-agent extension does not look the way the patch expects '
                f'({found} matches for "{old.strip()[:70]}") - the engine changed: the patch has to be read again')
        text = text.replace(old, new)
    path.write_text(text, encoding='utf-8')


def _stage_engine(package: Path, out: Path, enforce_pin: bool = True, track_latest: bool | None = None) -> dict:
    """The engine out of its package: checked against the package's own manifest, then unpacked where the
    environment's archive takes it (agent/runtime).

    The checks are the build's own: the manifest says which binary the package carries and which app it
    needs. A package that does not hold up to its manifest, or that needs a newer app than this build is,
    stops the build here - not on the player's phone."""
    import zipfile
    with zipfile.ZipFile(package) as z:
        try:
            manifest = json.loads(z.read('manifest.json'))
        except KeyError:
            raise SystemExit(f'android-apk: the engine package {package.name} carries no manifest')
        name = str(manifest.get('name', '')).strip()
        version = str(manifest.get('version', '')).strip()
        sha = str(manifest.get('sha256', '')).strip().lower()
        need = str(manifest.get('minAppVersion', '')).strip()
        if not (name and version and sha):
            raise SystemExit(f'android-apk: the engine package {package.name} says too little about itself')
        digest = hashlib.sha256()
        with z.open('pi') as f:
            for chunk in iter(lambda: f.read(1 << 20), b''):
                digest.update(chunk)
        if digest.hexdigest() != sha:
            raise SystemExit(f'android-apk: the engine package {package.name} is not the one its manifest describes')
        check_engine_compatibility(manifest, z)
        pinned = json.loads(ENGINE_VERSIONS.read_text(encoding='utf-8'))['engine']
        if enforce_pin and version == pinned['version'] and pinned.get('binarySha256') and sha != pinned['binarySha256']:
            raise EngineCompatibilityError(f'android-apk: pinned engine binary hash mismatch for {version}')
        if enforce_pin and not track_latest_enabled(track_latest) and version != pinned['version']:
            raise EngineCompatibilityError(f'android-apk: pinned engine version mismatch: expected {pinned["version"]}, got {version}')
        mine = app_version()
        need_v, mine_v = parse_version(need), parse_version(mine)
        if need_v and mine_v and need_v > mine_v:
            raise SystemExit(
                f'android-apk: the engine {version} needs the app {need} or newer (this build is {mine})')
        target = out / 'agent' / 'runtime'
        if target.exists(): shutil.rmtree(target)
        target.mkdir(parents=True)
        for member in z.infolist():
            if member.is_dir(): continue
            parts = Path(member.filename).parts
            if not member.filename or member.filename.startswith('/') or '..' in parts: continue
            path = target / member.filename
            path.parent.mkdir(parents=True, exist_ok=True)
            with z.open(member) as src, path.open('wb') as dst:
                shutil.copyfileobj(src, dst, 1 << 20)
    binary = target / 'pi'
    if not binary.is_file():
        raise SystemExit('android-apk: the engine package carries no pi binary')
    # the archive carries the permissions, the package does not: the engine is a program
    binary.chmod(0o755)
    if not os.access(binary, os.X_OK):
        raise SystemExit('android-apk: the engine binary is not executable')
    patch_engine_subagents(target)
    print(f'   the engine {version} ({package.stat().st_size / 2**20:.1f} MB packed, '
          f'{sum(m.file_size for m in zipfile.ZipFile(package).infolist()) / 2**20:.0f} MB unpacked)')
    return manifest


def stage_engine(package: Path, out: Path, track_latest: bool | None = None) -> dict:
    """Keep the previous cached archive as a build-time fallback if staging the selected one fails."""
    try:
        manifest = _stage_engine(package, out, track_latest=track_latest)
        print(f'   selected engine package staged: {package.name}')
        return manifest
    except EngineCompatibilityError:
        raise
    except (SystemExit, OSError, ValueError, KeyError) as error:
        folder = package.parent
        pinned = json.loads(ENGINE_VERSIONS.read_text(encoding='utf-8'))['engine']
        previous_version = pinned.get('previousVersion')
        fallback = folder / f'pi-agent-{previous_version}.zip' if previous_version else None
        if fallback is None or not fallback.is_file():
            raise SystemExit(f'android-apk: selected engine failed staging and no previous cached version is available: {error}')
        print(f'::warning::selected engine {package.name} failed staging; attempting previous cached package {fallback.name}: {error}')
        manifest = _stage_engine(fallback, out, enforce_pin=False, track_latest=track_latest)
        if manifest['version'] != previous_version:
            raise SystemExit(f'android-apk: fallback package {fallback.name} is not the declared previous version {previous_version}')
        print(f'::warning::build used fallback engine {manifest["version"]} from {fallback.name}')
        return manifest


def dotnet_runtime(cache):
    """The .NET runtime for an ARM64 Linux host: the newest one of the major the port builds with, checked against the
    SHA-512 in Microsoft's release list. The runtime, not the SDK: the phone only runs the two C# tools (nx_extract and
    the shader translator), which are built on the computer and shipped with the app — the phone cannot build them (its
    SDK crashes without ICU and a restore needs the network), so the SDK's compilers and MSBuild would be dead weight
    there (221 MB against the runtime's 50)"""
    req = urllib.request.Request(DOTNET_INDEX, headers={'User-Agent': 'nx2android-android-apk'})
    with urllib.request.urlopen(req, timeout=120) as r: rel = json.loads(r.read())
    item = None
    for release in rel['releases']:   # newest first
        runtime = release.get('runtime')   # the runtime's own files (the SDK's list holds the SDK's tarball)
        for f in (runtime or {}).get('files', []):
            if f.get('rid') == 'linux-arm64' and f['name'] == 'dotnet-runtime-linux-arm64.tar.gz':
                item = {'url': f['url'], 'hash': f['hash'], 'version': runtime['version']}
                break
        if item: break
    if not item: raise SystemExit(f'no .NET runtime {DOTNET_MAJOR} for linux-arm64 in {DOTNET_INDEX}')
    target = cache / Path(item['url']).name
    if not target.exists():
        print(f'>> the .NET runtime ({item["version"]})')
        req = urllib.request.Request(item['url'], headers={'User-Agent': 'nx2android-android-apk'})
        with urllib.request.urlopen(req, timeout=120) as r, open(target.with_suffix('.part'), 'wb') as f:
            shutil.copyfileobj(r, f, 1 << 20)
        part = target.with_suffix('.part')
        got = hashlib.sha512(part.read_bytes()).hexdigest()
        if got.lower() != item['hash'].lower():
            part.unlink(missing_ok=True)
            raise SystemExit("the .NET runtime's SHA-512 is not the one Microsoft's list gives")
        part.replace(target)
    item['file'] = target
    return item


def add_tree(out: tarfile.TarFile, source: Path, prefix: str) -> int:
    """Adds a folder to the archive, under [prefix]. The bytes it holds are returned."""
    if not source.exists(): return 0
    size = 0
    for path in sorted(source.rglob('*')):
        rel = path.relative_to(source).as_posix()
        member = out.gettarinfo(str(path), arcname=f'{prefix}/{rel}')
        if member.isreg():
            with path.open('rb') as f:
                out.addfile(member, f)
            size += member.size
        else:
            out.addfile(member)
    return size


def add_tarball(out: tarfile.TarFile, source: Path, prefix: str) -> int:
    """Adds the members of a tarball to the archive, under [prefix].

    The members are copied one by one: the tarball's own folder is not written to the disk again (the rootfs is
    close to a gigabyte). A hard link's target is renamed with it, or the app would not find the file it points
    at."""
    if not source.exists(): return 0
    size = 0
    with tarfile.open(source, 'r:gz') as src:
        for member in src:
            name = member.name
            if name in ('.', './'): continue
            if name.startswith('./'): name = name[2:]
            member.name = f'{prefix}/{name}'
            if member.islnk():
                link = member.linkname
                if link.startswith('./'): link = link[2:]
                member.linkname = f'{prefix}/{link}'
            if member.isreg():
                data = src.extractfile(member)
                if data is None: continue
                out.addfile(member, data)
                size += member.size
            else:
                out.addfile(member)
    return size


def payload_archive(assets: Path, apk: Path) -> int:
    """Packs the environment into one archive and stamps it. The bytes it holds unpacked are returned.

    The archive's first path segment says where a file goes (rootfs/, tool/ or agent/), so the app puts the
    trees where they belong in one pass. The permissions travel with the files: the APK's assets carry none, a tar does."""
    apk.mkdir(parents=True, exist_ok=True)
    # The name is not .gz on purpose: the build's asset pipeline takes a .gz asset for a compressed one, takes it
    # apart and stores it again. The .pkg name leaves the archive alone (the app reads the gzip stream itself).
    archive = apk / 'payload.pkg'
    size = 0
    with tarfile.open(archive, 'w:gz', compresslevel=6) as out:
        size += add_tarball(out, assets / 'rootfs.pkg', 'rootfs')
        size += add_tree(out, assets / 'tool', 'tool')
        # the toolchain: the compiler and the .NET runtime, the one folder the porter's own tools live in
        size += add_tree(out, assets / 'toolchain', 'tool/toolchain')
        size += add_tarball(out, assets / 'dotnet.pkg', 'tool/toolchain/dotnet')
        # the assistant's engine: it lives in the assistant's own folder (agent/runtime), and the environment's
        # rebuild puts it there - the player never installs it
        size += add_tree(out, assets / 'agent', 'agent')
    digest = hashlib.sha256()
    with archive.open('rb') as f:
        for chunk in iter(lambda: f.read(1 << 20), b''):
            digest.update(chunk)
    (apk / 'payload-stamp').write_text(digest.hexdigest() + '\n')
    print(f'>> the environment in one archive: {archive.stat().st_size / 2**20:.0f} MB '
          f'({size / 2**20:.0f} MB unpacked), stamp {digest.hexdigest()[:16]}')
    return size


def payload_manifest(apk: Path, size: int, modules) -> None:
    """What is in the app's assets: the archive, its size (the app checks the space before it unpacks it) and
    the driver's folder."""
    manifest = {'schema': 'nx2a.phone-assets.v2',
                'payload': 'payload.pkg',
                'payload_bytes': size,
                'modules': modules,
                'drivers': 'drivers'}
    (apk / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n')


def edge_config(apk: Path, given: str = '', base: str = 'HEAD', edge: str = 'arm-quick'):
    """The global edge config (configs/edge) in the app's assets: the shared core of the edge ref over
    this build's tree, generated from the two refs (devtools/build_edge_config.py). The app seeds it
    into files/configs/edge on the first start, so the build core picker has an edge entry.

    The base is the ref the payload's tool tree is staged from - this checkout (HEAD) by default -
    because the config's base refs are compared against that tree on the phone. --edge-config hands in
    a folder generated earlier instead (the committed packaging/android-apk/edge-config/, the curated
    alpha02 -> trunk edge, is used when no folder is given and it exists). A checkout without the refs
    (CI's tag checkout has no branches) ships no edge config: the app reads a missing one as 'no
    edge', not as an error. A generation that fails with the refs there stops the build - a broken
    config must not ship."""
    target = apk / 'configs' / 'edge'
    if given:
        src = Path(given)
        if not (src / 'manifest.json').is_file():
            raise SystemExit(f'android-apk: {src} holds no edge config (no manifest.json)')
        shutil.copytree(src, target)
        print(f'>> the edge config (from {src})')
        return
    spec = importlib.util.spec_from_file_location('build_edge_config', REPO / 'devtools/build_edge_config.py')
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    for ref in (base, edge):
        if subprocess.run(['git', '-C', str(REPO), 'rev-parse', '--verify', '--quiet', ref],
                          capture_output=True).returncode:
            print(f'>> no edge config: the {ref} ref is not in this checkout '
                  '(a tag checkout has no branches; the app treats a missing edge config as "no edge")')
            return
    man = mod.generate(REPO, base, REPO, edge, target, skip_empty=True)
    if man is None:
        # the build's tree IS the edge ref (a build on the edge branch): main already is the edge,
        # an empty config would only be noise in the picker
        print('>> no edge config in the assets')


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--out', required=True, help="the working tree: the tool's tree is staged there")
    ap.add_argument('--apk-out', required=True, help="what the Gradle build takes as the app's assets")
    ap.add_argument('--finalize', action='store_true', help='pack the environment again after the runtime tools have been staged')
    ap.add_argument('--payload', default='')
    ap.add_argument('--toolchain', default='')
    ap.add_argument('--cache', default='')
    ap.add_argument('--edge-config', default='',
                    help='a ready-made configs/edge folder (default: the committed '
                         'packaging/android-apk/edge-config/ when it exists, else generate it from the refs)')
    ap.add_argument('--no-wheels', action='store_true')
    a = ap.parse_args()
    out = Path(a.out); apk = Path(a.apk_out)
    cache = Path(a.cache or (Path(__file__).resolve().parent / '.cache'))
    if a.finalize:
        # the C# tools and the driver's hooks joined the tool's tree: the archive is packed again
        size = payload_archive(out, apk)
        payload_manifest(apk, size, MODULES if not a.no_wheels else [])
        return 0
    shutil.rmtree(out, ignore_errors=True)
    out.mkdir(parents=True)
    shutil.rmtree(apk, ignore_errors=True)
    apk.mkdir(parents=True)
    check_material_versions()

    # the overlay's pixel font (front_android.c asset('font/ui.bin'), upstream pipeline.ui_font_assets): without it
    # the pause menu draws Latin-1 only and the Chinese/Japanese/Korean labels come out as boxes
    font_d = REPO / 'nxnative/dm/third_party/fusion-pixel-font'
    ui_font = font_d / 'fusion-pixel-12px-proportional-zh_tw.nxpf'
    if not ui_font.is_file(): raise SystemExit(f'{ui_font} is missing (the overlay menu would draw Chinese as boxes)')
    (apk / 'font').mkdir(parents=True)
    shutil.copyfile(ui_font, apk / 'font/ui.bin')
    for lic in sorted(p for p in font_d.rglob('*.txt')):
        dst = apk / 'font' / lic.relative_to(font_d).as_posix()
        dst.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(lic, dst)

    payload = Path(a.payload) if a.payload else cache / 'payload-arm64.tar.gz'
    if not payload.exists(): raise SystemExit(f'{payload} is missing (fetch it from the nixport payload release)')

    tool = out / 'tool'
    (tool / 'tools').mkdir(parents=True, exist_ok=True)
    for name in KEEP:
        src = REPO / name
        if not src.exists(): continue
        copy_tree(src, tool / name, skip=TOOL_SKIP)
    # the phone's own tools (phone_tools/): they travel with the app, in the tool tree's tools folder, so the
    # assistant finds them at $NX2A_REPO/tools/<name>.py without looking for them
    if (REPO / 'phone_tools').is_dir():
        copy_tree(REPO / 'phone_tools', tool / 'tools', skip=TOOL_SKIP)
    # The static embedding model of the local search (phone_tools/memory_search.py): 5.6 MB, built on the
    # computer from the public corpus and published as a release of the public distribution
    # repository (zFitness/public-dist). Fetch it with devtools/fetch_memory_model.py before building.
    # It is optional - the search runs without it, on the lexical side alone - so a build that does
    # not have it is not a broken build.
    model = REPO / '.memembed/memory-embed'
    if (model / 'meta.json').is_file():
        copy_tree(model, tool / 'tools/memory-embed', skip=TOOL_SKIP)
        version = ''
        try:
            version = json.loads((model / 'meta.json').read_text(encoding='utf-8')).get('version', '')
        except (OSError, ValueError):
            pass
        print(f'>> the embedding model of the local search{f" ({version})" if version else ""}')
    else:
        print('>> no embedding model (.memembed/memory-embed): the search runs lexical only')
        print('   fetch it: python3 devtools/fetch_memory_model.py')
    # the tool's own patch script (the interpreter paths of the programs the porter starts) and the SDK's
    # globalization fix (the phone's .NET has no ICU): both are run by the app, so they travel with it
    shutil.copy2(REPO / 'packaging/android-apk/patch_interp.py', tool / 'tools/patch_interp.py')
    shutil.copy2(REPO / 'packaging/android-apk/fix_globalization.py', tool / 'tools/fix_globalization.py')
    # The license texts the app redistributes: its own (the tree's LICENSE carries the GPL-3.0-or-later text, and
    # NOTICE.md says what it covers and who holds the copyright), the index of the third-party components, and the
    # notice of the app's own license. The third-party licenses of the vendored code travel with it, in their own
    # directories.
    for src, dst in (('LICENSE', 'LICENSE'), ('NOTICE.md', 'NOTICE.md'), ('THIRD_PARTY_NOTICES.md', 'THIRD_PARTY_NOTICES.md'), ('android/NOTICE.md', 'android/NOTICE.md')):
        d = tool / dst; d.parent.mkdir(parents=True, exist_ok=True); shutil.copy2(REPO / src, d)
    # the C# tools are built on the phone: the NuGet packages they restore have to be there (no network)
    nuget_packages(tool / 'nxnative' / 'dm' / 'tools' / 'nx_extract', cache / 'nuget')
    # nx_extract itself: built here for linux-arm64, because the phone's .NET SDK cannot build it (its
    # globalization mode stops the SDK, and a restore needs the network)
    nx = tool / 'tools' / 'nx_extract'
    if not (nx / 'nx_extract').exists():
        print('>> nx_extract (linux-arm64): the .NET SDK is missing, the phone cannot build the tool')
    else:
        print(f'>> nx_extract (linux-arm64) at {nx}')
    if not a.no_wheels:
        wheels(tool / 'pylibs', cache / 'pylibs')

    toolchain = Path(a.toolchain) if a.toolchain else cache / 'toolchain'
    if not toolchain.exists(): raise SystemExit(f'{toolchain} is missing (run build_toolchain.py first)')
    print('>> the build tools')
    copy_tree(toolchain, out / 'toolchain')

    # the rootfs is trimmed against the tool tree and the build tools: they have to be there first
    payload_rootfs(payload, out, out)

    # The .NET runtime: the extractor and the shader translator are C# and run on it. They are built on the computer
    # and shipped with the app (the phone cannot build them), so the phone only needs a runtime. It travels in the
    # archive, next to the tools that run on it.
    dotnet = dotnet_runtime(cache)
    shutil.copy2(dotnet['file'], out / 'dotnet.pkg')

    # The Vulkan driver the app ships: a player has one without a network. The app unpacks it into its own folder
    # when it starts (the archive travels; the library does not). It is not part of the environment: the app puts
    # it in its own place and the player picks it there.
    driver_archive(cache, apk / 'drivers')

    # The assistant's engine: pinned by engine-versions.json; NX2A_ENGINE_TRACK_LATEST=1 opts into development tracking.
    stage_engine(engine_package(cache), out)

    # The game profiles: the app does not carry them (half a gigabyte of shader tables), the player imports a
    # package into their own folder. The package is cut here, beside the app that does not carry it, and the
    # app carries only its manifest: the package's name, its digest and its revision. The player compares that
    # with the receipt of what they imported, so the app can say whether there is a newer package - no version
    # rule, no nagging.
    print('>> the game profiles package')
    profiles_manifest, profiles_zip = cut_profiles(REPO / 'nxnative/dm/games', profiles_out(cache))
    (apk / 'profiles.json').write_text(json.dumps(profiles_manifest, indent=2) + '\n')

    # The global edge config: a loose asset (not part of the archive - the app reads it with the asset
    # manager and seeds it into files/configs), and small (3.4 MB), so it travels in every build.
    # Its base is the payload's source: the config's base refs are compared against the phone's tool
    # tree. The committed folder is the curated alpha02 -> trunk edge; without it the build falls back
    # to generating from the refs (which a tag checkout does not have, so it ships no edge config).
    committed = REPO / 'packaging/android-apk/edge-config'
    edge_src = a.edge_config or (str(committed) if (committed / 'manifest.json').is_file() else '')
    edge_config(apk, edge_src, base='HEAD', edge='arm-quick')

    size = payload_archive(out, apk)
    payload_manifest(apk, size, MODULES if not a.no_wheels else [])
    print(f'>> the app\'s assets at {apk}')
    return 0


if __name__ == '__main__':
    sys.exit(main())
