"""Local companion connection. Only the desktop process can approve new browsers."""
import asyncio
from contextlib import suppress
import hmac
import os
from pathlib import Path
import re
import secrets
from time import monotonic

from fastapi import APIRouter, HTTPException, Request, WebSocket, WebSocketDisconnect
from fastapi.responses import HTMLResponse, FileResponse, JSONResponse

router = APIRouter()
desktop_key = os.environ.get('LIVESUBTITLES_DESKTOP_KEY', '')
origin_pattern = re.compile(r'chrome-extension://[a-p]{32}')
browser_origin = 'http://127.0.0.1:8765'
pending = None
clients = {}
tickets = {}
player_keys = {}
extension = Path(__file__).resolve().parents[1] / 'extension'


def authorized(key):
    return bool(desktop_key and hmac.compare_digest(str(key), desktop_key))


def require_desktop(request):
    if request.headers.get('origin') or not authorized(request.headers.get('x-livesubtitles-desktop')):
        raise HTTPException(403)


def browser(request):
    origin = request.headers.get('origin', '')
    if not desktop_key or not origin_pattern.fullmatch(origin):
        raise HTTPException(403)
    return origin


def clear_expired(items):
    for key, (_, deadline) in list(items.items()):
        if deadline < monotonic():
            del items[key]


@router.post('/desktop/pair')
async def pair(request: Request):
    global pending
    origin = browser(request)
    body = await request.json()
    if body.get('action') == 'ask':
        if pending and pending['until'] > monotonic() and pending['origin'] != origin:
            raise HTTPException(409, 'Дождитесь ответа на открытый запрос.')
        pending = {'origin': origin, 'challenge': secrets.token_urlsafe(24),
                   'number': str(secrets.randbelow(9000) + 1000), 'until': monotonic() + 60,
                   'approved': False}
        return {'challenge': pending['challenge'], 'number': pending['number']}
    if not pending or pending['until'] <= monotonic() or pending['origin'] != origin:
        raise HTTPException(404)
    if not hmac.compare_digest(str(body.get('challenge', '')), pending['challenge']):
        raise HTTPException(403)
    if not pending['approved']:
        return {'waiting': True}
    token = request.app.state.connection_token
    pending = None
    return JSONResponse({'token': token}, headers={'Cache-Control': 'no-store'})


@router.get('/desktop/status')
async def status(request: Request):
    require_desktop(request)
    browsers = [
        {'id': client['id'], 'name': client['name'], 'sources': client['sources'],
         'active': client['active'], 'phase': client['phase']}
        for client in clients.values() if client['phase'] is not None
    ]
    pair_number = pending['number'] if pending and pending['until'] > monotonic() and not pending['approved'] else None
    return {'browsers': browsers, 'pairNumber': pair_number}


@router.post('/desktop/approve')
async def approve(request: Request):
    require_desktop(request)
    body = await request.json()
    if not pending or pending['until'] <= monotonic() or body.get('number') != pending['number']:
        raise HTTPException(409, 'Запрос подключения истёк.')
    pending['approved'] = True
    return {'ok': True}


@router.post('/desktop/chrome')
async def chrome(request: Request):
    require_desktop(request)
    body = await request.json()
    client = clients.get(body.get('id'))
    if client is None:
        raise HTTPException(409, 'Расширение Chrome отключилось.')
    action = body.get('action')
    tab = body.get('tabId')
    if action == 'focus':
        if not any(source['tabId'] == tab for source in client['sources']):
            raise HTTPException(409, 'Этот источник звука уже исчез.')
        await client['socket'].send_json({'type': 'focus', 'tabId': tab, 'settings': body.get('settings', {})})
    elif action == 'stop' and client['active'] == tab:
        await client['socket'].send_json({'type': 'stop', 'tabId': tab})
    else:
        raise HTTPException(409, 'Вкладка больше не переводится.')
    return {'ok': True}


@router.websocket('/desktop/bridge')
async def bridge(socket: WebSocket):
    origin = socket.headers.get('origin', '')
    if not desktop_key or not origin_pattern.fullmatch(origin):
        await socket.close(code=1008)
        return
    await socket.accept()
    key = None
    try:
        auth = await asyncio.wait_for(socket.receive_json(), 5)
        if not hmac.compare_digest(str(auth.get('token', '')), socket.app.state.connection_token):
            await socket.close(code=1008)
            return
        key = secrets.token_urlsafe(12)
        name = 'Edge' if auth.get('browser') == 'Edge' else 'Chrome'
        clients[key] = {'socket': socket, 'id': key, 'name': name, 'sources': [], 'active': None, 'phase': None}
        await socket.send_json({'type': 'ready'})
        while True:
            state = await asyncio.wait_for(socket.receive_json(), 45)
            sources = state.get('sources', [])
            if not isinstance(sources, list):
                break
            clients[key]['sources'] = [
                {'tabId': item['tabId'], 'title': str(item.get('title') or 'Вкладка')[:140]}
                for item in sources[:100] if isinstance(item, dict) and type(item.get('tabId')) is int
            ]
            active = state.get('active')
            phase = state.get('phase')
            if phase not in ('idle', 'starting', 'running', 'error'):
                phase = 'unknown'  # Older extension versions do not report readiness.
            clients[key]['phase'] = phase
            clients[key]['active'] = active if type(active) is int and phase not in ('idle', 'error') else None
    except (WebSocketDisconnect, ValueError, AttributeError, asyncio.TimeoutError):
        pass
    finally:
        if key is not None:
            clients.pop(key, None)
        with suppress(RuntimeError, WebSocketDisconnect):
            await socket.close()


@router.post('/desktop/file-ticket')
async def file_ticket(request: Request):
    require_desktop(request)
    settings = await request.json()
    clear_expired(tickets)
    key = secrets.token_urlsafe(24)
    tickets[key] = (settings, monotonic() + 40)
    return {'url': f'{browser_origin}/desktop/player?ticket={key}'}


@router.get('/desktop/player')
async def player(ticket: str):
    clear_expired(tickets)
    entry = tickets.pop(ticket, None)
    if entry is None:
        raise HTTPException(403, 'Откройте плеер из LiveSubtitles.')
    import html
    import json
    settings, _ = entry
    connection = secrets.token_urlsafe(32)
    clear_expired(player_keys)
    player_keys[connection] = (None, monotonic() + 8 * 60 * 60)
    encoded = html.escape(json.dumps({**settings, 'token': connection}), quote=True)
    page = (extension / 'player.html').read_text(encoding='utf-8')
    page = page.replace('<body>', f'<body data-desktop-settings="{encoded}">')
    return HTMLResponse(page, headers={
        'Cache-Control': 'no-store', 'Referrer-Policy': 'no-referrer', 'X-Frame-Options': 'DENY',
        'Content-Security-Policy': "default-src 'self'; media-src blob:; connect-src 'self' ws://127.0.0.1:8765 https:; frame-ancestors 'none'",
    })


@router.get('/desktop/{asset}')
async def player_asset(asset: str):
    if asset not in ('player.css', 'player.js'):
        raise HTTPException(404)
    return FileResponse(extension / asset)


def valid_player_token(token):
    clear_expired(player_keys)
    return isinstance(token, str) and token in player_keys
