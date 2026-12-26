// PW = path to playwright-core, CHROME = path to Chrome for Testing.
// Exercise Chrome's own extension sizing. A normal tab containing popup.html cannot test this.
const assert = require('node:assert/strict');
const path = require('node:path');
const {chromium} = require(process.env.PW || 'playwright-core');

async function test(scale) {
  const extension = path.resolve(__dirname, '../extension');
  const context = await chromium.launchPersistentContext('', {
    executablePath: process.env.CHROME, headless: true, viewport: null,
    args: ['--headless=new', '--disable-background-networking', '--enable-unsafe-extension-debugging',
      '--window-size=1300,950', '--force-device-scale-factor=' + scale,
      '--load-extension=' + extension, '--disable-extensions-except=' + extension]
  });
  try {
    const worker = context.serviceWorkers()[0] || await context.waitForEvent('serviceworker', {timeout: 7000});
    const cdp = await context.browser().newBrowserCDPSession();
    const targets = async () => (await cdp.send('Target.getTargets', {filter:[{}]})).targetInfos;
    const tab = (await targets()).find(t => t.type === 'tab');
    await cdp.send('Extensions.triggerAction', {id: new URL(worker.url()).host, targetId: tab.targetId});
    let popup;
    for (let i = 0; i < 50 && !popup; i++) {
      await new Promise(resolve => setTimeout(resolve, 100));
      popup = (await targets()).find(t => t.type === 'page' && t.url.endsWith('/popup.html'));
    }
    assert.ok(popup);
    assert.equal(await worker.evaluate(async () =>
      (await chrome.runtime.getContexts({contextTypes:['POPUP']})).length), 1);
    const {sessionId} = await cdp.send('Target.attachToTarget', {targetId: popup.targetId});
    const metrics = new Promise((resolve, reject) => {
      const timer = setTimeout(() => reject(Error('No response from popup')), 5000);
      cdp.on('Target.receivedMessageFromTarget', event => {
        if (event.sessionId !== sessionId) return;
        const response = JSON.parse(event.message);
        if (response.id !== 1) return;
        clearTimeout(timer);
        if (response.result.exceptionDetails) reject(Error(response.result.result.description));
        else resolve(response.result.result.value);
      });
    });
    const measure = async () => {
      if (document.readyState === 'loading') await new Promise(resolve => window.addEventListener('DOMContentLoaded', resolve, {once:true}));
      const pair = document.querySelector('#pair');
      for (let i = 0; i < 50 && pair.hidden; i++) await new Promise(resolve => setTimeout(resolve, 50));
      await new Promise(resolve => setTimeout(resolve, 250));
      return [innerWidth, innerHeight, document.documentElement.scrollWidth,
        document.documentElement.scrollHeight, devicePixelRatio, pair.offsetWidth];
    };
    await cdp.send('Target.sendMessageToTarget', {sessionId, message: JSON.stringify({
      id: 1, method: 'Runtime.evaluate', params: {
        expression: '(' + measure.toString() + ')()', awaitPromise: true, returnByValue: true
      }
    })});
    const [width, height, contentWidth, contentHeight, dpr, button] = await metrics;
    assert.ok(width >= 340 && width <= 400 && button >= 300);
    assert.ok(contentWidth <= width && contentHeight <= height && height <= 300);
    assert.equal(dpr, scale);
    console.log('Chrome popup', dpr, width, height);
  } finally { await context.close(); }
}

(async () => {
  for (const scale of [1, 1.25, 1.5]) await test(scale);
})().catch(error => { console.error(error); process.exitCode = 1; });
