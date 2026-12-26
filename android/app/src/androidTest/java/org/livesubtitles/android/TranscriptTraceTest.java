package org.livesubtitles.android;

import androidx.test.platform.app.InstrumentationRegistry;
import org.junit.Test;
import org.json.*;
import java.io.File;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** Diagnostic output contains only the bundled synthetic test phrase. */
public class TranscriptTraceTest {
    @Test(timeout=180000) public void traceOverlappingSyntheticSpeech() throws Exception {
        var instrumentation=InstrumentationRegistry.getInstrumentation();var context=instrumentation.getTargetContext();
        short[] audio=AccuracyBenchmarkTest.wav(AccuracyBenchmarkTest.read(instrumentation.getContext().getAssets().open("quality-0.wav")));
        long engine=NativeEngine.create(Models.accurateWhisper(context).getPath(),Models.translation(context).getPath(),Models.tokenizer(context).getPath(),4);
        JSONArray trace=new JSONArray();
        try(SpeechDetector detector=new SpeechDetector(Models.vad(context).getPath())) {
            AccurateSegmenter segmenter=new AccurateSegmenter();StableTranscript stable=new StableTranscript();
            for(int offset=0;offset<audio.length+3200*9;offset+=3200) {
                short[] frame=AccuracyBenchmarkTest.frame(audio,offset);var window=segmenter.push(frame,detector.push(frame));if(window==null)continue;
                TimedWord[] words=NativeEngine.recognize(engine,window.pcm());
                List<TimedWord> accepted=stable.accept(words,window.offsetMs(),window.offsetMs()+window.pcm().length/16,window.utterance(),window.last());
                JSONObject row=new JSONObject();row.put("offset",window.offsetMs());row.put("end",window.offsetMs()+window.pcm().length/16);row.put("last",window.last());
                JSONArray hypothesis=new JSONArray(),confirmed=new JSONArray();
                for(TimedWord word:words)hypothesis.put(new JSONArray().put(word.text).put(word.start).put(word.end));
                for(TimedWord word:accepted)confirmed.put(new JSONArray().put(word.text).put(word.start).put(word.end));
                row.put("hypothesis",hypothesis);row.put("confirmed",confirmed);trace.put(row);
            }
        } finally {NativeEngine.destroy(engine);}
        Files.write(new File(context.getExternalFilesDir(null),"synthetic-trace.json").toPath(),trace.toString(2).getBytes(StandardCharsets.UTF_8));
    }
}
