using System.Net;
using System.Net.Sockets;
using System.Net.WebSockets;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;

// Abre una URL en el navegador de una tele LG (webOS) por la red local.
static class LgTv
{
    static readonly string KeyFile = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "LetraSpoti", "tv.json");

    public static async Task<string?> Discover()
    {
        if (Load()?["ip"]?.GetValue<string>() is { } saved && await PortOpen(saved)) return saved;
        var self = TvServer.Address();
        if (self == null) return null;
        var prefix = self["http://".Length..].Split(':')[0];
        prefix = prefix[..prefix.LastIndexOf('.')];
        var tasks = Enumerable.Range(1, 254).Select(async i => await PortOpen($"{prefix}.{i}") ? $"{prefix}.{i}" : null).ToList();
        return (await Task.WhenAll(tasks)).FirstOrDefault(x => x != null);
    }

    static async Task<bool> PortOpen(string ip)
    {
        using var c = new TcpClient();
        try { return await c.ConnectAsync(ip, 3001).WaitAsync(TimeSpan.FromMilliseconds(500)).ContinueWith(t => t.IsCompletedSuccessfully && c.Connected); }
        catch { return false; }
    }

    // Devuelve null si fue bien o un mensaje de error.
    public static async Task<string?> Open(string ip, string url)
    {
        string? error = "La tele no respondió";
        foreach (var endpoint in new[] { $"wss://{ip}:3001", $"ws://{ip}:3000" })
        {
            error = await Attempt(ip, endpoint, url);
            if (error == null) break;
        }
        return error;
    }

    static async Task<string?> Attempt(string ip, string endpoint, string url)
    {
        using var ws = new ClientWebSocket();
        ws.Options.RemoteCertificateValidationCallback = (_, _, _, _) => true;
        using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(40));
        try { await ws.ConnectAsync(new Uri(endpoint), cts.Token); } catch { return "La tele no respondió"; }

        var saved = Load();
        var key = saved?["ip"]?.GetValue<string>() == ip ? saved?["key"]?.GetValue<string>() : null;
        var payload = new JsonObject
        {
            ["pairingType"] = "PROMPT",
            ["forcePairing"] = false,
            ["manifest"] = new JsonObject { ["manifestVersion"] = 1, ["permissions"] = new JsonArray("LAUNCH", "LAUNCH_WEBAPP", "APP_TO_APP", "CONTROL_AUDIO") },
        };
        if (key != null) payload["client-key"] = key;
        await Send(ws, new JsonObject { ["type"] = "register", ["id"] = "reg0", ["payload"] = payload }, cts.Token);

        try
        {
            while (ws.State == WebSocketState.Open)
            {
                var m = JsonNode.Parse(await Receive(ws, cts.Token));
                var type = m?["type"]?.GetValue<string>();
                var id = m?["id"]?.GetValue<string>();
                if (type == "registered")
                {
                    if (m?["payload"]?["client-key"]?.GetValue<string>() is { } k) Save(ip, k);
                    await Send(ws, new JsonObject { ["type"] = "request", ["id"] = "open0", ["uri"] = "ssap://system.launcher/open", ["payload"] = new JsonObject { ["target"] = url } }, cts.Token);
                }
                else if (id == "open0") return type == "response" ? null : "La tele rechazó abrir la página";
                else if (type == "error") return "La tele no aceptó la conexión";
            }
        }
        catch { }
        return "La tele no respondió";
    }

    static Task Send(ClientWebSocket ws, JsonNode msg, CancellationToken ct) =>
        ws.SendAsync(Encoding.UTF8.GetBytes(msg.ToJsonString()), WebSocketMessageType.Text, true, ct);

    static async Task<string> Receive(ClientWebSocket ws, CancellationToken ct)
    {
        var buf = new byte[8192];
        using var ms = new MemoryStream();
        WebSocketReceiveResult r;
        do { r = await ws.ReceiveAsync(buf, ct); ms.Write(buf, 0, r.Count); } while (!r.EndOfMessage);
        return Encoding.UTF8.GetString(ms.ToArray());
    }

    static JsonNode? Load() { try { return JsonNode.Parse(File.ReadAllText(KeyFile)); } catch { return null; } }

    static void Save(string ip, string key)
    {
        try { Directory.CreateDirectory(Path.GetDirectoryName(KeyFile)!); File.WriteAllText(KeyFile, new JsonObject { ["ip"] = ip, ["key"] = key }.ToJsonString()); } catch { }
    }
}
