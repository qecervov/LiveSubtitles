using System;
using System.Collections.Generic;
using System.ComponentModel;
using System.IO;
using System.Linq;
using System.Net.Http;
using System.Runtime.InteropServices;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Interop;
using System.Windows.Media;
using System.Windows.Threading;

namespace LiveSubtitles;

public partial class MainWindow : Window
{
    private sealed record Choice(string Code, string Name);
    private static readonly Choice[] Languages =
    [
        new("ru", "Русский"), new("en", "Английский"), new("de", "Немецкий"),
        new("fr", "Французский"), new("es", "Испанский"), new("uk", "Украинский"),
    ];
    private static readonly Brush Green = new SolidColorBrush(Color.FromRgb(130, 219, 176));
    private static readonly Brush Gray = new SolidColorBrush(Color.FromRgb(135, 144, 160));

    private sealed class SourceRow(AudioSource source) : INotifyPropertyChanged
    {
        public AudioSource Value { get; private set; } = source;
        public string Icon => Value.BrowserId is null ? "\uE7F4" : "\uE774";
        public string Title => Value.Title;
        public string Detail => Value.Detail;
        public float Peak => Value.Peak;
        public event PropertyChangedEventHandler? PropertyChanged;
        public void Update(AudioSource updated)
        {
            if (Value == updated) return;
            Value = updated;
            PropertyChanged?.Invoke(this, new PropertyChangedEventArgs(null));
        }
    }

    private readonly LocalEngine engine = new();
    private readonly CaptionWindow caption = new();
    private readonly DispatcherTimer refresh = new() { Interval = TimeSpan.FromSeconds(1) };
    private Preferences preferences = Preferences.Read();
    private SourceRow[] rows = [];
    private bool refreshing, modelReady, closed, busy, replacing, engineFailed;
    private string? pendingPair;
    private DateTime pairingDeadline;
    private string? pinned;
    private string? focusedBrowserTab;
    private AudioSource? translatingBrowser;
    private CancellationTokenSource? capture;

    public MainWindow()
    {
        InitializeComponent();
        MaxHeight = Math.Max(MinHeight, SystemParameters.WorkArea.Height);
        MaxWidth = Math.Max(MinWidth, SystemParameters.WorkArea.Width);
        SourceLanguage.ItemsSource = new[] {new Choice("auto", "Автоматически")}.Concat(Languages)
            .Concat([new("it", "Итальянский"), new("pt", "Португальский"), new("ja", "Японский"),
                new("ko", "Корейский"), new("zh", "Китайский")]);
        TargetLanguage.ItemsSource = Languages;
        Quality.ItemsSource = new[] {new Choice("standard", "Стандартная"), new Choice("accurate", "Повышенная")};
        Preview.Text = "Субтитры";
        Preview.Size = preferences.FontSize;
        UpdateMode();
        Loaded += async (_, _) =>
        {
            StartEngine();
            refresh.Start();
            await Refresh();
        };
        refresh.Tick += async (_, _) => await Refresh();
        SourceInitialized += (_, _) =>
        {
            int enabled = 1;
            DwmSetWindowAttribute(new WindowInteropHelper(this).Handle, 20, ref enabled, sizeof(int));
        };
    }

    private void StartEngine()
    {
        try { engine.Start(); engineFailed = false; Status.Text = ""; }
        catch (Exception ex) { engineFailed = true; Status.Text = ex.Message; }
        UpdateControls();
    }

    private async Task Refresh()
    {
        if (closed || refreshing) return;
        refreshing = true;
        try
        {
            AudioSource[] native = [];
            try { native = await Task.Run(AudioSources.Read); }
            catch (Exception ex) when (ex is COMException or InvalidOperationException)
            { if (string.IsNullOrEmpty(Status.Text)) Status.Text = "Не удалось получить список источников звука."; }

            List<AudioSource> browserSources = [];
            try
            {
                var connection = await engine.Status();
                var health = await engine.Health();
                if (closed) return;
                var browsers = connection.GetProperty("browsers");
                BrowserDot.Fill = browsers.GetArrayLength() > 0 ? Green : Gray;
                BrowserState.Text = "Нет связи с Chrome";
                if (Status.Text == "Подключаю расширение…")
                {
                    if (browsers.GetArrayLength() > 0) Status.Text = "";
                    else if (DateTime.UtcNow > pairingDeadline) Status.Text = "Нет ответа. Повторите подключение в расширении.";
                }
                modelReady = health.GetProperty("ready").GetBoolean();
                var failed = health.GetProperty("error").ValueKind == JsonValueKind.String;
                EngineDot.Fill = modelReady ? Green : Gray;
                EngineState.Text = modelReady ? "Модель готова" : failed ? "Ошибка загрузки модели" : "Подготовка модели";
                if (failed && !busy) Status.Text = health.GetProperty("status").GetString();
                pendingPair = connection.GetProperty("pairNumber").GetString();
                Approve.Visibility = pendingPair is null ? Visibility.Collapsed : Visibility.Visible;
                Approve.Content = pendingPair is null ? "" : $"Подтвердить подключение {pendingPair}";
                translatingBrowser = null;
                foreach (var browser in browsers.EnumerateArray())
                {
                    string id = browser.GetProperty("id").GetString()!;
                    string name = browser.GetProperty("name").GetString()!;
                    var activeTab = browser.GetProperty("active");
                    var phase = browser.TryGetProperty("phase", out var value) ? value.GetString() : null;
                    if (translatingBrowser is null)
                        BrowserState.Text = phase switch
                        {
                            "running" => $"{name} · слушаю вкладку",
                            "starting" => $"{name} · подготовка",
                            "error" => $"{name} · ошибка захвата",
                            _ => $"{name} подключён"
                        };
                    foreach (var tab in browser.GetProperty("sources").EnumerateArray())
                    {
                        int tabId = tab.GetProperty("tabId").GetInt32();
                        bool active = activeTab.ValueKind == JsonValueKind.Number && activeTab.GetInt32() == tabId;
                        var source = new AudioSource($"tab:{id}:{tabId}", tab.GetProperty("title").GetString()!,
                            $"Вкладка {name}", BrowserId: id, TabId: tabId, Peak: active ? .65f : .3f);
                        browserSources.Add(source);
                        if (active) translatingBrowser = source;
                    }
                }
                if (translatingBrowser is not null && capture is null && pinned != translatingBrowser.Id)
                {
                    pinned = translatingBrowser.Id;
                    focusedBrowserTab = null;
                    Status.Text = "";
                }
                else if (pinned?.StartsWith("tab:") == true && translatingBrowser?.Id != pinned)
                {
                    pinned = null;
                    Status.Text = "";
                }
            }
            catch (Exception ex) when (ex is HttpRequestException or IOException or TaskCanceledException or JsonException)
            {
                if (closed) return;
                modelReady = false;
                BrowserDot.Fill = EngineDot.Fill = Gray;
                BrowserState.Text = "Нет связи с Chrome";
                EngineState.Text = "Сервер запускается";
                translatingBrowser = null;
                if (pinned?.StartsWith("tab:") == true) pinned = null;
                Approve.Visibility = Visibility.Collapsed;
                if (engine.Exited || engine.Failure is not null || ex is IOException)
                {
                    engineFailed = true;
                    Status.Text = engine.Failure ?? (ex is IOException ? ex.Message
                        : "Запуск не завершился. Проверьте Python и подключение к интернету.");
                }
                else if (!engineFailed && string.IsNullOrEmpty(Status.Text))
                    Status.Text = "При первом запуске LiveSubtitles скачивает компоненты и модель.";
            }

            if (closed) return;
            if (focusedBrowserTab != null && !browserSources.Any(x => x.Id == focusedBrowserTab))
            {
                focusedBrowserTab = null;
                if (Status.Text?.StartsWith("Нажмите «Начать перевод»") == true) Status.Text = "";
            }
            var connected = browserSources.Count > 0;
            var available = browserSources.Concat(native.Where(item =>
                !connected || !IsBrowserProcess(item.Pid) || item.Id == pinned))
                .OrderBy(item => item.BrowserId is not null ? 0 : 1).ThenBy(item => item.Title).ToList();
            var selected = (Sources.SelectedItem as SourceRow)?.Value;
            if (pinned is not null && selected is not null && selected.Id == pinned && available.All(item => item.Id != pinned))
                available.Insert(0, selected with {Peak = 0});
            UpdateSources(available);
            if (translatingBrowser is not null && pinned == translatingBrowser.Id)
                Sources.SelectedItem = rows.FirstOrDefault(row => row.Value.Id == pinned);
            if (modelReady && Status.Text?.StartsWith("При первом запуске", StringComparison.Ordinal) == true) Status.Text = "";
            UpdateControls();
        }
        finally { refreshing = false; }
    }

    private static bool IsBrowserProcess(int pid)
    {
        try
        {
            using var process = System.Diagnostics.Process.GetProcessById(pid);
            return process.ProcessName is "chrome" or "msedge";
        }
        catch (ArgumentException) { return false; }
    }

    private void UpdateSources(List<AudioSource> available)
    {
        if (rows.Select(row => row.Value.Id).SequenceEqual(available.Select(source => source.Id)))
        {
            for (int i = 0; i < rows.Length; i++) rows[i].Update(available[i]);
        }
        else
        {
            var selected = pinned ?? (Sources.SelectedItem as SourceRow)?.Value.Id;
            replacing = true;
            rows = available.Select(source => new SourceRow(source)).ToArray();
            Sources.ItemsSource = rows;
            Sources.SelectedItem = rows.FirstOrDefault(row => row.Value.Id == selected)
                ?? (pinned is null ? rows.MaxBy(row => row.Value.Peak) : null);
            replacing = false;
        }
        Empty.Visibility = rows.Length == 0 ? Visibility.Visible : Visibility.Collapsed;
    }

    private void UpdateControls()
    {
        bool active = capture is not null || pinned is not null;
        if (!active && Sources.SelectedItem is null && !engineFailed)
        {
            RunButton.Content = "Проверить субтитры";
            RunButton.IsEnabled = !busy;
        }
        else
        {
            RunButton.Content = active ? "Остановить субтитры" : engineFailed ? "Перезапустить распознавание"
            : (Sources.SelectedItem as SourceRow)?.Value.BrowserId is not null ? "Перейти к вкладке" : "Включить субтитры";
        RunButton.IsEnabled = !busy && (active || engineFailed || (modelReady && Sources.SelectedItem is not null));
        }
        Sources.IsEnabled = !active;
        UpdateMode();
        OpenFile.IsEnabled = modelReady && !busy && !active && translatingBrowser is null;
    }

    private void SelectionChanged(object sender, SelectionChangedEventArgs args)
    {
        if (!replacing && RunButton is not null) UpdateControls();
    }

    private async void ApproveClicked(object sender, RoutedEventArgs args)
    {
        if (pendingPair is not { } number) return;
        try
        {
            await engine.Command("/desktop/approve", new {number});
            Approve.Visibility = Visibility.Collapsed;
            pairingDeadline = DateTime.UtcNow.AddSeconds(12);
            Status.Text = "Подключаю расширение…";
        }
        catch (Exception ex) { Status.Text = ex.Message; }
    }

    private async void RunClicked(object sender, RoutedEventArgs args)
    {
        if (capture is not null) { capture.Cancel(); return; }
        if (pinned is not null && translatingBrowser?.Id == pinned)
        {
            try
            {
                await engine.Command("/desktop/chrome", new {action = "stop", id = translatingBrowser.BrowserId,
                    tabId = translatingBrowser.TabId});
                pinned = null;
                Status.Text = "";
            }
            catch (Exception ex) { Status.Text = ex.Message; }
            UpdateControls();
            return;
        }
        if (engineFailed) { StartEngine(); return; }
        if ((Sources.SelectedItem as SourceRow)?.Value is not { } source)
        {
            caption.Display("Так выглядят субтитры", preferences.FontSize, Environment.ProcessId);
            return;
        }
        Status.Text = "";
        if (source.BrowserId is not null)
        {
            busy = true;
            UpdateControls();
            try
            {
                await engine.Command("/desktop/chrome", new {action = "focus", id = source.BrowserId,
                    tabId = source.TabId});
                focusedBrowserTab = source.Id;
                Status.Text = "Нажмите «Начать перевод» в расширении на выбранной вкладке.";
            }
            catch (Exception ex) { Status.Text = ex.Message; }
            finally { busy = false; UpdateControls(); }
            return;
        }

        var cancellation = capture = new CancellationTokenSource();
        pinned = source.Id;
        var chosen = preferences;
        Status.Text = "Подключаю звук выбранного приложения…";
        UpdateControls();
        try
        {
            await engine.Transcribe(source, chosen,
                text => { if (!closed && !cancellation.IsCancellationRequested) Status.Text = text; },
                text => { if (!closed && !cancellation.IsCancellationRequested) caption.Display(text, preferences.FontSize, source.Pid); },
                () => { if (!closed && !cancellation.IsCancellationRequested) Status.Text = "Слушаю выбранное приложение."; },
                cancellation.Token);
            if (!closed) Status.Text = "";
        }
        catch (OperationCanceledException) when (cancellation.IsCancellationRequested)
        { if (!closed) Status.Text = ""; }
        catch (Exception ex) { if (!closed) Status.Text = $"Не удалось продолжить захват. {ex.Message}"; }
        finally
        {
            capture = null;
            pinned = null;
            cancellation.Dispose();
            if (!closed) { caption.Clear(); UpdateControls(); }
        }
    }

    private async void FileClicked(object sender, RoutedEventArgs args)
    {
        try
        {
            busy = true;
            UpdateControls();
            var file = await engine.Command("/desktop/file-ticket", preferences.ForBrowser());
            LocalEngine.Open(file.GetProperty("url").GetString()!);
        }
        catch (Exception ex) { Status.Text = ex.Message; }
        finally { busy = false; UpdateControls(); }
    }

    private void ShowSettings(object sender, RoutedEventArgs args)
    {
        SourceLanguage.SelectedValue = preferences.Source;
        TargetLanguage.SelectedValue = preferences.Language;
        Quality.SelectedValue = preferences.Quality;
        FontSizeSlider.Value = preferences.FontSize;
        BottomSlider.Value = preferences.Bottom;
        Original.IsChecked = preferences.Original;
        Backdrop.IsChecked = preferences.Backdrop;
        SaveError.Visibility = Visibility.Collapsed;
        SettingsScroll.ScrollToTop();
        Home.Visibility = Visibility.Collapsed;
        Settings.Visibility = Visibility.Visible;
    }

    private void CloseSettings(object sender, RoutedEventArgs args)
    {
        Settings.Visibility = Visibility.Collapsed;
        Home.Visibility = Visibility.Visible;
    }

    private void PreviewSizeChanged(object sender, RoutedPropertyChangedEventArgs<double> args)
    {
        if (Preview is null) return;
        Preview.Size = (int)args.NewValue;
        Preview.InvalidateVisual();
    }

    private void SaveSettings(object sender, RoutedEventArgs args)
    {
        var chosen = new Preferences((string?)SourceLanguage.SelectedValue ?? "ru",
            (string?)TargetLanguage.SelectedValue ?? "ru", (string?)Quality.SelectedValue ?? "standard",
            (int)FontSizeSlider.Value, (int)BottomSlider.Value, Original.IsChecked == true, Backdrop.IsChecked == true);
        try { chosen.Save(); }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            SaveError.Text = "Не удалось сохранить настройки. Проверьте доступ к папке приложения и свободное место.";
            SaveError.Visibility = Visibility.Visible;
            return;
        }
        preferences = chosen;
        UpdateMode();
        CloseSettings(sender, args);
    }

    private void UpdateMode()
    {
        if (preferences.Source == "ru" && preferences.Language == "ru")
            Mode.Text = "Русская речь → русские субтитры";
        else
            Mode.Text = $"{SourceLanguageFor(preferences.Source)} → {SourceLanguageFor(preferences.Language)}";
    }

    private string SourceLanguageFor(string code) =>
        ((IEnumerable<Choice>)SourceLanguage.ItemsSource).FirstOrDefault(language => language.Code == code)?.Name ?? code;

    private void HelpClicked(object sender, RoutedEventArgs args)
    {
        MessageBox.Show(this, "В Chrome откройте chrome://extensions и включите «Режим разработчика».\n\n"
            + $"Нажмите «Загрузить распакованное расширение» и выберите:\n{Path.Combine(engine.FindRoot(), "extension")}\n\n"
            + "В меню LiveSubtitles нажмите «Подключить ПК» и подтвердите запрос в этом окне.",
            "Подключение Chrome", MessageBoxButton.OK, MessageBoxImage.Information);
        CloseSettings(sender, args);
    }

    protected override void OnClosed(EventArgs e)
    {
        closed = true;
        refresh.Stop();
        capture?.Cancel();
        caption.Close();
        engine.Dispose();
        base.OnClosed(e);
    }

    [DllImport("dwmapi.dll")]
    private static extern int DwmSetWindowAttribute(IntPtr window, int attribute, ref int value, int size);
}
