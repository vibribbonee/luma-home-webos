#!/usr/bin/python
"""Cycle the two HDMI inputs without opening LG's source picker. Entirely on the TV: no Home Assistant."""
from __future__ import print_function
import fcntl,json,os,subprocess

ROOT='/var/lib/webosbrew/lumahome'

def target(app_id):
    return 2 if app_id=='com.webos.app.hdmi1' else 1

def luna(method,body):
    process=subprocess.Popen(['/usr/bin/luna-send','-w','1000','-n','1','-f',
                              'luna://'+method,json.dumps(body)],stdout=subprocess.PIPE)
    raw=process.communicate()[0]
    try:return json.loads(raw)
    except ValueError:return {}

def select_input(port):
    # Switch right away; a device behind that input (a soundbar, a console) waking up never holds this up.
    luna('com.webos.applicationManager/launch',{'id':'com.webos.app.hdmi'+str(port)})
    # Then let a soundbar's sound mode follow, in the background (it may be asleep).
    if os.path.exists(ROOT+'/soundbar.json'):
        subprocess.Popen(['/usr/bin/python',ROOT+'/soundbar.py','follow',str(port)],
                         stdout=open(os.devnull,'wb'),stderr=open(os.devnull,'wb'))

def main():
    with open(ROOT+'/input-cycle.lock','a') as lock:
        try:fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
        except IOError:return
        # Dismiss the popup first so the foreground query sees the underlying source.
        luna('com.webos.surfacemanager/closeByAppId',{'id':'com.spinoff.lumahome.overlay'})
        current=luna('com.webos.applicationManager/getForegroundAppInfo',{}).get('appId','')
        select_input(target(current))

if __name__=='__main__':main()
