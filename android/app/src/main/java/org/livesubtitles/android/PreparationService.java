package org.livesubtitles.android;

import android.app.*;
import android.content.*;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.*;
import java.util.concurrent.atomic.AtomicBoolean;

public final class PreparationService extends Service {
    static volatile boolean running;
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private final Object guard = new Object();
    private long engine, session;
    private Thread worker;
    @Override public void onCreate() { super.onCreate(); Notifications.channel(this); }
    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || "STOP".equals(intent.getAction())) { stopPreparation(); return START_NOT_STICKY; }
        if (worker != null) return START_NOT_STICKY;
        Uri uri = intent.getData();
        if (uri == null || !("content".equals(uri.getScheme()) || "file".equals(uri.getScheme()))) { stopSelf(); return START_NOT_STICKY; }
        session = VideoSession.begin(uri);
        try {
            if (!Models.ready(this, true)) throw new IllegalStateException("Сначала скачайте точную модель.");
            if (State.capturing || State.downloading) throw new IllegalStateException("Остановите живой перевод и дождитесь загрузки моделей.");
            int type = Build.VERSION.SDK_INT >= 35 ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING : ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC;
            startForeground(3, Notifications.make(this, "Подготовка субтитров видеофайла", PreparationService.class, "STOP", 0), type);
        } catch (Exception error) { VideoSession.failed(session, error.getMessage()); stopSelf(); return START_NOT_STICKY; }
        worker = new Thread(() -> {
            try {
                java.util.List<SubtitleCue> result = FileSubtitlePreparer.prepare(this, uri, cancelled, value -> {
                    if (cancelled.get() || !VideoSession.current(session) || VideoSession.progress == value) return;
                    VideoSession.progress = value;
                    getSystemService(NotificationManager.class).notify(3, Notifications.make(this, "Подготовка субтитров: " + value + "%", PreparationService.class, "STOP", value));
                }, value -> { synchronized (guard) { engine = value; if (cancelled.get() && engine != 0) NativeEngine.cancel(engine); } });
                if (!cancelled.get()) VideoSession.complete(session, result);
            } catch (Throwable error) {
                VideoSession.failed(session, cancelled.get() ? "Подготовка остановлена." : error instanceof java.io.IOException ? error.getMessage() : "Не удалось подготовить этот файл. Попробуйте другой ролик или проверьте модели.");
            } finally { running = false; stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); }
        }, "prepare-local-video");
        running = true; worker.start(); return START_NOT_STICKY;
    }
    private void stopPreparation() {
        cancelled.set(true);
        synchronized (guard) { if (engine != 0) NativeEngine.cancel(engine); }
        if (worker != null) worker.interrupt();
        if (worker == null) { VideoSession.failed(session, "Подготовка остановлена."); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); }
        else if (VideoSession.current(session)) VideoSession.error = "Останавливаю подготовку…";
    }
    @Override public void onTimeout(int startId, int type) {
        stopPreparation(); VideoSession.failed(session, "Android ограничил время фоновой подготовки.");
        stopForeground(STOP_FOREGROUND_REMOVE); stopSelf();
    }
    @Override public void onDestroy() {
        cancelled.set(true); synchronized (guard) { if (engine != 0) NativeEngine.cancel(engine); }
        if (worker != null) worker.interrupt(); super.onDestroy();
    }
    @Override public IBinder onBind(Intent intent) { return null; }
}
