package org.livesubtitles.android;

import android.net.Uri;
import java.util.*;

/** One selected file and its captions in memory. No file history or persisted URI grant. */
final class VideoSession {
    static volatile Uri uri;
    static volatile boolean preparing, ready;
    static volatile int progress;
    static volatile String error = "";
    static volatile List<SubtitleCue> cues = Collections.emptyList();
    private static long generation;
    static synchronized boolean current(long id) { return id == generation; }
    static synchronized long begin(Uri selected) {
        generation++; uri = selected; cues = Collections.emptyList(); ready = false;
        error = ""; progress = 0; preparing = true; return generation;
    }
    static synchronized void complete(long id, List<SubtitleCue> result) {
        if (id != generation) return;
        cues = Collections.unmodifiableList(new ArrayList<>(result)); preparing = false; ready = true; progress = 100;
    }
    static synchronized void failed(long id, String message) {
        if (id != generation) return;
        preparing = ready = false; error = message; cues = Collections.emptyList();
    }
    static synchronized void clear() {
        generation++; preparing = ready = false; uri = null; error = ""; cues = Collections.emptyList();
    }
    private VideoSession() { }
}
