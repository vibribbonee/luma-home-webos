#!/usr/bin/python
# -*- coding: utf-8 -*-
"""Select a Samsung soundbar input over the soundbar's own IP control (JSON-RPC over HTTPS, port 1516).

The soundbar is set up from LumaX (soundbar.json): its permanent device id, its last address, the TV input it
is on and a name per soundbar input. When the saved address stops answering, the soundbar is found again on
this subnet by that device id (DHCP addresses change). No Home Assistant involved.

    soundbar.py select HDMI_IN1      the TV goes to the soundbar's input, the soundbar to HDMI_IN1
    soundbar.py select-only HDMI_IN1 only the soundbar (the launcher switches the TV itself)
    soundbar.py follow 2             the TV now shows HDMI 2: apply the matching sound mode
    soundbar.py status               what is configured (never the token)
"""
from __future__ import print_function

import json
import os
import re
import socket
import ssl
import subprocess
import sys
import threading
import time

try:
    from urllib.request import Request, urlopen
except ImportError:  # Python 2 on older webOS
    from urllib2 import Request, urlopen

ROOT = os.environ.get('LUMA_ROOT', '/var/lib/webosbrew/lumahome')
CONFIG = ROOT + '/soundbar.json'
SOURCES = ('HDMI_IN1', 'HDMI_IN2')
MODES = ('', 'STANDARD', 'SURROUND', 'GAME', 'MUSIC', 'DTS_VIRTUAL_X', 'ADAPTIVE')
try:
    TEXT = (str, unicode)  # noqa: F821 - Python 2
except NameError:
    TEXT = (str,)


def valid(cfg):
    """A soundbar setup exactly as LumaX sends it."""
    if not isinstance(cfg, dict):
        return False
    try:
        if not re.match(r'^[A-Za-z0-9-]{8,64}$', cfg['id']):
            return False
        if not re.match(r'^(?:\d{1,3}\.){3}\d{1,3}$', cfg['host']):
            return False
        if cfg['tv_input'] not in (1, 2) or isinstance(cfg['tv_input'], bool):
            return False
        inputs = cfg['inputs']
        if not isinstance(inputs, list) or len(inputs) > len(SOURCES):
            return False
        for item in inputs:
            if item.get('source') not in SOURCES or not isinstance(item.get('name'), TEXT) \
                    or not 0 < len(item['name']) <= 40 or not isinstance(item.get('shown', True), bool) \
                    or item.get('mode', '') not in MODES:
                return False
        return cfg.get('tv_mode', '') in MODES
    except (KeyError, TypeError, AttributeError):
        return False


def load():
    try:
        with open(CONFIG) as source:
            cfg = json.load(source)
    except (IOError, OSError, ValueError):
        return None
    return cfg if valid(cfg) else None


def save(cfg):
    if cfg is None:
        try:
            os.unlink(CONFIG)
        except OSError:
            pass
        return
    if not valid(cfg):
        raise ValueError('Invalid soundbar setup')
    keep = {'id': cfg['id'], 'host': cfg['host'], 'tv_input': cfg['tv_input'],
            'tv_mode': cfg.get('tv_mode', ''),
            'inputs': [{'source': i['source'], 'name': i['name'], 'shown': i.get('shown', True),
                        'mode': i.get('mode', 'GAME')} for i in cfg['inputs']]}
    tmp = CONFIG + '.tmp'
    with open(tmp, 'w') as target:
        json.dump(keep, target)
    os.chmod(tmp, 420)
    os.rename(tmp, CONFIG)


def _context():
    try:
        return ssl._create_unverified_context()  # the soundbar's certificate is self-signed
    except AttributeError:
        return None


def rpc(host, method, params=None, timeout=5):
    body = {'jsonrpc': '2.0', 'method': method, 'id': 1}
    if params is not None:
        body['params'] = params
    request = Request('https://%s:1516/' % host, json.dumps(body).encode('utf-8'),
                      {'Content-Type': 'application/json', 'Accept': 'application/json'})
    context = _context()
    response = urlopen(request, timeout=timeout, context=context) if context else urlopen(request, timeout=timeout)
    try:
        return json.loads(response.read().decode('utf-8'))
    finally:
        response.close()


def command(host, method, **params):
    """One authorised call; IP control hands out one token at a time, so get a fresh one."""
    token = rpc(host, 'createAccessToken').get('result', {}).get('AccessToken')
    if not token:
        raise IOError('Turn on IP control for the soundbar in the SmartThings app.')
    params['AccessToken'] = token
    reply = rpc(host, method, params)
    if 'result' not in reply:
        raise IOError('The soundbar refused %s' % method)
    return reply['result']


def device_id(host, timeout=2):
    """The soundbar's stable id from its device API (port 8001), or None."""
    try:
        response = urlopen('http://%s:8001/api/v2/' % host, timeout=timeout)
        try:
            device = json.loads(response.read().decode('utf-8')).get('device', {})
        finally:
            response.close()
    except Exception:  # noqa: BLE001 - anything unreachable or odd is simply "not it"
        return None
    if not str(device.get('ModelNumber', '')).upper().startswith('HW-'):
        return None
    return str(device.get('duid') or device.get('id') or '').replace('uuid:', '') or None


def own_prefix():
    probe = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        probe.connect(('192.0.2.1', 9))  # no packet is sent; this only picks the outgoing interface
        address = probe.getsockname()[0]
    finally:
        probe.close()
    return address.rsplit('.', 1)[0] + '.'


def find(wanted_id, prefix=None, port_check=None):
    """The soundbar's current address on this /24, matched by device id."""
    prefix = prefix or own_prefix()
    found = []
    lock = threading.Lock()

    def probe(host):
        try:
            sock = socket.create_connection((host, 8001), 0.4)
            sock.close()
        except (socket.error, OSError):
            return
        if (port_check or device_id)(host) == wanted_id:
            with lock:
                found.append(host)

    threads = [threading.Thread(target=probe, args=(prefix + str(i),)) for i in range(1, 255)]
    for start in range(0, len(threads), 48):
        batch = threads[start:start + 48]
        for t in batch:
            t.start()
        for t in batch:
            t.join()
        if found:
            break
    return found[0] if found else None


def switch_tv(port):
    subprocess.call(['/usr/bin/luna-send', '-n', '1', '-f', 'luna://com.webos.applicationManager/launch',
                     json.dumps({'id': 'com.webos.app.hdmi%d' % port})])


def select(source, cfg=None, switch=True):
    cfg = cfg or load()
    if cfg is None:
        raise IOError('No soundbar set up. Choose one in LumaX settings.')
    if source not in SOURCES:
        raise ValueError('Unknown soundbar input')
    if switch:
        switch_tv(cfg['tv_input'])
    for attempt in (0, 1):
        try:
            if command(cfg['host'], 'powerControl').get('power') != 'powerOn':
                command(cfg['host'], 'powerControl', power='powerOn')
            if command(cfg['host'], 'inputSelectControl', inputSource=source).get('success') is False:
                raise IOError('The soundbar does not offer that input.')
            set_mode(cfg, input_mode(cfg, source))
            return cfg['host']
        except (IOError, OSError, ValueError, socket.error):
            if attempt:
                raise
            moved = find(cfg['id'])
            if not moved:
                raise IOError('The soundbar was not found on the network.')
            cfg = dict(cfg, host=moved)
            save(cfg)


def input_mode(cfg, source):
    return next((i.get('mode', 'GAME') for i in cfg['inputs'] if i['source'] == source), '')


def set_mode(cfg, mode, wait=0.8):
    """Sets a sound mode (the soundbar needs a moment after an input change); '' leaves it alone."""
    if not mode:
        return
    time.sleep(wait)
    try:
        command(cfg['host'], 'soundModeControl', soundMode=mode)
    except (IOError, OSError, ValueError, socket.error):
        pass


def follow(port, cfg=None):
    """The TV changed input: on the soundbar's input, use the mode of what the soundbar plays; else the TV mode."""
    cfg = cfg or load()
    if cfg is None:
        return
    try:
        if port == cfg['tv_input']:
            source = command(cfg['host'], 'inputSelectControl').get('inputSource')
            if source in SOURCES:
                set_mode(cfg, input_mode(cfg, source), wait=0)
        else:
            set_mode(cfg, cfg.get('tv_mode', ''), wait=0)
    except (IOError, OSError, ValueError, socket.error):
        pass


def main(argv):
    if len(argv) >= 2 and argv[1] == 'status':
        cfg = load()
        print(json.dumps({'configured': cfg is not None, 'tv_input': cfg['tv_input'] if cfg else None,
                          'inputs': cfg['inputs'] if cfg else []}))
        return 0
    if len(argv) >= 3 and argv[1] == 'follow':
        follow(int(argv[2]) if argv[2].isdigit() else 0)
        return 0
    if len(argv) >= 3 and argv[1] in ('select', 'select-only'):
        try:
            select(argv[2], switch=argv[1] == 'select')
        except Exception as error:  # noqa: BLE001 - reported to the launcher as text
            print(json.dumps({'ok': False, 'error': str(error)}))
            return 1
        print(json.dumps({'ok': True}))
        return 0
    print(__doc__.strip())
    return 2


if __name__ == '__main__':
    sys.exit(main(sys.argv))
