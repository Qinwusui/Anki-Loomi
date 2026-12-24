'use strict';
// Run with Chromium and Playwright available: node --test updates.test.cjs
const {before, after, test} = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const {chromium} = require('playwright');

let browser;
before(async () => { browser = await chromium.launch(); });
after(async () => { await browser?.close(); });
const account = '11111111-1111-4111-8111-111111111111';
const device = '22222222-2222-4222-8222-222222222222';
const prefix = '/api/v1/admin/updates';

/** Exercise the real console with a simulated same-origin admin API. */
async function login(t, role = 'admin') {
  const page = await browser.newPage({viewport:{width:375,height:800}});
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  page.on('dialog', dialog => dialog.accept());
  page.setDefaultTimeout(4000);
  t.after(async () => { await page.close(); assert.deepEqual(errors, []); });
  const draft = {
    id:1,channel:'release',status:'draft',version:10,versionName:'2.1.0',
    patchVersion:0,patchBaseId:'base-a',patchMode:'',changelog:'<em>新功能</em>',
    size:10485760,sha256:'a'.repeat(64),percent:0,createdAt:1700000000000,updatedAt:1700000000000
  };
  const active = {
    ...draft,id:2,channel:'debug',patchVersion:3,patchMode:'prompt',status:'published',
    percent:20,events:{merge:3,merge_failed:1,load:1,rollback:2},
    failures:{'merge_failed:io':1},lastFailure:'merge_failed:io'
  };
  const data = {
    items:[draft,active],channels:{debug:true,release:true},storageBytes:20971520,tokenActive:false,
    distribution:[{channel:'debug',version:10,patchVersion:3,devices:38}]
  };
  const calls = [];
  await page.route('**/*', async route => {
    const req = route.request(), url = new URL(req.url()).pathname;
    if (url === '/') return route.fulfill({
      path:path.join(__dirname,'index.html'),
      headers:{'Content-Security-Policy':"default-src 'self'; script-src 'self'; style-src 'self'"}
    });
    if (url === '/console.js' || url === '/console.css') return route.fulfill({path:path.join(__dirname,url)});
    if (url.endsWith('/auth/login')) return route.fulfill({json:{
      user:{role,email:'tester@example.invalid'},session_id:'1',expires_at:4102444800,access_token:'stub'
    }});
    if (url.endsWith('/devices')) return route.fulfill({json:[]});
    if (url.endsWith('/admin/finance-ai')) return route.fulfill({json:{accounts:[]}});
    if (url.endsWith('/admin/life-ai')) return route.fulfill({json:{features:[]}});
    if (url.endsWith('/admin/festival-theme')) {
      calls.push(req);
      if (req.method() === 'PUT') {
        const saved = {...req.postDataJSON(), updated_at: 1798080000};
        return route.fulfill({json: saved});
      }
      return route.fulfill({json:{version:1,updated_at:0,festivals:[{id:'christmas',name:'圣诞节',mode:'auto',month:12,day:25,days_before:3,days_after:3}]}});
    }
    if (url.startsWith(prefix)) {
      calls.push(req);
      if (!req.headers().authorization) return route.fulfill({status:401,json:{}});
      if (url === prefix) return route.fulfill({json:data});
      if (url.endsWith('/token')) {
        data.tokenActive = req.method() === 'POST';
        return route.fulfill({json:data.tokenActive ? {token:'one-time-value'} : {ok:true}});
      }
      if (url.endsWith('/upload')) return route.fulfill({json:{id:2}});
      const item = data.items.find(x => url.startsWith(prefix+'/'+x.id+'/'));
      if (url.endsWith('/cleanup')) item.cleaned = true;
      else item.status = {publish:'published',pause:'paused',withdraw:'withdrawn'}[url.split('/').at(-1)];
    }
    return route.fulfill({json:{}});
  });
  await page.goto('http://localhost/');
  await page.fill('#signin input[type=email]', 'tester@example.invalid');
  await page.fill('#signin input[type=password]', 'test-only');
  await page.click('#signin button');
  await page.waitForSelector('#panel');
  if (role === 'admin') {
    assert.ok(await page.isVisible('#updates'));
    await page.waitForSelector('[data-update-id="1"]');
  }
  return {page,calls,data};
}

test('regular accounts never see or request release data', async t => {
  const {page,calls} = await login(t,'user');
  assert.equal(await page.isVisible('#updates'), false);
  assert.equal(await page.isVisible('#festivalTheme'), false);
  assert.equal(calls.length,0);
});

test('festival theme card displays default window and submits admin updates', async t => {
  const {page,calls} = await login(t);
  await page.waitForSelector('#festivalTheme:not([hidden])');
  assert.match(await page.textContent('.festivalSummary'), /12 月 22 日 ～ 12 月 28 日/);
  await page.selectOption('#festivalList [name=mode]', 'force_on');
  await page.fill('#festivalList [name=days_before]', '4');
  await page.click('#festivalSave');
  await page.waitForFunction(() => document.querySelector('#festivalStatus').textContent.includes('已保存'));
  const putReq = calls.find(r => r.url().endsWith('/admin/festival-theme') && r.method() === 'PUT');
  assert.deepEqual(putReq.postDataJSON().festivals[0], {
    id:'christmas',name:'圣诞节',mode:'force_on',month:12,day:25,days_before:4,days_after:3
  });
});

test('channel switches isolate reports, failure counts and version distribution', async t => {
  const {page} = await login(t);
  assert.equal(await page.locator('[data-update-id="2"]').count(),0);
  assert.match(await page.textContent('#updateList'), /<em>新功能<\/em>/);
  assert.equal(await page.locator('#updateList em').count(),0);
  assert.doesNotMatch(await page.textContent('#updateDistribution'), /38/);
  await page.selectOption('#updateChannel','debug');
  assert.equal(await page.locator('[data-update-id="1"]').count(),0);
  assert.match(await page.textContent('#updateDistribution'), /38/);
  const report = await page.textContent('#updateList');
  assert.match(report, /75%/);
  assert.match(report, /merge_failed:io/);
  assert.match(report, /回滚\s*2/);
  await page.locator('#updateList details').evaluateAll(nodes => nodes.forEach(node => node.open=true));
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth),true);
});

test('publish, pause, resume, withdraw and clean retain the exact selected release', async t => {
  const {page,calls} = await login(t);
  const row = page.locator('[data-update-id="1"]');
  await row.locator('.rollout summary').click();
  await row.locator('[name=percent]').fill('7');
  await row.locator('[name=devices]').fill(device+'\n'+device);
  await row.locator('[name=accounts]').fill(account);
  await row.locator('.publish').click();
  await row.locator('.pause').waitFor();
  assert.deepEqual(calls.find(r => r.url().endsWith('/publish')).postDataJSON(),
    {percent:7,devices:[device],accounts:[account]});
  await row.locator('.pause').click();
  await row.locator('.rollout summary').click();
  await row.locator('.publish').click();
  await row.locator('.pause').waitFor();
  await row.locator('.withdraw').click();
  await row.locator('.cleanup').click();
  await row.locator('.cleanup').waitFor({state:'hidden'});
  assert.equal(await row.locator('.publish').isVisible(),false);
  assert.deepEqual(calls.filter(r => r.method()==='POST').map(r => new URL(r.url()).pathname.slice(prefix.length)),
    ['/1/publish','/1/pause','/1/publish','/1/withdraw','/1/cleanup']);
});

test('upload sends all three binary parts and the chosen channel with browser boundary', async t => {
  const {page,calls} = await login(t);
  await page.selectOption('#updateChannel','debug');
  await page.click('#updateTools summary');
  for (const name of ['file','config','withdrawal']) {
    await page.setInputFiles('#updateUpload [name='+name+']',{
      name:name+'.bin',mimeType:'application/octet-stream',buffer:Buffer.from([0,255,1])
    });
  }
  await page.click('#updateUpload button');
  await page.waitForFunction(() => !document.querySelector('#updateUpload [name=file]').files.length);
  const req = calls.find(r => r.url().endsWith('/upload'));
  const form = await new Response(req.postDataBuffer(),{headers:req.headers()}).formData();
  assert.equal(form.get('channel'),'debug');
  for (const name of ['file','config','withdrawal'])
    assert.deepEqual([...new Uint8Array(await form.get(name).arrayBuffer())],[0,255,1]);
});

test('upload token is shown once and erased on revocation and logout', async t => {
  const {page,calls} = await login(t);
  await page.click('#updateTools summary');
  await page.click('#updateIssue');
  await page.waitForSelector('#updateSecret:not([hidden])');
  assert.equal(await page.inputValue('#updateSecret'),'one-time-value');
  await page.click('#updateRevoke');
  await page.waitForFunction(() => !document.querySelector('#updateSecret').value);
  assert.equal(calls.some(r => r.url().endsWith('/token') && r.method()==='DELETE'),true);
  await page.click('#updateIssue');
  await page.waitForSelector('#updateSecret:not([hidden])');
  await page.click('#logout');
  await page.waitForSelector('#login');
  assert.equal(await page.inputValue('#updateSecret'),'');
  assert.equal(await page.textContent('#updateList'),'');
  assert.doesNotMatch(await page.evaluate(() => JSON.stringify(localStorage)),/one-time-value/);
});

test('failed refresh hides stale actions until the dashboard can be fetched', async t => {
  const {page} = await login(t);
  await page.route('**'+prefix, route => route.abort('failed'));
  await page.click('#updateReload');
  await page.waitForSelector('#updateStatus.error');
  assert.match(await page.textContent('#updateStatus'), /网络/);
  await page.selectOption('#updateChannel','debug');
  await page.waitForSelector('#updateStatus.error');
  assert.equal(await page.isVisible('#updateContent'),false);
});

test('patch failures count devices and manual recovery carries explicit acknowledgement', async t => {
  const {page,calls,data} = await login(t);
  Object.assign(data.items[1],{status:'paused',reportingDevices:4,failedDevices:1,rollbackDevices:1});
  await page.selectOption('#updateChannel','debug');
  await page.locator('#updateReload').click();
  const row = page.locator('[data-update-id="2"]');
  await row.locator('.updateBadge[data-status=paused]').waitFor();
  assert.match(await row.textContent('.updateFailures'), /1 \/ 4 台.*25%/);
  await row.locator('.rollout summary').click();
  await row.locator('.publish').click();
  await row.locator('.pause').waitFor();
  assert.equal(calls.find(r=>r.url().endsWith('/publish')).postDataJSON().resume,true);
});

test('a patch pilot only accepts device IDs and expansion requires acknowledgement', async t => {
  const {page,calls,data} = await login(t);
  Object.assign(data.items[1],{status:'draft',percent:0,accounts:[],devices:[]});
  await page.selectOption('#updateChannel','debug');
  await page.locator('#updateReload').click();
  const row = page.locator('[data-update-id="2"]');
  await row.locator('.updateBadge[data-status=draft]').waitFor();
  await row.locator('.rollout summary').click();
  assert.equal(await row.locator('[name=percent]').isEditable(),false);
  assert.equal(await row.locator('[name=accounts]').isEnabled(),false);
  await row.locator('[name=devices]').fill(device);
  await row.locator('.publish').click();
  await row.locator('.pause').waitFor();
  await row.locator('.rollout summary').click();
  await row.locator('[name=percent]').fill('1');
  await row.locator('.publish').click();
  await page.waitForFunction(() => !document.querySelector('#updateControls').disabled);
  const writes=calls.filter(r=>r.url().endsWith('/publish'));
  assert.deepEqual(writes[0].postDataJSON(),{percent:0,accounts:[],devices:[device]});
  assert.equal(writes[1].postDataJSON().expand,true);
});
