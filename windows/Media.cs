using Windows.Media.Control;

namespace PCRemote;

record MediaSnap(bool Active, string Title, string Artist, string App, bool Playing, double Pos, double Dur, bool CanSeek);

/// <summary>Kontrol media lewat System Media Transport Controls (Spotify, browser, VLC, dll).</summary>
sealed class MediaController
{
    static readonly MediaSnap None = new(false, "", "", "", false, 0, 0, false);
    GlobalSystemMediaTransportControlsSessionManager? mgr;

    async Task<GlobalSystemMediaTransportControlsSessionManager?> Mgr()
    {
        if (mgr != null) return mgr;
        try { mgr = await GlobalSystemMediaTransportControlsSessionManager.RequestAsync(); } catch { }
        return mgr;
    }

    public async Task<MediaSnap> SnapshotAsync()
    {
        try
        {
            var m = await Mgr();
            var s = m?.GetCurrentSession();
            if (s == null) return None;

            var props = await s.TryGetMediaPropertiesAsync();
            var tl = s.GetTimelineProperties();
            var pb = s.GetPlaybackInfo();

            bool playing = pb.PlaybackStatus == GlobalSystemMediaTransportControlsSessionPlaybackStatus.Playing;
            double start = tl.StartTime.TotalSeconds;
            double dur = Math.Max(0, tl.EndTime.TotalSeconds - start);
            double pos = tl.Position.TotalSeconds - start;
            if (playing && tl.LastUpdatedTime.Year > 2000)
                pos += (DateTimeOffset.UtcNow - tl.LastUpdatedTime).TotalSeconds * (pb.PlaybackRate ?? 1.0);
            pos = dur > 0 ? Math.Clamp(pos, 0, dur) : Math.Max(0, pos);
            bool canSeek = dur > 0 && pb.Controls.IsPlaybackPositionEnabled;

            return new MediaSnap(true, props.Title ?? "", props.Artist ?? "", AppName(s.SourceAppUserModelId),
                playing, Math.Round(pos, 1), Math.Round(dur, 1), canSeek);
        }
        catch { return None; }
    }

    static string AppName(string id)
    {
        if (string.IsNullOrEmpty(id)) return "";
        int i = id.IndexOf('!');
        if (i >= 0) id = id[(i + 1)..];
        if (id.EndsWith(".exe", StringComparison.OrdinalIgnoreCase)) id = id[..^4];
        int dot = id.LastIndexOf('.');
        if (dot >= 0 && dot < id.Length - 1) id = id[(dot + 1)..];
        return id.Length == 0 ? "" : char.ToUpper(id[0]) + id[1..];
    }

    public async Task Cmd(string a)
    {
        try
        {
            var s = (await Mgr())?.GetCurrentSession();
            if (s != null)
            {
                bool ok = a switch
                {
                    "next" => await s.TrySkipNextAsync(),
                    "prev" => await s.TrySkipPreviousAsync(),
                    _ => await s.TryTogglePlayPauseAsync(),
                };
                if (ok) return;
            }
        }
        catch { }
        // Tidak ada sesi media / aksi ditolak -> pakai tombol media global.
        Input.Combo(null, a switch { "next" => "MediaNext", "prev" => "MediaPrev", _ => "MediaPlayPause" });
    }

    public async Task Seek(double sec)
    {
        try
        {
            var s = (await Mgr())?.GetCurrentSession();
            if (s == null) return;
            var tl = s.GetTimelineProperties();
            long ticks = (long)((Math.Max(0, sec) + tl.StartTime.TotalSeconds) * TimeSpan.TicksPerSecond);
            await s.TryChangePlaybackPositionAsync(ticks);
        }
        catch { }
    }
}
