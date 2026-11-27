using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text;

// Sirve la página de letra para abrirla desde el navegador de la tele.
class TvServer(Func<string> state)
{
    public const int Port = 8080;
    static readonly byte[] Page = ReadPage();

    static byte[] ReadPage()
    {
        using var s = typeof(TvServer).Assembly.GetManifestResourceStream("tv.html")!;
        using var ms = new MemoryStream();
        s.CopyTo(ms);
        return ms.ToArray();
    }
    TcpListener? listener;

    public void Start()
    {
        try { listener = new TcpListener(IPAddress.Any, Port); listener.Start(); } catch { listener = null; return; }
        _ = Task.Run(async () =>
        {
            while (listener != null)
            {
                TcpClient c;
                try { c = await listener.AcceptTcpClientAsync(); } catch { break; }
                _ = Task.Run(() => Handle(c));
            }
        });
    }

    async Task Handle(TcpClient c)
    {
        using (c)
        {
            try
            {
                var stream = c.GetStream();
                var line = await new StreamReader(stream).ReadLineAsync() ?? "";
                var path = line.Split(' ').ElementAtOrDefault(1) ?? "/";
                var (type, body) = path.StartsWith("/state")
                    ? ("application/json; charset=utf-8", Encoding.UTF8.GetBytes(state()))
                    : ("text/html; charset=utf-8", Page);
                var head = Encoding.ASCII.GetBytes($"HTTP/1.1 200 OK\r\nContent-Type: {type}\r\nContent-Length: {body.Length}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n");
                await stream.WriteAsync(head);
                await stream.WriteAsync(body);
            }
            catch { }
        }
    }

    public static string? Address()
    {
        var ip = NetworkInterface.GetAllNetworkInterfaces()
            .Where(n => n.OperationalStatus == OperationalStatus.Up && n.NetworkInterfaceType != NetworkInterfaceType.Loopback && n.GetIPProperties().GatewayAddresses.Count > 0)
            .SelectMany(n => n.GetIPProperties().UnicastAddresses)
            .Select(a => a.Address)
            .FirstOrDefault(a => a.AddressFamily == AddressFamily.InterNetwork && (a.ToString().StartsWith("192.168.") || a.ToString().StartsWith("10.") || a.ToString().StartsWith("172.")));
        return ip == null ? null : $"http://{ip}:{Port}";
    }
}
