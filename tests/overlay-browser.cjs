const {chromium}=require(process.env.PW);
const assert=require('node:assert/strict');
const fs=require('node:fs');
(async()=>{
 const b=await chromium.launch({executablePath:process.env.CHROME,headless:true});
 try {
 const page=await b.newPage({viewport:{width:360,height:480}});
 await page.setContent('<style>body{margin:0}video{width:360px;height:240px;position:absolute;top:290px;background:#28272a}iframe{display:none}</style><video></video><audio></audio><iframe></iframe>');
 await page.evaluate(()=>{
   const attach=Element.prototype.attachShadow;
   Element.prototype.attachShadow=function(opts){window.testRoot=attach.call(this,opts);return testRoot};
   window.events=[];window.chrome={runtime:{onMessage:{addListener(cb){window.send=m=>cb({target:"overlay",...m})}},sendMessage:async m=>events.push(m)}}
 });
 await page.addScriptTag({path:'extension/overlay.js'});
 const result=await page.evaluate(()=>{
   send({type:'PREVIEW',settings:{fontSize:36,bottom:25}});
   const wrap=testRoot.querySelector('.wrap');
   const rect=wrap.getBoundingClientRect();
   const line=testRoot.querySelector('.line');
   const preview=line.textContent;
   send({type:'SUBTITLE',text:'Видимый текст'});
   document.querySelector('audio').dispatchEvent(new Event('seeking'));
   document.querySelector('video').dispatchEvent(new Event('pause'));
   const kept=!wrap.classList.contains('hidden');
   document.querySelector('video').dispatchEvent(new Event('seeking'));
   return [preview,rect.top>=290 && rect.bottom<=480, kept, events.length,wrap.classList.contains('hidden')];
 });
 assert.deepEqual(result,['Так выглядят субтитры',true,true,1,true]);
 console.log('Preview, scroll clipping, unrelated player, pause and seek OK');
 await page.goto(require('node:url').pathToFileURL(require('node:path').resolve('extension/player.html')).href);
 for(const width of [320,390,960]){
  await page.setViewportSize({width,height:640});
  assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth),true);
 }
 console.log('Player widths OK')
 } finally {await b.close()}
})().catch(e=>{console.error(e);process.exitCode=1})
