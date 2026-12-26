package org.livesubtitles.android;

/** A one-second context compensates for the pinned VAD API resetting its LSTM per call. */
final class SpeechDetector implements AutoCloseable {
    private final short[] context = new short[16000];
    private long handle;
    SpeechDetector(String model) { handle = NativeEngine.vadCreate(model); }
    float push(short[] frame) {
        System.arraycopy(context, frame.length, context, 0, context.length - frame.length);
        System.arraycopy(frame, 0, context, context.length - frame.length, frame.length);
        return NativeEngine.voiceProbability(handle, context);
    }
    void reset() { java.util.Arrays.fill(context, (short) 0); }
    @Override public void close() { if (handle != 0) { NativeEngine.vadDestroy(handle); handle = 0; } }
}
