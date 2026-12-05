namespace SyfMedia.DesktopHost;

/// <summary>
/// One host-to-engine command, written as a single JSON line on the JVM's stdin.
/// </summary>
/// <remarks>
/// <see cref="EngineConnection"/> omits a null property. The engine's decoder defaults a missing <see cref="argument"/> to an empty string.
/// The response with the same <see cref="id"/> is the matching stdout line.
/// </remarks>
internal sealed class ProtocolRequest
{
    /// <summary>
    /// Caller-assigned correlation id for this command.
    /// </summary>
    /// <remarks>
    /// The host replaces the empty default with the decimal text of an incrementing counter, starting at 1, before it writes the line.
    /// The engine copies that text onto the response. <see cref="EngineSession"/> completes the in-flight send only when the response carries the same id.
    /// </remarks>
    public string id { get; set; } = "";

    /// <summary>
    /// Command name the engine dispatches.
    /// </summary>
    /// <remarks>
    /// Handled names are <c>ping</c>, <c>screen</c>, <c>select</c>, <c>back</c>, <c>embed</c>, <c>hide-surface</c>, and <c>show-surface</c>.
    /// Any other text, including empty, is an unknown command and produces a failed response with no screen.
    /// <c>embed</c>, <c>hide-surface</c>, and <c>show-surface</c> are handled by the applet process. The others go to engine-core.
    /// </remarks>
    public string command { get; set; } = "";

    /// <summary>
    /// Optional command argument. Null means the host leaves the member out of the JSON.
    /// </summary>
    /// <remarks>
    /// Required for <c>embed</c>, where it is the parent HWND as a decimal <see cref="long"/>.
    /// Required for <c>select</c>, where it is the chosen <see cref="ProtocolMenuItem.id"/>.
    /// <c>ping</c>, <c>screen</c>, <c>back</c>, <c>hide-surface</c>, and <c>show-surface</c> are sent with no argument.
    /// The engine treats a missing or empty argument as an empty string.
    /// </remarks>
    public string? argument { get; set; }
}

/// <summary>
/// One tile or menu row inside a <see cref="ProtocolScreen"/>.
/// </summary>
/// <remarks>
/// Present on <c>tiles</c> and <c>menu</c> screens. Station lists and station detail do not carry items on the wire.
/// The engine omits <see cref="highlighted"/>, <see cref="icon"/>, and <see cref="placeholder"/> when they are at their defaults.
/// A missing member deserializes as that default. <see cref="enabled"/> is always written.
/// </remarks>
internal sealed class ProtocolMenuItem
{
    /// <summary>
    /// Stable item id. A <c>select</c> command sends this value back as its argument.
    /// </summary>
    /// <remarks>
    /// Source and Web Radio tiles use the engine's ids, including <c>search</c>, <c>web-radio</c>, <c>countries</c>, and <c>source-empty</c>.
    /// A country row is <c>country-</c> plus the country code. The host does not check the id against a fixed set.
    /// An empty id does not match a tile, so <c>select</c> fails as an unknown item.
    /// </remarks>
    public string id { get; set; } = "";

    /// <summary>
    /// Text shown for the item.
    /// </summary>
    /// <remarks>
    /// The Source placeholder uses an empty label. The Web Radio previous-selection tile contains a newline between two words.
    /// Country rows use the country name. The engine always writes this member.
    /// </remarks>
    public string label { get; set; } = "";

    /// <summary>
    /// Whether the engine will navigate when this id is selected.
    /// </summary>
    /// <remarks>
    /// False keeps the current screen and returns a failed response whose message names the label.
    /// The Source placeholder and the disabled service tiles are false. Country rows are true.
    /// This member is always present. The host also refuses a click while the connection cannot send.
    /// </remarks>
    public bool enabled { get; set; }

    /// <summary>
    /// Whether the tile is drawn as highlighted.
    /// </summary>
    /// <remarks>
    /// False is the engine default and is omitted from the JSON. The host stores the flag and does not derive selection or playback from it.
    /// </remarks>
    public bool highlighted { get; set; }

    /// <summary>
    /// Icon name for a tile. An empty string means no icon was supplied.
    /// </summary>
    /// <remarks>
    /// Empty is the engine default and is omitted. Country rows leave it empty. Tile names currently include <c>search</c>, <c>history</c>, <c>star</c>, <c>globe-radio</c>, and <c>globe</c>.
    /// The host does not validate the name.
    /// </remarks>
    public string icon { get; set; } = "";

    /// <summary>
    /// True for an empty layout cell rather than a destination.
    /// </summary>
    /// <remarks>
    /// False is the engine default and is omitted. The Source board has one true cell, id <c>source-empty</c>, with an empty label and <see cref="enabled"/> false.
    /// Selecting a placeholder fails without changing screens. The host does not make a placeholder clickable.
    /// </remarks>
    public bool placeholder { get; set; }
}

/// <summary>
/// Screen payload nested in a <see cref="ProtocolResponse"/>.
/// </summary>
/// <remarks>
/// The engine omits <see cref="eyebrow"/>, <see cref="message"/>, <see cref="allowsBack"/>, <see cref="showsSettings"/>, <see cref="columns"/>, and <see cref="items"/> when they are at their defaults.
/// After deserialization, an omitted string is empty, an omitted Boolean is false, an omitted <see cref="columns"/> is 0, and an omitted <see cref="items"/> is null.
/// The WPF page copies a screen only when <see cref="kind"/> is <c>tiles</c> and <see cref="title"/> is <c>Source</c>. Other kinds are valid protocol and are left to the applet.
/// </remarks>
internal sealed class ProtocolScreen
{
    /// <summary>
    /// Screen discriminator.
    /// </summary>
    /// <remarks>
    /// <c>tiles</c> is a tile board. <c>menu</c> is the country directory. <c>notice</c> is a directory error.
    /// <c>stations</c> is a station list. <c>station</c> is one station's detail. The engine always writes this member.
    /// An empty or unrecognized value is not a host-owned Source screen.
    /// </remarks>
    public string kind { get; set; } = "";

    /// <summary>
    /// Screen title. The meaning depends on <see cref="kind"/>.
    /// </summary>
    /// <remarks>
    /// Tiles use <c>Source</c> or <c>Web Radio</c>. Country menus and country-directory notices use <c>Countries</c>.
    /// A station list uses the country name. Station detail uses the station uuid, not the station's display name.
    /// The engine always writes this member. The host treats only the title <c>Source</c> as its own page.
    /// </remarks>
    public string title { get; set; } = "";

    /// <summary>
    /// Small header above the title. Empty means the screen has no eyebrow.
    /// </summary>
    /// <remarks>
    /// The Source board sends <c>Radio</c>. Other current screens leave it empty, and the engine then omits it.
    /// Only tile screens have an eyebrow field in the engine model.
    /// </remarks>
    public string eyebrow { get; set; } = "";

    /// <summary>
    /// Notice body. Empty means this screen is not showing a notice message.
    /// </summary>
    /// <remarks>
    /// Set for <c>notice</c>, currently the country-directory error text. Other kinds leave it empty, and the engine then omits it.
    /// This is not the response-level <see cref="ProtocolResponse.message"/>.
    /// </remarks>
    public string message { get; set; } = "";

    /// <summary>
    /// Whether the screen offers a return to the previous engine screen.
    /// </summary>
    /// <remarks>
    /// False is the default and is omitted. Source is false. Web Radio tiles, the country menu, notices, station lists, and station detail are true.
    /// The host enables its Source Back command from this flag. While the applet is showing, host Back hides the surface instead of sending <c>back</c>.
    /// </remarks>
    public bool allowsBack { get; set; }

    /// <summary>
    /// Whether the screen offers a settings affordance.
    /// </summary>
    /// <remarks>
    /// False is the default and is omitted. Source and Web Radio tiles send true. Other current kinds leave it false.
    /// The host copies the flag. Its settings command does not open a settings surface.
    /// </remarks>
    public bool showsSettings { get; set; }

    /// <summary>
    /// Column count for a tile or menu layout. Zero means this screen did not supply one.
    /// </summary>
    /// <remarks>
    /// Tile boards send 4. The country menu sends 2. Notice, station list, and station detail leave the default, so the member is omitted and reads as 0.
    /// The host does not read this value.
    /// </remarks>
    public int columns { get; set; }

    /// <summary>
    /// Rows or tiles for this screen. Null means the member was omitted.
    /// </summary>
    /// <remarks>
    /// The engine omits an empty list, so notice, station list, and station detail arrive as null. The host treats null as no items.
    /// An explicit empty array would deserialize as an empty list. Tile and country-menu screens include the member.
    /// </remarks>
    public List<ProtocolMenuItem>? items { get; set; }
}

/// <summary>
/// One engine reply, written as a single JSON line on stdout.
/// </summary>
/// <remarks>
/// Ready and hide handshake lines are not this object. A response that fails to deserialize does not complete a send.
/// The engine always writes <see cref="id"/>, <see cref="success"/>, and <see cref="message"/>. A null <see cref="screen"/> is omitted.
/// </remarks>
internal sealed class ProtocolResponse
{
    /// <summary>
    /// Correlation id copied from the request. The host completes a send only when it equals that request's id.
    /// </summary>
    /// <remarks>
    /// A request the engine could not parse is answered with an empty id, <see cref="success"/> false, and <see cref="message"/> <c>Invalid request</c>.
    /// That empty id does not match the host's in-flight request.
    /// </remarks>
    public string id { get; set; } = "";

    /// <summary>
    /// Whether the command completed without an engine-reported failure.
    /// </summary>
    /// <remarks>
    /// False for an unknown command, a disabled or unknown selection, a placeholder selection, or an embed argument that is not an HWND.
    /// <c>ping</c>, <c>screen</c>, <c>hide-surface</c>, and <c>show-surface</c> succeed. <c>back</c> and a known enabled <c>select</c> succeed even when the screen does not change.
    /// The host uses a false result as the command status and does not treat it as a transport failure. There is no separate default on the wire: the engine always writes this member.
    /// </remarks>
    public bool success { get; set; }

    /// <summary>
    /// Short result text. An empty string means the command supplied no message.
    /// </summary>
    /// <remarks>
    /// <c>ping</c> returns <c>pong</c>. A successful embed returns <c>child=</c> plus the child HWND in decimal.
    /// Failed commands return a sentence such as <c>Unknown command: …</c> or <c>embed argument is not an HWND.</c>
    /// <c>screen</c>, <c>back</c>, surface show and hide, and a successful <c>select</c> return an empty string.
    /// The host displays this text when <see cref="success"/> is false, and uses it as embed-failure detail.
    /// </remarks>
    public string message { get; set; } = "";

    /// <summary>
    /// Screen after the command. Null means the response has no screen.
    /// </summary>
    /// <remarks>
    /// <c>screen</c>, <c>select</c>, and <c>back</c> include the current screen, including after a failed select that stays put.
    /// <c>ping</c>, <c>embed</c>, <c>hide-surface</c>, <c>show-surface</c>, an unknown command, and an unparseable request omit it.
    /// The host applies the screen only when it is the Source tile board.
    /// </remarks>
    public ProtocolScreen? screen { get; set; }
}
