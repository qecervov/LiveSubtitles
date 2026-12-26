package org.livesubtitles.android;

/** Times are relative to the supplied audio window, in milliseconds. */
final class TimedWord {
    final String text;
    final long start, end;
    private final String normalized;
    TimedWord(String text, long start, long end) {
        this.text = text.trim(); this.start = start; this.end = Math.max(start, end);
        normalized = this.text.toLowerCase(java.util.Locale.ROOT).replaceAll("[^\\p{L}\\p{N}']", "");
    }
    TimedWord offset(long milliseconds) { return new TimedWord(text, start + milliseconds, end + milliseconds); }
    String key() { return normalized; }
}
