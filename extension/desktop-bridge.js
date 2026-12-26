let desktopSocket;
let desktopReady = false;
let desktopInterval;
let desktopRetry;
let desktopOpening = false;

async function reportDesktop() {
  const socket = desktopSocket;
  if (!desktopReady || socket?.readyState !== WebSocket.OPEN) return;
  const capture = await state();
  const active = ['starting', 'running'].includes(capture.status) ? capture.tabId : null;
  const tabs = await chrome.tabs.query({audible: true});
  if (active != null && !tabs.some(tab => tab.id === active)) {
    const captured = await chrome.tabs.get(active).catch(() => null);
    if (captured) tabs.push(captured);
  }
  const sources = tabs.filter(tab => !tab.incognito && (tab.id === active || !tab.mutedInfo?.muted)
    && (!tab.url || /^https?:\/\//.test(tab.url)))
    .map(tab => ({tabId: tab.id, title: tab.title || `Вкладка ${tab.index + 1}`}));
  if (socket.readyState === WebSocket.OPEN) socket.send(JSON.stringify({sources, active, phase: capture.status}));
}

async function connectDesktop() {
  if (desktopSocket || desktopOpening) return;
  desktopOpening = true;
  try {
    const {settings} = await chrome.storage.local.get('settings');
    // Migrate 0.3.2 once. The desktop owns all translation and appearance choices.
    if (settings && Object.keys(settings).some(key => key !== 'token')) {
      await chrome.storage.local.set({settings: {token: settings.token || ''}});
    }
    if (!settings?.token) return;
    const socket = desktopSocket = new WebSocket('ws://127.0.0.1:8765/desktop/bridge');
    socket.onopen = () => socket.send(JSON.stringify({token: settings.token,
      browser: navigator.userAgent.includes('Edg/') ? 'Edge' : 'Chrome'}));
    socket.onclose = () => {
      if (desktopSocket !== socket) return;
      desktopSocket = undefined;
      desktopReady = false;
      clearInterval(desktopInterval);
      clearTimeout(desktopRetry);
      desktopRetry = setTimeout(() => connectDesktop().catch(() => {}), 5000);
    };
    socket.onmessage = async ({data}) => {
      try {
        const event = JSON.parse(data);
        if (event.type === 'ready') {
          desktopReady = true;
          desktopInterval = setInterval(() => reportDesktop().catch(() => {}), 15000);
          await reportDesktop();
        } else if (event.type === 'focus') {
          const tab = await chrome.tabs.get(event.tabId);
          if (tab.incognito) return;
          await chrome.tabs.update(tab.id, {active: true});
          await chrome.windows.update(tab.windowId, {focused: true});
        } else if (event.type === 'stop' && (await state()).tabId === event.tabId) {
          await stop();
        }
      } catch { /* A source can close while the desktop is focusing it. */ }
    };
  } finally {
    desktopOpening = false;
  }
}

chrome.alarms.create('desktop-link', {periodInMinutes: 0.5});
chrome.alarms.onAlarm.addListener(alarm => {
  if (alarm.name === 'desktop-link') connectDesktop().catch(() => {});
});
chrome.tabs.onUpdated.addListener((tabId, change) => {
  if (['audible', 'mutedInfo', 'title'].some(key => key in change)) reportDesktop().catch(() => {});
});
chrome.tabs.onRemoved.addListener(() => reportDesktop().catch(() => {}));
chrome.storage.onChanged.addListener((changes, area) => {
  if (area === 'session' && changes.captureState) reportDesktop().catch(() => {});
  if (area === 'local' && changes.settings?.newValue?.token !== changes.settings?.oldValue?.token) {
    if (desktopSocket) { desktopReady = false; desktopSocket.close(); }
    else connectDesktop().catch(() => {});
  }
});
connectDesktop().catch(() => {});
