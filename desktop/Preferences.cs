using System;
using System.IO;
using System.Text.Json;

namespace LiveSubtitles;

internal record Preferences(string Source = "ru", string Language = "ru", string Quality = "standard", int FontSize = 32,
    int Bottom = 8, bool Original = false, bool Backdrop = false)
{
    internal static readonly string Location = Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
        "LiveSubtitles", "desktop-settings.json");

    public static Preferences Read()
    {
        try { return JsonSerializer.Deserialize<Preferences>(File.ReadAllText(Location)) ?? new(); }
        catch (Exception ex) when (ex is IOException or JsonException or UnauthorizedAccessException)
        { return new(); }
    }

    public void Save()
    {
        Directory.CreateDirectory(Path.GetDirectoryName(Location)!);
        var temporary = Location + "." + Guid.NewGuid().ToString("N") + ".tmp";
        try
        {
            File.WriteAllText(temporary, JsonSerializer.Serialize(this));
            File.Move(temporary, Location, overwrite: true);
        }
        finally { File.Delete(temporary); }
    }

    public object ForBrowser() => new {source = Source, language = Language, quality = Quality, fontSize = FontSize.ToString(),
        bottom = Bottom.ToString(), original = Original, backdrop = Backdrop};
}
