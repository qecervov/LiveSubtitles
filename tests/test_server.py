"""Protocol/security tests use a deterministic engine; no model downloads."""
import os
from pathlib import Path
import struct
import sys
import tempfile
import threading
import time
import unittest
from unittest.mock import patch

TEST_DATA = tempfile.TemporaryDirectory(prefix='livesubtitles-test-')
os.environ['LIVESUBTITLES_DATA'] = TEST_DATA.name
sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'server'))
from fastapi.testclient import TestClient
from starlette.websockets import WebSocketDisconnect
import app as server

ORIGIN = {'origin': 'chrome-extension://' + 'a' * 32}
VOICE = struct.pack('<3200h', *([4000, -4000] * 1600))
SILENCE = bytes(6400)


class FakeEngine:
    status = 'ready'
    error = None
    ready = True

    def __init__(self):
        self.calls = 0
        self.block = False
        self.started = threading.Event()
        self.release = threading.Event()

    def load(self):
        pass

    def ensure_translation(self, source, target):
        pass

    def process(self, pcm, source, target):
        self.calls += 1
        number = self.calls
        self.started.set()
        if self.block and number == 1:
            self.release.wait(5)
        return {'type': 'subtitle', 'text': f'Перевод {number}', 'original': 'hello', 'language': 'en'}


def authenticate(ws):
    ws.send_json({'type': 'auth', 'token': server.TOKEN, 'source': 'auto', 'target': 'ru'})
    assert ws.receive_json()['type'] == 'accepted'
    while ws.receive_json()['type'] != 'ready':
        pass


def phrase(ws):
    for frame in [VOICE, VOICE, VOICE, SILENCE, SILENCE, SILENCE]:
        ws.send_bytes(frame)


class ServerTests(unittest.TestCase):
    def setUp(self):
        self.engine = FakeEngine()
        server.engine = self.engine
        server.client_busy = False

    def tearDown(self):
        self.engine.release.set()

    def test_preferences_are_authenticated_filtered_and_reloaded(self):
        import json
        import desktop
        url = '/desktop/preferences'
        key = {'x-livesubtitles-token': server.TOKEN}
        headers = {**ORIGIN, **key}
        with tempfile.TemporaryDirectory() as folder:
            config = Path(folder) / 'desktop-settings.json'
            with patch.dict(os.environ, {'LIVESUBTITLES_PREFERENCES': str(config)}), \
                    patch.object(desktop, 'desktop_key', 'test-only'), TestClient(server.app) as client:
                self.assertEqual(client.post(url, headers=ORIGIN).status_code, 403)
                self.assertEqual(client.post(url, headers={**key, 'origin': 'https://invalid.test'}).status_code, 403)
                self.assertEqual(client.post(url, headers=headers).json()['settings']['source'], 'ru')
                config.write_text(json.dumps({'Source': 'en', 'Language': 'de', 'Private': 'do-not-copy'}))
                response = client.post(url, headers=headers)
                self.assertNotIn('do-not-copy', response.text)
                self.assertNotIn(server.TOKEN, response.text)
                self.assertEqual(response.headers['cache-control'], 'no-store')
                self.assertEqual(response.json()['settings']['language'], 'de')
                config.write_text(json.dumps({'Source': 'auto', 'Language': 'fr', 'Quality': 'accurate',
                                               'FontSize': 42, 'Bottom': 25, 'Original': True, 'Backdrop': True}))
                self.assertEqual(client.post(url, headers=headers).json(), {'standalone': False, 'settings': {
                    'source': 'auto', 'language': 'fr', 'quality': 'accurate', 'fontSize': '42',
                    'bottom': '25', 'original': True, 'backdrop': True}})
                config.write_text('{"Language":"xx"}')
                self.assertEqual(client.post(url, headers=headers).status_code, 503)

    def test_start_cmd_uses_english_to_russian(self):
        import desktop
        with patch.object(desktop, 'desktop_key', ''), TestClient(server.app) as client:
            data = client.post('/desktop/preferences', headers={
                **ORIGIN, 'x-livesubtitles-token': server.TOKEN}).json()
            self.assertTrue(data['standalone'])
            self.assertEqual((data['settings']['source'], data['settings']['language']), ('en', 'ru'))

    def test_setup_and_health_do_not_cache_or_leak_code(self):
        with TestClient(server.app) as client:
            self.assertNotIn(server.TOKEN, client.get('/health').text)
            page = client.get('/setup')
            self.assertIn(server.TOKEN, page.text)
            self.assertEqual(page.headers['cache-control'], 'no-store')
            self.assertEqual(page.headers['x-frame-options'], 'DENY')
            self.assertEqual(client.get('/health', headers={'host': 'evil.example'}).status_code, 400)

    def test_web_page_origin_cannot_connect(self):
        with TestClient(server.app) as client:
            with self.assertRaises(WebSocketDisconnect) as error:
                with client.websocket_connect('/listen', headers={'origin': 'https://example.com'}):
                    pass
            self.assertEqual(error.exception.code, 1008)

    def test_wrong_connection_code_is_rejected(self):
        with TestClient(server.app) as client:
            with client.websocket_connect('/listen', headers=ORIGIN) as ws:
                ws.send_json({'type': 'auth', 'token': 'wrong'})
                self.assertEqual(ws.receive_json()['type'], 'error')
                with self.assertRaises(WebSocketDisconnect):
                    ws.receive_json()
            self.assertFalse(server.client_busy)

    def test_only_one_tab_can_use_models(self):
        with TestClient(server.app) as client:
            with client.websocket_connect('/listen', headers=ORIGIN) as first:
                authenticate(first)
                with client.websocket_connect('/listen', headers=ORIGIN) as second:
                    second.send_json({'type': 'auth', 'token': server.TOKEN, 'source': 'auto'})
                    self.assertIn('другая вкладка', second.receive_json()['message'])
                self.assertTrue(server.client_busy)
            self.assertFalse(server.client_busy)

    def test_cached_pair_does_not_wait_for_two_second_status_interval(self):
        with TestClient(server.app) as client:
            with client.websocket_connect('/listen', headers=ORIGIN) as ws:
                start = time.monotonic()
                ws.send_json({'type': 'auth', 'token': server.TOKEN, 'source': 'en', 'target': 'ru'})
                self.assertEqual(ws.receive_json()['type'], 'accepted')
                while (kind := ws.receive_json()['type']) != 'ready':
                    self.assertEqual(kind, 'status')
                self.assertLess(time.monotonic() - start, 1.5)

    def test_desktop_requires_approval_and_reports_real_bridge_state(self):
        import desktop
        headers = {'x-livesubtitles-desktop': 'test-only'}
        with patch.object(desktop, 'desktop_key', 'test-only'), patch.object(desktop, 'pending', None), \
                TestClient(server.app) as client:
            def status():
                return client.get('/desktop/status', headers=headers).json()['browsers']

            request = client.post('/desktop/pair', headers=ORIGIN, json={'action': 'ask'}).json()
            answer = {'action': 'check', 'challenge': request['challenge']}
            approval = {'number': request['number']}
            self.assertEqual(client.post('/desktop/approve', headers=ORIGIN, json=approval).status_code, 403)
            self.assertEqual(client.post('/desktop/pair', headers=ORIGIN, json=answer).json(), {'waiting': True})
            self.assertEqual(client.post('/desktop/approve', headers=headers, json=approval).status_code, 200)
            other = {'origin': 'chrome-extension://' + 'b' * 32}
            self.assertEqual(client.post('/desktop/pair', headers=other, json=answer).status_code, 404)
            result = client.post('/desktop/pair', headers=ORIGIN, json=answer).json()
            self.assertEqual(client.post('/desktop/pair', headers=ORIGIN, json=answer).status_code, 404)
            for _ in range(2):
                with client.websocket_connect('/desktop/bridge', headers=ORIGIN) as socket:
                    socket.send_json({'token': result['token']})
                    self.assertEqual(socket.receive_json()['type'], 'ready')
                    self.assertEqual(status(), [])
                    for phase in ['starting', 'running', 'error']:
                        socket.send_json({'phase': phase, 'active': 3, 'sources': [{'tabId': 3}]})
                        for _ in range(30):
                            browsers = status()
                            if browsers and browsers[0]['phase'] == phase:
                                break
                            time.sleep(.01)
                        self.assertEqual(browsers[0]['phase'], phase)
                        self.assertEqual(browsers[0]['active'], None if phase == 'error' else 3)
                self.assertEqual(status(), [])

    def test_pcm_phrase_becomes_translated_event(self):
        with TestClient(server.app) as client:
            with client.websocket_connect('/listen', headers=ORIGIN) as ws:
                authenticate(ws)
                phrase(ws)
                event = ws.receive_json()
                self.assertEqual(event['type'], 'subtitle')
                self.assertEqual(event['text'], 'Перевод 1')
                self.assertEqual(event['epoch'], 0)

    def test_file_reads_on_demand_and_returns_timed_subtitles(self):
        payload = bytes(range(256)) * 300

        def analyze(file, engine, source, target, publish, stopped):
            self.assertEqual(file.read(12), payload[:12])
            file.seek(-15, 2)
            self.assertEqual(file.read(), payload[-15:])
            publish({'type': 'cue', 'start': 2.5, 'end': 4, 'text': 'Привет', 'original': 'Hello'})
            return 1

        with patch('media.analyze_video', side_effect=analyze), TestClient(server.app) as client:
            with client.websocket_connect('/listen', headers=ORIGIN) as ws:
                ws.send_json({'type': 'auth', 'token': server.TOKEN, 'mode': 'file',
                              'source': 'auto', 'size': len(payload)})
                self.assertEqual(ws.receive_json()['type'], 'accepted')
                self.assertEqual(ws.receive_json(), {'type': 'ready', 'mode': 'file'})
                for offset in (0, 65536):
                    request = ws.receive_json()
                    self.assertEqual(request, {'type': 'read', 'offset': offset,
                                               'length': min(65536, len(payload) - offset)})
                    ws.send_bytes(payload[offset:offset + request['length']])
                cue = ws.receive_json()
                self.assertEqual((cue['type'], cue['start'], cue['end'], cue['text']), ('cue', 2.5, 4, 'Привет'))
                self.assertEqual(ws.receive_json(), {'type': 'complete', 'count': 1})
            self.assertFalse(server.client_busy)

    def test_file_aligns_words_and_keeps_offset_in_later_windows(self):
        import io
        import media
        import numpy as np
        from types import SimpleNamespace
        from unittest.mock import MagicMock

        def frame(t):
            return SimpleNamespace(time=t, samples=16000, to_ndarray=lambda: np.zeros(16000, dtype=np.int16))

        container = MagicMock()
        container.start_time = 0
        container.duration = 2000000
        container.decode.return_value = [frame(0), frame(1)]
        model = MagicMock()
        model.transcribe.return_value = ([SimpleNamespace(text='Hello', start=.15, end=.8,
            no_speech_prob=0, avg_logprob=0)], SimpleNamespace(language='en'))
        self.engine.model = model
        self.engine.translate_text = lambda *args: 'Привет'
        events = []
        with patch('av.open') as reader, patch('av.AudioResampler') as converter, \
                patch.object(media, 'WINDOW_SAMPLES', 16000):
            reader.return_value.__enter__.return_value = container
            converter.return_value.resample.side_effect = lambda x: [x] if x else []
            media.analyze_video(io.BytesIO(b'1234ftyp1234'), self.engine, 'en', 'ru', events.append, threading.Event())
        self.assertTrue(model.transcribe.call_args.kwargs['word_timestamps'])
        self.assertEqual([(e['start'], e['end']) for e in events if e['type'] == 'cue'], [(.15, .8), (1.15, 1.8)])

    def test_closing_file_during_read_releases_server(self):
        def analyze(file, *args):
            file.read(12)

        with patch('media.analyze_video', side_effect=analyze), TestClient(server.app) as client:
            with client.websocket_connect('/listen', headers=ORIGIN) as ws:
                ws.send_json({'type': 'auth', 'token': server.TOKEN, 'mode': 'file',
                              'source': 'auto', 'size': 50})
                self.assertEqual(ws.receive_json()['type'], 'accepted')
                self.assertEqual(ws.receive_json()['type'], 'ready')
                self.assertEqual(ws.receive_json()['type'], 'read')
            with client.websocket_connect('/listen', headers=ORIGIN) as ws:
                authenticate(ws)

    def test_invalid_audio_size_fails(self):
        with TestClient(server.app) as client:
            with client.websocket_connect('/listen', headers=ORIGIN) as ws:
                authenticate(ws)
                ws.send_bytes(b'bad')
                self.assertEqual(ws.receive_json()['type'], 'error')

    def test_seek_discards_inflight_translation(self):
        self.engine.block = True
        with TestClient(server.app) as client:
            with client.websocket_connect('/listen', headers=ORIGIN) as ws:
                authenticate(ws)
                phrase(ws)
                self.assertTrue(self.engine.started.wait(3))
                ws.send_json({'type': 'reset', 'epoch': 1})
                ws.send_json({'type': 'ping'})
                self.assertEqual(ws.receive_json()['type'], 'pong')
                phrase(ws)
                self.engine.release.set()
                event = ws.receive_json()
                self.assertEqual(event['epoch'], 1)
                self.assertEqual(event['text'], 'Перевод 2')

    def test_backlog_is_bounded_and_reports_dropped_audio(self):
        self.engine.block = True
        with TestClient(server.app) as client:
            with client.websocket_connect('/listen', headers=ORIGIN) as ws:
                authenticate(ws)
                phrase(ws)
                self.assertTrue(self.engine.started.wait(3))
                for _ in range(3):
                    phrase(ws)
                event = ws.receive_json()
                self.assertEqual(event['type'], 'status')
                self.assertIn('Пропущен', event['message'])
                self.engine.release.set()
                self.assertEqual(ws.receive_json()['type'], 'subtitle')


if __name__ == '__main__':
    unittest.main()
