#!/usr/bin/python
# -*- coding: utf-8 -*-
"""Validated runtime settings and pairing. Never prints credentials."""
from __future__ import print_function
import base64,json,os,re,subprocess,sys
sys.path.insert(0,os.path.dirname(os.path.abspath(__file__)))
import lumax_link
import soundbar
ROOT='/var/lib/webosbrew/lumahome'
try:unicode
except NameError:unicode=str
def write(name,value):
    path=ROOT+'/'+name+'.json';tmp=path+'.tmp'
    with open(tmp,'w') as f:json.dump(value,f)
    os.chmod(tmp,384);os.rename(tmp,path)
# Settings shared with LumaX (docs/direct-link.md); same list as app.js SHARED and SharedSettings.java.
SHARED={'pins':list,'hidden_apps':list,'room':str,'temperature':str,'humidity':str,'co2':str,'controls':list,'tiles':dict,'tilesize':str,'columns':(2,3),'theme':str,'background':str,'hdmi1':str,'hdmi2':str,'idle':(0,60),'climate':bool,'home_swap':bool,'home_button':bool,'input_button_cycle':bool,'microphone':bool,'no_signal':bool,'screensaver':bool,'voice_mode':str,'voice_reply':bool,'voice_reply_speaker':str,'voice_reply_output':str,'voice_listen_seconds':(3,30),'voice_start_seconds':(3,20),'voice_silence_seconds':(.5,5),'reverse_light_keys':bool,'night_clock':('off','late','bed'),'night_from':'time','night_to':'time'}
def shared_ok(key,value):
    rule=SHARED[key]
    if rule is bool:return isinstance(value,bool)
    if rule=='time':return isinstance(value,(str,unicode)) and re.match(r'^([01]\d|2[0-3]):[0-5]\d$',value) is not None
    if isinstance(rule,tuple) and isinstance(rule[0],str):return value in rule
    if rule is str:return isinstance(value,(str,unicode)) and len(value)<=2048
    if rule is list:return isinstance(value,list) and len(value)<=200 and all(isinstance(x,(str,unicode)) and len(x)<160 for x in value)
    if rule is dict:return isinstance(value,dict) and len(value)<=200
    return not isinstance(value,bool) and isinstance(value,(int,float)) and rule[0]<=value<=rule[1]
def merge_shared(incoming):
    """Keeps LumaX's newer shared settings in shared.json (newest change wins) and returns the ones that changed."""
    try:cur=json.load(open(ROOT+'/shared.json'))
    except (IOError,ValueError):cur={}
    values=cur.setdefault('values',{});times=cur.setdefault('times',{})
    vals=(incoming or {}).get('values') or {};stamps=(incoming or {}).get('times') or {};changed={}
    for key,value in vals.items():
        stamp=stamps.get(key)
        if key not in SHARED or isinstance(stamp,bool) or not isinstance(stamp,(int,float)) or not shared_ok(key,value):continue
        if stamp>times.get(key,0):values[key]=value;times[key]=stamp;changed[key]=value
    if changed:write('shared',cur)
    return changed
def main():
    data=json.loads(base64.b64decode(sys.argv[1]));cfg=data.get('settings',{})
    allowed={'voice_mode':('hold','tap'),'voice_listen_seconds':(3,30),'voice_silence_seconds':(.5,5),'voice_start_seconds':(3,20),'voice_reply':bool,'voice_pipeline':str,'lumax_enabled':bool,'lumax_input':(1,2),'input_button_cycle':bool,'home_button':bool,'home_swap':bool,'microphone':bool,'no_signal':bool,'screensaver':bool}
    current={}
    try:current=json.load(open(ROOT+'/runtime.json'))
    except (IOError,ValueError):pass
    if 'shared' in data:
        # Shared settings LumaX changed: the runtime ones apply now, the app reads the rest from shared.json.
        for key,value in merge_shared(data['shared']).items():
            if key in allowed and not (key=='voice_mode' and value not in ('hold','tap')):cfg[key]=value
    for key,value in cfg.items():
        if key not in allowed:continue
        rule=allowed[key]
        if rule is bool:
            if not isinstance(value,bool):raise ValueError('Invalid switch')
        elif rule is str:
            if not isinstance(value,(str,unicode)) or len(value)>100:raise ValueError('Invalid pipeline')
        elif key=='voice_mode':
            if value not in rule:raise ValueError('Invalid voice mode')
        elif key=='lumax_input':
            if isinstance(value,bool) or value not in rule:raise ValueError('Invalid HDMI port')
            value=int(value)
        elif not isinstance(value,(int,float)) or not rule[0]<=value<=rule[1]:raise ValueError('Invalid timing')
        current[key]=value
    if 'link' in data:
        # Only LumaX sends this, through the TV's own paired LG control channel (docs/direct-link.md).
        lumax_link.save(data['link'])
        if data['link'] is None:current['lumax_enabled']=False
        else:
            try:lumax_link.call('/v1/ping',timeout=1.0)  # so LumaX knows this TV's app version straight away
            except IOError:pass
    if 'soundbar' in data:
        # Set up in LumaX: which soundbar (by device id), the TV input it is on, a name per soundbar input.
        soundbar.save(data['soundbar'])
    write('runtime',current)
    if data.get('tv_id'):
        try:conn=json.load(open(ROOT+'/connection.json'))
        except (IOError,ValueError):conn={}
        conn['tv_id']=str(data['tv_id'])[:100];write('connection',conn)
    if data.get('pairing'):
        pair=data['pairing'];url=pair.get('url','');uuid=pair.get('uuid','');token=pair.get('token','')
        if not re.match(r'^https?://[^/]+(?::\d+)?/?$',url) or not re.match(r'^[a-f0-9]{32}$',uuid) or len(token)<40:raise ValueError('Invalid pairing')
        write('connection',{'uuid':uuid,'last_url':url.rstrip('/'),'service_name':pair.get('service_name','Home'),'tv_id':data.get('tv_id',''),'token':token})
    null=open(os.devnull,'wb')
    if 'home_button' in cfg:subprocess.check_call([ROOT+'/home-hook.sh','enable' if cfg['home_button'] else 'stop'],stdout=null,stderr=null)
    if 'microphone' in cfg:subprocess.check_call([ROOT+'/voice-control.sh','enable' if cfg['microphone'] else 'disable'],stdout=null,stderr=null)
    if 'input_button_cycle' in cfg and os.path.exists(ROOT+'/home-hook.enabled'):subprocess.check_call([ROOT+'/home-native.sh','enable'],stdout=null,stderr=null)
    print(json.dumps({'success':True,'home_button':os.path.exists(ROOT+'/home-hook.enabled'),'microphone':os.path.exists(ROOT+'/voice.enabled')}))
if __name__=='__main__':
    try:main()
    except Exception:print('{"success":false,"error":"Could not apply TV settings. Check model capabilities."}');sys.exit(1)
