using System.IO;
using System.Text.Json;
using System.Text.Json.Serialization;

namespace SyfMedia.DesktopHost;

internal sealed class LaunchSettings
{
    [JsonPropertyName("javaExecutable")]
    public string JavaExecutable { get; init; } = "";

    [JsonPropertyName("engineLibDirectory")]
    public string EngineLibDirectory { get; init; } = "";

    [JsonPropertyName("mainClass")]
    public string MainClass { get; init; } = "";

    [JsonIgnore]
    public string SourcePath { get; init; } = "";

    public string ResolvePath(string path)
    {
        if (Path.IsPathRooted(path))
        {
            return path;
        }

        var baseDirectory = Path.GetDirectoryName(SourcePath)
            ?? Directory.GetCurrentDirectory();
        return Path.GetFullPath(Path.Combine(baseDirectory, path));
    }
}

internal static class LaunchSettingsLoader
{
    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        PropertyNameCaseInsensitive = true,
        ReadCommentHandling = JsonCommentHandling.Skip,
        AllowTrailingCommas = true,
    };

    public static LaunchSettings Load()
    {
        var path = FindSettingsPath()
            ?? throw new FileNotFoundException(
                "launch-settings.json was not found. Copy launch-settings.example.json beside the desktop host project and set the JBR and engine lib paths. See docs/desktop-setup.md.");

        var settings = JsonSerializer.Deserialize<LaunchSettings>(File.ReadAllText(path), JsonOptions)
            ?? throw new InvalidDataException($"Launch configuration {path} is empty.");

        return new LaunchSettings
        {
            JavaExecutable = settings.JavaExecutable,
            EngineLibDirectory = settings.EngineLibDirectory,
            MainClass = settings.MainClass,
            SourcePath = path,
        };
    }

    private static string? FindSettingsPath()
    {
        var starts = new[]
        {
            AppContext.BaseDirectory,
            Directory.GetCurrentDirectory(),
        };

        foreach (var start in starts.Distinct(StringComparer.OrdinalIgnoreCase))
        {
            var dir = new DirectoryInfo(start);
            for (var depth = 0; depth < 8 && dir is not null; depth++)
            {
                var candidate = Path.Combine(dir.FullName, "launch-settings.json");
                if (File.Exists(candidate))
                {
                    return candidate;
                }

                dir = dir.Parent;
            }
        }

        return null;
    }
}
