const byId = id => document.getElementById(id);
const video = byId('video');
const progress = byId('progress');
const status = byId('status');
const MAX_LINK_BYTES = 256 * 1024 ** 2;
const MAX_FILE_BYTES = 16 * 1024 ** 3;
const track = video.addTextTrack('subtitles', 'LiveSubtitles');
let job;
let videoUrl;
if (document.body.dataset.desktopSettings) {
  const {source,language} = JSON.parse(document.body.dataset.desktopSettings);
  const names = new Intl.DisplayNames(['ru'], {type:'language'});
  status.textContent = (source === 'auto' ? 'Авто' : names.of(source || 'en')) + ' → ' + names.of(language || 'ru');
}

function display(message, error = false) {
  status.textContent = message;
  status.classList.toggle('error', error);
}

function resetVideo() {
  video.pause();
  video.hidden = true;
  video.removeAttribute('src');
  video.load();
  if (videoUrl) URL.revokeObjectURL(videoUrl);
  videoUrl = undefined;
  track.mode = 'hidden';
  while (track.cues.length) track.removeCue(track.cues[0]);
}

function finish(current) {
  if (job !== current) return;
  job = undefined;
  current.abort.abort();
  current.socket?.close();
  byId('source').disabled = false;
  byId('start').disabled = false;
  byId('cancel').hidden = true;
  progress.hidden = true;
}

async function download(urlText, signal) {
  const url = new URL(urlText);
  if (url.protocol !== 'https:' || url.username || url.password) {
    throw new Error('Введите прямую HTTPS-ссылку на MP4 или WebM.');
  }
  display('Загружаю видео по ссылке…');
  let response;
  try {
    response = await fetch(url, {credentials: 'omit', redirect: 'error', cache: 'no-store',
      referrerPolicy: 'no-referrer', signal});
  } catch {
    throw new Error('Сайт не разрешил загрузить видео по ссылке. Попробуйте открыть локальный файл.');
  }
  const type = response.headers.get('content-type')?.split(';')[0].trim();
  const types = ['video/mp4', 'video/webm', 'application/octet-stream'];
  if (!response.ok || !response.body || (type && !types.includes(type))) {
    throw new Error('Ссылка должна открывать сам файл MP4 или WebM.');
  }
  const size = Number(response.headers.get('content-length'));
  const reader = response.body.getReader();
  const chunks = [];
  let received = 0;
  try {
    if (size > MAX_LINK_BYTES) throw new Error('Для ссылки доступно до 256 МиБ. Более крупный ролик откройте как файл.');
    for (;;) {
      const {value, done} = await reader.read();
      if (done) break;
      received += value.byteLength;
      if (received > MAX_LINK_BYTES) throw new Error('Для ссылки доступно до 256 МиБ. Более крупный ролик откройте как файл.');
      chunks.push(value);
    }
  } finally {
    await reader.cancel().catch(() => {});
  }
  return new Blob(chunks, {type: type?.startsWith('video/') ? type : ''});
}

const escapeCue = text => text.replaceAll('&', '&amp;').replaceAll('<', '&lt;').replaceAll('>', '&gt;');

function prepare(blob, settings, current) {
  return new Promise((resolve, reject) => {
    const socket = current.socket = new WebSocket('ws://127.0.0.1:8765/listen');
    socket.addEventListener('open', () => {
      socket.send(JSON.stringify({type: 'auth', mode: 'file', size: blob.size,
        token: settings.token, source: settings.source || 'en', target: settings.language || 'ru'}));
    });
    socket.addEventListener('error', () => reject(new Error('Не удалось подключиться. Запустите START.cmd.')));
    socket.addEventListener('close', () => reject(new Error('Подготовка прервана. Проверьте, что START.cmd открыт.')));
    socket.addEventListener('message', async ({data}) => {
      if (job !== current) return;
      try {
        const event = JSON.parse(data);
        switch (event.type) {
          case 'status': display(event.message); break;
          case 'error': throw new Error(event.message);
          case 'ready':
            if (event.mode !== 'file') throw new Error('Обновите локальный сервер из того же архива, что и расширение.');
            display('Распознаю и перевожу речь…');
            progress.hidden = false;
            break;
          case 'progress': progress.value = event.value; break;
          case 'read': {
            const {offset, length} = event;
            if (!Number.isSafeInteger(offset) || offset < 0 || !Number.isSafeInteger(length)
                || length < 1 || length > 65536 || offset + length > blob.size) {
              throw new Error('Локальный сервер запросил некорректный фрагмент.');
            }
            const bytes = await blob.slice(offset, offset + length).arrayBuffer();
            if (job === current && socket.readyState === WebSocket.OPEN) socket.send(bytes);
            break;
          }
          case 'cue': {
            const extra = settings.original && event.original !== event.text
              ? '\n<c.original>' + escapeCue(event.original) + '</c>' : '';
            track.addCue(new VTTCue(event.start, event.end, escapeCue(event.text) + extra));
            break;
          }
          case 'complete': resolve(event.count); break;
        }
      } catch (error) { reject(error); }
    });
  });
}

byId('file').addEventListener('change', () => {
  if (byId('file').files.length) byId('url').value = '';
});
byId('url').addEventListener('input', () => {
  if (byId('url').value) byId('file').value = '';
});
byId('form').addEventListener('submit', async event => {
  event.preventDefault();
  if (job) return;
  const file = byId('file').files[0];
  const url = byId('url').value.trim();
  if (!file && !url) { display('Выберите файл или введите прямую ссылку.', true); return; }
  resetVideo();
  const current = job = {abort: new AbortController()};
  byId('source').disabled = true;
  byId('start').disabled = true;
  byId('cancel').hidden = false;
  progress.removeAttribute('value');
  display('Подключаюсь к локальному серверу…');
  try {
    let settings;
    if (document.body.dataset.desktopSettings) {
      settings = JSON.parse(document.body.dataset.desktopSettings);
    } else {
      const profile = await chrome.runtime.sendMessage({target:'background', type:'PROFILE'});
      if (!profile?.ok) throw Error(profile?.error || 'Нет связи с приложением.');
      const local = await chrome.storage.local.get('settings');
      settings = {...profile.settings, token: local.settings?.token};
    }
    if (job !== current) return;
    const blob = file || await download(url, current.abort.signal);
    if (job !== current) return;
    if (blob.size < 12 || blob.size > MAX_FILE_BYTES) throw new Error('Выберите непустой файл размером до 16 ГиБ.');
    display('Подключаюсь к локальному серверу…');
    const count = await prepare(blob, settings, current);
    if (job !== current) return;
    videoUrl = URL.createObjectURL(blob);
    video.src = videoUrl;
    video.hidden = false;
    video.style.setProperty('--caption', Math.max(18, Math.min(54, Number(settings.fontSize) || 28))+'px');
    video.scrollIntoView({block:'nearest'});
    track.mode = 'showing';
    display(count ? 'Субтитры готовы. Запустите видео.' : 'Речь не распознана. Видео можно смотреть без субтитров.');
  } catch (error) {
    if (job === current) {
      resetVideo();
      display(error.message, true);
    }
  } finally {
    finish(current);
  }
});
byId('cancel').addEventListener('click', () => {
  if (!job) return;
  finish(job);
  resetVideo();
  display('Подготовка отменена.');
});
video.addEventListener('error', () => {
  if (videoUrl) {
    resetVideo();
    display('Chrome не воспроизводит этот файл. Попробуйте другой MP4 или WebM.', true);
  }
});
window.addEventListener('pagehide', () => {
  if (job) finish(job);
  resetVideo();
});
byId('start').disabled = false;
