// Runs app/src/main/assets/agent.js against a test page in desktop Chromium.
// Usage: node tools/test-agent-js.js   (needs Playwright)
const { chromium } = require('playwright');
const fs = require('fs'), path = require('path'), assert = require('assert');
const root = path.join(__dirname, '..');
const js = fs.readFileSync(path.join(root, 'app/src/main/assets/agent.js'), 'utf8');
const html = fs.readFileSync(path.join(root, 'app/src/androidTest/assets/shop.html'), 'utf8');

(async () => {
  const browser = await chromium.launch();
  const page = await browser.newPage({ viewport: { width: 400, height: 700 }, hasTouch: true });
  await page.route('**/*', r => r.fulfill({ contentType: 'text/html; charset=utf-8', body: html }));
  const call = expr => page.evaluate(`(function(){${js};return pb.${expr}})()`);
  // Like WebViewBrowser.press: ask the page, then tap for real.
  const click = async (i, ok) => {
    const r = await call(`click(${i},${ok})`);
    if (r.tapX) { taps++; await page.touchscreen.tap(r.tapX * 400, r.tapY * 700); await page.waitForTimeout(100); await call('finishTap()'); }
    return r;
  };
  let taps = 0;
  const load = () => page.goto('https://test.local/');
  const read = async () => (await call('readPage(15000)')).text;
  const idx = (t, needle) => { const m = t.split('\n').find(l => /^\[\d+\]/.test(l) && l.includes(needle)); assert(m, 'no element ' + needle); return +m.match(/\d+/)[0]; };
  const title = () => page.title();
  await load();
  let t = await read();
  console.log(t.slice(0, 2000)); console.log('...', t.slice(-300), t.length);
  assert(t.length <= 15000 && t.includes('TRUNCATED') && t.includes('Hello there friend') && !t.includes('SECRET'));
  assert(t.includes('https://example.com/marketplace/item/42/?keep=1'));

  // Plain click, shadow DOM click
  assert(!(await click(idx(t, 'Card listing'), false)).confirm); assert.equal(await title(), 'card opened');
  await click(idx(t, 'Shadow open'), false); assert.equal(await title(), 'shadow');
  // Risky things ask first and do nothing until approved
  for (const n of ['Press enter to send', '"Go"', 'Email me']) assert((await click(idx(t, n), false)).confirm, n);
  assert.equal(await title(), 'shadow');
  assert(!(await click(idx(t, 'PowerEdge'), false)).confirm, 'listing link must not ask'); await page.waitForURL('**/item/42/**');
  await load(); t = await read();
  await click(idx(t, 'Press enter to send'), true); assert.equal(await title(), 'SENT');
  // Submits the label can't reveal are held back
  for (const n of ['"Continue"', '"Next"']) {
    await load(); t = await read();
    assert(!(await click(idx(t, n), false)).confirm); await page.waitForTimeout(500);
    assert((await call('takeBlocked()')).confirm, n); assert.equal(page.url(), 'https://test.local/');
    await click(idx(t, n), true); await page.waitForURL('**/results?q=');
  }
  // Typing
  await load(); t = await read();
  for (const n of ['"Password"', '"Number"']) assert(/Refused/.test((await call(`type(${idx(t, n)},"x")`)).error), n);
  await call(`type(${idx(t, 'Search items')},"poweredge")`); await call(`type(${idx(t, '"Note"')},"new\\ntext")`);
  await call(`type(${idx(t, '"Sort"')},"price low")`);
  assert.deepEqual(await page.evaluate(() => [q.value, note.innerText.replace(/\s+/g, ' '), sel.value, pw.value + cc.value], await page.evaluate(() => { window.q = document.querySelector('[name=q]'); })), ['poweredge', 'new text', 'p', '']);
  await call(`pressEnter(${idx(t, 'Search items')})`); await page.waitForURL('**/results?q=poweredge');
  // Stale index, scrolling moves the read window
  await load(); assert((await call('click(5,false)')).error);
  await read(); console.log((await call('scroll(true,20)')).text);
  t = await read(); assert(!t.includes('Test Market\nHello') && !t.includes('Listing number 1 ') && t.includes('Listing number 299'));
  await call('scroll(true,99)'); assert(/bottom/.test((await call('scroll(true,1)')).text));
  // A covered element still gets clicked; a tap that would land elsewhere presses nothing else.
  await load(); t = await read();
  await page.evaluate(() => { const d = document.createElement('div'); d.style.cssText = 'position:fixed;inset:0'; d.onclick = () => { document.title = 'cover'; }; document.body.append(d); });
  await click(idx(t, 'Card listing'), false); assert.equal(await title(), 'card opened');
  await load(); t = await read();
  const r = await call(`click(${idx(t, 'Card listing')},false)`);
  await page.evaluate(() => { const d = document.createElement('div'); d.style.cssText = 'position:fixed;inset:0'; d.onclick = () => { document.title = 'cover'; }; document.body.append(d); });
  await page.touchscreen.tap(r.tapX * 400, r.tapY * 700); assert.equal(await title(), 'Test Market');
  await call('finishTap()'); assert.equal(await title(), 'card opened');
  assert(taps >= 6, 'real taps used: ' + taps);
  await browser.close(); console.log('ALL OK');
})().catch(e => { console.error(e); process.exit(1); });
