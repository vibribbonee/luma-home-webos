// Room controls shows every chosen control (the panel scrolls) and readable states.
const {launch}=require('./_launch.cjs'),{setup}=require('./_ha-mock.cjs'),fs=require('fs'),path=require('path'),assert=require('assert');
const root=path.resolve(__dirname,'..'),boot=JSON.parse(fs.readFileSync(root+'/ha/bootstrap.json'));
(async()=>{const browser=await launch();const page=await browser.newPage({viewport:{width:1920,height:1080}});const errors=[];page.on('pageerror',e=>errors.push(e.message));
 await page.addInitScript(setup,{boot});
 await page.addInitScript(()=>{for(let i=1;i<=8;i++)window.mockStates['switch.extra'+i]={entity_id:'switch.extra'+i,state:'off',attributes:{friendly_name:'Extra '+i}};
  window.mockStates['scene.evening']={entity_id:'scene.evening',state:'2026-10-30T19:00:00+00:00',attributes:{friendly_name:'Evening'}};
  window.mockStates['cover.blind']={entity_id:'cover.blind',state:'closed',attributes:{friendly_name:'Blind'}};});
 await page.goto('file://'+root+'/src/com.spinoff.lumahome/index.html');await page.waitForTimeout(1200);
 const controls=['scene.evening','cover.blind'].concat([1,2,3,4,5,6,7,8].map(i=>'switch.extra'+i));
 await page.evaluate(c=>window.configChange({controls:c}),controls);await page.waitForTimeout(1200);
 const shown=await page.locator('#controls [data-entity]').evaluateAll(n=>n.map(x=>[x.dataset.entity,x.querySelector('.state').textContent]));
 assert.deepStrictEqual(shown.map(x=>x[0]),controls,'every chosen control is in Room controls');
 assert.strictEqual(shown[0][1],'','a scene shows no timestamp');
 assert.strictEqual(shown[1][1],'Closed','a cover state reads as a word');
 assert.deepStrictEqual(errors,[]);await browser.close();console.log('room panel ok');
})().catch(e=>{console.error(e);process.exit(1);});
