(() => {
  if (globalThis.__liveSubtitlesInstalled) return;
  globalThis.__liveSubtitlesInstalled = true;
  const host = document.createElement('div');
  host.id = 'local-live-subtitles';
  host.style.cssText = 'all:initial!important;position:fixed!important;z-index:2147483647!important;pointer-events:none!important;';
  const root = host.attachShadow({mode: 'closed'});
  root.innerHTML = `<style>
    :host{--size:28px;--bottom:8%}*{box-sizing:border-box}
    .wrap{position:absolute;bottom:var(--bottom);left:50%;transform:translateX(-50%);width:max-content;max-width:88%;text-align:center;font-family:Arial,sans-serif}
    .line{color:#fff;background:var(--fill,transparent);padding:5px 10px;border-radius:6px;font-weight:600;text-shadow:0 2px 4px black,1px 1px 2px black,-1px -1px 2px black,1px -1px 2px black,-1px 1px 2px black;-webkit-text-stroke:.085em black;paint-order:stroke fill;white-space:pre-wrap;overflow-wrap:anywhere;font-size:var(--size);line-height:1.35}
    .original{color:#d5d9e2;font-size:calc(var(--size)*.66);margin-top:5px;max-height:4em;overflow:hidden}
    .status{font-size:16px;color:white;background:#111e}.hidden{display:none}
  </style><div class="wrap hidden"><div class="line"></div><div class="line original hidden"></div></div>`;
  const wrap = root.querySelector('.wrap');
  const line = root.querySelector('.line');
  const original = root.querySelector('.original');
  let media, timeout, settings = {}, visible = false;

  function mount() {
    // A video's native fullscreen surface cannot host HTML. Request its parent instead
    // via the player fullscreen control. Container fullscreen works automatically.
    const fullscreen = document.fullscreenElement;
    const parent = fullscreen && !['VIDEO', 'IFRAME'].includes(fullscreen.tagName) ? fullscreen : document.documentElement;
    if (host.parentElement !== parent) parent.append(host);
    let rect = {left: 0, top: 0, width: innerWidth, height: innerHeight};
    media = fullscreen?.tagName === "VIDEO" ? fullscreen : fullscreen?.querySelector("video");
    if (!fullscreen) {
      const videos = [...document.querySelectorAll('video')];
      const candidates = [...videos, ...document.querySelectorAll('iframe')].flatMap(element => {
        const r = element.getBoundingClientRect();
        const left = Math.max(0,r.left), top = Math.max(0,r.top);
        const width = Math.min(innerWidth,r.right)-left, height = Math.min(innerHeight,r.bottom)-top;
        const css = getComputedStyle(element);
        if (width < 150 || height < 85 || css.visibility === 'hidden' || css.opacity === '0') return [];
        const score = width*height*(element.tagName === 'VIDEO' && !element.paused ? 2 : 1);
        return [{element,left,top,width,height,score}];
      });
      const best = candidates.sort((a,b) => b.score-a.score)[0];
      if (best) { rect = best; media = best.element; }
    }
    // Keep the entire caption visible in a small or partly scrolled player.
    const size = Math.max(16, Math.min(Number(settings.fontSize) || 28, rect.width / 20, rect.height / 6));
    const dimensions = [rect.width, rect.height, size].join('/');
    const changed = dimensions !== host.dataset.dimensions;
    if (changed) {
      host.dataset.dimensions = dimensions;
      host.style.setProperty('--size', size+'px');
    }
    for (const key of ['left', 'top', 'width', 'height']) host.style.setProperty(key, `${rect[key]}px`, 'important');
    if (changed) fit();
  }
  function fit() {
    if (wrap.classList.contains('hidden') || line.classList.contains('status')) return;
    const height = host.getBoundingClientRect().height;
    if (!height) return;
    const bottom = Math.max(3, Math.min(35, Number(settings.bottom) || 8));
    const available = height * (1 - bottom/100) - 6;
    for (let size = parseFloat(host.style.getPropertyValue('--size')); size > 14 && wrap.offsetHeight > available;) {
      size = Math.max(14, size - 1);
      host.style.setProperty('--size', size + 'px');
    }
    if (wrap.offsetHeight > available) original.classList.add('hidden');
  }
  function clear() { clearTimeout(timeout); wrap.classList.add('hidden'); }
  function show(text, source, status = false) {
    clearTimeout(timeout);
    delete host.dataset.dimensions;
    mount();
    line.textContent = text;
    line.classList.toggle('status', status);
    original.textContent = source || '';
    original.classList.toggle('hidden', !source || !settings.original);
    wrap.classList.remove('hidden');
    fit();
    timeout = setTimeout(clear, status ? 12000 : Math.min(13000, Math.max(4500, text.length * 65)));
  }
  chrome.runtime.onMessage.addListener(message => {
    if (message.target !== 'overlay') return;
    if (message.settings) {
      settings = message.settings;
      host.style.setProperty('--size', `${Math.max(18, Math.min(54, Number(settings.fontSize) || 28))}px`);
      host.style.setProperty('--bottom', `${Math.max(3, Math.min(35, Number(settings.bottom) || 8))}%`);
    }
    if (message.settings) host.style.setProperty('--fill', settings.backdrop ? 'rgba(0,0,0,.82)' : 'transparent');
    if (message.type === 'PREVIEW' && !visible) {
      show('Так выглядят субтитры', '');
      clearTimeout(timeout);
      timeout = setTimeout(() => { clear(); host.remove(); }, 4500);
    }
    if (message.type === 'HIDE') { visible = false; clear(); host.remove(); }
    if (message.type === 'CLEAR') clear();
    if (message.type === 'STATUS') { visible = true; show(message.text, '', true); }
    if (message.type === 'SUBTITLE') { visible = true; show(message.text, message.original); }
  });
  document.addEventListener('fullscreenchange', () => { if (visible) mount(); });
  setInterval(() => { if (visible) mount(); }, 500);
  let lastReset = 0;
  window.addEventListener('resize', () => { if (visible) mount(); });
  for (const event of ['seeking', 'ratechange']) {
    document.addEventListener(event, e => {
      if (!visible || e.target !== media || !(e.target instanceof HTMLMediaElement)) return;
      if (Date.now() - lastReset < 150) return;
      lastReset = Date.now(); clear();
      chrome.runtime.sendMessage({target: 'background', type: 'RESET'}).catch(() => {});
    }, true);
  }
})();
