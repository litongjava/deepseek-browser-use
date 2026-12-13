// Local fixture only. Record outcomes rather than retrying a failed dispatch.
const {url, scenario} = browserUse.args;
await page.goto(url);
const blocker = '<button role="dialog" aria-label="Consent" style="position:fixed;inset:0;width:100%;height:100%;z-index:10" onclick="localStorage.blocked++">Consent</button>';
const button = '<button id="target" onclick="localStorage.clicked++">Submit</button>';
await page.evaluate(({scenario, button, blocker}) => {
  localStorage.clicked = localStorage.blocked = '0';
  document.body.innerHTML = button;
  const b = document.querySelector('#target');
  switch (scenario) {
    case 'dialog': case 'explicit': case 'registry': case 'hover': case 'transient':
      b.insertAdjacentHTML('afterend',blocker);
      if (scenario === 'transient') setTimeout(() => b.nextSibling.remove(),2000);
      break;
    case 'animated': b.animate([{transform:'translateX(0)'},{transform:'translateX(400px)'}],{duration:800,iterations:Infinity}); break;
    case 'hidden': case 'expect': b.hidden=true; break;
    case 'disabled': case 'slow':
      b.disabled=true;
      if (scenario === 'slow') setTimeout(() => b.disabled=false,4000);
      break;
    case 'two': b.insertAdjacentHTML('afterend',button); break;
    case 'offscreen': b.style='position:fixed;left:-500px'; break;
    case 'shadow':
      document.body.innerHTML='<div></div>';
      document.querySelector('div').attachShadow({mode:'open'}).innerHTML=button+blocker;
      break;
    case 'iframe':
      document.body.innerHTML='<iframe style="margin:200px"></iframe>';
      document.querySelector('iframe').srcdoc=button+blocker;
      break;
    case 'fill': document.body.innerHTML='<input id=target disabled>'; break;
    case 'clearGone':
      document.body.innerHTML='<input id=target value=sample oninput="document.title=this.value || \'cleared\'; this.remove()">';
      break;
    case 'check': document.body.innerHTML='<input id=target type=checkbox disabled>'; break;
    case 'press': b.remove(); break;
    case 'same': case 'sameText': case 'sameLabel': case 'sameSelector': case 'popup': case 'both': case 'waitPopup':
      if (scenario === 'sameLabel') b.setAttribute('aria-label','Submit');
      b.addEventListener('click', () => {
        if (!scenario.startsWith('same')) window.open('/popup');
        if (scenario.startsWith('same') || scenario === 'both') location.assign('/changed');
      });
  }
}, {scenario,button,blocker});
const loc = (scenario==='iframe' ? page.frameLocator('iframe') : page).locator('#target');
const indexed = ['same','popup','both','registry','dialog'].includes(scenario);
const state = indexed ? (await browserUse.getBrowserState({highlight:false,screenshot:false})).data.text : '';
const start = Date.now();
let error='', result;
try {
  switch (scenario) {
    case 'sameText': result=(await browserUse.run('click_element_by_text',{text:'Submit',expectPopup:true})).data; break;
    case 'sameSelector': result=(await browserUse.clickElementBySelector({selector:'#target',expectPopup:true})).data; break;
    case 'sameLabel':
      await page.getByLabel('Submit').click();
      await page.waitForURL(url+'changed');
      break;
    case 'clearGone': {
      const cleared=await browserUse.run('clear_text',{selector:'#target'});
      result=[cleared.data?.value ?? null,await page.title(),await loc.count()]; break;
    }
    case 'same': case 'popup': case 'both':
      result=(await browserUse.clickElementByIndex({index:0,expectPopup:true})).data; break;
    case 'registry': result=(await browserUse.clickElementBySelector({selector:'#target'})).data; break;
    case 'explicit': await loc.click({timeout:3500}); break;
    case 'fill': await page.fill('#target','sample',{timeout:500}); break;
    case 'check': await loc.check({timeout:500}); break;
    case 'hover': await loc.hover({timeout:500}); break;
    case 'press': await loc.press('Enter',{timeout:500}); break;
    case 'expect': await expect(loc).toBeVisible({timeout:500}); break;
    case 'timers': {
      const list=[];
      const ignored=setTimeout(()=>list.push('bad'),1); clearTimeout(ignored);
      setTimeout(v=>list.push(v),15,'first');
      await new Promise(resolve=>setTimeout(resolve,80));
      result=list; break;
    }
    case 'globals': {
      result=[];
      for(const fn of [()=>location.href,()=>document.title,()=>window.name,()=>context.waitForEvent('page')]) {
        try { await fn(); } catch(e) { result.push(e.message); }
      }
      break;
    }
    case 'waitPopup': {
      const pending=page.waitForEvent('popup',{timeout:2000});
      await loc.click(); const popup=await pending;
      await popup.waitForLoadState(); result=popup.url(); break;
    }
    case 'shape': result={title:await browserUse.getTitle()}; break;
    default: await loc.click();
  }
} catch(e) { error=e.message; }
const ms=Date.now()-start;
const counts=await page.evaluate(()=>[Number(localStorage.clicked), Number(localStorage.blocked)]);
const path=await page.evaluate(()=>location.pathname);
// Leave the existing task's other tabs alone, including any that predate this test.
if (['popup','both','waitPopup'].includes(scenario)) {
  for (const candidate of context.pages()) {
    if (candidate.url()===url+'popup') await candidate.close();
  }
}
return {ms,error,counts,path,state,result};
