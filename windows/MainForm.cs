using System.Drawing.Drawing2D;
using System.Text.Json.Nodes;
using Windows.Media.Control;
using SessionManager = Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager;
using PlaybackStatus = Windows.Media.Control.GlobalSystemMediaTransportControlsSessionPlaybackStatus;

static class Program
{
    [STAThread]
    static void Main()
    {
        ApplicationConfiguration.Initialize();
        Application.Run(new MainForm());
    }
}

class MainForm : Form
{
    static readonly Color Bg = Color.FromArgb(18, 18, 18);
    static readonly Color Dim = Color.FromArgb(85, 255, 255, 255);

    readonly LyricsPanel panel = new() { Dock = DockStyle.Fill };
    readonly Label title = new() { Dock = DockStyle.Top, ForeColor = Color.White, Font = new Font("Segoe UI", 22, FontStyle.Bold), AutoEllipsis = true, Height = 52, TextAlign = ContentAlignment.MiddleCenter };
    readonly Label artist = new() { Dock = DockStyle.Top, ForeColor = Color.FromArgb(179, 255, 255, 255), Font = new Font("Segoe UI", 14), Height = 34, TextAlign = ContentAlignment.MiddleCenter };
    readonly Label offsetLabel = new() { Dock = DockStyle.Left, Width = 140, ForeColor = Color.FromArgb(128, 255, 255, 255), TextAlign = ContentAlignment.MiddleLeft };
    readonly System.Windows.Forms.Timer poll = new() { Interval = 1000 };
    readonly System.Windows.Forms.Timer tick = new() { Interval = 33 };

    SessionManager? manager;
    GlobalSystemMediaTransportControlsSession? session;
    string? trackKey;
    long basePos;
    DateTime baseTime = DateTime.UtcNow;
    bool playing;
    long offsetMs;
    volatile string tvState = "{}";
    int tvRev;
    bool quitting;
    readonly NotifyIcon tray = new() { Text = "LetraSpoti", Visible = true };
    readonly TvServer server;
    string offsetFile = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "LetraSpoti", "offset.txt");

    public MainForm()
    {
        Text = "LetraSpoti";
        BackColor = Bg;
        Size = new Size(900, 900);
        KeyPreview = true;
        KeyDown += (_, e) => { if (e.KeyCode == Keys.F11) ToggleFullscreen(); else if (e.KeyCode == Keys.Escape && FormBorderStyle == FormBorderStyle.None) ToggleFullscreen(); };
        Shown += (_, _) => ToggleFullscreen();
        Padding = new Padding(20, 16, 20, 8);
        DoubleBuffered = true;
        try { offsetMs = long.Parse(File.ReadAllText(offsetFile)); } catch { }

        var bar = new Panel { Dock = DockStyle.Bottom, Height = 36 };
        var minus = Btn("−0.5s", () => ChangeOffset(-500));
        var plus = Btn("+0.5s", () => ChangeOffset(500));
        var top = Btn("Siempre encima", () => TopMost = !TopMost);
        top.Width = 120;
        var full = Btn("Pantalla completa (F11)", ToggleFullscreen);
        full.Width = 170;
        Button? tvBtn = null;
        tvBtn = Btn("Mandar a TV", async () => await SendToTv(tvBtn!));
        tvBtn.Width = 190;
        bar.Controls.AddRange([full, top, tvBtn, plus, minus, offsetLabel]);
        offsetLabel.DoubleClick += (_, _) => ChangeOffset(-offsetMs);
        offsetLabel.Text = OffsetText();

        Controls.Add(panel);
        Controls.Add(artist);
        Controls.Add(title);
        Controls.Add(bar);

        tray.Icon = Icon.ExtractAssociatedIcon(Environment.ProcessPath!) ?? SystemIcons.Application;
        Icon = tray.Icon;
        tray.ContextMenuStrip = new ContextMenuStrip();
        tray.ContextMenuStrip.Items.Add("Abrir", null, (_, _) => ShowWindow());
        tray.ContextMenuStrip.Items.Add("Mandar a TV", null, async (_, _) => await SendToTv(null));
        tray.ContextMenuStrip.Items.Add("Salir", null, (_, _) => { quitting = true; Close(); });
        tray.DoubleClick += (_, _) => ShowWindow();
        // Cerrar la ventana la deja en la bandeja: la tele sigue recibiendo la letra.
        FormClosing += (_, e) =>
        {
            if (quitting || e.CloseReason != CloseReason.UserClosing) { tray.Visible = false; return; }
            e.Cancel = true;
            Hide();
            tray.ShowBalloonTip(2000, "LetraSpoti", "Sigo en segundo plano. Clic derecho en el icono para salir.", ToolTipIcon.Info);
        };
        server = new TvServer(TvJson);
        server.Start();

        panel.Seek = ms => _ = session?.TryChangePlaybackPositionAsync(TimeSpan.FromMilliseconds(Math.Max(0, ms - offsetMs)).Ticks);
        Show("LetraSpoti", "", "Esperando música…");

        poll.Tick += async (_, _) => await RefreshSession();
        tick.Tick += (_, _) => panel.SetPosition(CurrentPosition() + offsetMs);
        Load += async (_, _) =>
        {
            manager = await SessionManager.RequestAsync();
            await RefreshSession();
            poll.Start();
            tick.Start();
        };
    }

    void ShowWindow()
    {
        Show();
        if (WindowState == FormWindowState.Minimized) WindowState = FormWindowState.Maximized;
        Activate();
    }

    string TvJson()
    {
        var o = JsonNode.Parse(tvState)!.AsObject();
        o["position"] = CurrentPosition() + offsetMs;
        o["playing"] = playing;
        return o.ToJsonString();
    }

    void PublishTv(string t, string a, string? status, Lyrics? l)
    {
        var o = new JsonObject { ["key"] = $"{++tvRev}", ["title"] = t, ["artist"] = a, ["status"] = status ?? "" };
        if (l?.Synced != null) o["lines"] = new JsonArray(l.Synced.Select(x => (JsonNode)new JsonObject { ["t"] = x.TimeMs, ["x"] = x.Text }).ToArray());
        else if (l?.Plain != null) o["plain"] = l.Plain;
        tvState = o.ToJsonString();
    }

    async Task SendToTv(Button? btn)
    {
        var url = TvServer.Address();
        if (url == null) { MessageBox.Show("No estás conectado a la red de casa."); return; }
        if (btn != null) { btn.Enabled = false; btn.Text = "Buscando tele…"; }
        try
        {
            var ip = await LgTv.Discover();
            if (ip == null) { MessageBox.Show($"No encuentro la tele. Abre {url} en su navegador."); return; }
            if (btn != null) btn.Text = "Acepta el aviso en la tele…";
            var err = await LgTv.Open(ip, url);
            tray.ShowBalloonTip(3000, "LetraSpoti", err ?? "Abierto en la tele", err == null ? ToolTipIcon.Info : ToolTipIcon.Warning);
        }
        finally
        {
            if (btn != null) { btn.Enabled = true; btn.Text = "Mandar a TV"; }
        }
    }

    void ToggleFullscreen()
    {
        if (FormBorderStyle == FormBorderStyle.None)
        {
            FormBorderStyle = FormBorderStyle.Sizable;
            WindowState = FormWindowState.Normal;
        }
        else
        {
            WindowState = FormWindowState.Normal;
            FormBorderStyle = FormBorderStyle.None;
            WindowState = FormWindowState.Maximized;
        }
    }

    Button Btn(string text, Action a)
    {
        var b = new Button { Text = text, Dock = DockStyle.Right, Width = 70, FlatStyle = FlatStyle.Flat, ForeColor = Color.White };
        b.FlatAppearance.BorderColor = Color.FromArgb(60, 60, 60);
        b.Click += (_, _) => a();
        return b;
    }

    async Task RefreshSession()
    {
        if (manager == null) return;
        var sessions = manager.GetSessions();
        bool IsSpotify(GlobalSystemMediaTransportControlsSession s) => s.SourceAppUserModelId.Contains("Spotify", StringComparison.OrdinalIgnoreCase);
        bool IsPlaying(GlobalSystemMediaTransportControlsSession s) => s.GetPlaybackInfo()?.PlaybackStatus == PlaybackStatus.Playing;
        session = sessions.FirstOrDefault(s => IsSpotify(s) && IsPlaying(s))
            ?? sessions.FirstOrDefault(IsPlaying)
            ?? sessions.FirstOrDefault(IsSpotify)
            ?? manager.GetCurrentSession();
        if (session == null)
        {
            trackKey = null;
            Show("Nada sonando", "", "Pon una canción en Spotify");
            return;
        }

        var tl = session.GetTimelineProperties();
        var wasPlaying = playing;
        playing = IsPlaying(session);
        var reported = (long)tl.Position.TotalMilliseconds;
        var reportedAt = tl.LastUpdatedTime.UtcDateTime;
        // Solo resincroniza si la posición reportada difiere de la estimada (seek, pausa, cambio).
        var estimate = CurrentPosition();
        var fromReport = reported + (playing ? (long)(DateTime.UtcNow - reportedAt).TotalMilliseconds : 0);
        if (playing != wasPlaying || Math.Abs(fromReport - estimate) > 1500)
        {
            basePos = playing ? fromReport : reported;
            baseTime = DateTime.UtcNow;
        }

        GlobalSystemMediaTransportControlsSessionMediaProperties props;
        try { props = await session.TryGetMediaPropertiesAsync(); } catch { return; }
        if (string.IsNullOrWhiteSpace(props.Title)) return;
        var key = $"{props.Artist}|{props.Title}";
        if (key == trackKey) return;
        trackKey = key;
        basePos = reported;
        baseTime = reportedAt > DateTime.UtcNow.AddMinutes(-10) ? reportedAt : DateTime.UtcNow;
        Show(props.Title, props.Artist, "Buscando letra…");
        var lyrics = await LyricsRepo.Fetch(props.Title, props.Artist, props.AlbumTitle, (long)tl.EndTime.TotalMilliseconds);
        if (trackKey != key) return;
        PublishTv(props.Title, props.Artist, lyrics?.Synced != null ? null : lyrics?.Plain != null ? "Letra sin sincronizar" : "No se encontró letra", lyrics);
        if (lyrics?.Synced != null) panel.SetLines(lyrics.Synced, null, null);
        else if (lyrics?.Plain != null) panel.SetLines([], lyrics.Plain, "Letra sin sincronizar");
        else panel.SetLines([], null, "No se encontró letra");
    }

    long CurrentPosition() => playing ? basePos + (long)(DateTime.UtcNow - baseTime).TotalMilliseconds : basePos;

    void Show(string t, string a, string status)
    {
        title.Text = t;
        artist.Text = a;
        panel.SetLines([], null, status);
        PublishTv(t, a, status, null);
    }

    void ChangeOffset(long delta)
    {
        offsetMs += delta;
        offsetLabel.Text = OffsetText();
        try { Directory.CreateDirectory(Path.GetDirectoryName(offsetFile)!); File.WriteAllText(offsetFile, offsetMs.ToString()); } catch { }
    }

    string OffsetText() => $"Desfase {offsetMs / 1000.0:+0.0;-0.0;0.0}s";

    class LyricsPanel : Control
    {
        List<LyricLine> lines = [];
        string? plain, status;
        int current = -1;
        float scroll, targetScroll;
        float[] tops = [];
        public Action<long>? Seek;
        Font font = new("Segoe UI", 20, FontStyle.Bold);
        Font bigFont = new("Segoe UI", 24, FontStyle.Bold);
        readonly Font small = new("Segoe UI", 14);
        readonly StringFormat center = new() { Alignment = StringAlignment.Center };

        protected override void OnResize(EventArgs e)
        {
            base.OnResize(e);
            var size = Math.Clamp(Width / 32f, 20f, 44f);
            font = new Font("Segoe UI", size, FontStyle.Bold);
            bigFont = new Font("Segoe UI", size * 1.15f, FontStyle.Bold);
            tops = [];
        }

        float ContentWidth => Math.Min(Width - 8, Math.Max(600, Width * 0.7f));
        float ContentLeft => (Width - ContentWidth) / 2;

        public LyricsPanel()
        {
            SetStyle(ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer | ControlStyles.UserPaint | ControlStyles.ResizeRedraw, true);
            BackColor = Bg;
        }

        public void SetLines(List<LyricLine> l, string? p, string? s)
        {
            lines = l; plain = p; status = s;
            current = -1; scroll = targetScroll = 0; tops = [];
            Invalidate();
        }

        public void SetPosition(long pos)
        {
            if (lines.Count > 0)
            {
                var idx = -1;
                for (var i = 0; i < lines.Count && lines[i].TimeMs <= pos; i++) idx = i;
                current = idx;
                if (idx >= 0 && idx < tops.Length) targetScroll = Math.Max(0, tops[idx] - Height / 3f);
            }
            if (Math.Abs(targetScroll - scroll) > 0.5f) { scroll += (targetScroll - scroll) * 0.15f; Invalidate(); }
            else if (lines.Count > 0) Invalidate();
        }

        protected override void OnMouseWheel(MouseEventArgs e)
        {
            targetScroll = Math.Max(0, targetScroll - e.Delta);
            scroll = targetScroll;
            Invalidate();
        }

        protected override void OnMouseClick(MouseEventArgs e)
        {
            for (var i = 0; i < tops.Length; i++)
            {
                var next = i + 1 < tops.Length ? tops[i + 1] : float.MaxValue;
                if (e.Y + scroll >= tops[i] && e.Y + scroll < next) { Seek?.Invoke(lines[i].TimeMs); return; }
            }
        }

        protected override void OnPaint(PaintEventArgs e)
        {
            var g = e.Graphics;
            g.TextRenderingHint = System.Drawing.Text.TextRenderingHint.AntiAliasGridFit;
            g.SmoothingMode = SmoothingMode.AntiAlias;
            float y = 8;
            if (status != null)
            {
                using var b = new SolidBrush(Color.FromArgb(128, 255, 255, 255));
                g.DrawString(status, small, b, new RectangleF(0, y - scroll, Width, 60), center);
                y += 40;
            }
            if (plain != null)
            {
                g.DrawString(plain, bigFont.Size > 30 ? font : small, Brushes.White, new RectangleF(ContentLeft, y - scroll, ContentWidth, 100000), center);
                return;
            }
            var w = ContentWidth;
            var left = ContentLeft;
            y = Math.Max(y, Height / 3f);
            if (tops.Length != lines.Count) tops = new float[lines.Count];
            using var dim = new SolidBrush(Dim);
            for (var i = 0; i < lines.Count; i++)
            {
                var text = string.IsNullOrWhiteSpace(lines[i].Text) ? "♪" : lines[i].Text;
                var f = i == current ? bigFont : font;
                var h = g.MeasureString(text, bigFont, (int)w).Height + font.Size * 0.9f;
                tops[i] = y;
                var top = y - scroll;
                if (top + h > 0 && top < Height)
                    g.DrawString(text, f, i == current ? Brushes.White : dim, new RectangleF(left, top, w, h), center);
                y += h;
            }
        }
    }
}


