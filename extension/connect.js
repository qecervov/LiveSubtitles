const status = document.getElementById('status');
const retry = document.getElementById('retry');

async function pair(data) {
  const result = await fetch('http://127.0.0.1:8765/desktop/pair', {
    method: 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify(data),
  });
  if (result.status === 409) throw new Error('В приложении уже есть запрос подключения. Дождитесь его завершения.');
  if (!result.ok) throw new Error('Откройте LiveSubtitles для Windows и повторите подключение.');
  return result.json();
}

async function connected() {
  const reply = await chrome.runtime.sendMessage({target: 'background', type: 'DESKTOP_STATE'});
  if (!reply?.connected) return false;
  titles.hidden = await chrome.permissions.contains({permissions: ['tabs']});
  status.textContent = 'Приложение Windows подключено. Эту вкладку можно закрыть.';
  return true;
}

async function connect() {
  retry.hidden = true;
  status.textContent = 'Отправляю запрос…';
  try {
    if (await connected()) return;
    const request = await pair({action: 'ask'});
    status.textContent = `Подтвердите подключение с номером ${request.number} в окне LiveSubtitles для Windows.`;
    const deadline = Date.now() + 59000;
    while (Date.now() < deadline) {
      await new Promise(resolve => setTimeout(resolve, 800));
      const result = await pair({action: 'check', challenge: request.challenge});
      if (result.token) {
        await chrome.storage.local.setAccessLevel({accessLevel: 'TRUSTED_CONTEXTS'});
        await chrome.storage.local.set({settings: {token: result.token}});
        status.textContent = 'Проверяю связь с приложением…';
        for (let attempt = 0; attempt < 25; attempt++) {
          if (await connected()) return;
          await new Promise(resolve => setTimeout(resolve, 400));
        }
        throw new Error('Нет ответа от приложения Windows. Проверьте, что оно открыто.');
      }
    }
    throw new Error('Запрос подключения истёк.');
  } catch (error) {
    status.textContent = error.message === 'Failed to fetch'
      ? 'Откройте LiveSubtitles для Windows и повторите подключение.' : error.message;
    retry.hidden = false;
  }
}
const titles = document.getElementById('titles');
titles.addEventListener('click', async () => {
  titles.hidden = await chrome.permissions.request({permissions: ['tabs']});
});
retry.addEventListener('click', connect);
document.getElementById('save').addEventListener('click', async () => {
  const field = document.getElementById('token');
  const output = document.getElementById('manualStatus');
  const token = field.value.trim();
  if (!token) { output.textContent = 'Введите код со страницы сервера.'; return; }
  try {
    const result = await chrome.runtime.sendMessage({target:'background', type:'CONNECT_SERVER', token});
    if (!result?.ok) throw Error(result?.error || 'Нет ответа от сервера.');
    field.value = '';
    output.textContent = 'Сервер подключён. Откройте видео и нажмите «Начать перевод».';
    status.textContent = 'Подключён отдельный сервер.';
    retry.hidden = true;
  } catch (e) { output.textContent = e.message; }
});
connect();
