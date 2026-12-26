package org.livesubtitles.android;

import android.content.Context;
import android.media.*;
import android.net.Uri;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.*;
import java.util.concurrent.atomic.AtomicBoolean;

final class FileAudioDecoder {
    interface Progress { void update(int percent); }
    static void decode(Context context, Uri uri, AtomicBoolean cancelled, MonoResampler.Sink sink, Progress progress) throws Exception {
        MediaExtractor extractor = new MediaExtractor(); MediaCodec codec = null;
        try {
            extractor.setDataSource(context, uri, null);
            MediaFormat format = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat candidate = extractor.getTrackFormat(i);
                String mime = candidate.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) { format = candidate; extractor.selectTrack(i); break; }
            }
            if (format == null) throw new IOException("В файле нет доступной звуковой дорожки.");
            long durationUs = format.containsKey(MediaFormat.KEY_DURATION) ? format.getLong(MediaFormat.KEY_DURATION) : 0;
            if (durationUs > 12L * 60 * 60 * 1000000) throw new IOException("Поддерживаются ролики длительностью до 12 часов.");
            codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME));
            format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT);
            codec.configure(format, null, null, 0); codec.start();
            MediaFormat output = format; MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            MonoResampler resampler = new MonoResampler(sink);
            boolean inputEnded = false, outputEnded = false; int idle = 0;
            while (!outputEnded) {
                if (cancelled.get() || Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Подготовка остановлена.");
                boolean advanced = false;
                if (!inputEnded) {
                    int index = codec.dequeueInputBuffer(10000);
                    if (index >= 0) {
                        ByteBuffer buffer = codec.getInputBuffer(index); if (buffer == null) throw new IOException("Нет буфера декодера.");
                        buffer.clear(); int size = extractor.readSampleData(buffer, 0);
                        if (size < 0) {
                            codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputEnded = true;
                        } else {
                            if ((extractor.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0) throw new IOException("Зашифрованная звуковая дорожка не поддерживается.");
                            codec.queueInputBuffer(index, 0, size, extractor.getSampleTime(), 0); extractor.advance();
                        }
                        advanced = true;
                    }
                }
                int index = codec.dequeueOutputBuffer(info, 10000);
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { output = codec.getOutputFormat(); advanced = true; }
                else if (index >= 0) {
                    try {
                        if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            ByteBuffer buffer = codec.getOutputBuffer(index);
                            if (buffer == null) throw new IOException("Нет декодированного звука.");
                            buffer.position(info.offset); buffer.limit(info.offset + info.size); buffer.order(ByteOrder.LITTLE_ENDIAN);
                            int rate = output.getInteger(MediaFormat.KEY_SAMPLE_RATE), channels = output.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                            int encoding = output.containsKey(MediaFormat.KEY_PCM_ENCODING) ? output.getInteger(MediaFormat.KEY_PCM_ENCODING) : AudioFormat.ENCODING_PCM_16BIT;
                            if (rate <= 0 || rate > 384000 || channels <= 0 || channels > 32) throw new IOException("Неподдерживаемый формат звука.");
                            int bytes = encoding == AudioFormat.ENCODING_PCM_FLOAT ? 4 : 2;
                            if (encoding != AudioFormat.ENCODING_PCM_FLOAT && encoding != AudioFormat.ENCODING_PCM_16BIT) throw new IOException("Неподдерживаемая разрядность звука.");
                            int frames = info.size / (channels * bytes);
                            for (int frame = 0; frame < frames; frame++) {
                                float mono = 0;
                                for (int channel = 0; channel < channels; channel++) mono += bytes == 4 ? buffer.getFloat() : buffer.getShort() / 32768f;
                                resampler.push(mono / channels, info.presentationTimeUs + frame * 1000000L / rate);
                            }
                            if (durationUs > 0) progress.update((int) Math.min(99, Math.max(0, info.presentationTimeUs * 100 / durationUs)));
                        }
                        outputEnded = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0; advanced = true;
                    } finally { codec.releaseOutputBuffer(index, false); }
                }
                idle = advanced ? 0 : idle + 1;
                if (idle > 2000) throw new IOException("Декодер не отвечает. Попробуйте другой видеофайл.");
            }
        } finally {
            if (codec != null) { try { codec.stop(); } catch (Exception ignored) { } codec.release(); }
            extractor.release();
        }
    }
    private FileAudioDecoder() { }
}
