const byId = id => document.getElementById(id);
const names = new Intl.DisplayNames(['ru'], {type: 'language'});
let selectedTab, revision = 0, actionPending = false;
const language = code => {
  if (code === 'auto') return 'Авто';
  const name = names.of(code);
  return name.charAt(0).toUpperCase() + name.slice(1);
};

async function call(type, args = {}) {
  const result = await chrome.runtime.sendMessage({target: 'background', type, ...args});
  if (!result?.ok) throw Error(result?.error || 'Расширение не ответило.');
  return result;
}

function show(text, style = '') {
  byId('state').className = style;
  if (byId('state').textContent !== text) byId('state').textContent = text;
}

function direction({source, language: target}) {
  const label = language(source) + ' → ' + language(target);
  if (byId('mode').getAttribute('aria-label') === label) return;
  const arrow = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
  arrow.setAttribute('viewBox', '0 0 24 24');
  arrow.setAttribute('aria-hidden', 'true');
  const line = document.createElementNS(arrow.namespaceURI, 'path');
  line.setAttribute('d', 'M3 12h17m-6-6 6 6-6 6');
  arrow.append(line);
  byId('mode').replaceChildren(language(source), arrow, language(target));
  byId('mode').setAttribute('aria-label', label);
}

async function refresh() {
  const request = ++revision;
  const [{state}, link] = await Promise.all([
    call('STATE'), call('PROFILE').catch(error => ({error: error.message}))
  ]);
  if (request !== revision) return;
  const connected = !!link.settings;
  const busy = ['starting', 'running'].includes(state.status);
  const desktop = byId('desktop');
  desktop.classList.toggle('connected', connected);
  desktop.querySelector('span').textContent = connected
    ? (link.standalone ? 'Сервер' : 'ПК подключён') : 'Нет связи';

  // Keep showing the running session's languages until the next start.
  const pair = busy && state.source ? state : link.settings;
  if (pair) direction(pair);
  else {
    byId('mode').removeAttribute('aria-label');
    if (byId('mode').textContent !== 'Перевод вкладки') byId('mode').textContent = 'Перевод вкладки';
  }

  const unsupported = !selectedTab?.id || (selectedTab.url && !/^https?:/.test(selectedTab.url));
  byId('pair').hidden = busy || connected;
  byId('start').hidden = busy || !connected;
  byId('start').disabled = actionPending || busy || !connected || !!unsupported;
  byId('stop').hidden = !busy;
  byId('stop').disabled = actionPending || !busy;
  if (state.status === 'running') {
    show(state.tabId === selectedTab?.id ? 'Перевод включён' : 'Перевод идёт в другой вкладке', 'running');
  } else if (state.status === 'starting') show('Подготовка перевода…');
  else if (!connected) show(link.error);
  else if (state.status === 'error') show(state.error, 'error');
  else if (unsupported) show('Откройте веб-страницу с видео.');
  else if (link.standalone) show('Перевод через START.cmd');
  else show('Языки и вид субтитров задаются на ПК.');
}

const update = () => refresh().catch(error => show(error.message, 'error'));
async function run(type) {
  if (actionPending) return;
  actionPending = true;
  byId('start').disabled = byId('stop').disabled = true;
  show(type === 'STOP' ? 'Останавливаю перевод…' : 'Подготовка перевода…');
  try { await call(type, {tabId: selectedTab?.id}); }
  catch (error) { show(error.message, 'error'); }
  finally { actionPending = false; await update(); }
}
byId('start').onclick = () => run('START');
byId('stop').onclick = () => run('STOP');
byId('pair').onclick = byId('desktop').onclick = () =>
  chrome.tabs.create({url: chrome.runtime.getURL('connect.html')}).catch(error => show(error.message, 'error'));

(async () => {
  const manifest = chrome.runtime.getManifest();
  byId('about-version').textContent = manifest.version_name || manifest.version;
  await chrome.storage.local.setAccessLevel({accessLevel: 'TRUSTED_CONTEXTS'});
  [selectedTab] = await chrome.tabs.query({active: true, currentWindow: true});
  chrome.storage.onChanged.addListener((changes, area) => {
    if (area === 'session' && changes.captureState) update();
  });
  await update();
  // The popup is destroyed on close. Re-check the actual connection while visible.
  const timer = setInterval(() => { if (!actionPending) update(); }, 2500);
  window.addEventListener('pagehide', () => clearInterval(timer), {once: true});
})().catch(error => show(error.message, 'error'));
