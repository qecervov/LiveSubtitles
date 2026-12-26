package org.livesubtitles.android;

import java.util.*;

/** Local agreement between successive hypotheses, with audio times for overlap deduplication. */
final class StableTranscript {
    private List<TimedWord> previous = new ArrayList<>();
    private final ArrayDeque<TimedWord> committed = new ArrayDeque<>();
    private long utterance = -1, watermark = -1, lastAudioEnd = -1;

    List<TimedWord> accept(TimedWord[] hypothesis, long offset, long end, long utteranceId, boolean last) {
        if (end <= lastAudioEnd) return Collections.emptyList();
        lastAudioEnd = end;
        if (utteranceId != utterance) { previous.clear(); utterance = utteranceId; }
        List<TimedWord> current = new ArrayList<>();
        Set<TimedWord> matched = new HashSet<>();
        for (TimedWord word : hypothesis) {
            TimedWord absolute = word.offset(offset);
            if (word.key().isEmpty() || absolute.end <= watermark - 100 || duplicate(absolute, matched)) continue;
            current.add(absolute);
        }
        previous.removeIf(word -> word.end <= offset + 100 || duplicate(word));
        int count = 0;
        if (last) count = current.size();
        else while (count < current.size() && count < previous.size()) {
            TimedWord a = current.get(count), b = previous.get(count);
            if (!a.key().equals(b.key()) || Math.abs(a.start - b.start) > 700 || a.end > end - 500) break;
            count++;
        }
        List<TimedWord> accepted = new ArrayList<>(current.subList(0, count));
        for (TimedWord word : accepted) {
            committed.add(word); watermark = Math.max(watermark, word.end);
            if (committed.size() > 40) committed.removeFirst();
        }
        previous = last ? new ArrayList<>() : new ArrayList<>(current.subList(count, current.size()));
        return accepted;
    }
    private boolean duplicate(TimedWord word) {
        return duplicate(word, new HashSet<>());
    }
    private boolean duplicate(TimedWord word, Set<TimedWord> matched) {
        for (TimedWord old : committed) {
            if (!matched.contains(old) && old.key().equals(word.key()) && word.start < old.end && word.end > old.start
                    && Math.abs(word.start - old.start) <= Math.max(100, (old.end - old.start) / 2)
                    && Math.abs(word.end - old.end) <= 700) { matched.add(old); return true; }
        }
        return false;
    }
    void discardPending() { previous.clear(); }
    void reset() { previous.clear(); committed.clear(); utterance = watermark = lastAudioEnd = -1; }
}
