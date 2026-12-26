package org.livesubtitles.android;

import org.junit.Test;
import java.util.*;
import static org.junit.Assert.*;

public class VideoTimingTest {
    @Test public void captionsFollowForwardBackwardSeeksAndGaps() {
        SubtitleCue one=new SubtitleCue(1000,2000,"один","one"),two=new SubtitleCue(4000,5000,"два","two");
        SubtitleTimeline timeline=new SubtitleTimeline(List.of(two,one));
        assertNull(timeline.at(0)); assertSame(one,timeline.at(1500));assertNull(timeline.at(2000));
        assertSame(two,timeline.at(4500));assertSame(one,timeline.at(1100));assertNull(timeline.at(6000));
        assertSame(one,timeline.at(1100)); // Repeated reads while paused do not advance captions.
    }
    @Test public void resamplingHasNoLongTermMediaClockDrift() throws Exception {
        List<Long> times=new ArrayList<>();
        MonoResampler sampler=new MonoResampler((sample,time)->times.add(time));
        for(int i=0;i<44100*2;i++)sampler.push((float)Math.sin(i*.1),5000000+i*1000000L/44100);
        assertEquals(32000,times.size());assertEquals(Long.valueOf(5000000),times.get(0));
        assertEquals(Long.valueOf(6999937),times.get(times.size()-1));
    }
    @Test public void timestampGapsAreNotFilledWithHoursOfFabricatedAudio() throws Exception {
        List<Long> times=new ArrayList<>();MonoResampler sampler=new MonoResampler((sample,time)->times.add(time));
        sampler.push(.2f,0);sampler.push(.2f,10000000);assertEquals(List.of(0L,10000000L),times);
    }
    @Test public void cueTimesComeFromRecognizedWords() throws Exception {
        List<SubtitleCue> result=new ArrayList<>();CueBuilder builder=new CueBuilder((start,end,text)->result.add(new SubtitleCue(start,end,text,text)));
        builder.add(List.of(new TimedWord("Hello",5000,5500),new TimedWord("world.",5600,6200)),1,true);
        assertEquals(1,result.size());assertEquals(5000,result.get(0).startMs());assertEquals(6200,result.get(0).endMs());
    }
}
