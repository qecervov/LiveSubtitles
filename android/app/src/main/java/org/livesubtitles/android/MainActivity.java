package org.livesubtitles.android;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.*;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.*;
import android.provider.Settings;
import android.view.*;
import android.widget.*;
import java.util.*;

public final class MainActivity extends Activity {
    private static final int AUDIO = 101, CAPTURE = 102, VIDEO = 103;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final List<AppEntry> apps = new ArrayList<>();
    private static final String[] CODES = {"en", "auto", "ru", "de", "fr", "es", "it", "pt", "uk", "ja", "ko", "zh"};
    private TextView status, modelsLabel, permissionLabel, fontLabel;
    private Button download, start, stop, player;
    private TextView sample;
    private LinearLayout appearance;
    private Button styleButton, overlayPermission;
    private ProgressBar progress;
    private Spinner appPicker, language;
    private CheckBox original, accuracy;
    private int fastLanguageIndex;
    private SeekBar fontSize;
    private SharedPreferences prefs;
    private AppEntry selected;
    private boolean resumed;
    private final Runnable update = new Runnable() {
        @Override public void run() { refresh(); if (resumed) ui.postDelayed(this, 500); }
    };
    private static final class AppEntry {
        final String label, packageName; final int uid;
        AppEntry(String label, String packageName, int uid) { this.label = label; this.packageName = packageName; this.uid = uid; }
        @Override public String toString() { return label; }
    }

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        prefs = getSharedPreferences("settings", MODE_PRIVATE);
        if (Models.ready(this) && !State.capturing && !State.downloading && State.status.equals("Подготовьте модели и выберите приложение с видео.")) State.status = "Модели готовы. Выберите приложение с видео.";
        ScrollView scroll = new ScrollView(this); scroll.setFillViewport(true); scroll.setBackgroundColor(0xFF18191C);
        FrameLayout windowContent = new FrameLayout(this); windowContent.setBackgroundColor(0xFF18191C);
        LinearLayout shell = new LinearLayout(this) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                int width = Math.min(dp(620), MeasureSpec.getSize(widthSpec));
                super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), heightSpec);
            }
        };
        shell.setOrientation(LinearLayout.VERTICAL);
        shell.setGravity(Gravity.CENTER_HORIZONTAL);
        windowContent.addView(shell, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER_HORIZONTAL));
        shell.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout page = new LinearLayout(this); page.setOrientation(LinearLayout.VERTICAL); page.setPadding(dp(18), dp(18), dp(18), dp(24)); scroll.addView(page);
        windowContent.setOnApplyWindowInsetsListener((view, insets) -> {
            int left, top, right, bottom;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
                left = bars.left; top = bars.top; right = bars.right; bottom = bars.bottom;
            } else {
                left = insets.getSystemWindowInsetLeft(); top = insets.getSystemWindowInsetTop(); right = insets.getSystemWindowInsetRight(); bottom = insets.getSystemWindowInsetBottom();
            }
            view.setPadding(left, top, right, bottom); return insets;
        });
        TextView title = text("CC  LiveSubtitles", 23, Color.WHITE);
        android.text.SpannableString logo = new android.text.SpannableString("CC  LiveSubtitles");
        logo.setSpan(new android.text.style.ForegroundColorSpan(0xFFFFCA70),0,2,0);
        title.setText(logo); title.setTypeface(null, Typeface.BOLD); page.addView(title);
        status = text(State.status, 14, 0xFFDFE1E6);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(page, status, 8, 16);
        player = button("Открыть видеофайл", false);
        add(page, player, 0, 14);
        section(page, "Звук приложения");
        appPicker = picker();
        appPicker.setContentDescription("Приложение с видео");
        loadApps(); add(page, appPicker, 0, 0);
        if (saved != null) {
            String pending = saved.getString("pendingPackage");
            for (AppEntry entry : apps) if (entry.uid >= 0 && entry.packageName.equals(pending)) selected = entry;
        }
        TextView refreshApps = text("Обновить список", 14, 0xFFFFCA70);
        refreshApps.setGravity(Gravity.CENTER_VERTICAL); refreshApps.setMinimumHeight(dp(48));
        refreshApps.setFocusable(true); refreshApps.setOnClickListener(v -> { saveSettings(); loadApps(); });
        page.addView(refreshApps);
        accuracy = new CheckBox(this); accuracy.setText("Точный режим для английского"); accuracy.setMinHeight(dp(48));
        accuracy.setTextColor(Color.WHITE); accuracy.setChecked(prefs.getBoolean("accurate", true)); page.addView(accuracy);
        page.addView(text("Выключите для других языков и более быстрого отклика.", 12, 0xFFC4C6CC));
        
        modelsLabel = text("Для первого запуска потребуется около 230 МБ загрузки и 700 МБ свободного места. После установки модели работают без сети.", 13, 0xFFC4C6CC); page.addView(modelsLabel);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal); progress.setMax(100); progress.setProgressTintList(ColorStateList.valueOf(0xFFFFCA70)); add(page, progress, 8, 6);
        download = button("Скачать модели", true); download.setOnClickListener(v -> {
            if (State.downloading) startService(new Intent(this, DownloadService.class).setAction("STOP"));
            else startForegroundService(new Intent(this, DownloadService.class).putExtra("accurate", accuracy.isChecked()));
        });

        section(page, "Язык речи → русский");
        language = picker();
        language.setContentDescription("Язык речи");
        String[] labels = {"Английский", "Определять автоматически", "Русский", "Немецкий", "Французский", "Испанский", "Итальянский", "Португальский", "Украинский", "Японский", "Корейский", "Китайский"};
        language.setAdapter(pickerItems(language, Arrays.asList(labels)));
        String source = prefs.getString("language", "en"); for (int i = 0; i < CODES.length; i++) if (CODES[i].equals(source)) language.setSelection(i);
        fastLanguageIndex = language.getSelectedItemPosition();
        if (accuracy.isChecked()) language.setSelection(0);
        accuracy.setOnCheckedChangeListener((button, checked) -> {
            if (checked) { fastLanguageIndex = language.getSelectedItemPosition(); language.setSelection(0); }
            else language.setSelection(fastLanguageIndex);
            saveSettings(); refresh();
        });
        add(page, language, 4, 4);
        TextView languageHint = text("", 13, 0xFFC4C6CC);
        add(page, languageHint, 0, 12);
        language.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int index, long id) {
                String code = CODES[index];
                languageHint.setText(code.equals("ru") ? "Субтитры без перевода."
                    : code.equals("en") ? "Перевод на русский." : "Перевод на русский через английский.");
                if (!accuracy.isChecked()) prefs.edit().putString("language", code).apply();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });
        styleButton = button("Вид субтитров", false);
        add(page, styleButton, 2, 10);
        appearance = new LinearLayout(this); appearance.setOrientation(LinearLayout.VERTICAL);
        appearance.setVisibility(saved != null && saved.getBoolean("showStyle") ? View.VISIBLE : View.GONE);
        add(page, appearance, 0, 10);
        if (appearance.getVisibility() == View.VISIBLE) styleButton.setText("Скрыть настройки текста");
        styleButton.setOnClickListener(v -> {
            boolean show = appearance.getVisibility() != View.VISIBLE;
            appearance.setVisibility(show ? View.VISIBLE : View.GONE);
            if (show) scroll.post(() -> scroll.smoothScrollTo(0, styleButton.getTop()));
            styleButton.setText(show ? "Скрыть настройки текста" : "Вид субтитров");
        });
        sample = new CaptionView(this, 24);
        sample.setText("Так выглядит перевод");
        sample.setBackground(background(0xFF292B30, 12));
        sample.setMinimumHeight(dp(84));
        add(appearance, sample, 2, 6);
        original = new CheckBox(this); original.setText("Показывать распознанный текст"); original.setTextColor(0xFFDCE6F3); original.setTextSize(14); original.setMinHeight(dp(48)); original.setChecked(prefs.getBoolean("original", false)); appearance.addView(original);
        appearance.addView(text("Для других языков распознанный текст будет промежуточным английским переводом.", 11, 0xFFBBC0C9));
        fontLabel = text("", 13, 0xFFC4C6CC); add(appearance, fontLabel, 13, 0);
        fontSize = new SeekBar(this); fontSize.setMinimumHeight(dp(48)); fontSize.setContentDescription("Размер субтитров"); fontSize.setMax(18); fontSize.setProgress(Math.max(0, Math.min(18, prefs.getInt("font", 24) - 18)));
        sample.setTextSize(fontSize.getProgress()+18); fontLabel.setText("Размер субтитров: " + (fontSize.getProgress() + 18));
        fontSize.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar bar, int value, boolean user) { sample.setTextSize(value+18); fontLabel.setText("Размер субтитров: " + (value + 18)); }
            public void onStartTrackingTouch(SeekBar bar) { }
            public void onStopTrackingTouch(SeekBar bar) { saveSettings(); }
        }); add(appearance, fontSize, 0, 12);
        permissionLabel = text("", 12, 0xFFC4C6CC); page.addView(permissionLabel);
        overlayPermission = button("Разрешить показ поверх окон", false);
        overlayPermission.setOnClickListener(v -> openOverlaySettings()); add(page, overlayPermission, 7, 14);
        LinearLayout buttons = new LinearLayout(this); start = button("Начать перевод", true); stop = button("Стоп", false);
        buttons.setBackgroundColor(0xFF212226);
        buttons.setPadding(dp(16),dp(10),dp(16),dp(10));
        buttons.addView(download, new LinearLayout.LayoutParams(0, -2, 1));
        buttons.addView(start, new LinearLayout.LayoutParams(0, -2, 1));
        buttons.addView(stop, new LinearLayout.LayoutParams(0, -2, 1));
        shell.addView(buttons, new LinearLayout.LayoutParams(-1,-2));
        stop.setText("Остановить перевод");
        stop.setVisibility(View.GONE);
        start.setOnClickListener(v -> begin()); stop.setOnClickListener(v -> startService(new Intent(this, CaptureService.class).setAction("STOP")));
        add(page, text("Звук остаётся на устройстве. Некоторые приложения запрещают захват. Перетащите субтитры, чтобы изменить высоту. Коснитесь текста для остановки или сброса после перемотки.", 13, 0xFFBBC0C9), 2, 18);
        player.setOnClickListener(v -> {
            if (VideoSession.preparing && VideoSession.uri != null) {
                startActivity(new Intent(this, PlayerActivity.class).setData(VideoSession.uri)); return;
            }
            if (!Models.ready(this, true)) { accuracy.setChecked(true); toast("Сначала скачайте точную модель кнопкой внизу."); return; }
            Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("video/*").addCategory(Intent.CATEGORY_OPENABLE);
            pick.putExtra(Intent.EXTRA_LOCAL_ONLY, true); startActivityForResult(pick, VIDEO);
        });
        section(page, "О проекте");
        page.addView(text("0.2.2 Android alpha · Локальная обработка\nПриложение не сохраняет аудио и историю субтитров. Хранятся модели и настройки. При загрузке моделей используются внешние хранилища; звук им не передаётся.", 12, 0xFFC4C6CC));
        LinearLayout links = new LinearLayout(this);
        Button telegram = button("Telegram", false), github = button("GitHub", false);
        telegram.setOnClickListener(v -> open("https://t.me/qecervov")); github.setOnClickListener(v -> open("https://github.com/qecervov/LiveSubtitles"));
        links.addView(telegram, new LinearLayout.LayoutParams(0, dp(48), 1)); LinearLayout.LayoutParams next = new LinearLayout.LayoutParams(0, dp(48), 1); next.leftMargin = dp(10); links.addView(github, next); add(page, links, 10, 0);
        TextView licenses = text("Лицензии и сторонние компоненты", 12, 0xFFFFCA70); licenses.setPadding(0, dp(12), 0, dp(8)); licenses.setOnClickListener(v -> showLicenses()); page.addView(licenses);
        refresh();
        setContentView(windowContent);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putBoolean("showStyle", appearance.getVisibility() == View.VISIBLE);
        if (selected != null) state.putString("pendingPackage", selected.packageName);
        super.onSaveInstanceState(state);
    }

    private Spinner picker() {
        Spinner spinner = new Spinner(this, Spinner.MODE_DROPDOWN);
        spinner.setMinimumHeight(dp(48));
        spinner.setDropDownWidth(ViewGroup.LayoutParams.MATCH_PARENT);
        spinner.setPopupBackgroundDrawable(background(0xFF282B31, 12));
        return spinner;
    }

    private <T> ArrayAdapter<T> pickerItems(Spinner picker, List<T> items) {
        return new ArrayAdapter<T>(this, android.R.layout.simple_spinner_item, items) {
            @Override public View getView(int position, View recycled, ViewGroup parent) {
                TextView label = (TextView) super.getView(position, recycled, parent);
                label.setSingleLine(false);
                label.setEllipsize(null);
                label.setMinHeight(dp(48));
                label.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                label.setPadding(dp(10), dp(6), dp(10), dp(6));
                label.setTextColor(new ColorStateList(new int[][]{{-android.R.attr.state_enabled}, {}},
                    new int[]{0xFFB6B8C0, Color.WHITE}));
                return label;
            }
            @Override public View getDropDownView(int position, View recycled, ViewGroup parent) {
                TextView row = (TextView) getView(position, recycled, parent);
                boolean selected = position == picker.getSelectedItemPosition();
                row.setTextColor(selected ? 0xFFFFCA70 : Color.WHITE);
                row.setTypeface(null, selected ? Typeface.BOLD : Typeface.NORMAL);
                android.graphics.drawable.StateListDrawable surface = new android.graphics.drawable.StateListDrawable();
                surface.addState(new int[]{android.R.attr.state_pressed}, background(0xFF545962, 8));
                surface.addState(new int[]{android.R.attr.state_hovered}, background(0xFF41454E, 8));
                surface.addState(new int[]{android.R.attr.state_selected}, background(0xFF41454E, 8));
                surface.addState(new int[]{}, background(selected ? 0xFF483C2B : Color.TRANSPARENT, 8));
                row.setBackground(surface);
                return row;
            }
        };
    }

    private void loadApps() {
        apps.clear(); apps.add(new AppEntry("Выберите приложение…", "", -1));
        Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        Map<String, AppEntry> unique = new HashMap<>();
        for (ResolveInfo info : getPackageManager().queryIntentActivities(launcher, 0)) {
            ApplicationInfo app = info.activityInfo.applicationInfo;
            if (!app.packageName.equals(getPackageName())) unique.put(app.packageName, new AppEntry(app.loadLabel(getPackageManager()).toString(), app.packageName, app.uid));
        }
        List<AppEntry> sorted = new ArrayList<>(unique.values()); sorted.sort(Comparator.comparing(a -> a.label.toLowerCase(Locale.ROOT))); apps.addAll(sorted);
        appPicker.setAdapter(pickerItems(appPicker, apps));
        String previous = prefs.getString("package", ""); for (int i = 0; i < apps.size(); i++) if (apps.get(i).packageName.equals(previous)) appPicker.setSelection(i);
    }
    private void refresh() {
        if (status == null) return;
        if (!android.text.TextUtils.equals(status.getText(), State.status)) status.setText(State.status);
        
        stop.setVisibility(State.capturing ? View.VISIBLE : View.GONE);
        boolean ready = Models.ready(this, accuracy.isChecked());
        modelsLabel.setText(ready ? "Модель готова · Можно без интернета" : Models.ready(this) ? "Для точного режима нужно скачать ещё около 61 МБ. Потребуется около 160 МБ свободного места." : "Для первого запуска скачайте модели. Быстрый режим занимает 230 МБ, точный — около 291 МБ.");
        download.setText(State.downloading ? "Отменить загрузку" : ready ? "Модели установлены" : Models.ready(this) ? "Скачать точную модель" : "Скачать модели");
        boolean installing = (!ready || State.downloading) && !State.capturing;
        start.setVisibility(!State.capturing && !installing ? View.VISIBLE : View.GONE);
        download.setVisibility(installing ? View.VISIBLE : View.GONE);
        download.setEnabled(!State.capturing && !PreparationService.running && (!ready || State.downloading));
        progress.setVisibility(State.downloading ? View.VISIBLE : View.GONE); progress.setProgress(Math.max(0, State.downloadProgress));
        start.setEnabled(ready && !State.downloading && !State.capturing && !PreparationService.running); stop.setEnabled(State.capturing);
        appPicker.setEnabled(!State.capturing); language.setEnabled(!State.capturing && !accuracy.isChecked()); original.setEnabled(!State.capturing); fontSize.setEnabled(!State.capturing);
        accuracy.setEnabled(!State.capturing && !State.downloading && !PreparationService.running);
        player.setEnabled(!State.capturing && !State.downloading && (!PreparationService.running || VideoSession.preparing));
        player.setText(VideoSession.preparing ? "Вернуться к подготовке" : "Открыть видеофайл");
        boolean permitted = Settings.canDrawOverlays(this);
        overlayPermission.setVisibility(permitted ? View.GONE : View.VISIBLE);
        permissionLabel.setText(permitted ? "✓ Показ поверх приложений разрешён" : "Для субтитров потребуется разрешение на показ поверх приложений.");
    }
    private void saveSettings() {
        if (language == null || fontSize == null) return;
        SharedPreferences.Editor editor = prefs.edit().putBoolean("accurate", accuracy.isChecked()).putBoolean("original", original.isChecked()).putInt("font", fontSize.getProgress() + 18);
        if (!accuracy.isChecked()) editor.putString("language", CODES[language.getSelectedItemPosition()]);
        int selectedIndex = appPicker.getSelectedItemPosition(); if (selectedIndex > 0 && selectedIndex < apps.size()) editor.putString("package", apps.get(selectedIndex).packageName);
        editor.apply();
    }
    private void openOverlaySettings() {
        try {
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())));
        } catch (ActivityNotFoundException | SecurityException unavailable) {
            toast("В настройках Android разрешите LiveSubtitles показ поверх других приложений.");
        }
    }
    private void begin() {
        int index = appPicker.getSelectedItemPosition();
        if (index <= 0 || index >= apps.size()) { toast("Выберите приложение с видео."); return; }
        if (!Models.ready(this, accuracy.isChecked())) { toast("Сначала скачайте модели выбранного режима."); return; }
        if (!Settings.canDrawOverlays(this)) { openOverlaySettings(); toast("Разрешите показ поверх окон, затем нажмите «Начать» ещё раз."); return; }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            if (Build.VERSION.SDK_INT >= 33) requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS}, AUDIO);
            else requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, AUDIO);
            return;
        }
        selected = apps.get(index); saveSettings();
        MediaProjectionManager manager = getSystemService(MediaProjectionManager.class);
        if (Build.VERSION.SDK_INT >= 34) startActivityForResult(manager.createScreenCaptureIntent(android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay()), CAPTURE);
        else startActivityForResult(manager.createScreenCaptureIntent(), CAPTURE);
    }
    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code == AUDIO) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) begin();
            else toast("Без разрешения на аудио захват звука недоступен.");
        }
    }
    @Override protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code == VIDEO) {
            if (result == RESULT_OK && data != null && data.getData() != null) {
                Intent open = new Intent(this, PlayerActivity.class).setData(data.getData()).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivity(open);
            }
            return;
        }
        if (code != CAPTURE) return;
        AppEntry target = selected;
        selected = null;
        if (result != RESULT_OK || data == null || target == null) { toast("Захват отменён."); return; }
        Intent service = new Intent(this, CaptureService.class).putExtra("consent", data).putExtra("result", result)
            .putExtra("uid", target.uid).putExtra("package", target.packageName).putExtra("language", CODES[language.getSelectedItemPosition()])
            .putExtra("original", original.isChecked()).putExtra("font", fontSize.getProgress() + 18).putExtra("accurate", accuracy.isChecked());
        try { startForegroundService(service); }
        catch (SecurityException | IllegalStateException denied) {
            toast("Android не разрешил запуск. Откройте приложение и повторите захват."); return;
        }
        Intent launch = getPackageManager().getLaunchIntentForPackage(target.packageName);
        if (launch != null) { try { startActivity(launch); } catch (ActivityNotFoundException ignored) { } }
    }
    @Override protected void onResume() { super.onResume(); resumed = true; ui.removeCallbacks(update); ui.post(update); }
    @Override protected void onPause() { saveSettings(); resumed = false; ui.removeCallbacks(update); super.onPause(); }
    private void open(String url) { try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); } catch (ActivityNotFoundException ignored) { toast("Не найден браузер для ссылки."); } }
    private void showLicenses() {
        try (java.io.InputStream input = getAssets().open("third-party-licenses.txt")) {
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream(); byte[] buffer = new byte[8192]; int count;
            while ((count = input.read(buffer)) != -1) bytes.write(buffer, 0, count);
            TextView content = text(new String(bytes.toByteArray(), java.nio.charset.StandardCharsets.UTF_8), 12, 0xFFDCE6F3); content.setPadding(dp(16), dp(8), dp(16), dp(8)); content.setTextIsSelectable(true);
            ScrollView view = new ScrollView(this); view.addView(content); new AlertDialog.Builder(this).setTitle("Лицензии").setView(view).setPositiveButton("Закрыть", null).show();
        } catch (java.io.IOException ignored) { toast("Файл лицензий недоступен."); }
    }
    private void toast(String value) { Toast.makeText(this, value, Toast.LENGTH_LONG).show(); }
    private int dp(int value) { return (int) (getResources().getDisplayMetrics().density * value + .5f); }
    private TextView text(String value, int size, int color) { TextView view = new TextView(this); view.setText(value); view.setTextSize(size); view.setTextColor(color); return view; }
    private void section(LinearLayout page, String title) { TextView label = text(title, 16, Color.WHITE); label.setTypeface(null, Typeface.BOLD); add(page, label, 4, 8); }
    private Button button(String title, boolean primary) {
        Button view = new Button(this); view.setText(title); view.setAllCaps(false); view.setTextSize(15); view.setMinHeight(dp(52)); view.setTypeface(null,Typeface.BOLD); view.setTextColor(primary ? 0xFF241A0D : 0xFFDCE6F3); view.setBackgroundTintList(null);
        int fill = primary ? 0xFFFFCA70 : 0xFF303238;
        view.setBackground(new android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(0x35FFFFFF),
            background(fill,12),null));
        view.setTextColor(new ColorStateList(new int[][]{new int[]{-android.R.attr.state_enabled},new int[]{}},
            new int[]{0xFFB6B8C0, primary ? 0xFF241A0D : Color.WHITE}));
        view.setBackgroundTintList(new ColorStateList(new int[][]{new int[]{-android.R.attr.state_enabled},new int[]{}},
            new int[]{0xFF36373C,fill})); return view;
    }
    private GradientDrawable background(int color, int radius) { GradientDrawable shape = new GradientDrawable(); shape.setColor(color); shape.setCornerRadius(dp(radius)); return shape; }
    private void add(LinearLayout page, View child, int above, int below) { LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2); params.topMargin = dp(above); params.bottomMargin = dp(below); page.addView(child, params); }
}
