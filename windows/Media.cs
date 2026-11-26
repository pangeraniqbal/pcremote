using Windows.Media.Control;

namespace PCRemote;

record MediaSnap(bool Active, string Title, string Artist, string App, bool Playing, double Pos, double Dur, bool CanSeek);

/// <summary>Kontrol media lewat System Media Transport Controls (Spotify, browser, VLC, dll).</summary>
sealed class MediaController
{
    static readonly MediaSnap None = new(false, "", "", "", false, 0, 0, false);
    GlobalSystemMediaTransportControlsSessionManager? mgr;

    static async Task<T?> WithTimeout<T>(Task<T> task, int ms = 2000)
    {
        var done = await Task.WhenAny(task, Task.Delay(ms));
        return done == task ? await task : default;
    }

    static async Task<bool> WithTimeoutBool(Task<bool> task, int ms = 2000)
    {
        var done = await Task.WhenAny(task, Task.Delay(ms));
        return done == task && await task;
    }

    async Task<GlobalSystemMediaTransportControlsSessionManager?> Mgr()
    {
        if (mgr != null) return mgr;
        try
        {
            var m = await WithTimeout(GlobalSystemMediaTransportControlsSessionManager.RequestAsync().AsTask(), 2000);
            if (m != null) mgr = m;
        }
        catch { }
        return mgr;
    }

    public async Task<MediaSnap> SnapshotAsync()
    {
        try
        {
            var m = await Mgr();
            var s = m?.GetCurrentSession();
            if (s == null) return None;

            var props = await WithTimeout(s.TryGetMediaPropertiesAsync().AsTask(), 2000);
            if (props == null)
            {
                // WinRT SMTC sempat macet: reset manager agar pulih di siklus berikutnya tanpa memblokir server.
                mgr = null;
                return None;
            }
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
        catch
        {
            mgr = null;
            return None;
        }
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
                    "next" => await WithTimeoutBool(s.TrySkipNextAsync().AsTask(), 2000),
                    "prev" => await WithTimeoutBool(s.TrySkipPreviousAsync().AsTask(), 2000),
                    _ => await WithTimeoutBool(s.TryTogglePlayPauseAsync().AsTask(), 2000),
                };
                if (ok) return;
            }
        }
        catch { mgr = null; }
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
            await WithTimeoutBool(s.TryChangePlaybackPositionAsync(ticks).AsTask(), 2000);
        }
        catch { mgr = null; }
    }
}
