package org.livesubtitles.android;

import java.util.*;

/** Read captions from the player's media clock, including after backward seeks. */
final class SubtitleTimeline {
    private final List<SubtitleCue> cues;
    SubtitleTimeline(List<SubtitleCue> input) {
        List<SubtitleCue> sorted = new ArrayList<>(input);
        sorted.sort(Comparator.comparingLong(SubtitleCue::startMs)); cues = Collections.unmodifiableList(sorted);
    }
    SubtitleCue at(long positionMs) {
        int low = 0, high = cues.size() - 1, found = -1;
        while (low <= high) {
            int middle = (low + high) >>> 1;
            if (cues.get(middle).startMs() <= positionMs) { found = middle; low = middle + 1; }
            else high = middle - 1;
        }
        return found >= 0 && positionMs < cues.get(found).endMs() ? cues.get(found) : null;
    }
}
