#!/usr/bin/python
"""Route an LG Home press: straight to a linked LumaX, else through Home Assistant, else the TV itself.

Tap/hold Home on the LG remote while LumaX routing is on (docs/direct-link.md):
- home: the TV switches to the Streamer's input and LumaX opens its launcher;
- quick: Room controls where the person is looking: LumaX's own over the Streamer's picture, otherwise
  Luma's quick panel over whatever the TV shows.
"""
from __future__ import print_function

import json
import os
import signal
import subprocess
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import lumax_link  # noqa: E402
try:
    from urllib.request import HTTPRedirectHandler, Request, build_opener
except ImportError:
    from urllib2 import HTTPRedirectHandler, Request, build_opener

ROOT = '/var/lib/webosbrew/lumahome'
APP = 'com.spinoff.lumahome'


def timed_out(_signal, _frame):
    raise IOError('LumaX route timed out')


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


def home_assistant(view):
    with open(ROOT + '/connection.json') as source:
        pairing = json.load(source)
    url = pairing['last_url']
    if url.startswith('http://'):
        try:
            with open(ROOT + '/ha-endpoint.json') as source:
                endpoint = json.load(source)
            if endpoint['uuid'] == pairing['uuid']:
                url = endpoint['url']
        except (IOError, ValueError, KeyError):
            pass
    # Prevent following service redirects with the TV's access token.
    request = Request(url + '/api/services/luma_home/open',
                      json.dumps({'tv_id': pairing['tv_id'], 'view': view}).encode('utf-8'),
                      {'Authorization': 'Bearer ' + pairing['token'], 'Content-Type': 'application/json'})
    if not pairing['tv_id']:
        raise ValueError('The TV has no paired identity')
    # Quick Menu routing can wait for a just-requested HDMI switch to settle.
    timeout = 3.2 if view == 'quick' else 1.2
    response = build_opener(NoRedirect()).open(request, timeout=timeout)
    try:
        return response.getcode() == 200
    finally:
        response.close()


def local(view):
    overlay = view == 'quick'
    payload = {'id': APP + '.overlay' if overlay else APP, 'keepAlive': True,
               'params': {'quick': True, 'toggle': False} if overlay else {'luma': 'home'}}
    subprocess.call(['/usr/bin/luna-send', '-n', '1', '-f',
                     'luna://com.webos.applicationManager/launch', json.dumps(payload)])


def foreground():
    try:
        p = subprocess.Popen(['/usr/bin/luna-send', '-w', '800', '-n', '1', '-f',
                              'luna://com.webos.applicationManager/getForegroundAppInfo', '{}'],
                             stdout=subprocess.PIPE, stderr=open(os.devnull, 'wb'))
        out = p.communicate()[0]
        return json.loads(out.decode('utf-8') if isinstance(out, bytes) else out).get('appId', '')
    except (OSError, ValueError):
        return ''


def switch_input(port):
    subprocess.call(['/usr/bin/luna-send', '-n', '1', '-f', 'luna://com.webos.applicationManager/launch',
                     json.dumps({'id': 'com.webos.app.hdmi%d' % port})])


def direct(view, link):
    """True when the linked Streamer took care of it (or the input switch alone did)."""
    port = link['input']
    on_streamer = foreground() == 'com.webos.app.hdmi%d' % port
    if view == 'quick':
        if not on_streamer:
            return False  # Luma's own panel over this input
        try:
            lumax_link.call('/v1/home', {'view': 'quick'}, timeout=1.5, link=link)
            return True
        except IOError:
            return False
    # home: never wait for the Streamer before switching; a sleeping one wakes from the switch (HDMI-CEC),
    # so keep asking for its launcher for a few seconds.
    if not on_streamer:
        switch_input(port)
    deadline = time.time() + (5 if not on_streamer else 1.5)
    while True:
        try:
            lumax_link.call('/v1/home', {'view': 'home'}, timeout=1.0, link=link)
            return True
        except IOError:
            if time.time() >= deadline:
                return True  # the input switched; LumaX shows what it showed before
            time.sleep(0.4)


if __name__ == '__main__':
    view = sys.argv[1]
    if view not in ('home', 'quick'):
        sys.exit(1)
    link = lumax_link.load()
    if link is not None:
        if not direct(view, link):
            local(view)
        sys.exit(0)
    signal.signal(signal.SIGALRM, timed_out)
    signal.alarm(4 if view == 'quick' else 2)
    try:
        routed = home_assistant(view)
    except Exception:
        routed = False
    finally:
        signal.alarm(0)
    if not routed:
        local(view)
