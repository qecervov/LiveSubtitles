package org.livesubtitles.android;

import org.junit.Test;
import java.util.*;
import static org.junit.Assert.*;

public class AccuracyPipelineTest {
    private TimedWord word(String text, long start, long end) { return new TimedWord(text, start, end); }
    @Test public void revisedTailIsNotPublishedPrematurely() {
        StableTranscript stable = new StableTranscript();
        assertTrue(stable.accept(new TimedWord[]{word("A",100,200),word("cat",300,500)},0,2000,1,false).isEmpty());
        List<TimedWord> confirmed = stable.accept(new TimedWord[]{word("A",100,200),word("dog",300,500)},0,3000,1,false);
        assertEquals(1,confirmed.size()); assertEquals("A",confirmed.get(0).text);
        confirmed = stable.accept(new TimedWord[]{word("A",100,200),word("dog.",310,510)},0,4000,1,false);
        assertEquals(1,confirmed.size()); assertEquals("dog.",confirmed.get(0).text);
    }
    @Test public void overlapIsDeduplicatedButRealRepeatedWordsSurvive() {
        StableTranscript stable = new StableTranscript();
        stable.accept(new TimedWord[]{word("Go",0,400)},0,1000,1,true);
        List<TimedWord> words = stable.accept(new TimedWord[]{word("Go",50,450),word("go",400,800)},0,1500,1,true);
        assertEquals(1,words.size()); assertEquals(400,words.get(0).start);
    }
    @Test public void backwardSeekResetAllowsTheSameWordsAgain() {
        StableTranscript stable = new StableTranscript(); TimedWord[] words={word("Hello",0,400)};
        assertEquals(1,stable.accept(words,0,1000,1,true).size());
        stable.reset(); assertEquals(1,stable.accept(words,0,1000,1,true).size());
    }
    @Test public void shortWordsWithDriftingEndTimesAreNotRepeated() {
        StableTranscript stable=new StableTranscript();
        stable.accept(new TimedWord[]{word("then",2630,2690)},0,4200,1,true);
        assertTrue(stable.accept(new TimedWord[]{word("then",2650,2920)},0,5200,1,true).isEmpty());
    }
    @Test public void endOfUtteranceFlushesUnfinishedTail() {
        StableTranscript stable = new StableTranscript(); TimedWord[] words={word("Hello",0,400),word("world",500,900)};
        stable.accept(words,0,1000,1,false);
        assertEquals(2,stable.accept(words,0,1600,1,true).size());
    }
    @Test public void aNewUtteranceDoesNotConfirmAnUnrelatedOldHypothesis() {
        StableTranscript stable = new StableTranscript(); TimedWord[] words={word("Hello",0,400)};
        stable.accept(words,0,1000,1,false);
        assertTrue(stable.accept(words,2000,3000,2,false).isEmpty());
    }
    @Test public void accurateAudioKeepsContextAndMemoryBounded() {
        AccurateSegmenter segmenter = new AccurateSegmenter(); short[] frame=new short[3200]; Arrays.fill(frame,(short)1234);
        AccurateSegmenter.Window previous=null; int windows=0;
        for(int i=0;i<500;i++) {
            AccurateSegmenter.Window window=segmenter.push(frame,.9f);
            if(window!=null) {
                assertTrue(window.pcm().length<=16000*8);
                if(previous!=null) assertTrue(window.offsetMs()<previous.offsetMs()+previous.pcm().length/16);
                previous=window;windows++;
            }
        }
        assertTrue(windows>20);
        AccurateSegmenter.Window early=segmenter.push(frame,0); if(early!=null)assertFalse(early.last());
        early=segmenter.push(frame,0); if(early!=null)assertFalse(early.last());
        assertTrue(segmenter.push(frame,0).last());
    }
    @Test public void silenceNeverCreatesAccurateAudioWork() {
        AccurateSegmenter segmenter=new AccurateSegmenter();
        for(int i=0;i<500;i++)assertNull(segmenter.push(new short[3200],0));
    }
    @Test public void phraseTranslationWaitsForAStableClause() {
        PhraseAssembler phrases=new PhraseAssembler();
        assertEquals("",phrases.add(List.of(word("Hello",0,400)),1,false));
        assertEquals("Hello world.",phrases.add(List.of(word("world.",500,900)),1,false));
        assertEquals("",phrases.add(Collections.emptyList(),1,true));
    }
    @Test public void longStableClauseIsBounded() {
        PhraseAssembler phrases=new PhraseAssembler();List<TimedWord> words=new ArrayList<>();
        for(int i=0;i<16;i++)words.add(word("word",i*100,i*100+90));
        assertFalse(phrases.add(words,1,false).isEmpty());
    }
}
