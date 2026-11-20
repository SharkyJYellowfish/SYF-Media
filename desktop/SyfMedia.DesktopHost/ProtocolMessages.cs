namespace SyfMedia.DesktopHost;

internal sealed class ProtocolRequest
{
    public string id { get; set; } = "";

    public string command { get; set; } = "";

    public string? argument { get; set; }
}

internal sealed class ProtocolMenuItem
{
    public string id { get; set; } = "";

    public string label { get; set; } = "";

    public bool enabled { get; set; }

    public bool highlighted { get; set; }

    public string icon { get; set; } = "";

    public bool placeholder { get; set; }
}

internal sealed class ProtocolScreen
{
    public string kind { get; set; } = "";

    public string title { get; set; } = "";

    public string eyebrow { get; set; } = "";

    public string message { get; set; } = "";

    public bool allowsBack { get; set; }

    public bool showsSettings { get; set; }

    public int columns { get; set; }

    public List<ProtocolMenuItem>? items { get; set; }
}

internal sealed class ProtocolResponse
{
    public string id { get; set; } = "";

    public bool success { get; set; }

    public string message { get; set; } = "";

    public ProtocolScreen? screen { get; set; }
}
