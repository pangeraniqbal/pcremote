using System.Drawing.Drawing2D;
using System.Drawing.Imaging;
using System.Security.Cryptography;
using Windows.Media.Control;

namespace PCRemote;

record MediaSessionItem(string Id, string App, string Title, bool Playing);

record MediaSnap(
    bool Active,
    string Title,
    string Artist,
    string App,
    bool Playing,
    double Pos,
    double Dur,
    bool CanSeek,
    string SessionId,
    string ArtId,
    string ArtBase64,
    List<MediaSessionItem> Sessions);

/// <summary>
/// Kontrol media lewat System Media Transport Controls (Spotify, browser, VLC, Apple Music, dll.)
/// lengkap dengan Album Art (cache JPEG ringan per lagu) dan pemilihan sumber pemutar media (multi-session).
/// </summary>
sealed class MediaController
{
    static readonly MediaSnap None = new(false, "", "", "", false, 0, 0, false, "", "", "", new List<MediaSessionItem>());
    static readonly ImageCodecInfo? JpegCodec = ImageCodecInfo.GetImageEncoders()
        .FirstOrDefault(c => c.FormatID == ImageFormat.Jpeg.Guid);

    readonly object gate = new();
    GlobalSystemMediaTransportControlsSessionManager? mgr;
    GlobalSystemMediaTransportControlsSession? hookedSession;
    string preferredSessionId = "";
    int dirtyFlag = 1;

    // Cache cover album per lagu + pengambilan asinkron di background agar tidak menahan StateLoop saat lagu berganti
    public event Action? ArtUpdated;
    public event Action? StateChanged;
    string cachedArtTrackKey = "";
    string cachedArtId = "";
    string cachedArtB64 = "";
    string artFetchingKey = "";
    long lastArtMissTick;
    readonly Dictionary<string, string> secondaryTitles = new(StringComparer.OrdinalIgnoreCase);

    public void MarkDirty() => Volatile.Write(ref dirtyFlag, 1);
    public bool ConsumeDirty() => Interlocked.Exchange(ref dirtyFlag, 0) != 0;

    void NotifyChanged()
    {
        Volatile.Write(ref dirtyFlag, 1);
        try { StateChanged?.Invoke(); } catch { }
    }

    void OnCurrentSessionChanged(GlobalSystemMediaTransportControlsSessionManager sender, CurrentSessionChangedEventArgs args) => NotifyChanged();
    void OnSessionsChanged(GlobalSystemMediaTransportControlsSessionManager sender, SessionsChangedEventArgs args) => NotifyChanged();
    void OnMediaPropsChanged(GlobalSystemMediaTransportControlsSession sender, MediaPropertiesChangedEventArgs args) => NotifyChanged();
    void OnPlaybackInfoChanged(GlobalSystemMediaTransportControlsSession sender, PlaybackInfoChangedEventArgs args) => NotifyChanged();
    void OnTimelinePropsChanged(GlobalSystemMediaTransportControlsSession sender, TimelinePropertiesChangedEventArgs args) => NotifyChanged();

    void HookSession(GlobalSystemMediaTransportControlsSession? s)
    {
        GlobalSystemMediaTransportControlsSession? prev;
        lock (gate)
        {
            if (ReferenceEquals(hookedSession, s)) return;
            prev = hookedSession;
            hookedSession = s;
        }
        if (prev != null)
        {
            try { prev.MediaPropertiesChanged -= OnMediaPropsChanged; } catch { }
            try { prev.PlaybackInfoChanged -= OnPlaybackInfoChanged; } catch { }
            try { prev.TimelinePropertiesChanged -= OnTimelinePropsChanged; } catch { }
        }
        if (s != null)
        {
            try { s.MediaPropertiesChanged += OnMediaPropsChanged; } catch { }
            try { s.PlaybackInfoChanged += OnPlaybackInfoChanged; } catch { }
            try { s.TimelinePropertiesChanged += OnTimelinePropsChanged; } catch { }
        }
    }

    public void SelectSession(string? sessionId)
    {
        lock (gate)
        {
            preferredSessionId = (sessionId ?? "").Trim();
            cachedArtTrackKey = "";
            artFetchingKey = "";
        }
        MarkDirty();
    }

    static async Task<T?> WithTimeout<T>(Task<T> task, int ms = 2000)
    {
        using var delayCts = new CancellationTokenSource();
        var done = await Task.WhenAny(task, Task.Delay(ms, delayCts.Token));
        if (done == task)
        {
            delayCts.Cancel();
            return await task;
        }
        return default;
    }

    static async Task<bool> WithTimeoutBool(Task<bool> task, int ms = 2000)
    {
        using var delayCts = new CancellationTokenSource();
        var done = await Task.WhenAny(task, Task.Delay(ms, delayCts.Token));
        if (done == task)
        {
            delayCts.Cancel();
            return await task;
        }
        return false;
    }

    async Task<GlobalSystemMediaTransportControlsSessionManager?> Mgr()
    {
        if (mgr != null) return mgr;
        try
        {
            var m = await WithTimeout(GlobalSystemMediaTransportControlsSessionManager.RequestAsync().AsTask(), 2000);
            if (m != null)
            {
                try { m.CurrentSessionChanged += OnCurrentSessionChanged; } catch { }
                try { m.SessionsChanged += OnSessionsChanged; } catch { }
                mgr = m;
            }
        }
        catch { }
        return mgr;
    }

    GlobalSystemMediaTransportControlsSession? ResolveSession(
        GlobalSystemMediaTransportControlsSessionManager? m,
        out List<GlobalSystemMediaTransportControlsSession> all)
    {
        all = new List<GlobalSystemMediaTransportControlsSession>();
        if (m == null) return null;
        try
        {
            var list = m.GetSessions();
            if (list != null)
            {
                for (int i = 0; i < list.Count; i++) all.Add(list[i]);
            }
        }
        catch { }

        string pref;
        lock (gate) pref = preferredSessionId;
        if (pref.Length > 0)
        {
            var match = all.FirstOrDefault(x => string.Equals(x.SourceAppUserModelId, pref, StringComparison.OrdinalIgnoreCase));
            if (match != null) return match;
            lock (gate)
            {
                if (string.Equals(preferredSessionId, pref, StringComparison.OrdinalIgnoreCase))
                    preferredSessionId = "";
            }
        }
        return m.GetCurrentSession() ?? all.FirstOrDefault();
    }

    public async Task<MediaSnap> SnapshotAsync()
    {
        try
        {
            var m = await Mgr();
            var s = ResolveSession(m, out var all);
            HookSession(s);
            if (s == null)
            {
                lock (gate)
                {
                    cachedArtTrackKey = "";
                    cachedArtId = "";
                    cachedArtB64 = "";
                    secondaryTitles.Clear();
                }
                return None;
            }

            var props = await WithTimeout(s.TryGetMediaPropertiesAsync().AsTask(), 2000);
            if (props == null)
            {
                mgr = null;
                return None;
            }
            var tl = s.GetTimelineProperties();
            var pb = s.GetPlaybackInfo();

            string sid = s.SourceAppUserModelId ?? "";
            string title = props.Title ?? "";
            string artist = props.Artist ?? "";
            string app = AppName(sid);

            bool playing = pb.PlaybackStatus == GlobalSystemMediaTransportControlsSessionPlaybackStatus.Playing;
            double start = tl.StartTime.TotalSeconds;
            double dur = Math.Max(0, tl.EndTime.TotalSeconds - start);
            double pos = tl.Position.TotalSeconds - start;
            if (playing && tl.LastUpdatedTime.Year > 2000)
                pos += (DateTimeOffset.UtcNow - tl.LastUpdatedTime).TotalSeconds * (pb.PlaybackRate ?? 1.0);
            pos = dur > 0 ? Math.Clamp(pos, 0, dur) : Math.Max(0, pos);
            bool canSeek = dur > 0 && pb.Controls.IsPlaybackPositionEnabled;

            // Cover Album (metadata dikirim instan 0 ms; pembacaan + resize JPEG thumbnail berjalan asinkron di background!)
            string trackKey = $"{sid}|{title}|{artist}";
            string artId, artB64;
            bool launchArtFetch = false;
            lock (gate)
            {
                bool same = trackKey == cachedArtTrackKey;
                bool retryMiss = same && cachedArtId.Length == 0 && Environment.TickCount64 - lastArtMissTick > 3000;
                if (!same)
                {
                    cachedArtTrackKey = trackKey;
                    cachedArtId = "";
                    cachedArtB64 = "";
                    lastArtMissTick = 0;
                }
                artId = cachedArtId;
                artB64 = cachedArtB64;
                if ((!same || retryMiss) && artFetchingKey != trackKey)
                {
                    artFetchingKey = trackKey;
                    launchArtFetch = true;
                }
            }

            if (launchArtFetch)
            {
                var thumbRef = props.Thumbnail;
                _ = FetchThumbnailAsync(trackKey, thumbRef);
            }

            // Daftar semua pemutar media terbuka di Windows (paralel timeout ketat 150 ms agar sesi macet tidak menahan StateLoop)
            var sessions = new List<MediaSessionItem>(all.Count);
            if (all.Count > 1)
            {
                var seenIds = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
                var unique = new List<(string Id, GlobalSystemMediaTransportControlsSession Sess)>(all.Count);
                foreach (var sess in all)
                {
                    try
                    {
                        string xid = sess.SourceAppUserModelId ?? "";
                        if (xid.Length == 0 || !seenIds.Add(xid)) continue;
                        unique.Add((xid, sess));
                    }
                    catch { }
                }

                var tasks = new Task<MediaSessionItem?>[unique.Count];
                for (int i = 0; i < unique.Count; i++)
                {
                    var (xid, sess) = unique[i];
                    if (string.Equals(xid, sid, StringComparison.OrdinalIgnoreCase))
                    {
                        tasks[i] = Task.FromResult<MediaSessionItem?>(new MediaSessionItem(xid, app, title, playing));
                    }
                    else
                    {
                        tasks[i] = ReadSecondarySessionAsync(xid, sess);
                    }
                }
                var results = await Task.WhenAll(tasks);
                foreach (var item in results)
                    if (item != null) sessions.Add(item);
            }
            else if (sid.Length > 0)
            {
                sessions.Add(new MediaSessionItem(sid, app, title, playing));
            }

            return new MediaSnap(
                true, title, artist, app, playing, Math.Round(pos, 1), Math.Round(dur, 1), canSeek,
                sid, artId, artB64, sessions);
        }
        catch
        {
            mgr = null;
            return None;
        }
    }

    async Task<MediaSessionItem?> ReadSecondarySessionAsync(string xid, GlobalSystemMediaTransportControlsSession sess)
    {
        try
        {
            bool xPlay = false;
            try
            {
                var xpb = sess.GetPlaybackInfo();
                xPlay = xpb.PlaybackStatus == GlobalSystemMediaTransportControlsSessionPlaybackStatus.Playing;
            }
            catch { }

            var xp = await WithTimeout(sess.TryGetMediaPropertiesAsync().AsTask(), 150);
            string xTitle;
            if (xp != null)
            {
                xTitle = xp.Title ?? "";
                lock (gate)
                {
                    if (secondaryTitles.Count > 32) secondaryTitles.Clear();
                    secondaryTitles[xid] = xTitle;
                }
            }
            else
            {
                lock (gate) secondaryTitles.TryGetValue(xid, out xTitle!);
                xTitle ??= "";
            }
            return new MediaSessionItem(xid, AppName(xid), xTitle, xPlay);
        }
        catch
        {
            return null;
        }
    }

    async Task FetchThumbnailAsync(string trackKey, Windows.Storage.Streams.IRandomAccessStreamReference? thumb)
    {
        var (newId, newB64) = await TryReadThumbnailAsync(thumb);
        bool notify = false;
        lock (gate)
        {
            if (artFetchingKey == trackKey) artFetchingKey = "";
            if (cachedArtTrackKey == trackKey)
            {
                if (newId.Length > 0 && newId != cachedArtId)
                {
                    cachedArtId = newId;
                    cachedArtB64 = newB64;
                    notify = true;
                }
                else if (newId.Length == 0)
                {
                    lastArtMissTick = Environment.TickCount64;
                }
            }
        }
        if (notify)
        {
            MarkDirty();
            try { ArtUpdated?.Invoke(); } catch { }
        }
    }

    static async Task<(string Id, string B64)> TryReadThumbnailAsync(Windows.Storage.Streams.IRandomAccessStreamReference? thumb)
    {
        try
        {
            if (thumb == null) return ("", "");
            using var winrtStream = await WithTimeout(thumb.OpenReadAsync().AsTask(), 1500);
            if (winrtStream == null || winrtStream.Size == 0 || winrtStream.Size > 8 * 1024 * 1024)
                return ("", "");

            using var netStream = winrtStream.AsStreamForRead();
            using var rawMs = new MemoryStream();
            await netStream.CopyToAsync(rawMs);
            if (rawMs.Length == 0) return ("", "");
            rawMs.Position = 0;

            using var img = Image.FromStream(rawMs, useEmbeddedColorManagement: false, validateImageData: false);
            if (img.Width < 16 || img.Height < 16) return ("", "");

            const int MaxDim = 320;
            double scale = Math.Min(1.0, (double)MaxDim / Math.Max(img.Width, img.Height));
            int tw = Math.Max(16, (int)Math.Round(img.Width * scale));
            int th = Math.Max(16, (int)Math.Round(img.Height * scale));

            using var bmp = new Bitmap(tw, th, PixelFormat.Format24bppRgb);
            using (var g = Graphics.FromImage(bmp))
            {
                g.CompositingQuality = CompositingQuality.HighQuality;
                g.InterpolationMode = InterpolationMode.HighQualityBicubic;
                g.SmoothingMode = SmoothingMode.HighQuality;
                g.Clear(Color.Black);
                g.DrawImage(img, 0, 0, tw, th);
            }

            using var outMs = new MemoryStream();
            if (JpegCodec != null)
            {
                using var ep = new EncoderParameters(1);
                ep.Param[0] = new EncoderParameter(System.Drawing.Imaging.Encoder.Quality, 80L);
                bmp.Save(outMs, JpegCodec, ep);
            }
            else
            {
                bmp.Save(outMs, ImageFormat.Jpeg);
            }

            byte[] jpg = outMs.ToArray();
            if (jpg.Length == 0 || jpg.Length > 120 * 1024) return ("", "");
            string id = Convert.ToHexString(SHA256.HashData(jpg).AsSpan(0, 8)).ToLowerInvariant();
            return (id, Convert.ToBase64String(jpg));
        }
        catch
        {
            return ("", "");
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
        MarkDirty();
        try
        {
            var m = await Mgr();
            var s = ResolveSession(m, out _);
            if (s != null)
            {
                bool ok = a switch
                {
                    "next" => await WithTimeoutBool(s.TrySkipNextAsync().AsTask(), 2000),
                    "prev" => await WithTimeoutBool(s.TrySkipPreviousAsync().AsTask(), 2000),
                    "stop" => await WithTimeoutBool(s.TryStopAsync().AsTask(), 2000),
                    _ => await WithTimeoutBool(s.TryTogglePlayPauseAsync().AsTask(), 2000),
                };
                if (ok) return;
            }
        }
        catch { mgr = null; }
        Input.Combo(null, a switch { "next" => "MediaNext", "prev" => "MediaPrev", "stop" => "MediaStop", _ => "MediaPlayPause" });
    }

    public async Task Seek(double sec)
    {
        MarkDirty();
        try
        {
            var m = await Mgr();
            var s = ResolveSession(m, out _);
            if (s == null) return;
            var tl = s.GetTimelineProperties();
            long ticks = (long)((Math.Max(0, sec) + tl.StartTime.TotalSeconds) * TimeSpan.TicksPerSecond);
            await WithTimeoutBool(s.TryChangePlaybackPositionAsync(ticks).AsTask(), 2000);
        }
        catch { mgr = null; }
    }
}
