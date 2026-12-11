// Run only on an owned ephemeral task. The harness supplies its loopback HTTP fixture.
const url=browserUse.args.url, verified=[];
const type=v => v===null?'null':Array.isArray(v)?'array':typeof v;
const run=async rows => {
  for (const [name,expected,fn,check] of rows) {
    const v=await fn();
    if (type(v)!==expected || (check && !check(v))) throw Error(`${name}: expected ${expected}, got ${type(v)} (${JSON.stringify(v)})`);
    verified.push(name);
  }
};
const html=`<title>Coverage</title><label>Name<input id=n></label><button title="hit" onclick="out.textContent++">Add</button><output id=out>0</output><input type=file id=f><input type=checkbox id=c><iframe srcdoc="<b>inside</b>"></iframe>`;
await run([
 ['page.goto','object',()=>page.goto(url),r=>r.status()===200],
 ['page.goForward','null',()=>page.goForward()],
 ['page.setContent','undefined',()=>page.setContent(html)],
 ['page.setViewportSize','undefined',()=>page.setViewportSize({width:840,height:620})],
 ['page.viewportSize','object',()=>page.viewportSize(),s=>s.width===840],
 ['page.fill','undefined',()=>page.fill('#n','Ada')], ['page.click','undefined',()=>page.click('button')],
 ['page.waitForSelector','object',()=>page.waitForSelector('#out'),e=>e.innerText()==='1'],
 ['page.waitForTimeout','undefined',()=>page.waitForTimeout(1)],
 ['page.textContent','string',()=>page.textContent('#out'),v=>v==='1'],
 ['page.$','object',()=>page.$('#n'),e=>e.inputValue()==='Ada'], ['page.$$','array',()=>page.$$('input'),a=>a.length===3],
 ['page.$eval','string',()=>page.$eval('#n',e=>e.value),v=>v==='Ada'], ['page.$$eval','number',()=>page.$$eval('input',els=>els.length),v=>v===3],
 ['page.frames','array',()=>page.frames(),a=>a.length===2], ['page.mainFrame','object',()=>page.mainFrame(),f=>f.url()===url],
 ['page.title','string',()=>page.title(),v=>v==='Coverage'], ['page.content','string',()=>page.content(),v=>v.includes('inside')],
 ['page.url','string',()=>page.url(),v=>v===url], ['page.pdf','string',()=>page.pdf(),v=>v.endsWith('.pdf')],
 ['page.getByRole','object',()=>page.getByRole('button',{name:'Add'}),l=>l.count()===1],
 ['page.getByLabel','object',()=>page.getByLabel('Name'),l=>l.inputValue()==='Ada'],
 ['page.getByTitle','object',()=>page.getByTitle('hit'),l=>l.isVisible()],
 ['page.frameLocator','object',()=>page.frameLocator('iframe'),f=>f.locator('b').innerText()==='inside'],
 ['page.check','undefined',()=>page.check('#c')], ['page.isChecked','boolean',()=>page.isChecked('#c'),Boolean],
 ['page.uncheck','undefined',()=>page.uncheck('#c')], ['page.isClosed','boolean',()=>page.isClosed(),v=>!v],
 ['page.context','object',()=>page.context(),c=>c.pages().length===1],
 ['apiRequest.get','object',()=>page.request.get(url),r=>r.ok() && r.text().includes('Increment')],
]);
const l=page.locator('#n'), logs=[], fn=m=>logs.push(m.text());
await run([
 ['locator.innerHTML','string',()=>page.locator('button').innerHTML(),v=>v==='Add'],
 ['locator.boundingBox','object',()=>l.boundingBox(),b=>b.width>0],
 ['locator.setInputFiles','undefined',()=>page.locator('#f').setInputFiles({name:'test.txt',mimeType:'text/plain',buffer:[65]})],
 ['locator.evaluate','string',()=>page.locator('#f').evaluate(e=>e.files[0].name),v=>v==='test.txt'],
 ['locator.isEditable','boolean',()=>l.isEditable(),Boolean], ['locator.isEnabled','boolean',()=>l.isEnabled(),Boolean],
 ['locator.isDisabled','boolean',()=>l.isDisabled(),v=>!v], ['locator.isHidden','boolean',()=>l.isHidden(),v=>!v],
 ['locator.getAttribute','string',()=>l.getAttribute('id'),v=>v==='n'], ['locator.focus','undefined',()=>l.focus()],
 ['keyboard.press','undefined',()=>page.keyboard.press('End')], ['keyboard.insertText','undefined',()=>page.keyboard.insertText('!')],
 ['locator.inputValue','string',()=>l.inputValue(),v=>v==='Ada!'], ['locator.blur','undefined',()=>l.blur()],
 ['locator.all','array',()=>l.all(),a=>a.length===1], ['locator.first','object',()=>l.first()], ['locator.last','object',()=>l.last()],
 ['locator.nth','object',()=>l.nth(0)], ['locator.clear','undefined',()=>l.clear()], ['expect.toHaveValue','undefined',()=>expect(l).toHaveValue('')],
 ['page.on','object',()=>page.on('console',fn)], ['page.once','object',()=>page.once('console',m=>logs.push('once:'+m.text()))],
 ['page.evaluate','number',()=>page.evaluate(()=>{console.log('A');return 7}),v=>v===7], ['page.off','object',()=>page.off('console',fn)],
]);
await page.evaluate(()=>console.log('B'));
if (logs.join(',')!=='A,once:A') throw Error('console on/once/off: '+logs);
return {count:verified.length,console:logs};
