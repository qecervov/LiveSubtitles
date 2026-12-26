package org.livesubtitles.android;

import java.util.*;

final class CueBuilder {
    interface Output { void phrase(long start, long end, String text) throws Exception; }
    private final List<TimedWord> pending = new ArrayList<>();
    private final Output output;
    private long utterance = -1;
    CueBuilder(Output output) { this.output = output; }
    void add(List<TimedWord> words, long utteranceId, boolean last) throws Exception {
        if (utterance != utteranceId) { flush(); utterance = utteranceId; }
        for (TimedWord word : words) {
            pending.add(word);
            if (word.text.matches(".*[.!?][\"']?$" ) || pending.size() >= 16 || word.end - pending.get(0).start >= 5000) flush();
        }
        if (last) flush();
    }
    void flush() throws Exception {
        if (pending.isEmpty()) return;
        StringBuilder text = new StringBuilder();
        for (TimedWord word : pending) { if (text.length() > 0) text.append(' '); text.append(word.text); }
        long start = Math.max(0, pending.get(0).start), end = Math.max(start + 300, pending.get(pending.size() - 1).end);
        pending.clear(); output.phrase(start, end, text.toString());
    }
}
