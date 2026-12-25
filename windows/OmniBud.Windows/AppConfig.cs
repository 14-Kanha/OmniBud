using System.IO;
using System.Text.Json;
using System.Text.Json.Serialization;

namespace OmniBud.Windows;

public enum AudioSwitchingMode
{
    EndpointMute,
    VirtualCable
}

public sealed class PairedDeviceEntry
{
    public string DeviceId { get; set; } = string.Empty;
    public string DeviceName { get; set; } = "Android Device";
    public string AuthToken { get; set; } = string.Empty;
    public DateTimeOffset PairedAtUtc { get; set; } = DateTimeOffset.UtcNow;
}

public sealed class AppConfig
{
    public string PcId { get; set; } = Guid.NewGuid().ToString("N");
    public float StreamGain { get; set; } = 1.0f;
    public bool ForwardHardwareMediaKeys { get; set; } = true;
    public bool GlobalHotkeysEnabled { get; set; } = true;
    public bool AutoDuckingEnabled { get; set; } = true;
    public bool StartWithWindows { get; set; }
    public bool PerAppRoutingEnabled { get; set; }
    public List<string> RoutedAppProcessNames { get; set; } = new();
    public AudioSwitchingMode? PreferredSwitchingMode { get; set; }
    public List<PairedDeviceEntry> PairedDevices { get; set; } = new();

    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        WriteIndented = true,
        Converters = { new JsonStringEnumConverter() }
    };

    private static string ConfigPath =>
        Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData),
            "OmniBud",
            "config.json");

    public static AppConfig Load()
    {
        try
        {
            if (File.Exists(ConfigPath))
            {
                var json = File.ReadAllText(ConfigPath);
                var cfg = JsonSerializer.Deserialize<AppConfig>(json, JsonOptions);
                if (cfg != null)
                {
                    if (string.IsNullOrWhiteSpace(cfg.PcId))
                        cfg.PcId = Guid.NewGuid().ToString("N");
                    cfg.StreamGain = Math.Clamp(cfg.StreamGain, 0f, 1f);
                    return cfg;
                }
            }
        }
        catch
        {
            // Fall back to fresh default config if file is unreadable or corrupt.
        }

        return new AppConfig();
    }

    public void Save()
    {
        try
        {
            var dir = Path.GetDirectoryName(ConfigPath);
            if (!string.IsNullOrEmpty(dir))
                Directory.CreateDirectory(dir);
            File.WriteAllText(ConfigPath, JsonSerializer.Serialize(this, JsonOptions));
        }
        catch
        {
            // Non-fatal persistence failure; keep running in memory.
        }
    }
}
