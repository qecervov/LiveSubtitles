package org.livesubtitles.android;

import android.app.Activity;
import android.content.*;
import android.graphics.Color;
import android.net.Uri;
import android.os.*;
import android.view.*;
import android.widget.*;
import java.util.Collections;

public final class PlayerActivity extends Activity {
    private final Handler ui = new Handler(Looper.getMainLooper());
    private VideoView video;
    private CaptionView caption, original;
    private TextView status;
    private Button action;
    private LinearLayout preparation;
    private ProgressBar progress;
    private Uri selected;
    private boolean loaded, resumed, showOriginal, playbackError, ended;
    private int resumePosition;
    private SubtitleTimeline timeline = new SubtitleTimeline(Collections.emptyList());
    private final Runnable update = new Runnable() {
        @Override public void run() {
            refresh(); if (resumed) ui.postDelayed(this, loaded ? 100 : 300);
        }
    };
    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        selected = getIntent().getData();
        if (selected == null || !("content".equals(selected.getScheme()) || "file".equals(selected.getScheme()))) { finish(); return; }
        showOriginal = getSharedPreferences("settings", MODE_PRIVATE).getBoolean("original", false);
        FrameLayout page = new FrameLayout(this); page.setBackgroundColor(Color.BLACK);
        video = new VideoView(this); page.addView(video, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        MediaController controls = new MediaController(this); controls.setAnchorView(video); video.setMediaController(controls);
        LinearLayout captions = new LinearLayout(this); captions.setOrientation(LinearLayout.VERTICAL); captions.setGravity(Gravity.CENTER);
        captions.setPadding(dp(16), 0, dp(16), dp(12)); captions.setClickable(false);
        int size = getSharedPreferences("settings", MODE_PRIVATE).getInt("font", 24);
        caption = new CaptionView(this, size); caption.setMaxLines(4); caption.setContentDescription("Субтитры видеофайла"); captions.addView(caption);
        original = new CaptionView(this, Math.max(12, size * .65f)); original.setMaxLines(2); captions.addView(original);
        FrameLayout.LayoutParams position = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM); position.bottomMargin = dp(48); page.addView(captions, position);
        preparation = new LinearLayout(this); preparation.setOrientation(LinearLayout.VERTICAL); preparation.setGravity(Gravity.CENTER);
        preparation.setBackgroundColor(0xE6000000); preparation.setPadding(dp(24), dp(24), dp(24), dp(24));
        status = new TextView(this); status.setTextColor(Color.WHITE); status.setTextSize(18); status.setGravity(Gravity.CENTER); preparation.addView(status);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal); progress.setMax(100);
        preparation.addView(progress, new LinearLayout.LayoutParams(-1, dp(12)));
        action = new Button(this); action.setAllCaps(false); action.setMinHeight(dp(52)); action.setTextColor(0xFF241A0D);
        action.setBackgroundTintList(android.content.res.ColorStateList.valueOf(0xFFFFCA70)); preparation.addView(action);
        action.setOnClickListener(v -> {
            if (VideoSession.preparing) startService(new Intent(this, PreparationService.class).setAction("STOP"));
            else if (VideoSession.ready) { preparation.setVisibility(View.GONE); video.start(); }
            else startPreparation();
        });
        Button back = new Button(this); back.setAllCaps(false); back.setMinHeight(dp(48)); back.setTextColor(Color.WHITE);
        back.setBackgroundTintList(android.content.res.ColorStateList.valueOf(0xFF303238)); back.setText("Назад"); back.setOnClickListener(v -> finish()); preparation.addView(back);
        page.addView(preparation, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));
        setContentView(page);
        video.setOnPreparedListener(player -> {
            video.seekTo(resumePosition);
            status.setText(VideoSession.cues.isEmpty() ? "Речь не распознана. Можно посмотреть видео без субтитров." : "Субтитры готовы. Можно смотреть.");
            action.setText("Смотреть"); action.setEnabled(true);
        });
        video.setOnCompletionListener(player -> { ended = true; caption.setText(""); original.setText(""); });
        video.setOnErrorListener((player, what, extra) -> {
            playbackError = true; loaded = false; preparation.setVisibility(View.VISIBLE); progress.setVisibility(View.GONE);
            status.setText("Не удалось воспроизвести видео. Формат может не поддерживаться устройством."); action.setVisibility(View.GONE); return true;
        });
        if (!selected.equals(VideoSession.uri) || (!VideoSession.preparing && !VideoSession.ready)) startPreparation();
    }
    private void startPreparation() {
        if (PreparationService.running) { status.setText("Дождитесь остановки предыдущей подготовки."); return; }
        if (!Models.ready(this, true)) { status.setText("Вернитесь в LiveSubtitles и скачайте точную модель."); action.setEnabled(false); return; }
        loaded = false; video.stopPlayback(); caption.setText(""); original.setText("");
        preparation.setVisibility(View.VISIBLE); action.setVisibility(View.VISIBLE); action.setEnabled(true);
        status.setText("Подготавливаю субтитры. Ролик будет доступен после обработки.");
        startForegroundService(new Intent(this, PreparationService.class).setData(selected).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
    }
    private void refresh() {
        if (selected == null || !selected.equals(VideoSession.uri)) return;
        if (VideoSession.preparing) {
            progress.setVisibility(View.VISIBLE); progress.setProgress(VideoSession.progress);
            status.setText("Подготовка субтитров: " + VideoSession.progress + "%\nОбработка выполняется на устройстве."); action.setText("Остановить подготовку");
            if (!VideoSession.error.isEmpty()) { status.setText(VideoSession.error); action.setEnabled(false); }
        } else if (VideoSession.ready) {
            if (playbackError) return;
            if (!loaded) {
                loaded = true; timeline = new SubtitleTimeline(VideoSession.cues); progress.setVisibility(View.GONE);
                action.setText("Загружаю видео…"); action.setEnabled(false);
                status.setText(VideoSession.cues.isEmpty() ? "Речь не распознана. Видео можно посмотреть без субтитров." : "Субтитры готовы. Загружаю видео…");
                video.setVideoURI(selected);
            }
            if (video.isPlaying() || video.getCurrentPosition() < video.getDuration() - 500) ended = false;
            SubtitleCue cue = ended ? null : timeline.at(video.getCurrentPosition());
            caption.setText(cue == null ? "" : cue.text());
            original.setText(cue == null || !showOriginal ? "" : cue.original());
        } else {
            progress.setVisibility(View.GONE); status.setText(VideoSession.error.isEmpty() ? "Подготовка остановлена." : VideoSession.error);
            action.setText("Подготовить заново"); action.setEnabled(!PreparationService.running);
        }
    }
    @Override protected void onResume() { super.onResume(); resumed = true; ui.removeCallbacks(update); ui.post(update); }
    @Override protected void onPause() {
        resumed = false; ui.removeCallbacks(update);
        if (video != null) { resumePosition = video.getCurrentPosition(); video.pause(); } super.onPause();
    }
    @Override protected void onDestroy() {
        ui.removeCallbacksAndMessages(null); if (video != null) video.stopPlayback();
        if (isFinishing()) {
            if (VideoSession.preparing) startService(new Intent(this, PreparationService.class).setAction("STOP"));
            VideoSession.clear();
        }
        super.onDestroy();
    }
    private int dp(int value) { return (int) (value * getResources().getDisplayMetrics().density + .5f); }
}
