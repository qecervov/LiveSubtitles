package org.livesubtitles.android;

import android.content.Context;
import android.os.*;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.uiautomator.UiDevice;
import org.json.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.io.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class AccuracyBenchmarkTest {
    @Test(timeout=600000) public void compareIdenticalSyntheticPhrasesOffline() throws Exception {
        Context context=InstrumentationRegistry.getInstrumentation().getTargetContext();
        Context tests=InstrumentationRegistry.getInstrumentation().getContext();
        Models.installAccuracy(context,new AtomicBoolean(),(message,percent)->{
            Bundle report=new Bundle();report.putString("stream",message+"\n");InstrumentationRegistry.getInstrumentation().sendStatus(0,report);
        });
        assertTrue(Models.ready(context,true));
        UiDevice device=UiDevice.getInstance(InstrumentationRegistry.getInstrumentation());
        device.executeShellCommand("svc wifi disable");device.executeShellCommand("svc data disable");
        JSONArray references=new JSONArray(new String(read(tests.getAssets().open("quality-references.json")),StandardCharsets.UTF_8));
        JSONArray result=new JSONArray(); int[] errors=new int[2]; long[] elapsed=new long[2];
        StrictMode.ThreadPolicy previous=StrictMode.getThreadPolicy();
        StrictMode.setThreadPolicy(new StrictMode.ThreadPolicy.Builder().detectNetwork().penaltyDeath().build());
        try {
            for(int mode=0;mode<2;mode++) {
                long engine=NativeEngine.create((mode==0?Models.whisper(context):Models.accurateWhisper(context)).getPath(),Models.translation(context).getPath(),Models.tokenizer(context).getPath(),4);
                try {
                    for(int i=0;i<references.length();i++) {
                        short[] audio=wav(read(tests.getAssets().open("quality-"+i+".wav")));
                        long start=SystemClock.elapsedRealtime();
                        String[] hypothesis=mode==0?fast(engine,audio):accurate(context,engine,audio);
                        long time=SystemClock.elapsedRealtime()-start;elapsed[mode]+=time;
                        int mistakes=distance(normalize(references.getString(i)),normalize(hypothesis[0]));errors[mode]+=mistakes;
                        JSONObject row=new JSONObject();row.put("mode",mode==0?"fast":"accurate");row.put("case",i);
                        row.put("reference",references.getString(i));row.put("recognized",hypothesis[0]);row.put("translated",hypothesis[1]);row.put("word_errors",mistakes);row.put("processing_ms",time);result.put(row);
                    }
                } finally {NativeEngine.destroy(engine);}
            }
        } finally {StrictMode.setThreadPolicy(previous);}
        Files.write(new File(context.getExternalFilesDir(null),"accuracy-benchmark.json").toPath(),result.toString(2).getBytes(StandardCharsets.UTF_8));
        Bundle report=new Bundle();report.putString("stream","BENCHMARK: fast errors="+errors[0]+", accurate errors="+errors[1]+", processing_ms="+elapsed[0]+"/"+elapsed[1]+"\n");InstrumentationRegistry.getInstrumentation().sendStatus(0,report);
        assertTrue("Accurate mode must not regress on this fixed synthetic sample",errors[1]<=errors[0]);
    }
    private String[] fast(long engine,short[] audio) {
        AudioSegmenter segmenter=new AudioSegmenter();StringBuilder source=new StringBuilder(),translated=new StringBuilder();
        for(int offset=0;offset<audio.length+3200*3;offset+=3200) {
            short[] phrase=segmenter.push(frame(audio,offset));if(phrase==null)continue;
            String[] output=NativeEngine.process(engine,phrase,"en");if(output!=null){source.append(output[1]).append(' ');translated.append(output[0]).append(' ');}
        }
        return new String[]{source.toString().trim(),translated.toString().trim()};
    }
    private String[] accurate(Context context,long engine,short[] audio) {
        AccurateSegmenter segmenter=new AccurateSegmenter();StableTranscript stable=new StableTranscript();PhraseAssembler phrases=new PhraseAssembler();
        StringBuilder source=new StringBuilder(),translated=new StringBuilder();
        try(SpeechDetector detector=new SpeechDetector(Models.vad(context).getPath())) {
            for(int offset=0;offset<audio.length+3200*9;offset+=3200) {
                short[] frame=frame(audio,offset);AccurateSegmenter.Window window=segmenter.push(frame,detector.push(frame));if(window==null)continue;
                TimedWord[] words=NativeEngine.recognize(engine,window.pcm());assertNotNull(words);
                List<TimedWord> confirmed=stable.accept(words,window.offsetMs(),window.offsetMs()+window.pcm().length/16,window.utterance(),window.last());
                for(TimedWord word:confirmed)source.append(word.text).append(' ');
                String text=phrases.add(confirmed,window.utterance(),window.last());
                if(!text.isEmpty())translated.append(NativeEngine.translate(engine,text)).append(' ');
            }
        }
        return new String[]{source.toString().trim(),translated.toString().trim()};
    }
    static short[] frame(short[] audio,int offset) {
        short[] frame=new short[3200];if(offset<audio.length)System.arraycopy(audio,offset,frame,0,Math.min(frame.length,audio.length-offset));return frame;
    }
    static byte[] read(InputStream stream) throws IOException {
        try(InputStream input=stream;ByteArrayOutputStream out=new ByteArrayOutputStream()){byte[] data=new byte[8192];int n;while((n=input.read(data))!=-1)out.write(data,0,n);return out.toByteArray();}
    }
    static short[] wav(byte[] data) {
        ByteBuffer bytes=ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);int offset=12;
        while(offset+8<=data.length){int size=bytes.getInt(offset+4);if(bytes.getInt(offset)==0x61746164){short[] result=new short[size/2];for(int i=0;i<result.length;i++)result[i]=bytes.getShort(offset+8+i*2);return result;}offset+=8+size+(size&1);}
        throw new IllegalArgumentException("No PCM data");
    }
    private String[] normalize(String text) {String value=text.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9' ]"," ").trim();return value.isEmpty()?new String[0]:value.split("\\s+");}
    private int distance(String[] reference,String[] hypothesis) {
        int[] row=new int[hypothesis.length+1];for(int j=0;j<row.length;j++)row[j]=j;
        for(int i=1;i<=reference.length;i++){int diagonal=row[0];row[0]=i;for(int j=1;j<row.length;j++){int old=row[j];row[j]=Math.min(Math.min(row[j]+1,row[j-1]+1),diagonal+(reference[i-1].equals(hypothesis[j-1])?0:1));diagonal=old;}}
        return row[hypothesis.length];
    }
}
