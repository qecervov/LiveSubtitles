package org.livesubtitles.android;

import java.util.ArrayDeque;
import java.util.Arrays;

/** Bounded overlapping audio windows; Silero probabilities are supplied by the reader. */
final class AccurateSegmenter {
    record Window(short[] pcm, long offsetMs, long utterance, boolean last) { }
    private final ArrayDeque<short[]> frames = new ArrayDeque<>(), preroll = new ArrayDeque<>();
    private long samples, utterance;
    private int silent, sinceSnapshot;
    private boolean speaking;

    Window push(short[] input, float probability) {
        if (input.length != AudioSegmenter.FRAME_SAMPLES) throw new IllegalArgumentException("Expected 200 ms PCM");
        samples += input.length;
        boolean voice = probability >= (speaking ? .35f : .5f);
        short[] frame = Arrays.copyOf(input, input.length);
        if (!speaking && !voice) {
            preroll.add(frame); if (preroll.size() > 2) preroll.removeFirst(); return null;
        }
        if (!speaking) {
            speaking = true; utterance++; frames.addAll(preroll); preroll.clear();
        }
        frames.add(frame); if (frames.size() > 40) frames.removeFirst(); // At most 8 seconds.
        silent = voice ? 0 : silent + 1; sinceSnapshot++;
        boolean last = silent >= 3;
        if (!last && (frames.size() < 15 || sinceSnapshot < 6)) return null;
        short[] pcm = new short[frames.size() * input.length]; int offset = 0;
        for (short[] chunk : frames) { System.arraycopy(chunk, 0, pcm, offset, chunk.length); offset += chunk.length; }
        Window result = new Window(pcm, (samples - pcm.length) / 16, utterance, last);
        sinceSnapshot = 0;
        if (last) { frames.clear(); speaking = false; silent = 0; preroll.add(frame); }
        return result;
    }
    void reset() { frames.clear(); preroll.clear(); samples = utterance = 0; silent = sinceSnapshot = 0; speaking = false; }
}
