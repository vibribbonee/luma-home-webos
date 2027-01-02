(function(){
 'use strict';
 var SECTIONS=[['setup','Setup','list-checks'],['pins','Apps','layout-grid'],['widgets','Room controls','lightbulb'],['appearance','Appearance','image'],['remote','Remote and assistant','mic'],['streamer','Streamer','tv'],['ha','Home Assistant','house'],['soundbar','Soundbar','soundbar'],['system','System','settings']];
var TOGGLES=[['home_button','Home button shortcut'],['input_button_cycle','Input button switches HDMI'],['microphone','Home Assistant microphone'],['voice_reply','Spoken responses'],['no_signal','Home when HDMI has no signal'],['screensaver','Clock as screensaver']];
var BACKDROPS=['Twilight','Forest','Coast','Dunes','Alpine','Midnight','Aurora','Ember','Slate','Clear'];
 var $=function(id){return document.getElementById(id);};
 var VERSION='0.7.21';
 var boot=window.LUMA_BOOTSTRAP, catalog=boot.catalog.slice(),states={},selectedInput='1',settingsTab='',lastActivity=Date.now(),previewTimer=0,toastTimer=0,pending=false;
 var H=boot.helpers, controlsSignature='',launcherSignature='',catalogRevision=0,previewEnabled=true,previewActive=false,handoff=false;
 var catalogArtwork, reportedSocket, loadingCatalog=false;
 var autoDashboard=false,lastClockKey='';
 try{selectedInput=localStorage.getItem('luma-last-input')==='2'?'2':'1';}catch(_){}
 var cached={},times={},pending={};try{cached=JSON.parse(localStorage.getItem('luma-settings')||'{}');times=JSON.parse(localStorage.getItem('luma-settings-times')||'{}');pending=JSON.parse(localStorage.getItem('luma-settings-pending')||'{}');}catch(_){}
 // Settings the TV and LumaX on the Streamer share (docs/direct-link.md). Same list in LumaX's SharedSettings.java
 // and runtime-config.py; tests/test_shared_settings.py keeps the three in step. b: on/off, n: number, j: JSON.
 var SHARED={pins:'j',hidden_apps:'j',room:'s',temperature:'s',humidity:'s',co2:'s',controls:'j',tiles:'j',tilesize:'s',columns:'n',theme:'s',background:'s',hdmi1:'s',hdmi2:'s',idle:'n',climate:'b',home_swap:'b',home_button:'b',input_button_cycle:'b',microphone:'b',no_signal:'b',screensaver:'b',voice_mode:'s',voice_reply:'b',voice_reply_speaker:'s',voice_reply_output:'s',voice_listen_seconds:'n',voice_start_seconds:'n',voice_silence_seconds:'n',reverse_light_keys:'b',night_clock:'s',night_from:'s',night_to:'s'};
 var KINDS={lumax_enabled:'b',lumax_input:'n',notification_seconds:'n'};Object.keys(SHARED).forEach(function(k){KINDS[k]=SHARED[k];});
 var RUNTIME=['home_button','input_button_cycle','home_swap','microphone','no_signal','screensaver','voice_mode','voice_reply','voice_listen_seconds','voice_start_seconds','voice_silence_seconds'];
 var ha=new Luma.HA(null,changed,function(message){var s=$('haStatus');s.textContent=message;s.classList.toggle('ok',message==='Home Assistant connected');}),lastBackground=null,lastSaved='';
 ha.watchFn=function(s){var ids=[],x=function(k){var v=s[H[k]];return v&&v.state;};Luma.fit(Luma.list(x('controls')||'[]'),x('tilesize'),Luma.parseMap(x('tiles')),x('columns'),Infinity).forEach(function(i){ids.push(i);});['temperature','humidity','co2'].forEach(function(k){var v=x(k);if(v)ids.push(v);});return ids;};
 function activate(){try{var system=window.PalmSystem||window.webOSSystem;if(system&&typeof system.activate==='function')system.activate();}catch(_){}}
 function delay(ms){return new Promise(function(resolve){setTimeout(resolve,ms);});}
 catalog.push({id:'luma:app/smarttube',title:'SmartTube',icon:'',visible:true,system:false},{id:'luma:app/jellyfin',title:'Jellyfin (Google TV)',icon:'',visible:true,system:false});
 // The Streamer tiles only once a Streamer is picked in Luma Home's settings (Jellyfin also needs its ADB player).
 function streamerReady(id){var c=ha.config||{};return id==='luma:app/smarttube'?!!c.streamer_remote:id==='luma:app/jellyfin'?!!c.streamer_adb:true;}
 function value(key,fallback){var s=states[H[key]],v=cached[key]!==undefined&&cached[key]!=='unknown'&&cached[key]!=='unavailable'?cached[key]:s&&s.state!=='unknown'&&s.state!=='unavailable'?s.state:fallback;return (key==='hdmi1'||key==='hdmi2')&&!String(v||'').trim()?fallback:v;}
 function items(key,fallback){var s=value(key,JSON.stringify(fallback||[]));return Luma.list(s);}
 function say(message){$('toast').textContent=message;$('toast').hidden=false;clearTimeout(toastTimer);toastTimer=setTimeout(function(){$('toast').hidden=true;},4500);}
 function err(e){$('settingsError').textContent=e.message;say(e.message);}
 function node(tag,cls,text){var el=document.createElement(tag);if(cls)el.className=cls;if(text!==undefined)el.textContent=text;return el;}
 function name(entity){var s=states[entity];return s&&s.attributes.friendly_name||entity;}
 function app(id){return catalog.filter(function(a){return a.id===id;})[0]||{id:id,title:id};}
 function typed(key,v){var kind=KINDS[key];if(kind==='j')return typeof v==='string'?JSON.parse(v):v;if(kind==='n')return Number(v);if(kind==='b')return v===true||v==='on';return v;}
 function asState(v){return typeof v==='boolean'?(v?'on':'off'):typeof v==='object'?JSON.stringify(v):String(v);}
 function persist(){try{localStorage.setItem('luma-settings',JSON.stringify(cached));localStorage.setItem('luma-settings-times',JSON.stringify(times));localStorage.setItem('luma-settings-pending',JSON.stringify(pending));}catch(_){}}
 function encoded(x){return btoa(unescape(encodeURIComponent(JSON.stringify(x))));}
 // Shared settings go straight to LumaX over the link, with or without Home Assistant.
 function tellStreamer(values,stamps){var keys=Object.keys(values).filter(function(k){return SHARED[k];});if(!keys.length)return;var v={},t={};keys.forEach(function(k){v[k]=values[k];t[k]=stamps[k];});var body={shared:{values:v,times:t}};if('home_swap' in v)body.home_swap=v.home_swap;Luma.exec('/usr/bin/python /var/lib/webosbrew/lumahome/lumax_link.py settings '+encoded(body)).catch(function(){});}
 // Every change lands here first, so it works without Home Assistant; Home Assistant gets it when it can.
 function store(patch,stamps){var runtime={},any=false;Object.keys(patch).forEach(function(k){cached[k]=asState(patch[k]);times[k]=stamps[k];pending[k]=1;if(RUNTIME.indexOf(k)>=0){runtime[k]=patch[k];any=true;}});persist();if(any)LumaRuntime.configure({tv_id:ha.tvId,settings:runtime}).catch(function(){});}
 function save(key,v){var patch={},stamps={};patch[key]=typed(key,v);stamps[key]=Date.now();store(patch,stamps);tellStreamer(patch,stamps);changed(states);return flush();}
 var flushing=false;
 function flush(){var keys=Object.keys(pending);if(!ha.ready||!ha.entryId||!keys.length||flushing)return Promise.resolve();var patch={};keys.forEach(function(k){if(cached[k]!==undefined)patch[k]=typed(k,cached[k]);});flushing=true;
  return ha.setConfig(patch).then(function(){flushing=false;keys.forEach(function(k){delete pending[k];});persist();},function(e){flushing=false;if(ha.ready){keys.forEach(function(k){delete pending[k];});persist();throw e;}});}
 // Home Assistant's copy, over which a change it has not had yet still wins (also for the TV's own runtime).
 ha.overlayPending=function(config){var keys=Object.keys(pending);if(!keys.length)return config;var settings=Object.assign({},config.settings||{});keys.forEach(function(k){if(cached[k]!==undefined)settings[k]=typed(k,cached[k]);});return Object.assign({},config,{settings:settings});};
 // What LumaX changed while this app was closed or Home Assistant was away (runtime-config.py writes it).
 function readShared(){return Luma.exec('cat /var/lib/webosbrew/lumahome/shared.json 2>/dev/null || echo {}').then(function(raw){var d={};try{d=JSON.parse(raw);}catch(_){}var vals=d.values||{},ts=d.times||{},patch={},stamps={},any=false;Object.keys(vals).forEach(function(k){if(SHARED[k]&&Number(ts[k])>(times[k]||0)){patch[k]=vals[k];stamps[k]=Number(ts[k]);any=true;}});if(any){store(patch,stamps);changed(states);flush().catch(function(){});}}).catch(function(){});}
 function shareAll(){var v={},t={};Object.keys(SHARED).forEach(function(k){if(times[k]&&cached[k]!==undefined){v[k]=typed(k,cached[k]);t[k]=times[k];}});tellStreamer(v,t);}
 function saveItems(key,next){return save(key,next);}
 function pins(){return items('pins',boot.defaultPins);}
 // Night clock: between two times the clock says LA:TE or Go to bed instead of the time.
 function minutesOf(t){var m=/^(\d{1,2}):(\d{2})$/.exec(String(t||''));return m?Number(m[1])*60+Number(m[2]):-1;}
 function nightClock(time){var mode=value('night_clock','off');if(mode!=='late'&&mode!=='bed')return time;var now=minutesOf(time),from=minutesOf(value('night_from','00:00')),to=minutesOf(value('night_to','06:00'));if(now<0||from<0||to<0||from===to)return time;var inside=from<to?now>=from&&now<to:now>=from||now<to;return inside?(mode==='late'?'LA:TE':'Go to bed'):time;}
 function clock(){var saved={};try{saved=JSON.parse(localStorage.getItem('luma-clock')||'{}');}catch(_){}var zone=ha.timeZone||saved.zone,offset=ha.clockOffset===undefined?Number(saved.offset)||0:ha.clockOffset,now=new Date(Date.now()+offset),clockKey=Math.floor(now.getTime()/60000)+'|'+(zone||'')+'|'+value('night_clock','off')+value('night_from','00:00')+value('night_to','06:00'),timeOptions={hour:'2-digit',minute:'2-digit'},dateOptions={weekday:'long',day:'numeric',month:'long'};if(clockKey===lastClockKey)return;lastClockKey=clockKey;if(zone){timeOptions.timeZone=zone;dateOptions.timeZone=zone;}var time=now.toLocaleTimeString('en-GB',timeOptions),date=now.toLocaleDateString('en-GB',dateOptions);var hour=parseInt(time,10);$('greeting').textContent=hour<5||hour>=22?'Good night':hour<12?'Good morning':hour<17?'Good afternoon':'Good evening';var shown=nightClock(time);$('clock').textContent=shown;$('ambientClock').textContent=shown;document.body.classList.toggle('night-clock',shown!==time);$('date').textContent=date;$('ambientDate').textContent=date;}

 // Scenes and scripts have no state worth showing (HA stores when they last ran); words read as words.
 function stateLabel(entity){var d=entity.split('.')[0],s=states[entity];if(/^(scene|script|button|input_button)$/.test(d))return '';if(isFinite(Number(s.state)))return sensor(entity);var t=String(s.state).replace(/_/g,' ');return t.charAt(0).toUpperCase()+t.slice(1);}
 function sensor(entity){var s=states[entity];if(!ha.ready||!s||s.state==='unavailable'||s.state==='unknown')return '—';var n=Number(s.state);return (isFinite(n)?String(Math.round(n*10)/10):s.state)+' '+(s.attributes.unit_of_measurement||'');}
 function loadArtwork(){
  return Luma.exec('/usr/bin/python /media/developer/apps/usr/palm/applications/com.spinoff.lumahome/runtime/list-apps.py --artwork').then(function(raw){
   var icons=JSON.parse(raw);
   if(!icons||typeof icons!=='object'||Array.isArray(icons)||icons.error)return null;
   LumaLauncher.setArtwork(icons);
   return icons;
  });
 }
 function publishCatalog(){
  var socket=ha.ws;
  if(!catalogArtwork||!ha.ready||!ha.entryId||socket===reportedSocket)return;
  reportedSocket=socket;
  ha.report({catalog:catalog,version:VERSION,setup_complete:true}).then(function(){return catalogArtwork;}).then(function(icons){
   if(ha.ws===socket&&ha.ready&&icons&&Object.keys(icons).length)return ha.report({catalog_artwork:icons});
  }).catch(function(){if(reportedSocket===socket)reportedSocket=null;});
 }
 function loadCatalog(){
  if(loadingCatalog||catalogArtwork)return;
  loadingCatalog=true;
  LumaRuntime.setup().then(function(){ha.connect();return LumaRuntime.catalog();}).then(function(apps){
   catalog=apps.concat(catalog.filter(function(a){return a.id.indexOf('luma:')===0;}));
   catalogRevision++;
   renderApps();
   catalogArtwork=loadArtwork().catch(function(){return null;});
   publishCatalog();
   loadingCatalog=false;
  }).catch(function(e){loadingCatalog=false;say(e.message);ha.connect();});
 }
 function roomClimate(){
  var visible=[];
  ['temperature','humidity','co2'].forEach(function(key){
   var display=$(key),reading=sensor(value(key,''));
   display.parentNode.hidden=reading==='—';
   if(reading!=='—'){display.textContent=reading;visible.push(reading);}
  });
  var show=value('climate','on')==='on';
  $('climate').hidden=!show||!visible.length;
  $('ambientClimate').textContent=show?visible.join('  ·  '):'';
 }
 function launch(id){cancelAuto();
  if(id.indexOf('soundbar:')===0&&soundbarSetup){var source=id.slice(9);if(!/^HDMI_IN[12]$/.test(source))return Promise.reject(Error('Unknown soundbar input.'));
   // The soundbar switches over its own IP control while the TV changes input; neither waits for the other.
   var tvInput=launch('com.webos.app.hdmi'+soundbarSetup.tv_input);
   // Then the soundbar, detached: a sleeping or unreachable soundbar never holds up the input switch.
   Luma.exec('(/usr/bin/python /var/lib/webosbrew/lumahome/soundbar.py select-only '+source+' >/tmp/lumahome-soundbar.json 2>&1 &) ; true').catch(function(){});
   setTimeout(function(){Luma.exec('cat /tmp/lumahome-soundbar.json 2>/dev/null').then(function(raw){var r={};try{r=JSON.parse(raw);}catch(_){}if(r.ok===false)say(r.error||'The soundbar did not switch.');}).catch(function(){});},9000);
   return tvInput;}
  if(id==='com.webos.app.home')return Luma.exec('/var/lib/webosbrew/lumahome/home-hook.sh stock').then(function(){Luma.hide();});
  if(id.indexOf('luma:app/')===0)return ha.service('luma_home','launch_app',null,{entry_id:ha.entryId,app:id.slice(9)});
  var wait=Promise.resolve();if(/^com\.webos\.app\.hdmi[12]$/.test(id)){handoff=true;selectedInput=id.slice(-1);localStorage.setItem('luma-last-input',selectedInput);if(previewActive){stopPreview();wait=delay(350);}}
  return wait.then(function(){return Luma.prepareInput(id);}).then(function(){return Luma.luna('luna://com.webos.applicationManager/launch',{id:id});}).then(function(){if(soundbarSetup&&/^com\.webos\.app\.hdmi[12]$/.test(id))Luma.exec('(/usr/bin/python /var/lib/webosbrew/lumahome/soundbar.py follow '+id.slice(-1)+' >/dev/null 2>&1 &) ; true').catch(function(){});return Luma.restoreInputVideo(id);}).then(function(){Luma.hide();}).catch(function(e){handoff=false;throw e;});
 }
 function preview(input){
  if(handoff)return;
  stopPreview();
  closeRoomPanel(false);
  selectedInput=input;
  localStorage.setItem('luma-last-input',input);
  $('inputName').textContent=value('hdmi'+input,'HDMI '+input);
  $('previewMessage').textContent=previewEnabled?'Opening HDMI '+input+' preview…':'Choose Watch to open this input';
  $('previewFallback').hidden=false;
  $('inputPreview').hidden=false;
  $('watchBtn').focus();
  if(document.hidden||!previewEnabled)return;
  var video=$('inputVideo'),source=document.createElement('source');
  source.type='service/webos-external';source.src='ext://hdmi:'+input;video.appendChild(source);
  video.load();previewActive=true;
  var playback=video.play();if(playback&&playback.catch)playback.catch(unavailable);
  previewTimer=setTimeout(unavailable,8000);
 }
 function unavailable(){if(!$('inputPreview').hidden&&!$('previewFallback').hidden)$('previewMessage').textContent='Preview unavailable · choose Watch to open this input';}
 $('inputVideo').addEventListener('playing',function(){if(!previewActive)return;clearTimeout(previewTimer);$('previewFallback').hidden=true;});
 $('inputVideo').addEventListener('error',unavailable);
 function stopPreview(){
  $('inputPreview').hidden=true;
  if(!previewActive)return;
  previewActive=false;clearTimeout(previewTimer);
  var video=$('inputVideo');video.pause();video.removeAttribute('src');video.innerHTML='';video.load();
 }
 function readHiddenApps() {
  // Before 0.7.8 hidden apps stayed on this TV only; now they are shared (LumaX hides the same ones).
  try { if (cached.hidden_apps === undefined && localStorage.getItem('luma-hidden-apps')) { cached.hidden_apps = localStorage.getItem('luma-hidden-apps'); times.hidden_apps = 1; } } catch (_) {}
  try { return Luma.list(cached.hidden_apps || '[]'); } catch (_) { return []; }
 }
 var hiddenApps = readHiddenApps();
 function setAppHidden(id, hidden) {
  var next = hiddenApps.filter(function (appId) { return id !== appId; });
  if (hidden) next.push(id);
  hiddenApps = next;
  save('hidden_apps', next).catch(function () {});
  renderApps();
  renderSettings();
 }
 // Devices behind a soundbar (set up in LumaX): one tile each instead of the soundbar's plain HDMI tile.
 var soundbarSetup=null;
 function loadSoundbar(){Luma.exec('cat /var/lib/webosbrew/lumahome/soundbar.json 2>/dev/null || echo null').then(function(raw){var setup=null;try{setup=JSON.parse(raw);}catch(_){}soundbarSetup=setup&&Array.isArray(setup.inputs)?setup:null;renderApps();}).catch(function(){});}
 function soundbarTiles(){return soundbarSetup?soundbarSetup.inputs.filter(function(i){return i.shown!==false;}):[];}
 function renderApps(){
  var key=JSON.stringify([catalogRevision,streamerReady('luma:app/smarttube'),streamerReady('luma:app/jellyfin'),pins(),hiddenApps,value('hdmi1','HDMI 1'),value('hdmi2','HDMI 2'),soundbarSetup]);
  if(key===launcherSignature)return;
  launcherSignature=key;
  var behind=soundbarTiles();
  var entries=behind.map(function(i){return {id:'soundbar:'+i.source,title:i.name};}).concat(['1','2'].filter(function(input){return !behind.length||String(soundbarSetup.tv_input)!==input;}).map(function(input){return {id:'com.webos.app.hdmi'+input,input:input,title:value('hdmi'+input,'HDMI '+input)};}));
  var included={'com.webos.app.hdmi1':true,'com.webos.app.hdmi2':true,'com.spinoff.lumahome':true};
  catalog.forEach(function(item){
   if(item.visible===false||!streamerReady(item.id)||included[item.id]||hiddenApps.indexOf(item.id)>=0)return;
   included[item.id]=true;entries.push({id:item.id,title:item.title,icon:item.icon});
  });
  LumaLauncher.render(entries,pins(),function(id){launch(id).catch(err);});
 }
 function controlAction(id){
  var domain=id.split('.')[0],s=states[id];
  if(!ha.ready||!s||s.state==='unavailable'||s.state==='unknown'){say('That isn\'t responding right now.');return;}
  if(domain==='camera'){ha.service('luma_home','show_camera',null,{entry_id:ha.entryId,camera:id}).catch(err);return;}
  var service=['light','switch','input_boolean','fan'].indexOf(domain)>=0?(s.state==='on'?'turn_off':'turn_on'):
   domain==='climate'?(s.state==='off'?'turn_on':'turn_off'):
   domain==='cover'?(s.state==='closed'?'open_cover':'close_cover'):
   domain==='lock'?(s.state==='locked'?'unlock':'lock'):
   domain==='media_player'?'media_play_pause':
   domain==='automation'?'trigger':
   domain==='scene'||domain==='script'?'turn_on':
   domain==='button'||domain==='input_button'?'press':null;
  if(service)ha.service(domain,service,id).catch(err);else say(name(id)+': '+sensor(id));
 }
 function dimmable(id){var s=states[id];return id.indexOf('light.')===0&&s&&(s.attributes.supported_color_modes||[]).some(function(m){return m!=='onoff';});}
 function level(s){return Math.max(0,Math.min(100,Math.round((Number(s.attributes.brightness)||0)/2.55)));}
 var dimHold={},dimTimers={};
 function dimBy(id,delta){var s=states[id];if(!ha.ready||!s||s.state==='unavailable'||s.state==='unknown')return;var held=dimHold[id]&&Date.now()<dimHold[id].until,current=held?dimHold[id].pct:(s.state==='on'?level(s):0),next=Math.max(0,Math.min(100,Math.round((current+delta)/10)*10));dimHold[id]={pct:next,until:Date.now()+2500};renderControls();clearTimeout(dimTimers[id]);dimTimers[id]=setTimeout(function(){(next>0?ha.service('light','turn_on',id,{brightness_pct:next}):ha.service('light','turn_off',id)).catch(err);},250);}
  function renderControls(){
  var focusMark=LumaNav.bookmark($('controls'));var size=value('tilesize','Standard'),map=Luma.parseMap(value('tiles','{}')),all=items('controls',[]),ids=Luma.fit(all,size,map,value('columns',3),Infinity),canAdd=true,signature=JSON.stringify([ids,ids.map(dimmable),size,map,value('columns',3),canAdd,!!ha.current]);if(signature!==controlsSignature){controlsSignature=signature;$('controls').innerHTML='';ids.forEach(function(id){var b=node('div','control');b.tabIndex=0;b.dataset.navCard='';b.setAttribute('role','button');b.dataset.entity=id;b.dataset.size=Luma.sizeFor(id,size,map);b.appendChild(LumaIcons.icon(LumaIcons.control(id,states[id])));b.appendChild(node('span','name',name(id)));b.appendChild(node('span','state',''));b.onclick=function(e){if(e.target.closest('input,button,label'))return;controlAction(id);};if(dimmable(id)){b.setAttribute('role','group');b.dataset.dim='1';b.insertBefore(node('span','fill'),b.firstChild);LumaLights.attach(b,id,function(){return ha;},err);b.addEventListener('wheel',function(e){e.preventDefault();dimBy(id,e.deltaY<0?10:-10);});}$('controls').appendChild(b);});if(canAdd){var add=node('button','control');add.dataset.size=size;add.appendChild(LumaIcons.icon(ha.current?'plus':'house'));add.appendChild(node('span','name',ha.current?'Add a favorite':'Set up Home Assistant'));add.appendChild(node('span','state',''));add.onclick=function(){openSettings(ha.current?'widgets':'ha');};$('controls').appendChild(add);}}
  var layout=Luma.layout(ids.concat(canAdd?['x.x']:[]),size,map,value('columns',3),Infinity),bottom=0;layout.forEach(function(item,i){bottom=Math.max(bottom,item.y+item.height);var b=$('controls').children[i];if(!b)return;b.style.left=(item.x*100)+'%';b.style.top=item.y+'px';b.style.width='calc('+(item.width*100)+'% - '+(item.width<1?12:0)+'px)';b.style.height=item.height+'px';});$('controls').style.height=bottom+'px';LumaLights.update($('controls'),ha);var details=$('lightDetails');if(details)LumaLights.update(details,ha);
  document.querySelectorAll('#controls [data-entity]').forEach(function(b){var s=states[b.dataset.entity],live=ha.ready&&s&&s.state!=='unavailable'&&s.state!=='unknown';b.setAttribute('aria-pressed',String(!!live&&s.state==='on'));b.querySelector('.name').textContent=name(b.dataset.entity);var held=dimHold[b.dataset.entity]&&Date.now()<dimHold[b.dataset.entity].until,pct=held?dimHold[b.dataset.entity].pct:(live&&s.state==='on'?level(s):0);if(b.dataset.dim){b.querySelector('.fill').style.width=pct+'%';b.querySelector('.fill').style.opacity=pct>0?'1':'0';if(held)b.setAttribute('aria-pressed',String(pct>0));}b.querySelector('.state').textContent=live?(s.state==='on'||(held&&pct>0)?(b.dataset.dim?pct+'%':'On'):s.state==='off'?'Off':stateLabel(b.dataset.entity)):'Unavailable';});
  LumaNav.restore($('controls'),focusMark);
 }
 function changed(next){states=next;hiddenApps=readHiddenApps();var news={},stamps={},now=Date.now();Object.keys(H).forEach(function(k){var s=states[H[k]];if(!s||pending[k]||s.state==='unknown'||s.state==='unavailable'||cached[k]===s.state)return;cached[k]=s.state;times[k]=now;if(SHARED[k]){news[k]=typed(k,s.state);stamps[k]=now;}});var saved=JSON.stringify(cached);if(saved!==lastSaved){lastSaved=saved;persist();tellStreamer(news,stamps);}if(ha.ready&&ha.entryId&&Object.keys(pending).length)flush().catch(function(){});$('roomName').textContent=value('room','Home');document.body.dataset.theme=value('theme','Twilight');var palette=value('palette','');document.documentElement.style.setProperty('--wallpaper-accent',/^[0-9, ]+$/.test(palette)?palette:'110,145,186');var bg=value('background','').trim();var imageUrl=bg.charAt(0)==='/'&&ha.current?ha.current.url+bg:/^https?:\/\//i.test(bg)?bg:'';if(imageUrl!==lastBackground){lastBackground=imageUrl;document.querySelector('.backdrop').style.backgroundImage=imageUrl?'url('+JSON.stringify(imageUrl)+')':'';document.body.classList.toggle('custom-background',!!imageUrl);}roomClimate();$('inputName').textContent=value('hdmi'+selectedInput,'HDMI '+selectedInput);renderApps();renderControls();publishCatalog();}
 function pin(id){var next=pins().slice(),at=next.indexOf(id);if(at<0)next.push(id);else next.splice(at,1);return saveItems('pins',next).then(function(){return refreshStates();});}
 function refreshStates(all){if(!ha.ready){if(!$('settings').hidden&&!(document.activeElement&&document.activeElement.dataset.edit==='1'))renderSettings();return Promise.resolve();}var request=all===true?ha.call({type:'get_states'}).then(function(a){a.forEach(function(s){ha.states[s.entity_id]=s;});ha.applyConfig({entry_id:ha.entryId,tv_id:ha.tvId,settings:ha.config,catalog:ha.catalog});}):ha.refreshScoped();return request.then(function(){if(!$('settings').hidden&&!(document.activeElement&&document.activeElement.dataset.edit==='1'))renderSettings();});}
 function row(label,field){var r=node('label','field');r.appendChild(node('span','',label));r.appendChild(field);return r;}
 function selection(key,options){var select=node('select');select.dataset.setting=key;options.forEach(function(o){var option=node('option','',o.label);option.value=o.value;select.appendChild(option);});select.value=value(key,'');if(select.selectedIndex<0)select.selectedIndex=0;select.onchange=function(){save(key,select.value).catch(err);};return select;}
 function entityOptions(filter){var ids=Object.keys(states).filter(function(id){return filter(id,states[id]);});ids.sort(function(a,b){return name(a).localeCompare(name(b));});return [{label:'None',value:''}].concat(ids.map(function(id){return {value:id,label:name(id)};}));}
 function textField(key,label){var input=node('input');input.dataset.setting=key;input.value=value(key,'');input.maxLength=key==='background'?2048:100;input.readOnly=true;input.onmousedown=function(){input.readOnly=false;input.dataset.edit='1';};input.onblur=function(){input.readOnly=true;delete input.dataset.edit;};input.onchange=function(){save(key,input.value).catch(err);};return row(label,input);}
 // What a working Luma Home needs, then the optional extras; the same idea as Setup in LumaX.
 function setupSteps(){return [['Home button shortcut',value('home_button','off')==='on',true,'remote'],['Link with the Streamer',linkState.linked,false,'streamer'],['Home Assistant',!!ha.ready,false,'ha']];}
 var linkState={linked:false};
 function sectionState(id,el){
  if(id==='setup'){var todo=setupSteps().filter(function(x){return x[2]&&!x[1];}).length;return todo?todo+' to do':'All done';}
  if(id==='ha')return ha.ready?'Connected':ha.current?'Offline':'Not set up';
  if(id==='soundbar')return soundbarSetup?'Set up':'Not set up';
  if(id==='pins'){var n=pins().length;return n?n+' pinned':'None pinned';}
  if(id==='widgets'){if(!ha.current)return 'Needs Home Assistant';var c=items('controls',[]).length;return c?c+(c===1?' control':' controls'):'None';}
  if(id==='appearance')return value('background','').trim()?'Own picture':value('theme','Twilight');
  if(id==='remote')return value('voice_mode','hold')==='tap'?'Tap to speak':'Hold to speak';
  if(id==='streamer'){Luma.exec('/usr/bin/python /var/lib/webosbrew/lumahome/lumax_link.py status').then(function(raw){var st={};try{st=JSON.parse(raw);}catch(_){}linkState.linked=!!st.linked;el.textContent=st.linked?'Linked (HDMI '+st.input+')':'Not linked';}).catch(function(){el.textContent='';});return '';}
  return '';
 }
 function openSection(id){settingsTab=id;if(id==='widgets')refreshStates(true).catch(function(){});renderSettings();var first=$('settingsContent').querySelector('button:not([disabled]):not([hidden]),select,input');(first||$('closeSettings')).focus();}
 function settingsBack(){var from=settingsTab;if(!from){$('settings').hidden=true;$('settingsBtn').focus();return;}settingsTab='';renderSettings();var row=$('settingsContent').querySelector('[data-tab="'+from+'"]');(row||$('closeSettings')).focus();}
 function renderSettings(){
  var root=$('settingsContent'),bookmark=LumaNav.bookmark(root);root.innerHTML='';$('settingsError').textContent='';
  var section=SECTIONS.filter(function(x){return x[0]===settingsTab;})[0];
  $('settingsTitle').textContent=section?section[1]:'Settings';$('closeSettings').textContent=section?'Back':'Done';
  if(!section){
   SECTIONS.forEach(function(x){var b=node('button','settings-row');b.dataset.tab=x[0];b.appendChild(LumaIcons.icon(x[2]));b.appendChild(node('span','settings-name',x[1]));var state=node('span','settings-state');b.appendChild(state);state.textContent=sectionState(x[0],state);b.onclick=function(){openSection(x[0]);};root.appendChild(b);});
  }else if(settingsTab==='setup'){
   setupSteps().forEach(function(x){var b=node('button','settings-row');b.appendChild(node('span','settings-name',x[0]));b.appendChild(node('span','settings-state',x[1]?'Done':x[2]?'To do':'Optional'));b.onclick=function(){openSection(x[3]);};root.appendChild(b);});
  }else if(settingsTab==='ha'){
   root.appendChild(row(ha.ready?'Connected':$('haStatus').textContent||'Not connected',(function(){var b=node('button','','Look again');b.onclick=function(){ha.connect();say('Looking for Home Assistant…');};return b;})()));
   root.appendChild(node('p','settings-hint','Add the Luma Home integration in Home Assistant. It finds this TV by itself.'));
  }else if(settingsTab==='soundbar'){
   if(soundbarSetup){root.appendChild(row('TV input',node('span','','HDMI '+soundbarSetup.tv_input)));(soundbarSetup.inputs||[]).forEach(function(i){root.appendChild(row(i.name||i.source,node('span','',String(i.source||'').replace('HDMI_IN','HDMI '))));});}
   root.appendChild(node('p','settings-hint',soundbarSetup?'Change it in LumaX on the Streamer: Settings → Soundbar.':'Set it up in LumaX on the Streamer: Settings → Soundbar.'));
  }else if(settingsTab==='pins'){
   var rows=node('div','rows');var chosen=pins();var candidates=catalog.filter(function(item){return !/^com\.webos\.app\.hdmi[12]$/.test(item.id);}).concat(['1','2'].map(function(input){return {id:'com.webos.app.hdmi'+input,title:value('hdmi'+input,'HDMI '+input),visible:true};}));var ordered=candidates.filter(function(a){return a.visible&&streamerReady(a.id)&&a.id!=='com.spinoff.lumahome'&&a.id!=='amazon.alexa.view'&&a.id!=='google.assistant.promo';}).sort(function(a,b){var aa=chosen.indexOf(a.id),bb=chosen.indexOf(b.id);return aa>=0&&bb>=0?aa-bb:aa>=0?-1:bb>=0?1:a.title.localeCompare(b.title);});
   ordered.forEach(function (a) {
    var r = node('div', 'pin-row');
    var pinned = chosen.indexOf(a.id) >= 0;
    var hidden = hiddenApps.indexOf(a.id) >= 0;
    var input = /^com\.webos\.app\.hdmi[12]$/.test(a.id);
    var title = node('span', 'title');
    title.appendChild(input ? LumaIcons.icon('monitor') : LumaLauncher.artwork(a.id));
    title.appendChild(document.createTextNode(a.title));
    r.appendChild(title);
    if (!hidden && pinned) {
     var left = node('button');
     left.appendChild(LumaIcons.icon('arrow-left'));
     left.setAttribute('aria-label', 'Move ' + a.title + ' earlier');
     left.disabled = chosen.indexOf(a.id) === 0;
     left.onclick = function () {
      var current = pins().slice(), i = current.indexOf(a.id);
      if (i <= 0) return;
      current.splice(i, 1);
      current.splice(i - 1, 0, a.id);
      saveItems('pins', current).then(refreshStates).catch(err);
     };
     r.appendChild(left);
    }
    if (!hidden) {
     var pinButton = node('button', 'pin', pinned ? 'Unpin' : 'Pin');
     pinButton.setAttribute('aria-pressed', String(pinned));
     pinButton.onclick = function () { pin(a.id).catch(err); };
     r.appendChild(pinButton);
    }
    if (!input) {
     var visibility = node('button', '', hidden ? 'Show' : 'Hide');
     visibility.setAttribute('aria-label', (hidden ? 'Show ' : 'Hide ') + a.title);
     visibility.onclick = function () { setAppHidden(a.id, !hidden); };
     r.appendChild(visibility);
    }
    rows.appendChild(r);
   });
   if(!chosen.length)root.appendChild(node('p','','Nothing pinned yet: the dock shows the first four apps.')).id='settingsHint';
   root.appendChild(rows);
  }else if(settingsTab==='widgets'){
   root.appendChild(textField('room','Room name'));
   if(!ha.current){root.appendChild(row('Sensors and controls',(function(){var b=node('button','','Set up Home Assistant');b.onclick=function(){openSection('ha');};return b;})()));LumaNav.restore(root,bookmark);return;}
   root.appendChild(row('Favorite tile size',selection('tilesize',['Small','Compact','Standard','Large'].map(function(x){return {value:x,label:x};}))));
   root.appendChild(row('Small tiles across',selection('columns',[{value:'2',label:'2 across'},{value:'3',label:'3 across'}])));
   root.appendChild(row('Temperature sensor',selection('temperature',entityOptions(function(id,s){return id.indexOf('sensor.')===0&&s.attributes.device_class==='temperature';}))));
   root.appendChild(row('Humidity sensor',selection('humidity',entityOptions(function(id,s){return id.indexOf('sensor.')===0&&s.attributes.device_class==='humidity';}))));
   root.appendChild(row('Carbon dioxide sensor',selection('co2',entityOptions(function(id,s){return id.indexOf('sensor.')===0&&s.attributes.device_class==='carbon_dioxide';}))));
   var ids=items('controls',[]);ids.forEach(function(id){var remove=node('button','','Remove');remove.onclick=function(){saveItems('controls',items('controls',[]).filter(function(x){return x!==id;})).then(refreshStates).catch(err);};
    var sizeSelect=node('select');[['','Default size'],['Small','Small'],['Compact','Compact'],['Standard','Standard'],['Large','Large']].forEach(function(o){var op=node('option','',o[1]);op.value=o[0];sizeSelect.appendChild(op);});sizeSelect.value=Luma.parseMap(value('tiles','{}'))[id]||'';
    sizeSelect.dataset.tileEntity=id;sizeSelect.onchange=function(){var size=sizeSelect.value;sizeSelect.disabled=true;ha.setConfig(function(config){var m=Object.assign({},config.tiles||{});if(size)m[id]=size;else delete m[id];return {tiles:m};}).then(function(){sizeSelect.disabled=false;say('Tile size saved');},function(e){sizeSelect.disabled=false;err(e);});};

    var pair=node('div','row-pair');pair.appendChild(sizeSelect);pair.appendChild(remove);root.appendChild(row(name(id),pair));});
   if(ids.length<200){var select=node('select');entityOptions(function(id){return ['light','switch','input_boolean','fan','scene','script','button','input_button','camera','climate','cover','lock','media_player','automation','number','input_number','select','input_select','sensor','binary_sensor'].indexOf(id.split('.')[0])>=0&&id.indexOf('luma_home_')<0&&ids.indexOf(id)<0;}).forEach(function(o){var el=node('option','',o.label);el.value=o.value;select.appendChild(el);});select.onchange=function(){if(select.value)saveItems('controls',items('controls',[]).concat([select.value])).then(refreshStates).catch(err);};root.appendChild(row('Add a control',select));}
  }else if(settingsTab==='appearance'){
   root.appendChild(row('Backdrop',selection('theme',BACKDROPS.map(function(x){return {value:x,label:x};}))));
   root.appendChild(textField('background','Picture URL'));
   var idle=node('select');[0,1,2,5,10,15,30].forEach(function(v){var o=node('option','',v?v+' minutes':'Off');o.value=v;idle.appendChild(o);});idle.value=value('idle','2');idle.onchange=function(){save('idle',idle.value).catch(err);};root.appendChild(row('Idle clock',idle));
   var nightMode=selection('night_clock',[{value:'off',label:'Shows the time'},{value:'late',label:'LA:TE'},{value:'bed',label:'Go to bed'}]);
   // From and until show only while it is on: redraw, keeping focus here.
   nightMode.onchange=function(){save('night_clock',nightMode.value).catch(err);renderSettings();var again=$('settingsContent').querySelector('select[data-setting=night_clock]');if(again)again.focus();};
   root.appendChild(row('Night clock',nightMode));
   if(value('night_clock','off')!=='off'){var halves=[];for(var m=0;m<1440;m+=30)halves.push({value:('0'+Math.floor(m/60)).slice(-2)+':'+(m%60?'30':'00'),label:('0'+Math.floor(m/60)).slice(-2)+':'+(m%60?'30':'00')});
    root.appendChild(row('Night clock from',selection('night_from',halves)));root.appendChild(row('Night clock until',selection('night_to',halves)));}
   var climate=node('button','',value('climate','on')==='on'?'Shown':'Hidden');climate.onclick=function(){save('climate',value('climate','on')!=='on').then(refreshStates).catch(err);};root.appendChild(row('Room widgets',climate));
  }else if(settingsTab==='remote'){
   // The Home button reads the TV's own runtime settings, so they are the truth here: they work without
   // Home Assistant, and a linked LumaX hears about the change (docs/direct-link.md).
   var swap=node('button','','Checking…'),tapHome=value('home_swap','on')==='on';
   function showSwap(){swap.textContent=tapHome?'Home':'Room controls';}
   showSwap();
   Luma.exec('cat /var/lib/webosbrew/lumahome/runtime.json 2>/dev/null || echo {}').then(function(raw){var r={};try{r=JSON.parse(raw);}catch(_){}if(typeof r.home_swap==='boolean'){tapHome=r.home_swap;showSwap();}}).catch(function(){});
   swap.onclick=function(){var next=!tapHome;LumaRuntime.configure({settings:{home_swap:next}}).then(function(){
     tapHome=next;showSwap();
     Luma.exec('/usr/bin/python /var/lib/webosbrew/lumahome/lumax_link.py settings '+JSON.stringify(JSON.stringify({home_swap:next}))).catch(function(){});
     if(ha.ready)save('home_swap',next).catch(function(){});
    }).catch(err);};
   root.appendChild(row('Tap Home opens',swap));
   if(ha.quickHoldConfirm){
    var reverse=value('reverse_light_keys','off')==='on';
    var lightKeys=node('button','',reverse?'Tap toggles · Hold adjusts':'Tap adjusts · Hold toggles');
    lightKeys.onclick=function(){save('reverse_light_keys',!reverse).then(renderSettings).catch(err);};
    root.appendChild(row('Adjustable lights',lightKeys));
   }
   root.appendChild(row('Assist reply speaker',selection('voice_reply_speaker',[{value:'',label:'Device audio (no external speaker)'}].concat(entityOptions(function(id,s){return id.indexOf('media_player.')===0&&s.attributes.device_class!=='tv';}).filter(function(o){return !!o.value;})))));
   root.appendChild(row('Use reply speaker',selection('voice_reply_output',[{value:'tv_off',label:'Only when TV is off'},{value:'always',label:'Always'}])));
   root.appendChild(row('Mic button',selection('voice_mode',[{value:'hold',label:'Hold to speak'},{value:'tap',label:'Tap to speak'}])));
   [['voice_listen_seconds','Maximum listening time',3,30,1],['voice_start_seconds','Wait for speech',3,20,1],['voice_silence_seconds','Stop after silence (tap mode)',.5,5,.1]].forEach(function(spec){var input=node('input');input.type='range';input.min=spec[2];input.max=spec[3];input.step=spec[4];input.value=value(spec[0],spec[2]);var text=node('span','',input.value+' s');var group=node('div','timing');group.appendChild(input);group.appendChild(text);input.oninput=function(){text.textContent=input.value+' s';};input.onchange=function(){save(spec[0],Number(input.value)).catch(err);};root.appendChild(row(spec[1],group));});
   TOGGLES.slice(0,4).forEach(function(spec){var toggle=node('button','',value(spec[0],'off')==='on'?'On':'Off');toggle.onclick=function(){save(spec[0],value(spec[0],'off')!=='on').then(function(){renderSettings();}).catch(err);};root.appendChild(row(spec[1],toggle));});
   }else if(settingsTab==='system'){
   root.appendChild(textField('hdmi1','HDMI 1 name'));root.appendChild(textField('hdmi2','HDMI 2 name'));
   var previewToggle=node('button','',previewEnabled?'Enabled':'Disabled');previewToggle.onclick=function(){previewEnabled=!previewEnabled;localStorage.setItem('luma-preview',previewEnabled?'on':'off');if(previewEnabled)preview(selectedInput);else{stopPreview();$('previewMessage').textContent='Preview is off · Watch to open HDMI '+selectedInput;}renderSettings();};root.appendChild(row('HDMI preview on this TV',previewToggle));
   TOGGLES.slice(4).forEach(function(spec){var toggle=node('button','',value(spec[0],'off')==='on'?'On':'Off');toggle.onclick=function(){save(spec[0],value(spec[0],'off')!=='on').then(function(){renderSettings();}).catch(err);};root.appendChild(row(spec[1],toggle));});
   var idleNow=node('button','','Show idle clock');idleNow.onclick=function(){$('settings').hidden=true;ambient();};root.appendChild(row('Idle screen',idleNow));
   var stock=node('button','','Open LG Home');stock.onclick=function(){launch('com.webos.app.home').catch(err);};root.appendChild(row('LG Home',stock));
   var uninstall=node('button','','Uninstall…');uninstall.onclick=function(){root.innerHTML='';root.appendChild(node('p','','Remove Luma from this TV and restore the Home button? Other TVs keep their settings.'));var keep=node('button','','Keep Luma');keep.onclick=renderSettings;root.appendChild(keep);var remove=node('button','','Uninstall from this TV');remove.onclick=function(){remove.disabled=true;stopPreview();Luma.exec('cp /var/lib/webosbrew/lumahome/uninstall.sh /tmp/luma-uninstall.sh && nohup /bin/sh /tmp/luma-uninstall.sh >/tmp/luma-uninstall.log 2>&1 </dev/null &').catch(err);};root.appendChild(remove);keep.focus();};root.appendChild(row('Remove Luma Home',uninstall));
   }else if(settingsTab==='streamer'){
   var linkRow=node('button','','Unlink'),linkField=row('Checking…',linkRow);linkRow.hidden=true;
   function showLink(raw){var st={};try{st=JSON.parse(raw);}catch(_){}linkField.firstChild.textContent=st.linked?(st.name||'Streamer')+' · HDMI '+st.input:'Not linked';linkRow.hidden=!st.linked;}
   linkRow.onclick=function(){Luma.exec('/usr/bin/python /var/lib/webosbrew/lumahome/lumax_link.py forget').then(function(){return LumaRuntime.configure({settings:{lumax_enabled:false}});}).then(function(){showLink('{}');say('Unlinked from LumaX.');}).catch(err);};
   Luma.exec('/usr/bin/python /var/lib/webosbrew/lumahome/lumax_link.py status').then(showLink).catch(function(){linkField.firstChild.textContent='Unavailable';});
   root.appendChild(linkField);
   var recovery=node('button','','Checking…');
   var suspendFile='/var/lib/webosbrew/lumahome/lumax.suspended';
   function showRecovery(state){var paused=state.trim()==='paused';recovery.textContent=paused?'This TV':'Streamer';recovery.onclick=function(){Luma.exec(paused?'rm -f '+suspendFile:'touch '+suspendFile).then(function(){showRecovery(paused?'enabled':'paused');}).catch(err);};}
   Luma.exec('if [ -f '+suspendFile+' ]; then echo paused; else echo enabled; fi').then(showRecovery).catch(function(){recovery.disabled=true;recovery.textContent='Unavailable';});
   root.appendChild(row('Home button opens',recovery));
   root.appendChild(node('p','settings-hint','Link from LumaX on the Streamer: Settings → LG TV.'));

  }
  LumaNav.restore(root,bookmark);
 }
 function openRoomPanel(){
  stopPreview();
  $('roomPanel').hidden=false;
  document.body.classList.add('lumax-room-open');
  ($('controls').querySelector('button,input,[tabindex]')||$('closeRoomPanel')).focus();
 }
 function closeRoomPanel(restore){
  $('roomPanel').hidden=true;
  document.body.classList.remove('lumax-room-open');
  if(restore)$('lumaxControls').focus();
 }
 $('lumaxControls').onclick=openRoomPanel;
 $('closeRoomPanel').onclick=function(){closeRoomPanel(true);};
 function openSettings(tab){cancelAuto();readShared();closeRoomPanel(false);stopPreview();$('settings').hidden=false;if(tab){openSection(tab);return;}settingsTab='';refreshStates().catch(function(){});renderSettings();($('settingsContent').firstChild||$('closeSettings')).focus();}
 $('settingsBtn').onclick=function(){openSettings();};$('closeSettings').onclick=settingsBack;
 $('watchBtn').onclick=function(){launch('com.webos.app.hdmi'+selectedInput).catch(err);};
 function focusHome(){if(!LumaLauncher.focusDock())$('settingsBtn').focus();}
 function wake(){$('ambient').hidden=true;lastActivity=Date.now();focusHome();}
 function ambient(){closeRoomPanel(false);stopPreview();$('ambient').hidden=false;$('wakeBtn').focus();}
 $('closePreviewBtn').onclick=function(){stopPreview();focusHome();};$('wakeBtn').onclick=wake;
 function cancelAuto(){if(autoDashboard){autoDashboard=false;Luma.exec('rm -f /var/lib/webosbrew/lumahome/ambient-auto').catch(function(){});}}
 function activity(){lastActivity=Date.now();}
 ['pointermove','mousemove','mousedown','touchstart','keydown'].forEach(function(event){document.addEventListener(event,activity);});
 document.addEventListener('keydown',function(e){
  var key=e.keyCode;if(!$('ambient').hidden){if(key!==13){e.preventDefault();wake();}return;}
  var scope=$('lightDetails')||(!$('settings').hidden?$('settings'):!$('roomPanel').hidden?$('roomPanel'):!$('inputPreview').hidden?$('inputPreview'):$('home'));
  if(scope===$('home')&&LumaLauncher.handle(e))return;
  if(LumaNav.handle(e,scope))return;
  if(key===461||key===27){e.preventDefault();if(!$('settings').hidden)settingsBack();else if(!$('roomPanel').hidden)closeRoomPanel(true);else if(!$('inputPreview').hidden){stopPreview();focusHome();}else launch('com.webos.app.hdmi'+selectedInput).catch(err);}
 });
 document.addEventListener('visibilitychange',function(){if(document.hidden)stopPreview();else{lastActivity=Date.now();readShared();if(!ha.ready)ha.connect();}});
 setInterval(function(){var minutes=Number(value('idle','2'));if(!document.hidden&&$('settings').hidden&&$('ambient').hidden&&minutes>0&&Date.now()-lastActivity>minutes*60000)ambient();},1000);
 function resize(){var scale=Math.min(window.innerWidth/1920,window.innerHeight/1080);$('home').style.transform='scale('+scale+')';}
 function launchParams(event){try{if(event&&event.detail)return typeof event.detail==='string'?JSON.parse(event.detail):event.detail;var p=window.webOSSystem&&window.webOSSystem.launchParams||window.PalmSystem&&window.PalmSystem.launchParams||'{}';return typeof p==='string'?JSON.parse(p||'{}'):p;}catch(_){return {};}}
 // Home Assistant can drive the TV by launching this app with {"luma":...} (see ha/scripts.md).
 function runAction(params){
  var action=params&&params.luma;if(!action)return false;
  var tab=SECTIONS.some(function(x){return x[0]===params.tab;})?params.tab:'',input=String(params.input)==='2'?'2':'1';
  if(action==='settings'){$('ambient').hidden=true;openSettings(tab);}
  else if(action==='no_signal'){$('settings').hidden=true;$('ambient').hidden=true;autoDashboard=true;selectedInput=input;stopPreview();say('HDMI '+input+' has no signal.');focusHome();}
  else if(action==='idle'){$('settings').hidden=true;ambient();}
  else if(action==='input'){$('settings').hidden=true;$('ambient').hidden=true;if(params.watch===true||String(params.watch).toLowerCase()==='true')launch('com.webos.app.hdmi'+input).catch(err);else{selectedInput=input;preview(input);}}
  else if(action==='app'){launch(params.app_id).catch(err);}
  else if(action==='hook'||action==='voice'){var script=action==='hook'?'home-hook.sh':'voice-control.sh',on=String(params.state).toLowerCase()==='on';Luma.exec('/var/lib/webosbrew/lumahome/'+script+' '+(action==='hook'?(on?'enable':'stop'):(on?'enable':'disable'))).then(function(){say((action==='hook'?'Home button shortcut ':'Remote microphone ')+(on?'on':'off'));}).catch(err);}
  else if(action==='home'){cancelAuto();$('settings').hidden=true;$('ambient').hidden=true;if(params.input)selectedInput=input;focusHome();}
  else return false;
  return true;
 }
 document.addEventListener('webOSRelaunch',function(event){
  handoff=false;closeRoomPanel(false);stopPreview();loadSoundbar();
  var params=launchParams(event);if(params&&params.parameters)params=params.parameters;
  $('settings').hidden=true;$('ambient').hidden=true;lastActivity=Date.now();clock();focusHome();activate();
  if(!ha.ready)ha.connect();loadCatalog();loadSoundbar();runAction(params);
 });
 window.addEventListener('resize',resize);resize();clock();setInterval(clock,1000);
 previewEnabled=localStorage.getItem('luma-preview')!=='off';changed(states);focusHome();
 loadCatalog();loadSoundbar();readShared().then(shareAll);
 setTimeout(function(){runAction(launchParams());},0);
 // Read-only runtime status for on-device inspection; never exposes credentials.
 window.lumaStatus=function(){return {version:VERSION,haConnected:ha.ready,stateCount:Object.keys(states).length,pins:pins(),input:selectedInput,video:{readyState:$('inputVideo').readyState,width:$('inputVideo').videoWidth,height:$('inputVideo').videoHeight,error:$('inputVideo').error&&$('inputVideo').error.code}};};
})();
