"""Decode selected video bytes on demand, without saving a copy on the server."""
import asyncio
from contextlib import suppress
import io
import os
from threading import Event

from starlette.websockets import WebSocketDisconnect

BLOCK_SIZE = 65536
SAMPLE_RATE = 16000
WINDOW_SAMPLES = 24 * SAMPLE_RATE
MAX_DURATION = 6 * 60 * 60


def valid_media_size(size):
    return type(size) is int and 12 <= size <= 16 * 1024 ** 3


class BrowserFile(io.RawIOBase):
    """Seekable source with a one-block cache for PyAV's format probing and reads."""

    def __init__(self, size, request):
        super().__init__()
        self.size = size
        self.request = request
        self.position = 0
        self.block_start = -1
        self.block = b''

    def readable(self):
        return True

    def seekable(self):
        return True

    def tell(self):
        return self.position

    def seek(self, offset, whence=os.SEEK_SET):
        base = {os.SEEK_SET: 0, os.SEEK_CUR: self.position, os.SEEK_END: self.size}
        position = base[whence] + offset
        if position < 0:
            raise OSError('Invalid video offset')
        self.position = position
        return position

    def readinto(self, buffer):
        if self.position >= self.size or not len(buffer):
            return 0
        start = self.position // BLOCK_SIZE * BLOCK_SIZE
        if start != self.block_start:
            self.block = self.request(start, min(BLOCK_SIZE, self.size - start))
            self.block_start = start
        offset = self.position - start
        data = self.block[offset:offset + len(buffer)]
        buffer[:len(data)] = data
        self.position += len(data)
        return len(data)


def reject_external_io(*args):
    raise OSError('Внешние дорожки не поддерживаются.')


def analyze_video(file, engine, source, target, publish, stopped):
    import av
    import numpy as np

    chunks = []
    sample_count = 0
    first_sample = 0
    language = None if source == 'auto' else source
    previous_progress = -1
    duration = None
    cue_count = 0

    def check_stopped():
        if stopped.is_set():
            raise InterruptedError()

    def recognize():
        nonlocal sample_count, language, cue_count, previous_progress
        if not sample_count:
            return
        check_stopped()
        audio = np.concatenate(chunks).astype(np.float32) / 32768.0
        chunks.clear()
        segment_offset = first_sample / SAMPLE_RATE
        window_duration = len(audio) / SAMPLE_RATE
        sample_count = 0
        segments, info = engine.model.transcribe(
            audio, language=language, beam_size=4, temperature=0, vad_filter=True, word_timestamps=True,
            vad_parameters={'min_silence_duration_ms': 450},
        )
        for segment in segments:
            check_stopped()
            original = segment.text.strip()
            start = max(0, segment_offset + max(0, segment.start))
            end = segment_offset + min(segment.end, window_duration)
            if not original or end <= start or segment.no_speech_prob >= 0.7 or segment.avg_logprob <= -1.2:
                continue
            language = info.language
            engine.ensure_translation(language, target)
            translated = engine.translate_text(original, language, target).strip()
            if translated:
                cue_count += 1
                if cue_count > 20000:
                    raise ValueError('В видео слишком много строк субтитров.')
                publish({'type': 'cue', 'start': start, 'end': end,
                         'text': translated, 'original': original})
        if duration:
            progress = max(0, min(99, int(100 * (segment_offset + window_duration) / duration)))
            if progress > previous_progress:
                publish({'type': 'progress', 'value': progress})
                previous_progress = progress

    def consume(frame, origin):
        nonlocal sample_count, first_sample
        position = round((frame.time - origin) * SAMPLE_RATE) if frame.time is not None else first_sample + sample_count
        if position + frame.samples > MAX_DURATION * SAMPLE_RATE:
            raise ValueError('Поддерживаются видео длительностью до 6 часов.')
        expected = first_sample + sample_count
        if sample_count and abs(position - expected) > SAMPLE_RATE // 20:
            recognize()
        if not sample_count:
            first_sample = position
        chunks.append(frame.to_ndarray().reshape(-1))
        sample_count += frame.samples
        if sample_count >= WINDOW_SAMPLES:
            recognize()

    header = file.read(12)
    file.seek(0)
    if header[4:8] == b'ftyp':
        format_name = 'mov'
    elif header.startswith(b'\x1a\x45\xdf\xa3'):
        format_name = 'webm'
    else:
        raise ValueError('Выберите видео MP4 или WebM.')

    with av.open(file, format=format_name, io_open=reject_external_io, options={'enable_drefs': '0'} if format_name == 'mov' else {}) as media:
        if not media.streams.audio or not media.streams.video:
            raise ValueError('В файле нужна доступная звуковая дорожка и видео.')
        duration = media.duration / av.time_base if media.duration else None
        if duration and duration > MAX_DURATION:
            raise ValueError('Поддерживаются видео длительностью до 6 часов.')
        origin = (media.start_time or 0) / av.time_base
        resampler = av.AudioResampler(format='s16', layout='mono', rate=SAMPLE_RATE)
        for frame in media.decode(audio=0):
            check_stopped()
            for converted in resampler.resample(frame):
                consume(converted, origin)
        for converted in resampler.resample(None):
            consume(converted, origin)
        recognize()
    return cue_count


async def prepare_file(ws, size, engine, source, target, run_engine):
    loop = asyncio.get_running_loop()
    stopped = Event()
    pending = None

    async def read_block(offset, length):
        nonlocal pending
        pending = loop.create_future()
        try:
            await ws.send_json({'type': 'read', 'offset': offset, 'length': length})
            data = await asyncio.wait_for(pending, timeout=30)
            if len(data) != length:
                raise ValueError('Получен неполный фрагмент видео.')
            return data
        finally:
            pending = None

    async def receive():
        while True:
            data = await ws.receive_bytes()
            if pending is None or pending.done():
                raise ValueError('Получен неожиданный фрагмент видео.')
            pending.set_result(data)

    def on_loop(operation, *args):
        if stopped.is_set():
            raise InterruptedError()
        future = asyncio.run_coroutine_threadsafe(operation(*args), loop)
        try:
            return future.result(timeout=35)
        except TimeoutError:
            future.cancel()
            raise

    def work():
        import av
        with io.BufferedReader(BrowserFile(size, lambda offset, length: on_loop(read_block, offset, length)),
                               buffer_size=BLOCK_SIZE) as file:
            try:
                return analyze_video(file, engine, source, target, lambda event: on_loop(ws.send_json, event), stopped)
            except (av.FFmpegError, TimeoutError, OSError):
                raise ValueError('Не удалось прочитать видео. Проверьте файл или попробуйте другой MP4/WebM.') from None

    reader = asyncio.create_task(receive())
    analysis = asyncio.create_task(run_engine(work))
    try:
        await asyncio.wait((reader, analysis), return_when=asyncio.FIRST_COMPLETED)
        if reader.done():
            await reader
        count = await analysis
        await ws.send_json({'type': 'complete', 'count': count})
        await ws.close()
    except WebSocketDisconnect:
        pass
    finally:
        stopped.set()
        if pending is not None:
            pending.cancel()
        for task in (reader, analysis):
            task.cancel()
            with suppress(asyncio.CancelledError, Exception):
                await task
