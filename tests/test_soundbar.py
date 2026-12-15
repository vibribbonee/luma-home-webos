"""The TV's direct soundbar control (tools/soundbar.py)."""
import importlib.util
import os
import tempfile
import unittest
from pathlib import Path
from unittest import mock

TOOLS = Path(__file__).resolve().parents[1] / 'tools'


def load():
    spec = importlib.util.spec_from_file_location('soundbar', TOOLS / 'soundbar.py')
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


SETUP = {'id': '3f14bd96-0000', 'host': '192.0.2.10', 'tv_input': 2, 'tv_mode': 'ADAPTIVE',
         'inputs': [{'source': 'HDMI_IN1', 'name': 'Game console', 'shown': True, 'mode': 'GAME'},
                    {'source': 'HDMI_IN2', 'name': 'PC', 'shown': False, 'mode': ''}]}


class FakeBar:
    """Answers like the soundbar's IP control, at one address at a time."""

    def __init__(self, at='192.0.2.10'):
        self.at = at
        self.power = 'powerOff'
        self.source = 'E_ARC'
        self.mode = 'SURROUND'
        self.calls = []

    def rpc(self, host, method, params=None, timeout=5):
        if host != self.at:
            raise OSError('No route to host')
        self.calls.append((method, params))
        if method == 'createAccessToken':
            return {'result': {'AccessToken': 't'}}
        if method == 'powerControl':
            if params and 'power' in params:
                self.power = params['power']
                return {'result': {'success': True}}
            return {'result': {'power': self.power}}
        if method == 'inputSelectControl':
            if 'inputSource' not in params:
                return {'result': {'inputSource': self.source}}
            if params['inputSource'] not in ('HDMI_IN1', 'HDMI_IN2', 'E_ARC'):
                return {'result': {'success': False}}
            self.source = params['inputSource']
            return {'result': {'success': True}}
        if method == 'soundModeControl':
            if params and 'soundMode' in params:
                self.mode = params['soundMode']
                return {'result': {'success': True}}
            return {'result': {'soundMode': self.mode}}
        return {'error': {'code': -32601}}


class SoundbarTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        os.environ['LUMA_ROOT'] = self.tmp.name
        self.sb = load()
        self.switched = []
        self.sb.switch_tv = self.switched.append
        self.sb.time.sleep = lambda s: None

    def tearDown(self):
        os.environ.pop('LUMA_ROOT', None)
        self.tmp.cleanup()

    def test_only_a_well_formed_setup_is_saved(self):
        self.sb.save(SETUP)
        self.assertEqual(self.sb.load(), SETUP)
        for change in ({'id': 'x'}, {'host': 'soundbar.local'}, {'tv_input': 3}, {'tv_input': True},
                       {'inputs': [{'source': 'BT', 'name': 'x'}]}, {'inputs': [{'source': 'HDMI_IN1', 'name': ''}]},
                       {'inputs': [{'source': 'HDMI_IN1', 'name': 'n' * 41}]}):
            with self.subTest(change=change):
                with self.assertRaises(ValueError):
                    self.sb.save(dict(SETUP, **change))
        self.sb.save(None)
        self.assertIsNone(self.sb.load())

    def test_select_powers_on_switches_the_tv_and_the_soundbar(self):
        self.sb.save(SETUP)
        bar = FakeBar()
        with mock.patch.object(self.sb, 'rpc', bar.rpc):
            self.sb.select('HDMI_IN1')
        self.assertEqual(self.switched, [2])
        self.assertEqual((bar.power, bar.source, bar.mode), ('powerOn', 'HDMI_IN1', 'GAME'))

    def test_select_only_leaves_the_tv_alone(self):
        self.sb.save(SETUP)
        bar = FakeBar()
        with mock.patch.object(self.sb, 'rpc', bar.rpc):
            self.sb.select('HDMI_IN2', switch=False)
        self.assertEqual(self.switched, [])
        self.assertEqual(bar.source, 'HDMI_IN2')

    def test_a_soundbar_with_a_new_address_is_found_by_its_id(self):
        self.sb.save(SETUP)
        bar = FakeBar(at='192.0.2.77')
        with mock.patch.object(self.sb, 'rpc', bar.rpc), \
                mock.patch.object(self.sb, 'find', lambda wanted: '192.0.2.77' if wanted == SETUP['id'] else None):
            self.sb.select('HDMI_IN1')
        self.assertEqual(bar.source, 'HDMI_IN1')
        self.assertEqual(self.sb.load()['host'], '192.0.2.77', 'remembered for next time')

    def test_a_soundbar_that_is_gone_says_so(self):
        self.sb.save(SETUP)
        with mock.patch.object(self.sb, 'rpc', FakeBar(at='nowhere').rpc), mock.patch.object(self.sb, 'find', lambda wanted: None):
            with self.assertRaisesRegex(IOError, 'not found'):
                self.sb.select('HDMI_IN1')

    def test_ip_control_off_is_explained(self):
        self.sb.save(SETUP)

        def no_token(host, method, params=None, timeout=5):
            return {'result': {}} if method == 'createAccessToken' else {'result': {'success': True}}

        with mock.patch.object(self.sb, 'rpc', no_token), mock.patch.object(self.sb, 'find', lambda wanted: '192.0.2.10'):
            with self.assertRaisesRegex(IOError, 'IP control'):
                self.sb.select('HDMI_IN1')

    def test_find_matches_by_device_id_not_by_address(self):
        ids = {'192.0.2.5': 'someone-else', '192.0.2.9': SETUP['id']}

        class Conn:
            def close(self):
                pass

        def connect(address, timeout):
            if address[0] not in ids:
                raise OSError('closed')
            return Conn()

        with mock.patch.object(self.sb.socket, 'create_connection', connect):
            self.assertEqual(self.sb.find(SETUP['id'], prefix='192.0.2.', port_check=ids.get), '192.0.2.9')
            self.assertIsNone(self.sb.find('unknown', prefix='192.0.2.', port_check=ids.get))

    def test_sound_mode_follows_the_tv_input(self):
        self.sb.save(SETUP)
        bar = FakeBar()
        with mock.patch.object(self.sb, 'rpc', bar.rpc):
            bar.source = 'HDMI_IN1'
            self.sb.follow(2)
            self.assertEqual(bar.mode, 'GAME', 'on the soundbar input: the device behind it decides')
            self.sb.follow(1)
            self.assertEqual(bar.mode, 'ADAPTIVE', 'anywhere else: the TV mode')
            bar.mode = 'MUSIC'
            bar.source = 'HDMI_IN2'
            self.sb.follow(2)
            self.assertEqual(bar.mode, 'MUSIC', 'an input set to Unchanged leaves the mode alone')

    def test_a_missing_soundbar_never_breaks_following(self):
        self.sb.save(SETUP)
        with mock.patch.object(self.sb, 'rpc', FakeBar(at='nowhere').rpc):
            self.sb.follow(1)

    def test_unknown_inputs_are_refused(self):
        self.sb.save(SETUP)
        with self.assertRaises(ValueError):
            self.sb.select('BT')


if __name__ == '__main__':
    unittest.main()
