const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const extension = path.join(__dirname, '..', 'extension');

function processor(rate) {
  let Processor;
  const output = [];
  const context = vm.createContext({sampleRate: rate, Int16Array, Math,
    AudioWorkletProcessor: class {constructor() {this.port = {postMessage: buffer => output.push(new Int16Array(buffer).slice())};}},
    registerProcessor: (name, value) => {Processor = value;}
  });
  vm.runInContext(fs.readFileSync(path.join(extension, 'pcm-worklet.js'), 'utf8'), context);
  return {node: new Processor(), output};
}

for (const rate of [44100, 48000, 16000]) {
  test(`${rate} Hz becomes exactly 16000 PCM samples without drift`, () => {
    const {node, output} = processor(rate);
    for (let i = 0; i < rate; i += 128) {
      const chunk = new Float32Array(Math.min(128, rate - i)).fill(.25);
      node.process([[chunk]]);
    }
    assert.equal(output.length, 5);
    assert.equal(output.reduce((sum, x) => sum + x.length, 0), 16000);
    assert.ok(output.every(frame => frame.every(x => Math.abs(x - 8192) <= 1)));
  });
}

test('stereo audio is mixed to mono without clipping', () => {
  const {node, output} = processor(48000);
  node.process([[new Float32Array(9600).fill(1), new Float32Array(9600).fill(-1)]]);
  assert.equal(output.length, 1);
  assert.ok(output[0].every(x => x === 0));
});

test('seek reset discards partial PCM', () => {
  const {node, output} = processor(48000);
  node.process([[new Float32Array(4800).fill(.8)]]);
  node.port.onmessage({data: {type: 'reset'}});
  node.process([[new Float32Array(9600).fill(0)]]);
  assert.equal(output.length, 1);
  assert.ok(output[0].every(x => x === 0));
});

test('background routes translated subtitle to the overlay and rejects stale sessions', async () => {
  let listener;
  const messages = [];
  const current = {status: 'running', sessionId: 'new-session', tabId: 42};
  const chrome = {
    runtime: {getContexts: async () => [{}], onMessage: {addListener: value => {listener = value;}}},
    storage: {session: {get: async () => ({captureState: current})}},
    tabs: {sendMessage: async (id, data) => messages.push({id, data}),
      onRemoved: {addListener() {}}, onUpdated: {addListener() {}}}
  };
  vm.runInNewContext(fs.readFileSync(path.join(extension, 'background.js'), 'utf8'), {chrome});
  const deliver = id => new Promise(resolve => listener({target: 'background', type: 'EVENT',
    sessionId: id, event: {type: 'subtitle', text: 'Привет', original: 'Hello'}}, {}, resolve));
  await deliver('old-session');
  assert.equal(messages.length, 0);
  await deliver('new-session');
  assert.equal(messages.length, 1);
  assert.equal(messages[0].data.type, 'SUBTITLE');
  assert.equal(messages[0].data.text, 'Привет');
  assert.equal(messages[0].id, 42);
});

test('manifest uses local code and only loopback host permissions', () => {
  const manifest = JSON.parse(fs.readFileSync(path.join(extension, 'manifest.json'), 'utf8'));
  assert.equal(manifest.manifest_version, 3);
  assert.deepEqual(manifest.host_permissions, ['http://127.0.0.1:8765/*']);
  for (const file of [manifest.background.service_worker, manifest.action.default_popup]) {
    assert.ok(fs.existsSync(path.join(extension, file)));
  }
  assert.ok(!manifest.permissions.includes('debugger'));
});

test('project links are explicit user clicks without background loading', () => {
  const html = fs.readFileSync(path.join(extension, 'popup.html'), 'utf8');
  for (const url of ['https://t.me/qecervov', 'https://github.com/qecervov']) {
    const anchor = html.match(new RegExp(`<a[^>]*href="${url.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}"[^>]*>`));
    assert.ok(anchor, `Missing project link: ${url}`);
    assert.ok(anchor[0].includes('rel="noopener noreferrer"'));
  }
  assert.ok(!/<(?:iframe|img|script)[^>]+src="https?:/i.test(html));
  assert.ok(!/<link[^>]+rel="(?:prefetch|preconnect)"/i.test(html));
});

test('desktop bridge migrates legacy preferences and reports actual readiness', async () => {
  const settings = {source:'en', language:'ru', fontSize:'28', token:'local-test'};
  let stored = settings;
  const noop = () => {};
  const event = {addListener: noop};
  let socket, focused;
  const reports = [];
  class Socket {
    static OPEN = 1;
    readyState = 1;
    constructor() { socket = this; }
    send(data) { reports.push(JSON.parse(data)); }
  }
  const chrome = {
    alarms: {create: noop, onAlarm: event},
    storage: {local: {get: async () => ({settings:stored}), set: async s => {stored=s.settings;}}, onChanged: event},
    tabs: {onUpdated: event, onRemoved: event, query: async () => [{id: 3, index: 0}],
      get: async id => ({id, windowId: 7}), update: async id => { focused = id; }},
    windows: {update: noop}
  };
  const ctx = vm.createContext({chrome, WebSocket: Socket, setInterval: noop,
    state: async () => ({status:'starting', tabId:3})});
  vm.runInContext(fs.readFileSync(path.join(extension,'desktop-bridge.js'),'utf8'),ctx);
  await new Promise(resolve => setImmediate(resolve));
  await socket.onmessage({data: JSON.stringify({type:'ready'})});
  await socket.onmessage({data: JSON.stringify({type:'focus', tabId:3,
    settings:{source:'ru', language:'ru', fontSize:'32'}})});
  assert.equal(focused,3);
  assert.deepEqual({...stored},{token:'local-test'});
  assert.equal(reports[0].phase,'starting');
  assert.equal(reports[0].active,3);
  assert.equal('token' in reports[0],false);
});

test('a crashed offscreen document cannot leave a running status', async () => {
  const event = {addListener() {}};
  const chrome = {
    runtime: {getContexts: async () => [], onMessage: event},
    storage: {session: {get: async () => ({captureState: {status:'running', tabId:3}})}},
    tabs: {onUpdated: event, onRemoved: event}
  };
  const ctx = vm.createContext({chrome});
  vm.runInContext(fs.readFileSync(path.join(extension,'background.js'),'utf8'),ctx);
  assert.equal((await ctx.state()).status,'error');
});

test('popup contains no competing settings or manual token form', () => {
  const html = fs.readFileSync(path.join(extension, 'popup.html'), 'utf8');
  assert.doesNotMatch(html, /<(select|input)\b/i);
  for (const id of ['start', 'stop', 'pair', 'state']) assert.ok(html.includes('id="' + id + '"'));
  assert.doesNotMatch(fs.readFileSync(path.join(extension,'popup.js'),'utf8'), /storage\.local\.set\(/);
});
