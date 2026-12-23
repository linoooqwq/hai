import os
import json
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest.mock import patch

import importlib.util

PATCH_TEST = Path(__file__).with_name('test_engine_subagent_patch.py')
PATCH_SPEC = importlib.util.spec_from_file_location('test_engine_subagent_patch', PATCH_TEST)
PATCH_MODULE = importlib.util.module_from_spec(PATCH_SPEC)
PATCH_SPEC.loader.exec_module(PATCH_MODULE)
build_assets = PATCH_MODULE.build_assets


class EngineVersionTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.cache = self.root / 'cache'
        self.cache.mkdir()
        self.versions = self.root / 'engine-versions.json'
        self.manifest = {
            'engine': {
                'version': 'r1.6.0-4',
                'tag': 'v1.6.0-4',
                'previousVersion': 'r1.5.0',
                'archiveSha256': '',
            },
            'compatibility': {
                'rpcCommands': [],
                'rpcEvents': [],
                'rpcEngineTokens': [],
                'sessionEngineTokens': [],
                'extensions': [],
                'extensionTokens': {},
                'sessionFormat': 'test',
            },
        }
        self.write_versions()
        self.version_patch = patch.object(build_assets, 'ENGINE_VERSIONS', self.versions)
        self.version_patch.start()
        self.addCleanup(self.version_patch.stop)

    def write_versions(self):
        self.versions.write_text(json.dumps(self.manifest), encoding='utf-8')

    def write_android_sources(self, app='"prompt"', catalog='session_info parentSession "jsonl"', session='".jsonl"'):
        base = self.root / 'android/app/src/main/java/com/nx/android/agent'
        (base / 'env').mkdir(parents=True, exist_ok=True)
        (base / 'runtime').mkdir(parents=True, exist_ok=True)
        (base / 'env/PiAgentChat.kt').write_text(app, encoding='utf-8')
        (base / 'env/PiSessionCatalog.kt').write_text(catalog, encoding='utf-8')
        (base / 'runtime/AgentSessionStore.kt').write_text(session, encoding='utf-8')

    def write_zip(self, name, entries):
        path = self.root / name
        with zipfile.ZipFile(path, 'w') as archive:
            for member, data in entries.items():
                archive.writestr(member, data)
        return path

    def test_pinned_release_tag_and_name(self):
        self.assertEqual(
            ('v1.6.0-4', 'pi-agent-r1.6.0-4.zip'),
            build_assets.pinned_engine_release({'version': 'r1.6.0-4'}),
        )
        self.assertEqual(
            ('v1.6.0-4', 'pi-agent-r1.6.0-4.zip'),
            build_assets.pinned_engine_release({'version': 'r1.6.0-4', 'tag': 'v1.6.0-4'}),
        )

    def test_default_selects_manifest_pin(self):
        package_dir = self.cache / 'pi-respack'
        package_dir.mkdir()
        (package_dir / 'pi-agent-r1.6.0-4.zip').touch()
        with patch.dict(os.environ, {'NX2A_ENGINE_TRACK_LATEST': '0'}):
            with patch.object(build_assets, 'engine_release', side_effect=AssertionError('network must not be queried')):
                self.assertEqual('pi-agent-r1.6.0-4.zip', build_assets.engine_package(self.cache).name)

    def test_missing_pinned_package_downloads_from_manifest_tag(self):
        requested = []

        class Response:
            def __init__(self):
                self.data = b'zip-bytes'

            def read(self, size=-1):
                if size in (-1, None):
                    data, self.data = self.data, b''
                    return data
                data, self.data = self.data[:size], self.data[size:]
                return data

            def __enter__(self):
                return self

            def __exit__(self, *args):
                return False

        def fake_urlopen(req, timeout=None):
            requested.append(req.full_url)
            return Response()

        with patch.dict(os.environ, {'NX2A_ENGINE_TRACK_LATEST': '0'}):
            with patch.object(build_assets.urllib.request, 'urlopen', side_effect=fake_urlopen):
                path = build_assets.engine_package(self.cache)
        self.assertEqual('pi-agent-r1.6.0-4.zip', path.name)
        self.assertEqual(
            'https://github.com/NixPort/pi-respack/releases/download/v1.6.0-4/pi-agent-r1.6.0-4.zip',
            requested[0],
        )

    def test_development_tracking_selects_latest(self):
        package_dir = self.cache / 'pi-respack'
        package_dir.mkdir()
        (package_dir / 'pi-agent-r1.7.0.zip').touch()
        with patch.dict(os.environ, {'NX2A_ENGINE_TRACK_LATEST': '1'}):
            with patch.object(build_assets, 'engine_release', return_value=('v1.7.0', 'pi-agent-r1.7.0.zip')):
                self.assertEqual('pi-agent-r1.7.0.zip', build_assets.engine_package(self.cache).name)

    def test_development_tracking_can_be_explicit(self):
        package_dir = self.cache / 'pi-respack'
        package_dir.mkdir()
        (package_dir / 'pi-agent-r1.8.0.zip').touch()
        with patch.dict(os.environ, {'NX2A_ENGINE_TRACK_LATEST': '0'}):
            with patch.object(build_assets, 'engine_release', return_value=('v1.8.0', 'pi-agent-r1.8.0.zip')):
                self.assertEqual('pi-agent-r1.8.0.zip', build_assets.engine_package(self.cache, True).name)

    def test_latest_release_api_uses_ci_token_and_github_headers(self):
        class Response:
            def __enter__(self): return self
            def __exit__(self, *args): return False
            def read(self): return json.dumps({'tag_name': 'v1.9.0', 'assets': [
                {'name': 'pi-agent-r1.9.0.zip'}]}).encode()

        seen = []
        def fake_urlopen(request, timeout=None):
            seen.append(request)
            return Response()

        with patch.dict(os.environ, {'GH_TOKEN': 'ci-token'}, clear=False):
            with patch.object(build_assets.urllib.request, 'urlopen', side_effect=fake_urlopen):
                self.assertEqual(('v1.9.0', 'pi-agent-r1.9.0.zip'), build_assets.engine_release())
        self.assertEqual('Bearer ci-token', seen[0].headers['Authorization'])
        self.assertEqual('application/vnd.github+json', seen[0].headers['Accept'])
        self.assertIn('nx2android-android-apk', seen[0].headers['User-agent'])

    def test_cache_keeps_previous_version_while_downloading_new_one(self):
        package_dir = self.cache / 'pi-respack'
        package_dir.mkdir()
        previous = package_dir / 'pi-agent-r1.5.0.zip'
        previous.write_bytes(b'previous-package')

        class Response:
            def __init__(self):
                self.data = b'new-package'

            def read(self, size=-1):
                if size in (-1, None):
                    data, self.data = self.data, b''
                    return data
                data, self.data = self.data[:size], self.data[size:]
                return data

            def __enter__(self):
                return self

            def __exit__(self, *args):
                return False

        self.manifest['engine']['version'] = 'r1.6.0-4'
        self.manifest['engine']['archiveSha256'] = ''
        self.write_versions()
        with patch.dict(os.environ, {'NX2A_ENGINE_TRACK_LATEST': '0'}):
            with patch.object(build_assets.urllib.request, 'urlopen', return_value=Response()):
                selected = build_assets.engine_package(self.cache)
        self.assertEqual('pi-agent-r1.6.0-4.zip', selected.name)
        self.assertTrue(previous.is_file())
        self.assertEqual(b'previous-package', previous.read_bytes())
        self.assertEqual(b'new-package', selected.read_bytes())

    def test_incompatible_contract_stops_build(self):
        self.manifest['compatibility']['rpcCommands'] = ['missing_command']
        self.write_versions()
        self.write_android_sources(app='"different"')
        with patch.object(build_assets, 'REPO', self.root):
            with zipfile.ZipFile(self.write_zip('empty.zip', {'pi': b'pi'}), 'r') as archive:
                with self.assertRaisesRegex(SystemExit, 'lacks missing_command'):
                    build_assets.check_engine_compatibility({}, archive)

    def test_engine_binary_rpc_contract_is_checked(self):
        self.manifest['compatibility']['rpcEngineTokens'] = ['new_session']
        self.write_versions()
        self.write_android_sources()
        with patch.object(build_assets, 'REPO', self.root):
            with zipfile.ZipFile(self.write_zip('engine.zip', {'pi': b'other'}), 'r') as archive:
                with self.assertRaisesRegex(build_assets.EngineCompatibilityError, 'engine binary lacks new_session'):
                    build_assets.check_engine_compatibility({}, archive)

    def test_engine_binary_session_contract_is_checked(self):
        self.manifest['compatibility']['sessionEngineTokens'] = ['session_info', '.jsonl']
        self.write_versions()
        self.write_android_sources()
        with patch.object(build_assets, 'REPO', self.root):
            with zipfile.ZipFile(self.write_zip('engine.zip', {'pi': b'session_info'}), 'r') as archive:
                with self.assertRaisesRegex(build_assets.EngineCompatibilityError, 'engine binary lacks .jsonl'):
                    build_assets.check_engine_compatibility({}, archive)

    def test_android_session_contract_is_checked(self):
        self.write_versions()
        self.write_android_sources(catalog='session_info parentSession .jsonl')
        with patch.object(build_assets, 'REPO', self.root):
            with zipfile.ZipFile(self.write_zip('engine.zip', {'pi': b'pi'}), 'r') as archive:
                with self.assertRaisesRegex(build_assets.EngineCompatibilityError, 'Android JSONL session contract changed'):
                    build_assets.check_engine_compatibility({}, archive)

    def test_extension_contract_is_checked(self):
        self.manifest['compatibility']['extensions'] = ['pi-subagents']
        self.write_versions()
        self.write_android_sources()
        with patch.object(build_assets, 'REPO', self.root):
            with zipfile.ZipFile(self.write_zip('engine.zip', {'pi': b'pi'}), 'r') as archive:
                with self.assertRaisesRegex(build_assets.EngineCompatibilityError, 'missing extensions pi-subagents'):
                    build_assets.check_engine_compatibility({}, archive)

    def test_extension_entry_and_markers_are_checked(self):
        self.manifest['compatibility']['extensions'] = ['pi-subagents']
        self.manifest['compatibility']['extensionTokens'] = {'extensions/pi-subagents/index.js': ['marker']}
        self.write_versions()
        self.write_android_sources()
        entries = {'pi': b'pi', 'extensions/pi-subagents/index.js': b'other'}
        with patch.object(build_assets, 'REPO', self.root):
            with zipfile.ZipFile(self.write_zip('engine.zip', entries), 'r') as archive:
                with self.assertRaisesRegex(build_assets.EngineCompatibilityError, 'extension contract changed'):
                    build_assets.check_engine_compatibility({'extensions': ['pi-subagents']}, archive)

    def test_material_versions_are_independent_and_fail_on_mismatch(self):
        root = self.root / 'nx2a'
        (root / 'agent/dot-agents/skills').mkdir(parents=True)
        (root / 'agent/workspace/knowledge').mkdir(parents=True)
        (root / 'AGENTS.md').write_text('agents v1', encoding='utf-8')
        (root / 'agent/dot-pi/agent/agents').mkdir(parents=True)
        (root / 'agent/dot-pi/agent/agents/gamespec.md').write_text('gamespec v1', encoding='utf-8')
        (root / 'agent/dot-agents/skills/SKILL.md').write_text('skills v1', encoding='utf-8')
        (root / 'agent/workspace/knowledge/kb.md').write_text('knowledge v1', encoding='utf-8')
        prompts = ['AGENTS.md', 'agent/dot-pi/agent/agents/gamespec.md']
        self.manifest['prompts'] = {'version': 'prompts-v1', 'paths': prompts, 'sha256': build_assets.material_digest(root, prompts)}
        self.manifest['skills'] = {
            'version': 'skills-v1',
            'paths': ['agent/dot-agents/skills'],
            'sha256': build_assets.material_digest(root, ['agent/dot-agents/skills']),
        }
        self.manifest['knowledgeBase'] = {
            'version': 'kb-v1',
            'paths': ['agent/workspace/knowledge'],
            'sha256': build_assets.material_digest(root, ['agent/workspace/knowledge']),
        }
        self.write_versions()
        build_assets.check_material_versions(root)
        (root / 'agent/dot-agents/skills/SKILL.md').write_text('skills v2', encoding='utf-8')
        with self.assertRaisesRegex(SystemExit, 'Skills version skills-v1 does not match'):
            build_assets.check_material_versions(root)

    def test_staging_failure_uses_previous_cached_archive(self):
        folder = self.cache / 'pi-respack'
        folder.mkdir()
        selected = folder / 'pi-agent-r1.6.0-4.zip'
        previous = folder / 'pi-agent-r1.5.0.zip'
        for path, version in ((selected, 'r1.6.0-4'), (previous, 'r1.5.0')):
            with zipfile.ZipFile(path, 'w') as archive:
                archive.writestr('manifest.json', json.dumps({'version': version}))
        with patch.object(build_assets, '_stage_engine', side_effect=[SystemExit('stage rejected'), {'version': 'r1.5.0'}]) as stage:
            result = build_assets.stage_engine(selected, self.root / 'out')
        self.assertEqual('r1.5.0', result['version'])
        self.assertEqual(previous, stage.call_args.args[0])

    def test_compatibility_failure_does_not_fall_back(self):
        folder = self.cache / 'pi-respack'
        folder.mkdir()
        selected = folder / 'pi-agent-r1.6.0-4.zip'
        (folder / 'pi-agent-r1.5.0.zip').touch()
        with patch.object(build_assets, '_stage_engine', side_effect=build_assets.EngineCompatibilityError('compat failed')) as stage:
            with self.assertRaisesRegex(build_assets.EngineCompatibilityError, 'compat failed'):
                build_assets.stage_engine(selected, self.root / 'out')
        self.assertEqual(1, stage.call_count)

    def test_staging_failure_without_previous_package_is_reported(self):
        folder = self.cache / 'pi-respack'
        folder.mkdir()
        selected = folder / 'pi-agent-r1.6.0-4.zip'
        with patch.object(build_assets, '_stage_engine', side_effect=SystemExit('stage rejected')):
            with self.assertRaisesRegex(SystemExit, 'no previous cached version is available'):
                build_assets.stage_engine(selected, self.root / 'out')


if __name__ == '__main__':
    unittest.main()
