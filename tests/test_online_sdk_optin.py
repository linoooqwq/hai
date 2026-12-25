"""The online SDK opt-in: NX2A_ALLOW_ONLINE_SDK=1 (set by build_ipa_from_nsp.collect_nros for a profile with `online_sdk 1`) packs an NRO that exports EOS_Platform_Create; without it the NRO is refused.

From upstream nx2arm cedaee93 (nxnative/dm/tools/tests/test_online_sdk_optin.py),
adapted to this fork's tests/ layout. The default has to stay "refuse": every game without the opt-in plays offline.
"""
import importlib.util
import os
from pathlib import Path
import sys
import unittest
from unittest import mock

TOOLS = Path(__file__).resolve().parents[1] / 'nxnative/dm/gfx/tools'
sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'nxnative/dm/tools'))


def load(name):
    spec = importlib.util.spec_from_file_location(name, Path(__file__).resolve().parents[1] / 'nxnative/dm/tools' / (name + '.py'))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class OnlineSdkOptIn(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.nro_collect = load('nro_collect')

    def test_default_refuses(self):
        with mock.patch.dict(os.environ, {}, clear=False), mock.patch('nso_syms.dynsyms', create=True, return_value=[('EOS_Platform_Create', True, 0)]):
            os.environ.pop('NX2A_ALLOW_ONLINE_SDK', None)
            self.assertEqual(self.nro_collect.online_sdk(b'x'), 'Epic Online Services SDK')

    def test_opt_in_packs(self):
        with mock.patch.dict(os.environ, {'NX2A_ALLOW_ONLINE_SDK': '1'}), mock.patch('nso_syms.dynsyms', create=True, return_value=[('EOS_Platform_Create', True, 0)]):
            self.assertIsNone(self.nro_collect.online_sdk(b'x'))


if __name__ == '__main__':
    unittest.main()
