package org.livesubtitles.android;

/** Linear interpolation to 16 kHz. Media timestamps, rather than buffer counts, anchor the clock. */
final class MonoResampler {
    interface Sink { void sample(short value, long timeUs) throws Exception; }
    private final Sink sink;
    private boolean initialized;
    private long epoch, nextIndex, previousTime;
    private float previous;
    MonoResampler(Sink sink) { this.sink = sink; }
    void push(float sample, long timeUs) throws Exception {
        if (!Float.isFinite(sample)) sample = 0;
        if (timeUs < 0) return;
        if (!initialized || timeUs < previousTime || timeUs - previousTime > 100000) {
            initialized = true; epoch = previousTime = timeUs; previous = sample; nextIndex = 1;
            emit(sample, timeUs); return;
        }
        long next;
        while ((next = epoch + nextIndex * 1000000L / 16000) <= timeUs) {
            float fraction = timeUs == previousTime ? 1 : (float) (next - previousTime) / (timeUs - previousTime);
            emit(previous + (sample - previous) * fraction, next); nextIndex++;
        }
        previousTime = timeUs; previous = sample;
    }
    private void emit(float sample, long time) throws Exception {
        sink.sample((short) Math.round(Math.max(-1, Math.min(.999969f, sample)) * 32768), time);
    }
}
