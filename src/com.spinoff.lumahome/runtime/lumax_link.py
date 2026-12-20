#!/usr/bin/python
# -*- coding: utf-8 -*-
"""The TV side of the direct LumaX link (docs/direct-link.md).

LumaX hands the TV its address and a secret through the LG TV's own paired control API; this module keeps
that in link.json and signs every request to LumaX with it. No Home Assistant is involved.

    lumax_link.py ping | home | quick | panel open|closed | status | forget | settings '<json>'

Never prints the secret.
"""
from __future__ import print_function

import binascii
import hashlib
import hmac
import base64
import json
import os
import re
import sys
import time

try:
    from urllib.request import Request, build_opener, HTTPRedirectHandler
    from urllib.error import HTTPError, URLError
except ImportError:  # Python 2 on older webOS
    from urllib2 import Request, build_opener, HTTPRedirectHandler, HTTPError, URLError

ROOT = os.environ.get('LUMA_ROOT', '/var/lib/webosbrew/lumahome')
LINK = ROOT + '/link.json'
try:
    TEXT = (str, unicode)  # noqa: F821 - Python 2
except NameError:
    TEXT = (str,)
HOST = re.compile(r'^(?:\d{1,3}\.){3}\d{1,3}$|^[A-Za-z0-9][A-Za-z0-9.-]{0,252}$')


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


def valid(link):
    """A link exactly as LumaX sends it; anything else is refused."""
    if not isinstance(link, dict):
        return False
    try:
        return (re.match(r'^[A-Za-z0-9-]{8,64}$', link['id']) is not None
                and HOST.match(link['host']) is not None
                and isinstance(link['port'], int) and not isinstance(link['port'], bool) and 1 <= link['port'] <= 65535
                and re.match(r'^[0-9a-f]{64}$', link['secret']) is not None
                and link['input'] in (1, 2) and not isinstance(link['input'], bool)
                and isinstance(link.get('name', ''), TEXT)
                and len(link.get('name', '')) <= 60)
    except (KeyError, TypeError):
        return False


def load():
    """The saved link, or None when this TV is not linked (or the file is damaged)."""
    try:
        with open(LINK) as source:
            link = json.load(source)
    except (IOError, OSError, ValueError):
        return None
    return link if valid(link) else None


def save(link):
    if link is None:
        try:
            os.unlink(LINK)
        except OSError:
            pass
        return
    if not valid(link):
        raise ValueError('Invalid link')
    keep = dict((k, link[k]) for k in ('id', 'name', 'host', 'port', 'secret', 'input') if k in link)
    tmp = LINK + '.tmp'
    with open(tmp, 'w') as target:
        json.dump(keep, target)
    os.chmod(tmp, 384)
    os.rename(tmp, LINK)


def tv_version():
    """The Luma Home version installed on this TV (written next to the helpers by build.py)."""
    try:
        with open(os.path.join(os.path.dirname(os.path.abspath(__file__)), 'VERSION')) as handle:
            return handle.read().strip()
    except (IOError, OSError):
        return ''


def signature(secret, stamp, nonce, path, body):
    message = (stamp + '\n' + nonce + '\n' + path + '\n' + body).encode('utf-8')
    return hmac.new(secret.encode('utf-8'), message, hashlib.sha256).hexdigest()


def call(path, body=None, timeout=1.5, link=None):
    """Sends one signed request to LumaX; returns its JSON reply. Raises IOError when it cannot."""
    link = link or load()
    if link is None:
        raise IOError('Not linked with LumaX')
    body = dict(body or {})
    version = tv_version()
    if version:
        body.setdefault('tv_version', version)  # LumaX shows when a newer TV app is out
    data = json.dumps(body, separators=(',', ':'))
    stamp = str(int(time.time()))
    nonce = binascii.hexlify(os.urandom(16)).decode('ascii')
    request = Request('http://%s:%d%s' % (link['host'], link['port'], path), data.encode('utf-8'), {
        'Content-Type': 'application/json',
        'X-Luma-Link': link['id'],
        'X-Luma-Time': stamp,
        'X-Luma-Nonce': nonce,
        'X-Luma-Signature': signature(link['secret'], stamp, nonce, path, data),
    })
    try:
        response = build_opener(NoRedirect()).open(request, timeout=timeout)
    except HTTPError as error:
        error.close()
        raise IOError('LumaX refused the request (%d)' % error.code)
    except (URLError, OSError) as error:
        raise IOError('LumaX is not reachable: %s' % getattr(error, 'reason', error))
    try:
        return json.loads(response.read().decode('utf-8') or '{}')
    finally:
        response.close()


def main(argv):
    if len(argv) < 2:
        print(__doc__.strip())
        return 2
    command = argv[1]
    if command == 'status':
        link = load()
        print(json.dumps({'linked': link is not None, 'name': link.get('name', '') if link else '',
                          'input': link['input'] if link else None}))
        return 0
    if command == 'forget':
        try:
            call('/v1/unlink', timeout=1.0)  # best effort: LumaX forgets its side too
        except IOError:
            pass
        save(None)
        print(json.dumps({'linked': False}))
        return 0
    try:
        if command == 'ping':
            reply = call('/v1/ping')
        elif command == 'panel' and len(argv) > 2:
            reply = call('/v1/panel', {'open': argv[2] == 'open'}, timeout=1.0)
        elif command in ('home', 'quick'):
            reply = call('/v1/home', {'view': command})
        elif command == 'settings' and len(argv) > 2:
            raw = argv[2]
            body = json.loads(raw if raw.startswith('{') else base64.b64decode(raw).decode('utf-8'))
            reply = call('/v1/settings', body)
        else:
            print('Unknown command', file=sys.stderr)
            return 2
    except (IOError, ValueError) as error:
        print(json.dumps({'ok': False, 'error': str(error)}))
        return 1
    print(json.dumps(reply))
    return 0


if __name__ == '__main__':
    sys.exit(main(sys.argv))
