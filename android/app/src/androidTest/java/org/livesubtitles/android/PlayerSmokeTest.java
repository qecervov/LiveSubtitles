package org.livesubtitles.android;

import android.content.*;
import android.net.Uri;
import android.os.SystemClock;
import android.view.*;
import android.widget.VideoView;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.uiautomator.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.io.*;
import java.nio.file.Files;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class PlayerSmokeTest {
    @Test(timeout=240000) public void preparesLocalVideoOfflineAndSeeksByMediaTime() throws Exception {
        var instrumentation=InstrumentationRegistry.getInstrumentation();
        Context context=instrumentation.getTargetContext();UiDevice device=UiDevice.getInstance(instrumentation);
        assertTrue("Install models with AccuracyBenchmarkTest first",Models.ready(context,true));
        if ("true".equals(InstrumentationRegistry.getArguments().getString("expectNoCapturePermissions"))) {
            assertNotEquals(android.content.pm.PackageManager.PERMISSION_GRANTED,context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO));
            assertFalse(android.provider.Settings.canDrawOverlays(context));
        }
        device.executeShellCommand("svc wifi disable");device.executeShellCommand("svc data disable");
        File file=new File(context.getCacheDir(),"synthetic-player.mp4");
        Files.write(file.toPath(),AccuracyBenchmarkTest.read(instrumentation.getContext().getAssets().open("player.mp4")));
        VideoSession.clear();
        PlayerActivity activity=(PlayerActivity)instrumentation.startActivitySync(new Intent(context,PlayerActivity.class)
                .setData(Uri.fromFile(file)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TASK));
        try {
            long deadline=SystemClock.elapsedRealtime()+180000;
            while(!VideoSession.ready && VideoSession.error.isEmpty() && SystemClock.elapsedRealtime()<deadline)Thread.sleep(200);
            assertTrue(VideoSession.error,VideoSession.ready);assertTrue("Expected multiple timed captions",VideoSession.cues.size()>=2);
            SubtitleCue first=VideoSession.cues.get(0),last=VideoSession.cues.get(VideoSession.cues.size()-1);
            assertTrue("Intro silence must be preserved in the cue clock",first.startMs()>=1500);
            assertTrue(first.text().matches("(?s).*[А-Яа-я].*"));assertTrue(last.startMs()>first.startMs());
            assertNotNull(device.wait(Until.findObject(By.text("Смотреть")),10000));
            device.findObject(By.text("Смотреть")).click();
            VideoView[] video=new VideoView[1];
            instrumentation.runOnMainSync(()->video[0]=find(activity.getWindow().getDecorView(),VideoView.class));
            assertNotNull(video[0]);
            long firstTime=(first.startMs()+first.endMs())/2;
            instrumentation.runOnMainSync(()->{video[0].pause();video[0].seekTo((int)firstTime);});
            assertNotNull(device.wait(Until.findObject(By.text(first.text())),5000));
            Thread.sleep(1200);
            assertNotNull("Paused captions must not expire on a wall-clock timer",device.findObject(By.text(first.text())));
            long lastTime=(last.startMs()+last.endMs())/2;
            instrumentation.runOnMainSync(()->video[0].seekTo((int)lastTime));
            assertNotNull(device.wait(Until.findObject(By.text(last.text())),5000));
            instrumentation.runOnMainSync(()->video[0].seekTo((int)firstTime));
            assertNotNull(device.wait(Until.findObject(By.text(first.text())),5000));
            device.setOrientationLeft();device.waitForIdle();
            assertNotNull(device.wait(Until.findObject(By.text(first.text())),5000));
            device.takeScreenshot(new File(context.getExternalFilesDir(null),"local-player-proof.png"));
            android.os.Bundle report=new android.os.Bundle();report.putString("stream","PLAYER_CUES: "+VideoSession.cues.size()+", FIRST_CUE_MS: "+first.startMs()+"-"+first.endMs()+"\n");instrumentation.sendStatus(0,report);
        } finally {
            instrumentation.runOnMainSync(activity::finish);
            device.setOrientationNatural();device.unfreezeRotation();
            long deadline=SystemClock.elapsedRealtime()+5000;while(VideoSession.ready&&SystemClock.elapsedRealtime()<deadline)Thread.sleep(50);
        }
        assertFalse(VideoSession.ready);assertTrue(VideoSession.cues.isEmpty());assertNull(VideoSession.uri);
    }
    @Test(timeout=30000) public void cancellationDoesNotPublishLateResults() throws Exception {
        var instrumentation=InstrumentationRegistry.getInstrumentation();Context context=instrumentation.getTargetContext();
        assertTrue(Models.ready(context,true));File file=new File(context.getCacheDir(),"synthetic-player.mp4");
        Files.write(file.toPath(),AccuracyBenchmarkTest.read(instrumentation.getContext().getAssets().open("player.mp4")));
        VideoSession.clear();
        PlayerActivity activity=(PlayerActivity)instrumentation.startActivitySync(new Intent(context,PlayerActivity.class).setData(Uri.fromFile(file)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TASK));
        try {
            long deadline=SystemClock.elapsedRealtime()+10000;while(!VideoSession.preparing&&SystemClock.elapsedRealtime()<deadline)Thread.sleep(50);
            assertTrue(VideoSession.preparing);
            context.startService(new Intent(context,PreparationService.class).setAction("STOP"));
            deadline=SystemClock.elapsedRealtime()+10000;while(VideoSession.preparing&&SystemClock.elapsedRealtime()<deadline)Thread.sleep(50);
            assertFalse(VideoSession.preparing);Thread.sleep(1500);assertFalse(VideoSession.ready);assertTrue(VideoSession.cues.isEmpty());
        } finally {instrumentation.runOnMainSync(activity::finish);}
    }
    private <T extends View>T find(View view,Class<T> type) {
        if(type.isInstance(view))return type.cast(view);
        if(view instanceof ViewGroup group)for(int i=0;i<group.getChildCount();i++){T result=find(group.getChildAt(i),type);if(result!=null)return result;}
        return null;
    }
}
