using System.Net.Http;
using System.Text.Json;
using System.Text.RegularExpressions;

record LyricLine(long TimeMs, string Text);
record Lyrics(List<LyricLine>? Synced, string? Plain);

static class LyricsRepo
{
    static readonly HttpClient Http = new() { Timeout = TimeSpan.FromSeconds(8) };
    static readonly Dictionary<string, Lyrics?> Cache = new();
    static readonly Regex TimeTag = new(@"\[(\d+):(\d+)(?:[.:](\d+))?\]");

    static LyricsRepo() => Http.DefaultRequestHeaders.UserAgent.ParseAdd("LetraSpoti/0.1");

    public static async Task<Lyrics?> Fetch(string title, string artist, string? album, long durationMs)
    {
        var key = $"{artist}|{title}";
        lock (Cache) if (Cache.TryGetValue(key, out var c)) return c;
        Lyrics? result = null;
        var first = artist.Split([",", "&", " feat.", " ft."], StringSplitOptions.None)[0].Trim();
        try { result = await Query(title, artist, album, durationMs); } catch { }
        if (result == null && first != artist) try { result = await Query(title, first, null, durationMs); } catch { }
        if (result == null) try { result = await Search($"q={E(title + " " + first)}", durationMs); } catch { }
        if (result?.Synced == null)
        {
            List<LyricLine>? synced = null;
            try { synced = await SearchSynced($"q={E(title + " " + first)}", durationMs); } catch { }
            if (synced == null) try { synced = await NetEase(title, first, durationMs); } catch { }
            if (synced != null) result = new Lyrics(synced, result?.Plain);
        }
        lock (Cache) Cache[key] = result;
        return result;
    }

    static async Task<Lyrics?> Query(string title, string artist, string? album, long durationMs)
    {
        var q = $"track_name={E(title)}&artist_name={E(artist)}";
        if (!string.IsNullOrWhiteSpace(album)) q += $"&album_name={E(album)}";
        if (durationMs > 0) q += $"&duration={durationMs / 1000}";
        var body = await Get($"https://lrclib.net/api/get?{q}");
        if (body != null && Parse(JsonDocument.Parse(body).RootElement) is { } l0) return l0;

        var clean = Regex.Replace(Regex.Replace(title, @"\s*[(\[].*?[)\]]", ""), @"\s+-\s+.*$", "");
        return await Search($"track_name={E(clean)}&artist_name={E(artist)}", durationMs);
    }

    static async Task<Lyrics?> Search(string q, long durationMs)
    {
        var body = await Get($"https://lrclib.net/api/search?{q}");
        if (body == null) return null;
        Lyrics? fallback = null;
        foreach (var o in JsonDocument.Parse(body).RootElement.EnumerateArray())
        {
            var l = Parse(o);
            if (l == null) continue;
            var d = o.TryGetProperty("duration", out var dv) && dv.ValueKind == JsonValueKind.Number ? (long)(dv.GetDouble() * 1000) : 0;
            if (l.Synced != null && (durationMs <= 0 || Math.Abs(d - durationMs) < 4000)) return l;
            if (fallback == null || (fallback.Synced == null && l.Synced != null)) fallback = l;
        }
        return fallback;
    }

    static async Task<List<LyricLine>?> SearchSynced(string q, long durationMs)
    {
        var body = await Get($"https://lrclib.net/api/search?{q}");
        if (body == null) return null;
        foreach (var o in JsonDocument.Parse(body).RootElement.EnumerateArray())
        {
            var d = o.TryGetProperty("duration", out var dv) && dv.ValueKind == JsonValueKind.Number ? (long)(dv.GetDouble() * 1000) : 0;
            if (durationMs > 0 && Math.Abs(d - durationMs) > 4000) continue;
            if (Parse(o)?.Synced is { } s) return s;
        }
        return null;
    }

    static async Task<List<LyricLine>?> NetEase(string title, string artist, long durationMs)
    {
        var body = await Get($"https://music.163.com/api/search/get?type=1&limit=10&s={E(title + " " + artist)}");
        if (body == null) return null;
        var root = JsonDocument.Parse(body).RootElement;
        if (!root.TryGetProperty("result", out var r) || !r.TryGetProperty("songs", out var songs)) return null;
        static string N(string x) => new(x.ToLowerInvariant().Where(char.IsLetterOrDigit).ToArray());
        foreach (var song in songs.EnumerateArray())
        {
            var d = song.TryGetProperty("duration", out var dv) ? dv.GetInt64() : 0;
            if (durationMs > 0 && d > 0 && Math.Abs(d - durationMs) > 4000) continue;
            var name = N(song.GetProperty("name").GetString() ?? "");
            if (name.Length == 0 || !(N(title).Contains(name) || name.Contains(N(title)))) continue;
            var lb = await Get($"https://music.163.com/api/song/lyric?lv=1&id={song.GetProperty("id").GetInt64()}");
            if (lb == null) continue;
            var lr = JsonDocument.Parse(lb).RootElement;
            if (!lr.TryGetProperty("lrc", out var lrc) || !lrc.TryGetProperty("lyric", out var lyr) || lyr.GetString() is not { } text) continue;
            var lines = ParseLrc(text).Where(l => !l.Text.Contains("作词") && !l.Text.Contains("作曲")).ToList();
            if (lines.Count > 3) return lines;
        }
        return null;
    }

    static Lyrics? Parse(JsonElement o)
    {
        string? S(string n) => o.TryGetProperty(n, out var v) && v.ValueKind == JsonValueKind.String && !string.IsNullOrWhiteSpace(v.GetString()) ? v.GetString() : null;
        var synced = S("syncedLyrics") is { } s ? ParseLrc(s) : null;
        var plain = S("plainLyrics");
        if ((synced == null || synced.Count == 0) && plain == null) return null;
        return new Lyrics(synced is { Count: > 0 } ? synced : null, plain);
    }

    static List<LyricLine> ParseLrc(string lrc)
    {
        var o = new List<LyricLine>();
        foreach (var raw in lrc.Split('\n'))
        {
            var tags = TimeTag.Matches(raw);
            if (tags.Count == 0) continue;
            var last = tags[^1];
            var text = raw[(last.Index + last.Length)..].Trim();
            foreach (Match t in tags)
            {
                var f = t.Groups[3].Value;
                long ms = f.Length switch { 0 => 0, 1 => long.Parse(f) * 100, 2 => long.Parse(f) * 10, _ => long.Parse(f[..3]) };
                o.Add(new LyricLine(long.Parse(t.Groups[1].Value) * 60000 + long.Parse(t.Groups[2].Value) * 1000 + ms, text));
            }
        }
        return o.OrderBy(l => l.TimeMs).ToList();
    }

    static async Task<string?> Get(string url)
    {
        for (var i = 0; ; i++)
        {
            using var r = await Http.GetAsync(url);
            if (r.IsSuccessStatusCode) return await r.Content.ReadAsStringAsync();
            if ((int)r.StatusCode < 500 || i == 2) return null;
            await Task.Delay(700 * (i + 1));
        }
    }

    static string E(string s) => Uri.EscapeDataString(s);
}
