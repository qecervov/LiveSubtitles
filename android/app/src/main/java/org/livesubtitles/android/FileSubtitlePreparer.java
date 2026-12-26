package org.livesubtitles.android;

import android.content.Context;
import android.net.Uri;
import java.io.InterruptedIOException;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongConsumer;

final class FileSubtitlePreparer {
    static List<SubtitleCue> prepare(Context context, Uri uri, AtomicBoolean cancelled,
            FileAudioDecoder.Progress progress, LongConsumer engineChanged) throws Exception {
        long engine = NativeEngine.create(Models.accurateWhisper(context).getPath(), Models.translation(context).getPath(),
                Models.tokenizer(context).getPath(), Math.min(4, Runtime.getRuntime().availableProcessors()));
        engineChanged.accept(engine);
        try (SpeechDetector detector = new SpeechDetector(Models.vad(context).getPath())) {
            List<SubtitleCue> cues = new ArrayList<>();
            CueBuilder builder = new CueBuilder((start, end, original) -> {
                checkCancelled(cancelled);
                String translated = NativeEngine.translate(engine, original);
                if (translated == null) throw new InterruptedIOException("Подготовка остановлена.");
                if (cues.size() >= 20000) throw new java.io.IOException("В ролике слишком много фрагментов субтитров.");
                if (!translated.trim().isEmpty()) cues.add(new SubtitleCue(start, end, translated.trim(), original));
            });
            final class Stream implements MonoResampler.Sink {
                final AccurateSegmenter segmenter = new AccurateSegmenter();
                final StableTranscript stable = new StableTranscript();
                short[] frame = new short[AudioSegmenter.FRAME_SAMPLES];
                int count; long originMs = -1, frameStartUs, previousUs = -1, decodedEnd;
                @Override public void sample(short value, long timeUs) throws Exception {
                    checkCancelled(cancelled);
                    if (previousUs >= 0 && Math.abs(timeUs - previousUs) > 100000) {
                        finish(); segmenter.reset(); stable.reset(); detector.reset(); originMs = -1; decodedEnd = 0;
                    }
                    previousUs = timeUs;
                    if (count == 0) frameStartUs = timeUs;
                    frame[count++] = value;
                    if (count == frame.length) {
                        if (originMs < 0) originMs = frameStartUs / 1000;
                        process(segmenter.push(frame, detector.push(frame))); count = 0;
                    }
                }
                void process(AccurateSegmenter.Window window) throws Exception {
                    if (window == null) return;
                    long end = window.offsetMs() + window.pcm().length / 16;
                    if (!window.last() && end - decodedEnd < 6000) return;
                    decodedEnd = end; checkCancelled(cancelled);
                    TimedWord[] words = NativeEngine.recognize(engine, window.pcm());
                    checkCancelled(cancelled); if (words == null) return;
                    // Leave a second of right context for the next overlapping window.
                    if (!window.last()) words = Arrays.stream(words).filter(word -> word.end <= window.pcm().length / 16 - 1000).toArray(TimedWord[]::new);
                    List<TimedWord> accepted = stable.accept(words, originMs + window.offsetMs(), originMs + end, window.utterance(), true);
                    builder.add(accepted, window.utterance(), window.last());
                }
                void finish() throws Exception {
                    if (count > 0) {
                        Arrays.fill(frame, count, frame.length, (short) 0);
                        if (originMs < 0) originMs = frameStartUs / 1000;
                        process(segmenter.push(frame, detector.push(frame))); count = 0;
                    }
                    short[] silence = new short[AudioSegmenter.FRAME_SAMPLES];
                    for (int i = 0; i < 3; i++) process(segmenter.push(silence, 0));
                    builder.flush();
                }
            }
            Stream stream = new Stream();
            FileAudioDecoder.decode(context, uri, cancelled, stream, progress); stream.finish();
            checkCancelled(cancelled); return cues;
        } finally { engineChanged.accept(0); NativeEngine.destroy(engine); }
    }
    private static void checkCancelled(AtomicBoolean cancelled) throws InterruptedIOException {
        if (cancelled.get() || Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Подготовка остановлена.");
    }
    private FileSubtitlePreparer() { }
}
