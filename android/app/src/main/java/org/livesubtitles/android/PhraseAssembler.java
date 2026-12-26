package org.livesubtitles.android;

import java.util.*;

/** Translate stable clauses, not each newly recognized word. */
final class PhraseAssembler {
    private final List<TimedWord> pending = new ArrayList<>();
    private long utterance = -1;
    String add(List<TimedWord> words, long utteranceId, boolean last) {
        StringBuilder ready = new StringBuilder();
        if (utterance != utteranceId) { flushInto(ready); utterance = utteranceId; }
        for (TimedWord word : words) {
            pending.add(word);
            if (word.text.matches(".*[.!?][\"']?$" ) || pending.size() >= 16
                    || word.end - pending.get(0).start >= 4000) flushInto(ready);
        }
        if (last) flushInto(ready);
        return ready.toString().trim();
    }
    private void flushInto(StringBuilder output) {
        for (TimedWord word : pending) { if (output.length() > 0) output.append(' '); output.append(word.text); }
        pending.clear();
    }
    void reset() { pending.clear(); utterance = -1; }
}
