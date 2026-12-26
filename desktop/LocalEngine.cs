using System;
using System.Diagnostics;
using System.IO;
using System.Net;
using System.Net.Http;
using System.Net.Http.Json;
using System.Net.WebSockets;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;

namespace LiveSubtitles;

internal sealed class LocalEngine : IDisposable
{
    private readonly string key = Convert.ToHexString(RandomNumberGenerator.GetBytes(32));
    private readonly HttpClient http = new(new HttpClientHandler { UseProxy = false })
    {
        BaseAddress = new Uri("http://127.0.0.1:8765"),
        Timeout = TimeSpan.FromSeconds(2)
    };
    private Process? process;
    private ProcessJob? job;
    public string? Failure { get; private set; }

    public LocalEngine() => http.DefaultRequestHeaders.Add("x-livesubtitles-desktop", key);

    public string FindRoot()
    {
        for (var folder = new DirectoryInfo(AppContext.BaseDirectory); folder is not null; folder = folder.Parent)
            if (File.Exists(Path.Combine(folder.FullName, "server", "app.py"))
                && File.Exists(Path.Combine(folder.FullName, "extension", "manifest.json")))
                return folder.FullName;
        throw new IOException("Распакуйте весь архив в одну папку.");
    }

    public void Start()
    {
        if (process is { HasExited: false }) return;
        process?.Dispose();
        job?.Dispose();
        Failure = null;
        string folder = Path.Combine(FindRoot(), "server");
        string python = Path.Combine(folder, ".venv", "Scripts", "python.exe");
        var info = new ProcessStartInfo
        {
            WorkingDirectory = folder, UseShellExecute = false, CreateNoWindow = true,
            RedirectStandardOutput = true, RedirectStandardError = true,
            StandardOutputEncoding = Encoding.UTF8, StandardErrorEncoding = Encoding.UTF8,
        };
        if (File.Exists(python) && RequirementsMatch(folder))
        {
            info.FileName = python;
            info.ArgumentList.Add(Path.Combine(folder, "app.py"));
        }
        else
        {
            info.FileName = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.System),
                "WindowsPowerShell", "v1.0", "powershell.exe");
            foreach (var arg in new[] {"-NoProfile", "-ExecutionPolicy", "Bypass", "-File", Path.Combine(folder, "start.ps1")})
                info.ArgumentList.Add(arg);
        }
        info.Environment["LIVESUBTITLES_DESKTOP_KEY"] = key;
        info.Environment["LIVESUBTITLES_PREFERENCES"] = Preferences.Location;
        info.Environment["PYTHONUTF8"] = "1";
        info.Environment["PYTHONUNBUFFERED"] = "1";
        job = ProcessJob.Create();
        process = Process.Start(info) ?? throw new IOException("Не удалось запустить распознавание.");
        try { job.Add(process); }
        catch
        {
            if (!process.HasExited) process.Kill(entireProcessTree: true);
            job.Dispose();
            throw;
        }
        process.OutputDataReceived += (_, e) => ReadFailure(e.Data);
        process.ErrorDataReceived += (_, e) => ReadFailure(e.Data);
        process.BeginOutputReadLine();
        process.BeginErrorReadLine();
    }

    private void ReadFailure(string? line)
    {
        if (line is null) return;
        if (line.Contains("Python is required", StringComparison.Ordinal))
            Failure = "Установите Python 3.12 и перезапустите LiveSubtitles.";
        if (line.Contains("10048", StringComparison.Ordinal))
            Failure = "Порт 8765 занят. Закройте другое окно LiveSubtitles или START.cmd.";
    }

    private static bool RequirementsMatch(string folder)
    {
        string stamp = Path.Combine(folder, ".requirements.sha256");
        if (!File.Exists(stamp)) return false;
        byte[] hash = SHA256.HashData(File.ReadAllBytes(Path.Combine(folder, "requirements.txt")));
        return Convert.ToHexString(hash).Equals(File.ReadAllText(stamp).Trim(), StringComparison.OrdinalIgnoreCase);
    }

    public bool Exited => process is { HasExited: true };

    public Task<JsonElement> Status() => Get("/desktop/status");
    public Task<JsonElement> Health() => Get("/health");

    private async Task<JsonElement> Get(string path)
    {
        using var response = await http.GetAsync(path);
        if (response.StatusCode == HttpStatusCode.Forbidden)
            throw new IOException("Закройте другое окно LiveSubtitles или START.cmd.");
        response.EnsureSuccessStatusCode();
        return await response.Content.ReadFromJsonAsync<JsonElement>();
    }

    public async Task<JsonElement> Command(string endpoint, object message)
    {
        using var response = await http.PostAsJsonAsync(endpoint, message);
        var value = await response.Content.ReadFromJsonAsync<JsonElement>();
        if (!response.IsSuccessStatusCode)
            throw new IOException(value.TryGetProperty("detail", out var detail) && detail.ValueKind == JsonValueKind.String
                ? detail.GetString() : "Источник недоступен.");
        return value;
    }

    public static void Open(string path) => Process.Start(new ProcessStartInfo(path) { UseShellExecute = true });

    public async Task Transcribe(AudioSource source, Preferences preferences, Action<string> status,
        Action<string> caption, Action ready, CancellationToken cancellation)
    {
        using var socket = new ClientWebSocket();
        socket.Options.Proxy = null;
        socket.Options.SetRequestHeader("x-livesubtitles-desktop", key);
        using var active = CancellationTokenSource.CreateLinkedTokenSource(cancellation);
        await socket.ConnectAsync(new Uri("ws://127.0.0.1:8765/listen"), active.Token);
        await socket.SendAsync(JsonSerializer.SerializeToUtf8Bytes(new
        {
            type = "auth", source = preferences.Source, target = preferences.Language, quality = preferences.Quality
        }).AsMemory(), WebSocketMessageType.Text, true, active.Token);
        var permission = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);

        async Task Receive()
        {
            byte[] buffer = new byte[8192];
            using var message = new MemoryStream();
            while (!active.IsCancellationRequested && socket.State == WebSocketState.Open)
            {
                var result = await socket.ReceiveAsync(buffer.AsMemory(), active.Token);
                if (result.MessageType == WebSocketMessageType.Close)
                    throw new IOException("Локальное распознавание отключилось.");
                message.Write(buffer, 0, result.Count);
                if (message.Length > 65536) throw new IOException("Получен недопустимый ответ.");
                if (!result.EndOfMessage) continue;
                using var document = JsonDocument.Parse(message.ToArray());
                message.SetLength(0);
                var item = document.RootElement;
                switch (item.GetProperty("type").GetString())
                {
                    case "ready": ready(); permission.TrySetResult(); break;
                    case "status": status(item.GetProperty("message").GetString() ?? ""); break;
                    case "subtitle": caption(item.GetProperty("text").GetString() ?? ""); break;
                    case "error": throw new IOException(item.GetProperty("message").GetString());
                }
            }
        }

        var reader = Receive();
        Task writer = SendAudio();
        try { await await Task.WhenAny(reader, writer); }
        finally
        {
            await active.CancelAsync();
            socket.Abort();
            try { await Task.WhenAll(reader, writer); } catch (Exception) when (active.IsCancellationRequested) { }
        }

        async Task SendAudio()
        {
            await permission.Task.WaitAsync(active.Token);
            await ProcessAudio.Run(source.Pid,
                bytes => socket.SendAsync(bytes.AsMemory(), WebSocketMessageType.Binary, true, active.Token),
                active.Token);
        }
    }

    public void Dispose()
    {
        http.Dispose();
        job?.Dispose();
        if (process is null) return;
        try { if (!process.HasExited) process.Kill(entireProcessTree: true); }
        catch (InvalidOperationException) { }
        process.Dispose();
    }
}
