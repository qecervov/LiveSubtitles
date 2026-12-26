package org.livesubtitles.android;

record SubtitleCue(long startMs, long endMs, String text, String original) {
    SubtitleCue {
        if (startMs < 0 || endMs <= startMs) throw new IllegalArgumentException("Invalid subtitle interval");
    }
}
