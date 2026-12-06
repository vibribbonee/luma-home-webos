"""The TV side of the direct LumaX link (tools/lumax_link.py, tools/lumax-home.py)."""
import hashlib
import hmac
import importlib.util
import json
import os
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from unittest import mock

TOOLS = Path(__file__).resolve().parents[1] / 'tools'
SECRET = '00' * 32
# Shared with android-native/app/src/test/java/com/gathin/tvhome/LumaLinkTest.java.
VECTOR = 'f0ffc4172996539485853819ec217b73c0738743bd527cd48efb3b09d819ad0a'


def load(name, filename):
    spec = importlib.util.spec_from_file_location(name, TOOLS / filename)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class LinkTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        os.environ['LUMA_ROOT'] = self.tmp.name
        self.link = load('lumax_link', 'lumax_link.py')
        self.good = {'id': 'abcdef12-3456', 'name': 'Bedroom Streamer', 'host': '127.0.0.1', 'port': 1,
                     'secret': SECRET, 'input': 2}

    def tearDown(self):
        os.environ.pop('LUMA_ROOT', None)
        self.tmp.cleanup()

    def test_signature_matches_lumax(self):
        self.assertEqual(VECTOR, self.link.signature(SECRET, '1700000000', '0123456789abcdef', '/v1/home',
                                                     '{"view":"quick"}'))

    def test_only_a_well_formed_link_is_saved(self):
        self.link.save(self.good)
        self.assertEqual(self.link.load(), self.good)
        self.assertEqual(os.stat(self.link.LINK).st_mode & 0o777, 0o600, 'the secret stays private')
        for key, bad in (('secret', 'short'), ('secret', 'Z' * 64), ('input', 3), ('input', True),
                         ('port', 0), ('port', '80'), ('host', 'a b'), ('host', 'http://x'), ('id', 'x'),
                         ('name', 'n' * 61)):
            with self.subTest(key=key, bad=bad):
                with self.assertRaises(ValueError):
                    self.link.save(dict(self.good, **{key: bad}))
        self.assertEqual(self.link.load(), self.good, 'a bad update leaves the link alone')
        self.link.save(None)
        self.assertIsNone(self.link.load())
        self.link.save(None)  # unlinking twice is fine

    def test_a_damaged_file_means_not_linked(self):
        with open(self.link.LINK, 'w') as f:
            f.write('{not json')
        self.assertIsNone(self.link.load())

    def test_unlinked_calls_fail_cleanly(self):
        with self.assertRaises(IOError):
            self.link.call('/v1/ping')

    def test_signed_round_trip_with_a_lumax_stand_in(self):
        seen = []

        class Handler(BaseHTTPRequestHandler):
            def do_POST(self):
                body = self.rfile.read(int(self.headers['Content-Length'])).decode()
                expected = hmac.new(SECRET.encode(), '\n'.join([self.headers['X-Luma-Time'], self.headers['X-Luma-Nonce'],
                                                                 self.path, body]).encode(), hashlib.sha256).hexdigest()
                ok = self.headers['X-Luma-Signature'] == expected and self.headers['X-Luma-Link'] == 'abcdef12-3456'
                seen.append((self.path, json.loads(body), ok))
                reply = json.dumps({'ok': ok}).encode()
                self.send_response(200 if ok else 401)
                self.send_header('Content-Length', str(len(reply)))
                self.end_headers()
                self.wfile.write(reply)

            def log_message(self, *args):
                pass

        server = HTTPServer(('127.0.0.1', 0), Handler)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            self.link.save(dict(self.good, port=server.server_address[1]))
            self.assertEqual(self.link.call('/v1/home', {'view': 'quick'}), {'ok': True})
            self.assertEqual(seen, [('/v1/home', {'view': 'quick'}, True)])
            with self.assertRaises(IOError):
                self.link.call('/v1/home', {}, link=dict(self.good, port=server.server_address[1], secret='11' * 32))
        finally:
            server.shutdown()


class HomeRoutingTest(unittest.TestCase):
    """What an LG Home press does once the TV is linked."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        os.environ['LUMA_ROOT'] = self.tmp.name
        self.home = load('lumax_home', 'lumax-home.py')
        self.link = {'id': 'abcdef12-3456', 'host': '127.0.0.1', 'port': 1, 'secret': SECRET, 'input': 2}
        self.calls = []
        self.switched = []
        self.home.lumax_link.call = self.fake_call
        self.home.switch_input = self.switched.append
        self.home.time.sleep = lambda s: None
        self.reachable = True

    def tearDown(self):
        os.environ.pop('LUMA_ROOT', None)
        self.tmp.cleanup()

    def fake_call(self, path, body=None, timeout=1.5, link=None):
        self.calls.append((path, body))
        if not self.reachable:
            raise IOError('asleep')
        return {'ok': True}

    def press(self, view, showing):
        with mock.patch.object(self.home, 'foreground', return_value=showing):
            return self.home.direct(view, self.link)

    def test_home_over_another_input_switches_then_opens_lumax(self):
        self.assertTrue(self.press('home', 'com.webos.app.hdmi1'))
        self.assertEqual(self.switched, [2])
        self.assertEqual(self.calls, [('/v1/home', {'view': 'home'})])

    def test_home_on_the_streamer_only_asks_lumax(self):
        self.assertTrue(self.press('home', 'com.webos.app.hdmi2'))
        self.assertEqual(self.switched, [])

    def test_a_sleeping_streamer_still_gets_the_input_switch(self):
        self.reachable = False
        clock = iter(range(0, 100))
        with mock.patch.object(self.home.time, 'time', lambda: next(clock)):
            self.assertTrue(self.press('home', 'youtube.leanback.v4'))
        self.assertEqual(self.switched, [2])
        self.assertGreater(len(self.calls), 1, 'keeps asking while the Streamer wakes')

    def test_quick_goes_where_the_person_is_looking(self):
        self.assertFalse(self.press('quick', 'com.webos.app.hdmi1'), "Luma's own panel over another input")
        self.assertEqual(self.calls, [])
        self.assertTrue(self.press('quick', 'com.webos.app.hdmi2'))
        self.assertEqual(self.calls, [('/v1/home', {'view': 'quick'})])

    def test_quick_falls_back_to_the_tv_when_lumax_is_away(self):
        self.reachable = False
        self.assertFalse(self.press('quick', 'com.webos.app.hdmi2'))


if __name__ == '__main__':
    unittest.main()
