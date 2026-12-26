using System.Buffers.Binary;
using System.Collections.Concurrent;
using System.Diagnostics;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Security;
using System.Net.Sockets;
using System.Net.WebSockets;
using System.Security.Authentication;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Text.Json;
using Microsoft.Win32;

namespace PCRemote;

/// <summary>
/// Ring buffer terbatas 16 slot (80 ms maks) khusus koneksi WebSocket audio terpisah (audio.sub).
/// Bebas alokasi heap per paket & membuang paket terlama bila TCP melambat agar delay tidak menumpuk.
/// </summary>
sealed class AudioSink : IDisposable
{
    const int Slots = 16;
    readonly object gate = new();
    readonly byte[][] bufs = Enumerable.Range(0, Slots).Select(_ => new byte[16 + 1024]).ToArray();
    readonly int[] lens = new int[Slots];
    int head, count;
    readonly SemaphoreSlim sig = new(0, 1);

    public void Enqueue(byte[] pkt, int len)
    {
        if (len <= 0 || len > 16 + 1024) return;
        lock (gate)
        {
            if (count == Slots)
            {
                head = (head + 1) % Slots;
                count--;
            }
            int idx = (head + count) % Slots;
            Buffer.BlockCopy(pkt, 0, bufs[idx], 0, len);
            lens[idx] = len;
            count++;
        }
        try { sig.Release(); } catch { }
    }

    public async Task<int> WaitPacketAsync(byte[] dst, CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            lock (gate)
            {
                if (count > 0)
                {
                    int len = lens[head];
                    Buffer.BlockCopy(bufs[head], 0, dst, 0, len);
                    head = (head + 1) % Slots;
                    count--;
                    return len;
                }
            }
            await sig.WaitAsync(ct);
        }
        return 0;
    }

    public void Dispose()
    {
        try { sig.Dispose(); } catch { }
    }
}

sealed class Client
{
    public int Id;
    public TcpClient? Tcp;
    public WebSocket Ws = null!;
    public string Ip = "";
    public string? DeviceId;
    public string Name = "";
    public volatile bool Authed;
    public volatile bool IsScreen;
    public int ScreenMon;
    public CancellationTokenSource? ScreenCts;
    public ScreenSink? ScreenSink;
    public volatile bool IsAudio;
    public volatile bool IsWebcam;
    public int AudioSid;
    public CancellationTokenSource? AudioCts;
    public AudioSink? AudioSink;
    public int Closed;
    public long LastWsSeen;
    public long LastInputSeen;
    public int HeldBtnMask;
    public int UdpSid;
    public byte[]? UdpKey;
    public uint LastUdpSeq;
    public uint LastGpUdpSeq;
    public volatile bool AudioWant;
    public volatile bool AudioOpus;
    public long AudioWantAt;
    public volatile bool AudioUdpEverOk;
    public volatile bool MixerWatch;
    public volatile bool MixerNeedsInitial;
    public volatile bool LiveWatch;
    public volatile bool LiveNeedsInitial;
    public readonly object LiveIconsGate = new();
    public readonly HashSet<string> SentLiveIcons = new(StringComparer.OrdinalIgnoreCase);
    public IPEndPoint? AudioUdpEp;
    public long AudioUdpLastSeen;
    public uint AudioSeq;
    public string LastArtId = "";
    public readonly SemaphoreSlim SendLock = new(1, 1);
}

/// <summary>
/// Server: TCP + TLS + WebSocket (ditulis tanpa ASP.NET agar ringan), UDP discovery,
/// autentikasi PIN/token, dan pengiriman status media/audio.
/// </summary>
sealed class RemoteServer : IDisposable
{
    public const int Port = 45820;
    public const string AppVersion = "26.5";
    const string WsGuid = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

    public event Action? Changed;
    public Config Cfg { get; }
    public PinGuard Pin { get; }
    public string CertFingerprint => Convert.ToHexString(cert.GetCertHash(HashAlgorithmName.SHA256)).ToLowerInvariant();

    readonly X509Certificate2 cert;
    readonly MediaController media = new();
    readonly MacroRunner macros = new();
    readonly AudioStreamer audioStream = new();
    readonly ScreenStreamer screenStream = new(0);
    readonly ScreenStreamer extScreenStream = new(1);
    readonly GamepadManager gamepad = new();
    readonly Handoff.FileReceiver fileReceiver = new();
    long gamepadOpGen;
    int extOwnerClientId;
    long extAbandonedAt;
    long extStreamDetachedAt;
    AudioEndpointWatcher? audioWatcher;
    volatile bool outputsDirty;
    readonly object audioPktGate = new();
    readonly byte[] audioPkt = new byte[16 + 1024];
    readonly byte[] prevOpusBuf = new byte[512];
    int prevOpusLen;
    long prevOpusTick;
    readonly ConcurrentDictionary<int, Client> clients = new();
    readonly ConcurrentDictionary<int, Client> udpClients = new();
    readonly SemaphoreSlim wake = new(0, 1);
    readonly SemaphoreSlim mixerWake = new(0, 1);
    readonly CancellationTokenSource cts = new();
    readonly object netGate = new();
    readonly object soundChainGate = new();
    Task soundChain = Task.CompletedTask;
    CancellationTokenSource netCts = new();
    long lastNetResetTick;
    volatile UdpClient? activeUdp;
    volatile TcpListener? listener;
    int nextId;
    int disposed;

    public RemoteServer(Config cfg, PinGuard pin)
    {
        Cfg = cfg;
        Pin = pin;
        cert = Tls.LoadOrCreate();
    }

    public void Start()
    {
        try { SystemEvents.PowerModeChanged += OnPowerModeChanged; } catch { }
        try { NetworkChange.NetworkAddressChanged += OnNetworkChanged; } catch { }
        try { NetworkChange.NetworkAvailabilityChanged += OnNetworkAvailabilityChanged; } catch { }
        Soundboard.StateChanged += OnSoundState;
        SystemControl.BrightnessApplied += OnBrightnessApplied;
        AudioController.AudioChanged += OnAudioChanged;
        AudioController.MixerDirty += OnMixerDirty;
        AudioController.DefaultOutputChanged += OnDefaultOutputChanged;
        macros.StateChanged += OnMacroStateChanged;
        media.ArtUpdated += OnMediaArtUpdated;
        media.StateChanged += OnMediaStateChanged;
        screenStream.ModeChanged += OnScreenModeChanged;
        extScreenStream.ModeChanged += OnExtScreenModeChanged;
        screenStream.IdleStopped += OnScreenIdleStopped;
        extScreenStream.IdleStopped += OnScreenIdleStopped;
        screenStream.TargetChanged += OnScreenTargetChanged;
        VirtualMicManager.StateChanged += OnVirtualMicStateChanged;
        WebcamManager.StateChanged += OnWebcamStateChanged;
        MemoryTrimmer.IsBusyCheck = () => screenStream.HasClients || extScreenStream.HasClients || audioStream.IsRunning || VirtualMicManager.IsPhoneMicActive || WebcamManager.IsActive;
        _ = Task.Run(VirtualMicManager.EnsureIdleHidden);
        _ = Task.Run(() => DisplayManager.EnsureIdleClean(disableDevice: true));
        audioWatcher = new AudioEndpointWatcher(
            onDefaultChanged: id => OnDefaultOutputChanged(id),
            onTopologyChanged: () =>
            {
                outputsDirty = true;
                KickMixer(180);
            });
        _ = Task.Run(AcceptLoop);
        _ = Task.Run(DiscoveryLoop);
        _ = Task.Run(StateLoop);
        _ = Task.Run(MixerLoop);
    }

    void OnAudioChanged() => Kick();

    void OnMediaArtUpdated() { media.MarkDirty(); Kick(); }

    void OnMediaStateChanged() => Kick();

    void OnMixerDirty() => KickMixer(80);

    void OnScreenIdleStopped() => MemoryTrimmer.ScheduleTrim(1500, compactLoh: true);

    static object ScreenTargetMsg(ScreenTarget t, string note = "") => new
    {
        t = "screen.target",
        kind = t.Kind,
        hwnd = t.Hwnd,
        title = t.Title,
        proc = t.Proc,
        x = t.CropX,
        y = t.CropY,
        w = t.CropW,
        h = t.CropH,
        minimized = t.Minimized,
        note,
    };

    void OnScreenTargetChanged(ScreenTarget t, string note) => Broadcast(ScreenTargetMsg(t, note));

    void OnDefaultOutputChanged(string newDevId)
    {
        VirtualMicManager.GuardDefaultRender(newDevId);
        audioStream.NotifyOutputChanged(newDevId);
        outputsDirty = true;
        Kick(120);
        // Windows memerlukan ~200-500 ms untuk memindahkan sesi audio aplikasi ke perangkat baru
        KickMixer(260);
        KickMixer(650);
    }

    void OnVirtualMicStateChanged(VirtualMicState st)
    {
        Broadcast(MicStateMsg(st));
        Broadcast(DriversMsg());
        Raise();
    }

    static object MicStateMsg(VirtualMicState st) => new
    {
        t = "mic.state",
        active = st.Active,
        mode = st.Mode,
        vbcable = st.VbCableInstalled,
        soundToMic = st.SoundToMic,
        autoDefault = st.AutoDefault,
        err = st.Error,
    };

    public void ShutdownVirtualDevicesBeforeDriverChange()
    {
        DisplayManager.Deactivate(forceIfMttVdd: true);
        VirtualMicManager.Shutdown();
        WebcamManager.Shutdown();
    }

    void OnWebcamStateChanged(WebcamState st)
    {
        Broadcast(new
        {
            t = "webcam.state",
            active = st.Active,
            available = st.Available,
            codec = st.Codec,
            w = st.Width,
            h = st.Height,
            fps = st.Fps,
            err = st.Error,
        });
        Broadcast(DriversMsg());
        Raise();
    }

    void OnMacroStateChanged(string kind)
    {
        switch (kind)
        {
            case "output":
                _ = Task.Run(() => Broadcast(AudioOutputsMsg()));
                Kick(120);
                KickMixer(260);
                KickMixer(650);
                break;
            case "mixer":
                KickMixer(80);
                break;
            case "audio":
                AudioController.MarkDirty();
                Kick(60);
                break;
            case "sys":
                _ = Task.Run(async () =>
                {
                    try { Broadcast(SysMsg(await SystemControl.SnapshotAsync(forceRadio: true))); } catch { }
                });
                break;
        }
    }

    void OnBrightnessApplied()
    {
        _ = Task.Run(async () =>
        {
            try
            {
                if (!clients.Values.Any(x => x.Authed)) return;
                Broadcast(SysMsg(await SystemControl.SnapshotAsync()));
            }
            catch { }
        });
    }

    void OnSoundState(bool playing, string id, string name, int durMs) =>
        Broadcast(new { t = "sound.state", playing, id, name, durMs });

    ScreenStreamer StreamFor(int mon) => mon >= 1 ? extScreenStream : screenStream;

    public void NotifyDriversChanged()
    {
        _ = Task.Run(() => Broadcast(DriversMsg()));
        Raise();
    }

    object DriversMsg()
    {
        var d = DriverManager.GetStatus();
        var ext = DisplayManager.GetSnapshot();
        return new
        {
            t = "drivers.status",
            vigem = d.ViGEmInstalled,
            vdd = d.VddInstalled,
            vbcable = d.VbCableInstalled,
            vcam = d.VCamInstalled,
            extActive = ext.Active,
            monitors = ext.MonitorCount,
            gamepadActive = gamepad.IsActive,
            gamepadMode = gamepad.ActiveModeCode,
            micActive = VirtualMicManager.IsPhoneMicActive,
            soundToMic = VirtualMicManager.IsSoundToMicActive,
            webcamActive = WebcamManager.IsActive,
        };
    }

    static object ExtMsg(ExtDisplaySnap s) => new
    {
        t = "ext.state",
        active = s.Active,
        w = s.Width,
        h = s.Height,
        side = s.Side,
        portrait = s.Portrait,
        byUs = s.ExtendedByUs,
        vdd = s.VddInstalled,
        monitors = s.MonitorCount,
        err = s.Error,
    };

    void OnScreenModeChanged()
    {
        string mode = screenStream.ActiveMode;
        if (!string.IsNullOrEmpty(mode))
        {
            foreach (var c in clients.Values)
            {
                if (c.IsScreen && c.ScreenMon == 0 && c.ScreenSink != null)
                {
                    string codec = c.ScreenSink.UseH264 ? "h264" : "jpeg";
                    _ = SendAsync(c, new { t = "screen.codec", codec, mode });
                }
            }
        }
        Raise();
    }

    void OnExtScreenModeChanged()
    {
        string mode = extScreenStream.ActiveMode;
        if (!string.IsNullOrEmpty(mode))
        {
            foreach (var c in clients.Values)
            {
                if (c.IsScreen && c.ScreenMon == 1 && c.ScreenSink != null)
                {
                    string codec = c.ScreenSink.UseH264 ? "h264" : "jpeg";
                    _ = SendAsync(c, new { t = "screen.codec", codec, mode });
                }
            }
        }
        Raise();
    }

    public string StreamSummary()
    {
        var parts = new List<string>(4);
        string sm = screenStream.ActiveMode;
        if (!string.IsNullOrEmpty(sm)) parts.Add(sm);
        string em = extScreenStream.ActiveMode;
        if (!string.IsNullOrEmpty(em)) parts.Add("Display #2 " + em);
        string gm = gamepad.ActiveModeLabel;
        if (!string.IsNullOrEmpty(gm)) parts.Add(gm);
        string mm = VirtualMicManager.ActiveModeLabel;
        if (!string.IsNullOrEmpty(mm)) parts.Add(mm);
        string wm = WebcamManager.ActiveModeLabel;
        if (!string.IsNullOrEmpty(wm)) parts.Add(wm);
        long now = Environment.TickCount64;
        bool udpAud = clients.Values.Any(x => x.Authed && x.AudioWant && x.AudioUdpEp != null && now - Volatile.Read(ref x.AudioUdpLastSeen) < 12000);
        bool wsAud = clients.Values.Any(x => x.IsAudio);
        if (udpAud || wsAud)
        {
            bool opus = clients.Values.Any(x => ((x.Authed && x.AudioWant) || x.IsAudio) && x.AudioOpus);
            parts.Add((opus ? "Opus " : "PCM ") + (udpAud ? "UDP" : "WS"));
        }
        return string.Join(" · ", parts);
    }

    void EnqueueSound(Func<Task> work)
    {
        lock (soundChainGate)
        {
            soundChain = soundChain.ContinueWith(async _ =>
            {
                try { await work(); } catch { }
            }, TaskScheduler.Default).Unwrap();
        }
    }

    CancellationToken CurrentNetToken()
    {
        lock (netGate) return cts.IsCancellationRequested ? cts.Token : netCts.Token;
    }

    /// <summary>
    /// Memaksa TcpListener dan UdpClient melakukan rebind bersih (mis. setelah laptop bangun dari Hibernate/Sleep
    /// atau adaptor Wi-Fi mendapat IP DHCP baru). Koneksi klien yang sedang sehat tidak terputus kecuali killClients=true.
    /// </summary>
    public void ResetNetwork(bool killClients = false, bool force = false)
    {
        if (cts.IsCancellationRequested) return;
        long now = Environment.TickCount64;
        if (!force && now - Interlocked.Read(ref lastNetResetTick) < 1500) return;
        Interlocked.Exchange(ref lastNetResetTick, now);

        if (killClients)
        {
            foreach (var c in clients.Values) Kill(c);
        }

        CancellationTokenSource old;
        lock (netGate)
        {
            old = netCts;
            netCts = new CancellationTokenSource();
        }
        try { old.Cancel(); } catch { }
        // Dispose old CTS setelah loop sempat merespons
        _ = Task.Delay(2000).ContinueWith(_ => { try { old.Dispose(); } catch { } });
        Kick(200);
    }

    void OnPowerModeChanged(object? sender, PowerModeChangedEventArgs e)
    {
        if (e.Mode == PowerModes.Resume)
        {
            // Setelah laptop bangun dari Hibernate/Sleep: tutup sesi pre-sleep & rebind penuh TCP + UDP.
            ResetNetwork(killClients: true, force: true);
            // Bersihkan monitor virtual MttVDD bila Windows otomatis mengaktifkannya saat bangun dari Sleep.
            _ = Task.Run(async () =>
            {
                try
                {
                    await Task.Delay(1500, cts.Token);
                    if (!cts.IsCancellationRequested && Volatile.Read(ref extOwnerClientId) == 0 && !extScreenStream.HasClients)
                        DisplayManager.EnsureIdleClean(disableDevice: true);
                }
                catch { }
            });
            // Rebind ulang 5 detik kemudian (saat driver Wi-Fi selesai konek & dapat IP) bila belum ada HP yang tersambung.
            _ = Task.Run(async () =>
            {
                try
                {
                    await Task.Delay(5000, cts.Token);
                    if (!cts.IsCancellationRequested && clients.IsEmpty)
                        ResetNetwork(killClients: false, force: true);
                }
                catch { }
            });
        }
    }

    void OnNetworkChanged(object? sender, EventArgs e)
    {
        // TcpListener & UdpClient pada 0.0.0.0 otomatis melayani IP baru.
        // Jangan bongkar listener yang masih sehat saat Bluetooth/IPv6 berkedip — hanya rebind bila mati!
        _ = Task.Run(async () =>
        {
            try
            {
                await Task.Delay(800, cts.Token);
                if (!cts.IsCancellationRequested && (listener == null || activeUdp == null))
                    ResetNetwork(killClients: false, force: false);
            }
            catch { }
        });
    }

    void OnNetworkAvailabilityChanged(object? sender, NetworkAvailabilityEventArgs e)
    {
        SystemControl.InvalidateRadioCache();
        if (e.IsAvailable) OnNetworkChanged(sender, EventArgs.Empty);
    }

    public List<string> ConnectedIds() =>
        clients.Values.Where(c => c.Authed && c.DeviceId != null).Select(c => c.DeviceId!).Distinct().ToList();

    public List<string> ConnectedNames() =>
        clients.Values.Where(c => c.Authed).Select(c => c.Name).Distinct().ToList();

    void Kill(Client c)
    {
        bool first = Interlocked.Exchange(ref c.Closed, 1) == 0;
        bool wasScreen = c.IsScreen;
        int screenMon = c.ScreenMon;
        bool wasAudio = c.IsAudio;
        bool wasWebcam = c.IsWebcam;
        c.Authed = false;
        c.IsScreen = false;
        c.IsAudio = false;
        c.IsWebcam = false;
        c.AudioWant = false;
        c.AudioOpus = false;
        c.AudioUdpEverOk = false;
        c.MixerWatch = false;
        c.AudioUdpEp = null;
        var scts = Interlocked.Exchange(ref c.ScreenCts, null);
        if (scts != null) { try { scts.Cancel(); } catch { } }
        Interlocked.Exchange(ref c.ScreenSink, null);
        var acts = Interlocked.Exchange(ref c.AudioCts, null);
        if (acts != null) { try { acts.Cancel(); } catch { } }
        var asink = Interlocked.Exchange(ref c.AudioSink, null);
        asink?.Dispose();
        if (wasScreen)
        {
            StreamFor(screenMon).Unregister(c.Id);
            if (screenMon == 1 && DisplayManager.IsActive && !extScreenStream.HasClients)
                Volatile.Write(ref extStreamDetachedAt, Environment.TickCount64);
        }
        if (wasWebcam) WebcamManager.Stop(c.Id);
        bool closedGp = false;
        if (!wasScreen && !wasAudio && !wasWebcam && gamepad.IsOwnedBy(c.Id))
        {
            Interlocked.Increment(ref gamepadOpGen);
            closedGp = gamepad.Close(c.Id);
        }
        if (!wasScreen && !wasAudio && !wasWebcam && Volatile.Read(ref extOwnerClientId) == c.Id && DisplayManager.IsActive)
        {
            Volatile.Write(ref extAbandonedAt, Environment.TickCount64);
        }
        if (!wasScreen && !wasAudio && !wasWebcam)
        {
            fileReceiver.AbortAllForClient(c.Id);
            VirtualMicManager.OnClientDisconnected(c.Id, clients.Values.Any(x => x.Authed));
        }
        if (Interlocked.Exchange(ref c.HeldBtnMask, 0) != 0) Input.ReleaseAllHeld();
        clients.TryRemove(c.Id, out _);
        if (!wasScreen && !wasAudio && c.UdpSid != 0) udpClients.TryRemove(c.UdpSid, out _);
        try { c.Ws.Abort(); } catch { }
        try { c.Tcp?.Dispose(); } catch { }
        if (first)
        {
            SyncAudioStream();
            if ((!wasScreen && !wasAudio) || closedGp) Raise();
        }
    }

    public void Disconnect(string deviceId)
    {
        foreach (var c in clients.Values.Where(c => c.DeviceId == deviceId))
            Kill(c);
    }

    /// <summary>Beritahu HP secara instan bahwa perangkat dihapus lalu putuskan sesi.</summary>
    public void Revoke(string deviceId)
    {
        var targets = clients.Values.Where(c => c.DeviceId == deviceId).ToList();
        if (targets.Count == 0) return;
        _ = Task.Run(async () =>
        {
            foreach (var c in targets)
            {
                try { await SendAsync(c, new { t = "unpaired", reason = "bad_token" }); } catch { }
            }
            await Task.Delay(150);
            foreach (var c in targets) Kill(c);
        });
    }

    void Raise() => Changed?.Invoke();

    // ------------------------------------------------------------ accept / TLS / handshake (self-healing + auto-rebind)
    async Task AcceptLoop()
    {
        while (!cts.IsCancellationRequested)
        {
            var netTok = CurrentNetToken();
            using var linked = CancellationTokenSource.CreateLinkedTokenSource(cts.Token, netTok);
            TcpListener? cur = null;
            try
            {
                cur = new TcpListener(IPAddress.Any, Port);
                try { cur.Server.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true); } catch { }
                cur.Start(32);
                listener = cur;
                while (!linked.Token.IsCancellationRequested)
                {
                    var tcp = await cur.AcceptTcpClientAsync(linked.Token);
                    _ = Task.Run(() => HandleTcp(tcp));
                }
            }
            catch (OperationCanceledException)
            {
                if (cts.IsCancellationRequested) break;
            }
            catch
            {
                if (cts.IsCancellationRequested) break;
            }
            finally
            {
                if (cur != null)
                {
                    try { cur.Stop(); } catch { }
                    if (listener == cur) listener = null;
                }
            }
            try { await Task.Delay(netTok.IsCancellationRequested ? 150 : 600, cts.Token); } catch { break; }
        }
    }

    async Task HandleTcp(TcpClient tcp)
    {
        using (tcp)
        {
            try
            {
                // Jangan pernah mengunci koneksi baru jika slot penuh: usir sesi paling lama/tidak aktif lebih dulu!
                while (clients.Count >= 16)
                {
                    var oldest = clients.Values.OrderBy(x => Volatile.Read(ref x.LastWsSeen)).FirstOrDefault();
                    if (oldest == null) break;
                    Kill(oldest);
                }

                tcp.NoDelay = true;
                tcp.Client.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.KeepAlive, true);
                try
                {
                    tcp.Client.SetSocketOption(SocketOptionLevel.Tcp, SocketOptionName.TcpKeepAliveTime, 15);
                    tcp.Client.SetSocketOption(SocketOptionLevel.Tcp, SocketOptionName.TcpKeepAliveInterval, 5);
                    tcp.Client.SetSocketOption(SocketOptionLevel.Tcp, SocketOptionName.TcpKeepAliveRetryCount, 3);
                }
                catch { }
                string ip = (tcp.Client.RemoteEndPoint as IPEndPoint)?.Address.ToString() ?? "";

                using var ssl = new SslStream(tcp.GetStream(), false);
                using (var hs = new CancellationTokenSource(5000))
                {
                    await ssl.AuthenticateAsServerAsync(new SslServerAuthenticationOptions
                    {
                        ServerCertificate = cert,
                        ClientCertificateRequired = false,
                        EnabledSslProtocols = SslProtocols.Tls12 | SslProtocols.Tls13,
                    }, hs.Token);
                }

                var key = await ReadHandshake(ssl);
                if (key == null) return;
                var accept = Convert.ToBase64String(SHA1.HashData(Encoding.ASCII.GetBytes(key + WsGuid)));
                var resp = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                           "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
                using (var wr = new CancellationTokenSource(5000))
                {
                    await ssl.WriteAsync(Encoding.ASCII.GetBytes(resp), wr.Token);
                    await ssl.FlushAsync(wr.Token);
                }

                using var ws = WebSocket.CreateFromStream(ssl, new WebSocketCreationOptions
                {
                    IsServer = true,
                    KeepAliveInterval = Timeout.InfiniteTimeSpan, // gunakan JSON ping/pong deterministik agar tidak balapan dengan SslStream/SendLock
                });
                await Session(tcp, ws, ip);
            }
            catch { }
        }
    }

    static async Task<string?> ReadHandshake(Stream s)
    {
        var sb = new StringBuilder();
        var one = new byte[1];
        using var cts = new CancellationTokenSource(5000);
        while (sb.Length < 8192)
        {
            int n = await s.ReadAsync(one, 0, 1, cts.Token);
            if (n == 0) return null;
            sb.Append((char)one[0]);
            if (sb.Length >= 4 && sb[^4] == '\r' && sb[^3] == '\n' && sb[^2] == '\r' && sb[^1] == '\n') break;
        }
        foreach (var line in sb.ToString().Split("\r\n"))
            if (line.StartsWith("Sec-WebSocket-Key:", StringComparison.OrdinalIgnoreCase))
                return line[18..].Trim();
        return null;
    }

    // ------------------------------------------------------------ session
    async Task Session(TcpClient tcp, WebSocket ws, string ip)
    {
        var c = new Client { Id = Interlocked.Increment(ref nextId), Tcp = tcp, Ws = ws, Ip = ip, LastWsSeen = Environment.TickCount64 };
        clients[c.Id] = c;
        try
        {
            var buf = new byte[32768];
            using var ms = new MemoryStream();
            while (ws.State == WebSocketState.Open)
            {
                ms.SetLength(0);
                WebSocketReceiveResult r;
                do
                {
                    r = await ws.ReceiveAsync(new ArraySegment<byte>(buf), cts.Token);
                    if (r.MessageType == WebSocketMessageType.Close) return;
                    Volatile.Write(ref c.LastWsSeen, Environment.TickCount64);
                    ms.Write(buf, 0, r.Count);
                    if (ms.Length > ((c.Authed || c.IsWebcam) ? 8 * 1024 * 1024 : 65536)) return;
                } while (!r.EndOfMessage);

                if (r.MessageType == WebSocketMessageType.Binary)
                {
                    if (c.IsWebcam && ms.Length > 12)
                        WebcamManager.PushPacket(c.Id, ms.GetBuffer(), (int)ms.Length);
                    continue;
                }
                if (r.MessageType != WebSocketMessageType.Text) continue;
                try { await Dispatch(c, ms.GetBuffer().AsMemory(0, (int)ms.Length)); }
                catch (JsonException) { }                       // pesan rusak: abaikan, jangan putus
                catch (WebSocketException) { return; }
                catch (ObjectDisposedException)
                {
                    if (Volatile.Read(ref c.Closed) != 0 || ws.State != WebSocketState.Open) return;
                }
                catch { }
            }
        }
        catch { }
        finally
        {
            Kill(c);
        }
    }

    async Task SendAsync(Client c, object msg)
    {
        if (Volatile.Read(ref c.Closed) != 0 || c.Ws.State != WebSocketState.Open) return;
        var bytes = JsonSerializer.SerializeToUtf8Bytes(msg);
        if (!await c.SendLock.WaitAsync(8000)) { Kill(c); return; }
        try
        {
            if (Volatile.Read(ref c.Closed) != 0 || c.Ws.State != WebSocketState.Open) return;
            using var to = new CancellationTokenSource(8000);
            await c.Ws.SendAsync(new ArraySegment<byte>(bytes), WebSocketMessageType.Text, true, to.Token);
        }
        catch { Kill(c); }
        finally { c.SendLock.Release(); }
    }

    void Broadcast(object msg)
    {
        foreach (var c in clients.Values)
            if (c.Authed) _ = SendAsync(c, msg);
    }

    // ------------------------------------------------------------ auth
    async Task Hello(Client c, JsonElement r)
    {
        var dev = Cfg.Find(J.Str(r, "id"));
        if (dev == null || !Cfg.Verify(dev, J.Str(r, "token")))
        {
            await SendAsync(c, new { t = "auth", ok = false, reason = "bad_token" });
            return;
        }
        await Authorize(c, dev, null);
    }

    async Task Pair(Client c, JsonElement r)
    {
        var id = J.Str(r, "id");
        if (string.IsNullOrEmpty(id) || id.Length > 64) { c.Ws.Abort(); return; }

        var (ok, retry) = Pin.Check(J.Str(r, "pin"));
        if (!ok)
        {
            await SendAsync(c, new { t = "auth", ok = false, reason = retry > 0 ? "locked" : "bad_pin", retry });
            return;
        }
        var token = Cfg.AddDevice(id, J.Str(r, "name"));
        Pin.Regenerate();                      // satu PIN = satu pairing
        await Authorize(c, Cfg.Find(id)!, token);
    }

    async Task Authorize(Client c, Device d, string? newToken)
    {
        // Koneksi kontrol lama perangkat yang sama (mis. setengah-mati setelah Wi-Fi putus) ditutup segera (jangan tutup stream layar/audio).
        foreach (var old in clients.Values.Where(o => o != c && !o.IsScreen && !o.IsAudio && o.DeviceId == d.Id))
            Kill(old);

        c.DeviceId = d.Id;
        c.Name = d.Name;
        int udpSid = RandomNumberGenerator.GetInt32(1, int.MaxValue);
        byte[] udpKey = RandomNumberGenerator.GetBytes(16);
        string udpKeyB64 = Convert.ToBase64String(udpKey);
        c.UdpSid = udpSid;
        c.UdpKey = udpKey;
        c.LastUdpSeq = 0;
        udpClients[udpSid] = c;
        // Wajib set Authed=true SEBELUM mengirim auth ok!
        // Mencegah race condition jika HP langsung mengirim audio.stream / UDP PMA1 seketika setelah menerima auth ok.
        c.Authed = true;

        if (newToken == null)
            await SendAsync(c, new { t = "auth", ok = true, serverId = Cfg.ServerId, name = Cfg.Name, ver = AppVersion, udpSid, udpKey = udpKeyB64 });
        else
            await SendAsync(c, new { t = "auth", ok = true, token = newToken, serverId = Cfg.ServerId, name = Cfg.Name, ver = AppVersion, udpSid, udpKey = udpKeyB64 });

        // Jalankan disk I/O & snapshot awal di background agar Session() langsung siap membaca pesan HP (< 1 ms)!
        _ = Task.Run(() => Cfg.Touch(d));
        _ = Task.Run(() => SendInitial(c));
        Kick();
        Raise();
    }

    async Task ScreenSub(Client c, JsonElement r)
    {
        var dev = Cfg.Find(J.Str(r, "id"));
        if (dev == null || !Cfg.Verify(dev, J.Str(r, "token")))
        {
            await SendAsync(c, new { t = "auth", ok = false, reason = "bad_token" });
            return;
        }
        int mon = J.Int(r, "mon", 0) >= 1 ? 1 : 0;
        // Tutup stream layar lama dari HP yang sama bila ada
        foreach (var old in clients.Values.Where(o => o != c && o.IsScreen && o.DeviceId == dev.Id))
            Kill(old);

        c.DeviceId = dev.Id;
        c.Name = dev.Name;
        c.ScreenMon = mon;
        c.IsScreen = true;
        if (mon == 1) Volatile.Write(ref extStreamDetachedAt, 0);
        try { if (c.Tcp != null) c.Tcp.SendBufferSize = 524288; } catch { }

        bool wantH264 = false;
        if (r.TryGetProperty("codecs", out var codecsEl) && codecsEl.ValueKind == JsonValueKind.Array)
        {
            foreach (var el in codecsEl.EnumerateArray())
            {
                if (el.ValueKind == JsonValueKind.String &&
                    string.Equals(el.GetString(), "h264", StringComparison.OrdinalIgnoreCase))
                {
                    wantH264 = true;
                    break;
                }
            }
        }

        var streamer = StreamFor(mon);
        bool tryH264 = streamer.CanTryH264(wantH264);
        await SendAsync(c, new { t = "screen.ok", codec = tryH264 ? "h264" : "jpeg", mode = streamer.ActiveMode, mon });
        if (Volatile.Read(ref c.Closed) != 0 || c.Ws.State != WebSocketState.Open) return;

        var (sink, actualH264) = streamer.Register(
            c.Id,
            tryH264,
            onSwitchedToJpeg: () => _ = SendAsync(c, new { t = "screen.codec", codec = "jpeg", mode = "JPEG" }));
        c.ScreenSink = sink;
        if (tryH264 && !actualH264)
            _ = SendAsync(c, new { t = "screen.codec", codec = "jpeg", mode = "JPEG" });

        var scts = CancellationTokenSource.CreateLinkedTokenSource(cts.Token);
        c.ScreenCts = scts;
        if (Volatile.Read(ref c.Closed) != 0)
        {
            Interlocked.Exchange(ref c.ScreenSink, null);
            streamer.Unregister(c.Id);
            try { scts.Cancel(); } catch { }
            try { scts.Dispose(); } catch { }
            return;
        }
        _ = Task.Run(() => ScreenSendLoop(c, streamer, sink, scts));
    }

    async Task ScreenSendLoop(Client c, ScreenStreamer streamer, ScreenSink sink, CancellationTokenSource scts)
    {
        var ct = scts.Token;
        var sw = new Stopwatch();
        try
        {
            while (!ct.IsCancellationRequested && c.Ws.State == WebSocketState.Open)
            {
                var frame = await sink.WaitFrameAsync(ct);
                if (frame == null) break;
                try
                {
                    if (ct.IsCancellationRequested || c.Ws.State != WebSocketState.Open) break;
                    var raw = frame.Data;
                    if (raw == null || frame.Length <= 0) continue;

                    if (!await c.SendLock.WaitAsync(3000, ct)) { Kill(c); break; }
                    try
                    {
                        if (c.Ws.State != WebSocketState.Open) break;
                        sw.Restart();
                        using var to = new CancellationTokenSource(3000);
                        using var linked = CancellationTokenSource.CreateLinkedTokenSource(ct, to.Token);
                        await c.Ws.SendAsync(new ArraySegment<byte>(raw, 0, frame.Length), WebSocketMessageType.Binary, true, linked.Token);
                        streamer.ReportSendTime(sw.ElapsedMilliseconds);
                    }
                    catch { Kill(c); break; }
                    finally { c.SendLock.Release(); }
                }
                finally
                {
                    frame.Release();
                }
            }
        }
        catch { }
        finally
        {
            streamer.Unregister(c.Id);
            try { scts.Dispose(); } catch { }
        }
    }

    async Task AudioSub(Client c, JsonElement r)
    {
        var dev = Cfg.Find(J.Str(r, "id"));
        if (dev == null || !Cfg.Verify(dev, J.Str(r, "token")))
        {
            await SendAsync(c, new { t = "auth", ok = false, reason = "bad_token" });
            return;
        }
        // Tutup stream audio WebSocket lama dari HP yang sama bila ada
        foreach (var old in clients.Values.Where(o => o != c && o.IsAudio && o.DeviceId == dev.Id))
            Kill(old);

        c.DeviceId = dev.Id;
        c.Name = dev.Name;
        c.AudioSid = J.Int(r, "sid");
        c.AudioOpus = string.Equals(J.Str(r, "codec"), "opus", StringComparison.OrdinalIgnoreCase);
        c.IsAudio = true;
        await SendAsync(c, new { t = "audio.ok", codec = c.AudioOpus ? "opus" : "pcm" });
        if (Volatile.Read(ref c.Closed) != 0 || c.Ws.State != WebSocketState.Open) return;

        var sink = new AudioSink();
        var acts = CancellationTokenSource.CreateLinkedTokenSource(cts.Token);
        c.AudioSink = sink;
        c.AudioCts = acts;
        if (Volatile.Read(ref c.Closed) != 0)
        {
            var s = Interlocked.Exchange(ref c.AudioSink, null);
            s?.Dispose();
            try { acts.Cancel(); } catch { }
            try { acts.Dispose(); } catch { }
            return;
        }
        SyncAudioStream();
        _ = Task.Run(() => AudioSendLoop(c, sink, acts));
    }

    async Task AudioSendLoop(Client c, AudioSink sink, CancellationTokenSource acts)
    {
        var ct = acts.Token;
        var buf = new byte[16 + 1024];
        try
        {
            while (!ct.IsCancellationRequested && c.Ws.State == WebSocketState.Open)
            {
                int len = await sink.WaitPacketAsync(buf, ct);
                if (len <= 0 || ct.IsCancellationRequested || c.Ws.State != WebSocketState.Open) break;

                if (!await c.SendLock.WaitAsync(3000, ct)) { Kill(c); break; }
                try
                {
                    if (c.Ws.State != WebSocketState.Open) break;
                    using var to = new CancellationTokenSource(3000);
                    using var linked = CancellationTokenSource.CreateLinkedTokenSource(ct, to.Token);
                    await c.Ws.SendAsync(new ArraySegment<byte>(buf, 0, len), WebSocketMessageType.Binary, true, linked.Token);
                }
                catch { Kill(c); break; }
                finally { c.SendLock.Release(); }
            }
        }
        catch { }
        finally
        {
            var s = Interlocked.Exchange(ref c.AudioSink, null);
            s?.Dispose();
            try { acts.Dispose(); } catch { }
            SyncAudioStream();
        }
    }

    async Task WebcamSub(Client c, JsonElement r)
    {
        var dev = Cfg.Find(J.Str(r, "id"));
        if (dev == null || !Cfg.Verify(dev, J.Str(r, "token")))
        {
            await SendAsync(c, new { t = "auth", ok = false, reason = "bad_token" });
            return;
        }
        foreach (var old in clients.Values.Where(o => o != c && o.IsWebcam))
            Kill(old);

        c.DeviceId = dev.Id;
        c.Name = dev.Name;
        c.IsWebcam = true;
        try { if (c.Tcp != null) c.Tcp.ReceiveBufferSize = 524288; } catch { }

        int w = J.Int(r, "w", 1920);
        int h = J.Int(r, "h", 1080);
        var st = await Task.Run(() => WebcamManager.Start(c.Id, w, h));
        await SendAsync(c, new { t = "webcam.ok", ok = st.Active, available = st.Available, err = st.Error });
        if (!st.Active) Kill(c);
    }

    // ------------------------------------------------------------ dispatch
    async Task Dispatch(Client c, ReadOnlyMemory<byte> data)
    {
        using var doc = JsonDocument.Parse(data);
        var r = doc.RootElement;
        var t = J.Str(r, "t");

        if (c.IsScreen || c.IsAudio)
        {
            var streamer = StreamFor(c.ScreenMon);
            if (t == "ping") _ = SendAsync(c, new { t = "pong" });
            else if (t == "s.ack" && c.IsScreen)
            {
                var sink = c.ScreenSink;
                if (sink != null && r.TryGetProperty("s", out var sv) && sv.ValueKind == JsonValueKind.Number)
                {
                    uint seq = sv.TryGetUInt32(out var u) ? u : (uint)Math.Max(0L, sv.GetInt64());
                    long rtt = sink.Ack(seq);
                    if (rtt > 0) streamer.ReportAckRtt(rtt);
                }
            }
            else if (t == "s.idr" && c.IsScreen)
            {
                streamer.RequestKeyFrame(c.Id);
            }
            else if (t == "s.fallback" && c.IsScreen)
            {
                if (string.Equals(J.Str(r, "codec"), "jpeg", StringComparison.OrdinalIgnoreCase))
                {
                    streamer.SwitchSinkToJpeg(c.Id);
                }
            }
            else if (t == "stream.mode" && c.IsScreen)
            {
                streamer.SetStreamMode(J.Str(r, "mode"));
            }
            return;
        }

        if (c.IsWebcam)
        {
            if (t == "ping") _ = SendAsync(c, new { t = "pong" });
            else if (t == "webcam.stop") WebcamManager.Stop(c.Id);
            return;
        }

        if (!c.Authed)
        {
            if (t == "hello") await Hello(c, r);
            else if (t == "pair") await Pair(c, r);
            else if (t == "screen.sub") await ScreenSub(c, r);
            else if (t == "audio.sub") await AudioSub(c, r);
            else if (t == "webcam.sub") await WebcamSub(c, r);
            else Kill(c);
            return;
        }

        switch (t)
        {
            case "ping":
                _ = SendAsync(c, new { t = "pong" });
                break;
            case "stream.mode":
            {
                var m = J.Str(r, "mode");
                screenStream.SetStreamMode(m);
                extScreenStream.SetStreamMode(m);
                break;
            }
            case "drivers.status":
                _ = Task.Run(async () => await SendAsync(c, DriversMsg()));
                break;

            // ---- Mode Gamepad (Xbox 360 virtual ViGEmBus + fallback Keyboard/Mouse)
            case "gamepad.open":
            {
                bool preferXbox = !r.TryGetProperty("xbox", out var xb) || xb.ValueKind != JsonValueKind.False;
                bool kbRmb = J.Bool(r, "kbRmb");
                long myGen = Interlocked.Increment(ref gamepadOpGen);
                _ = Task.Run(async () =>
                {
                    var (ok, mode, slot, warn) = gamepad.Open(c.Id, preferXbox, kbRmb, (cid, lo, hi) =>
                    {
                        if (clients.TryGetValue(cid, out var cl) && cl.Authed)
                            _ = SendAsync(cl, new { t = "gamepad.rumble", lo = (int)lo, hi = (int)hi });
                    });
                    if (Volatile.Read(ref gamepadOpGen) != myGen || Volatile.Read(ref c.Closed) != 0)
                    {
                        gamepad.Close(c.Id);
                        return;
                    }
                    await SendAsync(c, new { t = "gamepad.ok", active = ok, mode, slot, warn });
                    Broadcast(DriversMsg());
                    Raise();
                });
                break;
            }
            case "gamepad.config":
            {
                gamepad.SetKbOptions(c.Id, J.Bool(r, "kbRmb"));
                break;
            }
            case "gamepad.close":
                Interlocked.Increment(ref gamepadOpGen);
                gamepad.Close(c.Id);
                _ = SendAsync(c, new { t = "gamepad.ok", active = false, mode = "", slot = -1, warn = "" });
                Broadcast(DriversMsg());
                Raise();
                break;
            case "gamepad.state":
            {
                Volatile.Write(ref c.LastInputSeen, Environment.TickCount64);
                ushort btn = (ushort)Math.Clamp(J.Int(r, "b"), 0, 65535);
                short lx = (short)Math.Clamp(J.Int(r, "lx"), -32768, 32767);
                short ly = (short)Math.Clamp(J.Int(r, "ly"), -32768, 32767);
                short rx = (short)Math.Clamp(J.Int(r, "rx"), -32768, 32767);
                short ry = (short)Math.Clamp(J.Int(r, "ry"), -32768, 32767);
                byte lt = (byte)Math.Clamp(J.Int(r, "lt"), 0, 255);
                byte rt = (byte)Math.Clamp(J.Int(r, "rt"), 0, 255);
                gamepad.Update(c.Id, btn, lx, ly, rx, ry, lt, rt);
                break;
            }

            // ---- Mode Layar Eksternal (Monitor ke-2 virtual MttVDD / monitor fisik)
            case "ext.start":
            {
                int w = J.Int(r, "w", 1800);
                int h = J.Int(r, "h", 810);
                string side = J.Str(r, "side") ?? "right";
                bool port = J.Bool(r, "portrait");
                Volatile.Write(ref extOwnerClientId, c.Id);
                Volatile.Write(ref extAbandonedAt, 0);
                Volatile.Write(ref extStreamDetachedAt, 0);
                _ = Task.Run(async () =>
                {
                    var snap = DisplayManager.Activate(w, h, side, port);
                    if (Volatile.Read(ref extOwnerClientId) != c.Id)
                    {
                        if (snap.Active) DisplayManager.Deactivate(forceIfMttVdd: true);
                        return;
                    }
                    if (snap.Active) extScreenStream.RequestRebuild();
                    await SendAsync(c, ExtMsg(snap));
                    Broadcast(DriversMsg());
                    Raise();
                });
                break;
            }
            case "ext.config":
            {
                int w = J.Int(r, "w", 1800);
                int h = J.Int(r, "h", 810);
                string side = J.Str(r, "side") ?? "right";
                bool port = J.Bool(r, "portrait");
                Volatile.Write(ref extOwnerClientId, c.Id);
                Volatile.Write(ref extAbandonedAt, 0);
                Volatile.Write(ref extStreamDetachedAt, 0);
                _ = Task.Run(async () =>
                {
                    var snap = DisplayManager.Configure(w, h, side, port);
                    if (snap.Active) extScreenStream.RequestRebuild();
                    await SendAsync(c, ExtMsg(snap));
                });
                break;
            }
            case "ext.stop":
            {
                Volatile.Write(ref extOwnerClientId, 0);
                Volatile.Write(ref extAbandonedAt, 0);
                Volatile.Write(ref extStreamDetachedAt, 0);
                _ = Task.Run(async () =>
                {
                    // Tutup stream monitor #2 dulu agar DXGI melepas handle sebelum topologi layar kembali Internal
                    foreach (var sc in clients.Values.Where(x => x.IsScreen && x.ScreenMon == 1))
                        Kill(sc);
                    await Task.Delay(120);
                    var snap = DisplayManager.Deactivate(forceIfMttVdd: true);
                    await SendAsync(c, ExtMsg(snap));
                    Broadcast(DriversMsg());
                    Raise();
                });
                break;
            }

            // ---- media & volume
            case "media.cmd":
            {
                var a = J.Str(r, "a") ?? "playpause";
                _ = Task.Run(async () => { await media.Cmd(a); media.MarkDirty(); Kick(180); });
                break;
            }
            case "media.seek":
            {
                double p = J.Dbl(r, "pos");
                _ = Task.Run(async () => { await media.Seek(p); media.MarkDirty(); Kick(220); });
                break;
            }
            case "media.session":
            {
                var sid = J.Str(r, "id") ?? "";
                media.SelectSession(sid);
                media.MarkDirty();
                Kick();
                break;
            }
            case "audio.outputs":
                _ = Task.Run(async () => await SendAsync(c, AudioOutputsMsg()));
                break;
            case "audio.output.set":
            {
                var oid = J.Str(r, "id") ?? "";
                _ = Task.Run(async () =>
                {
                    var (ok, err) = AudioController.SetDefaultOutput(oid);
                    if (!ok && err != null) await SendAsync(c, new { t = "err", msg = err });
                    Broadcast(AudioOutputsMsg());
                    if (!ok) Kick(120);
                });
                break;
            }
            case "mouse.pos":
            {
                var (mx, my) = Input.GetCursorPermille();
                _ = SendAsync(c, new { t = "mouse.pos", x = mx, y = my });
                break;
            }
            case "windows.list":
                _ = Task.Run(async () =>
                {
                    var items = WindowControl.ListOpenWindows().Select(x => new { proc = x.Proc, title = x.Title }).ToList();
                    await SendAsync(c, new { t = "windows.list", items });
                });
                break;
            case "peek.list":
                _ = Task.Run(async () =>
                {
                    var items = WindowControl.ListPeekWindows()
                        .Select(x => new { hwnd = x.Hwnd, proc = x.Proc, title = x.Title, w = x.Width, h = x.Height, min = x.Minimized, active = x.Active })
                        .ToList();
                    await SendAsync(c, new { t = "peek.list", items });
                });
                break;
            case "screen.target":
            {
                string kind = J.Str(r, "kind") ?? "full";
                long hwnd = r.TryGetProperty("hwnd", out var hw) && hw.ValueKind == JsonValueKind.Number ? hw.GetInt64() : 0L;
                double cx = J.Dbl(r, "x", 0.0);
                double cy = J.Dbl(r, "y", 0.0);
                double cw = J.Dbl(r, "w", 1.0);
                double ch = J.Dbl(r, "h", 1.0);
                _ = Task.Run(async () =>
                {
                    var applied = screenStream.SetTarget(kind, hwnd, cx, cy, cw, ch, out var err);
                    if (!string.IsNullOrEmpty(err))
                    {
                        await SendAsync(c, new { t = "err", msg = err });
                        await SendAsync(c, ScreenTargetMsg(applied));
                    }
                });
                break;
            }
            case "window.restore":
            {
                long hwnd = r.TryGetProperty("hwnd", out var hw) && hw.ValueKind == JsonValueKind.Number ? hw.GetInt64() : 0L;
                if (hwnd != 0) _ = Task.Run(() => { WindowControl.RestoreWindow(new IntPtr(hwnd)); Kick(80); });
                break;
            }
            case "live.watch":
            {
                bool on = J.Bool(r, "on");
                c.LiveWatch = on;
                if (on)
                {
                    lock (c.LiveIconsGate) c.SentLiveIcons.Clear();
                    c.LiveNeedsInitial = true;
                    Kick();
                }
                else
                {
                    c.LiveNeedsInitial = false;
                }
                break;
            }
            case "win.focus":
            {
                long hwnd = r.TryGetProperty("hwnd", out var hw) && hw.ValueKind == JsonValueKind.Number ? hw.GetInt64() : 0L;
                if (hwnd != 0) _ = Task.Run(() => { WindowControl.RestoreWindow(new IntPtr(hwnd)); Kick(80); Kick(260); });
                break;
            }
            case "win.act":
            {
                long hwnd = r.TryGetProperty("hwnd", out var hw) && hw.ValueKind == JsonValueKind.Number ? hw.GetInt64() : 0L;
                string act = (J.Str(r, "act") ?? "focus").ToLowerInvariant();
                if (hwnd != 0)
                {
                    _ = Task.Run(() =>
                    {
                        var ptr = new IntPtr(hwnd);
                        switch (act)
                        {
                            case "min": WindowControl.MinimizeWindow(ptr); break;
                            case "close": WindowControl.CloseWindow(ptr); break;
                            default: WindowControl.RestoreWindow(ptr); break;
                        }
                        Kick(120);
                        Kick(420);
                    });
                }
                break;
            }
            case "vol.set":
                AudioController.QueueVolume(J.Int(r, "v"));
                break;
            case "vol.step":
                AudioController.QueueStep(J.Int(r, "d"));
                break;
            case "vol.mute":
                _ = Task.Run(() => { AudioController.ToggleMute(); Kick(); });
                break;
            case "mic.toggle":
                _ = Task.Run(async () =>
                {
                    if (!AudioController.ToggleMic()) await SendAsync(c, new { t = "err", msg = "No active microphone found on PC" });
                    Kick();
                });
                break;

            // ---- mixer per-aplikasi (semua perangkat output aktif, real-time) & speaker HP
            case "mixer.get":
                _ = Task.Run(async () => await SendAsync(c, MixerMsg()));
                break;
            case "mixer.watch":
            {
                bool on = J.Bool(r, "on");
                c.MixerWatch = on;
                if (on)
                {
                    c.MixerNeedsInitial = true;
                    outputsDirty = true;
                    KickMixer();
                }
                else
                {
                    c.MixerNeedsInitial = false;
                }
                break;
            }
            case "mixer.set":
            {
                int pid = J.Int(r, "pid");
                string? appName = J.Str(r, "name");
                string? devId = J.Str(r, "devId");
                int? v = r.TryGetProperty("v", out var vv) && vv.ValueKind == JsonValueKind.Number ? (int)Math.Round(vv.GetDouble()) : null;
                bool? m = r.TryGetProperty("m", out var mm) && (mm.ValueKind == JsonValueKind.True || mm.ValueKind == JsonValueKind.False) ? mm.GetBoolean() : null;
                AudioController.QueueApp(pid, appName, devId, v, m);
                break;
            }
            case "audio.stream":
            {
                bool on = J.Bool(r, "on");
                long now = Environment.TickCount64;
                if (r.TryGetProperty("codec", out _))
                    c.AudioOpus = string.Equals(J.Str(r, "codec"), "opus", StringComparison.OrdinalIgnoreCase);
                c.AudioWant = on;
                if (on)
                {
                    Volatile.Write(ref c.AudioWantAt, now);
                }
                else
                {
                    c.AudioUdpEp = null;
                    c.AudioUdpEverOk = false;
                    if (c.DeviceId != null)
                    {
                        foreach (var a in clients.Values.Where(x => x.IsAudio && x.DeviceId == c.DeviceId))
                            Kill(a);
                    }
                }
                SyncAudioStream();
                bool udpAlive = c.AudioUdpEp != null && now - Volatile.Read(ref c.AudioUdpLastSeen) < 12000;
                bool wsAlive = c.DeviceId != null && clients.Values.Any(x => x.IsAudio && x.DeviceId == c.DeviceId);
                string mode = !on ? "" : (udpAlive ? "udp" : (wsAlive ? "ws" : ""));
                _ = SendAsync(c, new { t = "audio.stream", on, mode });
                break;
            }

            // ---- aplikasi
            case "apps.list":
            {
                bool force = J.Bool(r, "force");
                _ = Task.Run(async () =>
                {
                    var items = Launcher.Scan(force).Select(a => new { id = a.Id, name = a.Name, icon = a.Icon }).ToList();
                    await SendAsync(c, new { t = "apps", items });
                });
                break;
            }
            case "app.launch":
            {
                var id = J.Str(r, "id") ?? "";
                _ = Task.Run(async () =>
                {
                    try { Launcher.Launch(id); Kick(500); }
                    catch (Exception ex) { await SendAsync(c, new { t = "err", msg = "Failed to launch app: " + ex.Message }); }
                });
                break;
            }

            // ---- keyboard & mouse (antrean FIFO keyboard agar dikte panjang tidak memblokir ReceiveAsync, urutan tetap terjaga)
            case "key.combo":
                Volatile.Write(ref c.LastInputSeen, Environment.TickCount64);
                Input.EnqueueCombo(J.StrList(r, "mods"), J.Str(r, "key"), () => Kick(150));
                break;
            case "key.text":
                Volatile.Write(ref c.LastInputSeen, Environment.TickCount64);
                Input.EnqueueType(J.Int(r, "del"), J.Str(r, "ins"));
                break;
            case "mouse.move":
                Volatile.Write(ref c.LastInputSeen, Environment.TickCount64);
                bool lin = J.Bool(r, "lin");
                if (r.TryGetProperty("dx4", out _) || r.TryGetProperty("dy4", out _))
                {
                    if (lin) Input.MoveLinear(J.Int(r, "dx4") / 4.0, J.Int(r, "dy4") / 4.0);
                    else Input.Move(J.Int(r, "dx4") / 4.0, J.Int(r, "dy4") / 4.0);
                }
                else
                {
                    if (lin) Input.MoveLinear(J.Int(r, "dx"), J.Int(r, "dy"));
                    else Input.Move(J.Int(r, "dx"), J.Int(r, "dy"));
                }
                break;
            case "mouse.btn":
            {
                Volatile.Write(ref c.LastInputSeen, Environment.TickCount64);
                string? b = J.Str(r, "b");
                string? s = J.Str(r, "s");
                int bit = b == "right" ? 2 : b == "middle" ? 4 : 1;
                if (s == "down") Interlocked.Or(ref c.HeldBtnMask, bit);
                else Interlocked.And(ref c.HeldBtnMask, ~bit);
                Input.Button(b, s);
                break;
            }
            case "mouse.scroll":
                Volatile.Write(ref c.LastInputSeen, Environment.TickCount64);
                Input.Scroll(J.Int(r, "dx"), J.Int(r, "dy"));
                break;
            case "mouse.abs":
            {
                Volatile.Write(ref c.LastInputSeen, Environment.TickCount64);
                double nx = J.Dbl(r, "x");
                double ny = J.Dbl(r, "y");
                string? act = J.Str(r, "a");
                int mon = J.Int(r, "mon", 0);
                if (act == "down") Interlocked.Or(ref c.HeldBtnMask, 1);
                else if (act == "up" || act == "click") Interlocked.And(ref c.HeldBtnMask, ~1);
                else if (act == "rclick") Interlocked.And(ref c.HeldBtnMask, ~2);
                if (mon == 0)
                {
                    screenStream.TryGetDirectTouchTarget(out var bounds, out var focusHwnd);
                    if (focusHwnd != IntPtr.Zero && act is "click" or "dclick" or "rclick" or "mclick" or "down")
                        WindowControl.BringToFront(focusHwnd);
                    Input.MoveAbsInRect(bounds, nx, ny, act);
                }
                else
                {
                    Input.MoveAbs(nx, ny, act, mon);
                }
                break;
            }

            // ---- sistem PC (Wi-Fi, Bluetooth, kecerahan) & power & macro
            case "sys.get":
                _ = Task.Run(async () => await SendAsync(c, SysMsg(await SystemControl.SnapshotAsync(forceRadio: true))));
                break;
            case "pc.wifi":
                _ = Task.Run(async () =>
                {
                    var (ok, err) = await SystemControl.ToggleWifiAsync();
                    if (!ok && err != null) await SendAsync(c, new { t = "err", msg = err });
                    Broadcast(SysMsg(await SystemControl.SnapshotAsync(forceRadio: true)));
                });
                break;
            case "pc.bt":
                _ = Task.Run(async () =>
                {
                    var (ok, err) = await SystemControl.ToggleBluetoothAsync();
                    if (!ok && err != null) await SendAsync(c, new { t = "err", msg = err });
                    Broadcast(SysMsg(await SystemControl.SnapshotAsync(forceRadio: true)));
                });
                break;
            case "pc.brightness":
                SystemControl.QueueBrightness(J.Int(r, "v"));
                break;
            case "pc.power":
            {
                var a = J.Str(r, "a") ?? "";
                _ = Task.Run(() => Power.Do(a));
                break;
            }
            case "pc.timer":
            {
                var a = J.Str(r, "a") ?? "";
                int min = J.Int(r, "min");
                Power.Schedule(a, min, () => _ = Task.Run(async () => Broadcast(SysMsg(await SystemControl.SnapshotAsync()))));
                break;
            }
            case "macro.run":
                if (r.TryGetProperty("steps", out var steps) && steps.ValueKind == JsonValueKind.Array)
                {
                    var mid = J.Str(r, "id") ?? "";
                    var mname = J.Str(r, "name") ?? "Macro";
                    int mrep = J.Int(r, "repeat", 1);
                    int mdelay = J.Int(r, "stepDelay", 100);
                    bool hasSound = false;
                    foreach (var stEl in steps.EnumerateArray())
                    {
                        if (J.Str(stEl, "k") == "sound") { hasSound = true; break; }
                    }
                    if (hasSound)
                    {
                        var clonedSteps = steps.Clone();
                        long runGen = macros.CancelGen;
                        EnqueueSound(() =>
                        {
                            if (macros.CancelGen != runGen) return Task.CompletedTask;
                            macros.Run(
                                mid, mname, clonedSteps, mrep, mdelay,
                                st => Broadcast(MacroMsg(st)),
                                msg => _ = SendAsync(c, new { t = "err", msg })
                            );
                            return Task.CompletedTask;
                        });
                    }
                    else
                    {
                        macros.Run(
                            mid, mname, steps, mrep, mdelay,
                            st => Broadcast(MacroMsg(st)),
                            msg => _ = SendAsync(c, new { t = "err", msg })
                        );
                    }
                }
                break;
            case "macro.cancel":
                macros.Cancel();
                Soundboard.StopAll();
                Broadcast(MacroMsg(new MacroState(false, "", "", 0, 0, 0, 0, "")));
                break;

            // ---- soundboard (klip audio macro — diproses antrean FIFO background agar ReceiveAsync tidak pernah terhenti)
            case "sound.upload":
            {
                var sid = J.Str(r, "id") ?? "";
                var ext = J.Str(r, "ext") ?? "mp3";
                var b64 = J.Str(r, "data") ?? "";
                EnqueueSound(async () =>
                {
                    var (ok, err) = Soundboard.Save(sid, ext, b64);
                    if (ok) await SendAsync(c, new { t = "sound.saved", id = sid });
                    else
                    {
                        await SendAsync(c, new { t = "sound.err", id = sid, msg = err ?? "Failed to save sound" });
                        if (err != null) await SendAsync(c, new { t = "err", msg = err });
                    }
                });
                break;
            }
            case "sound.play":
            {
                var sid = J.Str(r, "id") ?? "";
                int vol = J.Int(r, "vol", 100);
                var sname = J.Str(r, "name");
                EnqueueSound(async () =>
                {
                    var (ok, err) = Soundboard.Play(sid, vol, sname);
                    if (!ok && err != null) await SendAsync(c, new { t = "err", msg = err });
                });
                break;
            }
            case "sound.stop":
                Soundboard.StopAll();
                break;

            // ---- Wireless Pro Mic + Real Soundboard Injector (VB-CABLE, auto-hidden saat idle)
            case "mic.stream":
            {
                bool on = J.Bool(r, "on");
                bool autoDef = !r.TryGetProperty("autoDefault", out var ad) || ad.ValueKind != JsonValueKind.False;
                bool s2m = J.Bool(r, "soundToMic");
                _ = Task.Run(async () =>
                {
                    if (on)
                    {
                        var st = VirtualMicManager.StartPhoneMic(c.Id, autoDef, s2m);
                        await SendAsync(c, MicStateMsg(st));
                    }
                    else
                    {
                        VirtualMicManager.StopPhoneMic(c.Id);
                        await SendAsync(c, MicStateMsg(VirtualMicManager.GetState()));
                    }
                });
                break;
            }
            case "mic.config":
            {
                bool autoDef = !r.TryGetProperty("autoDefault", out var ad) || ad.ValueKind != JsonValueKind.False;
                bool s2m = J.Bool(r, "soundToMic");
                _ = Task.Run(() => VirtualMicManager.UpdateConfig(c.Id, autoDef, s2m));
                break;
            }
            case "mic.sound_route":
            {
                bool toMic = J.Bool(r, "toMic");
                _ = Task.Run(async () =>
                {
                    var st = VirtualMicManager.SetSoundToMic(toMic);
                    await SendAsync(c, MicStateMsg(st));
                });
                break;
            }
            case "mic.opus":
            {
                uint seq = r.TryGetProperty("seq", out var sq) && sq.ValueKind == JsonValueKind.Number
                    ? (sq.TryGetUInt32(out var u) ? u : (uint)Math.Max(0L, sq.GetInt64())) : 0u;
                bool muted = J.Bool(r, "muted");
                string b64 = J.Str(r, "data") ?? "";
                if (muted || b64.Length == 0)
                {
                    VirtualMicManager.PushVoiceOpus(c.Id, seq, Array.Empty<byte>(), 0, 0, true, "ws");
                }
                else
                {
                    try
                    {
                        byte[] raw = Convert.FromBase64String(b64);
                        VirtualMicManager.PushVoiceOpus(c.Id, seq, raw, 0, raw.Length, false, "ws");
                    }
                    catch { }
                }
                break;
            }

            // ---- Snap-to-PC (Auto-Paste Gambar / Windows 11 Native OCR / Save & Open) & Continuity Handoff
            case "handoff.snap":
            {
                string reqId = J.Str(r, "reqId") ?? "";
                string action = J.Str(r, "action") ?? "paste_image";
                bool autoPaste = !r.TryGetProperty("autoPaste", out var ap) || ap.ValueKind != JsonValueKind.False;
                string b64 = J.Str(r, "data") ?? "";
                _ = Task.Run(async () =>
                {
                    try
                    {
                        byte[] bytes = Convert.FromBase64String(b64);
                        var res = await Handoff.ProcessSnapAsync(action, bytes, autoPaste);
                        await SendAsync(c, new
                        {
                            t = "handoff.snap.res",
                            reqId,
                            ok = res.Ok,
                            action = res.Action,
                            text = res.Text,
                            path = res.Path,
                            err = res.Err,
                        });
                    }
                    catch (Exception ex)
                    {
                        await SendAsync(c, new { t = "handoff.snap.res", reqId, ok = false, action, text = "", path = "", err = "Invalid image: " + ex.Message });
                    }
                });
                break;
            }
            case "handoff.send":
            {
                string reqId = J.Str(r, "reqId") ?? "";
                string kind = J.Str(r, "kind") ?? "text";
                string val = J.Str(r, "v") ?? "";
                string action = J.Str(r, "action") ?? "";
                _ = Task.Run(async () =>
                {
                    var res = await Handoff.HandleSendAsync(kind, val, action);
                    await SendAsync(c, new { t = "handoff.send.res", reqId, ok = res.Ok, msg = res.Msg, err = res.Err });
                });
                break;
            }
            case "handoff.file.start":
            {
                string id = J.Str(r, "id") ?? "";
                string name = J.Str(r, "name") ?? "";
                long size = r.TryGetProperty("size", out var sz) && sz.ValueKind == JsonValueKind.Number ? sz.GetInt64() : 0L;
                string action = J.Str(r, "action") ?? "save_open";
                var (ok, err) = fileReceiver.Start(c.Id, id, name, size, action);
                if (!ok) _ = SendAsync(c, new { t = "handoff.file.res", id, ok = false, path = "", text = "", msg = "", err });
                break;
            }
            case "handoff.file.chunk":
            {
                string id = J.Str(r, "id") ?? "";
                int seq = J.Int(r, "seq");
                string dataB64 = J.Str(r, "data") ?? "";
                var (ok, shouldAck, ackSeq, err) = fileReceiver.WriteChunk(c.Id, id, seq, dataB64);
                if (!ok) _ = SendAsync(c, new { t = "handoff.file.res", id, ok = false, path = "", text = "", msg = "", err });
                else if (shouldAck) _ = SendAsync(c, new { t = "handoff.file.ack", id, seq = ackSeq });
                break;
            }
            case "handoff.file.end":
            {
                string id = J.Str(r, "id") ?? "";
                bool autoPaste = !r.TryGetProperty("autoPaste", out var ap) || ap.ValueKind != JsonValueKind.False;
                _ = Task.Run(async () =>
                {
                    var (ok, path, text, msg, err) = await fileReceiver.FinishAsync(c.Id, id, autoPaste);
                    await SendAsync(c, new { t = "handoff.file.res", id, ok, path, text, msg, err });
                });
                break;
            }
            case "handoff.file.abort":
                fileReceiver.Abort(c.Id, J.Str(r, "id") ?? "");
                break;
            case "handoff.pull":
            {
                _ = Task.Run(async () =>
                {
                    MediaSnap? m = null;
                    try { m = await media.SnapshotAsync(); } catch { }
                    var ctx = await Handoff.CapturePcContextAsync(m);
                    await SendAsync(c, HandoffPushMsg(ctx));
                });
                break;
            }

            case "unpair":
            {
                var devId = c.DeviceId;
                if (devId != null)
                {
                    Cfg.Remove(devId);
                    foreach (var other in clients.Values.Where(x => x.DeviceId == devId))
                        Kill(other);
                }
                else
                {
                    Kill(c);
                }
                Raise();
                break;
            }
        }
    }

    static object HandoffPushMsg(HandoffContext h) => new
    {
        t = "handoff.push",
        kind = h.Kind,
        url = h.Url,
        title = h.Title,
        text = h.Text,
        data = h.ImageB64,
        tsSec = h.TsSec,
        source = h.Source,
    };

    /// <summary>Kirim URL browser aktif (plus timestamp YouTube) atau clipboard PC ke semua HP yang tersambung.</summary>
    public void PushHandoffToPhones()
    {
        if (!clients.Values.Any(x => x.Authed)) return;
        _ = Task.Run(async () =>
        {
            try
            {
                MediaSnap? m = null;
                try { m = await media.SnapshotAsync(); } catch { }
                var ctx = await Handoff.CapturePcContextAsync(m);
                if (ctx.Kind != "empty") Broadcast(HandoffPushMsg(ctx));
            }
            catch { }
        });
    }

    // ------------------------------------------------------------ state push
    static object MediaMsg(MediaSnap m, bool includeArt)
    {
        var sess = m.Sessions.Select(x => new { id = x.Id, app = x.App, title = x.Title, playing = x.Playing }).ToList();
        if (includeArt)
        {
            return new
            {
                t = "media", active = m.Active, title = m.Title, artist = m.Artist, app = m.App,
                playing = m.Playing, pos = m.Pos, dur = m.Dur, canSeek = m.CanSeek,
                sessionId = m.SessionId, artId = m.ArtId, art = m.ArtBase64, sessions = sess,
            };
        }
        return new
        {
            t = "media", active = m.Active, title = m.Title, artist = m.Artist, app = m.App,
            playing = m.Playing, pos = m.Pos, dur = m.Dur, canSeek = m.CanSeek,
            sessionId = m.SessionId, artId = m.ArtId, sessions = sess,
        };
    }

    void BroadcastMedia(MediaSnap m)
    {
        object? withArt = null;
        object? noArt = null;
        foreach (var c in clients.Values)
        {
            if (!c.Authed) continue;
            bool needArt = c.LastArtId != m.ArtId;
            if (needArt) c.LastArtId = m.ArtId;
            var msg = needArt ? (withArt ??= MediaMsg(m, true)) : (noArt ??= MediaMsg(m, false));
            _ = SendAsync(c, msg);
        }
    }

    static object AudioOutputsMsg(List<AudioOutputDevice>? devs = null)
    {
        var items = (devs ?? AudioController.ListOutputs())
            .Select(x => new { id = x.Id, name = x.Name, active = x.IsDefault }).ToList();
        return new { t = "audio.outputs", items };
    }

    static object AudioMsg(AudioSnap a) => new { t = "audio", vol = a.Vol, muted = a.Muted, mic = a.Mic };
    static object SysMsg(SysSnap s) => new
    {
        t = "sys", wifi = s.Wifi, bt = s.Bt, brightness = s.Brightness,
        timerAction = s.TimerAction, timerSec = s.TimerSec,
    };
    static object ActiveMsg(ActiveApp a) => new { t = "active", proc = a.Proc, title = a.Title };

    static string LiveFingerprint(List<WindowControl.LiveWindowInfo> list)
    {
        var sb = new StringBuilder(list.Count * 40);
        foreach (var x in list)
        {
            sb.Append(x.Hwnd).Append('|')
              .Append(x.Active ? '1' : '0')
              .Append(x.Minimized ? '1' : '0').Append('|')
              .Append(x.Proc).Append('|')
              .Append(x.Title).Append('\n');
        }
        return sb.ToString();
    }

    static object LiveWindowsMsgForClient(Client c, List<WindowControl.LiveWindowInfo> list)
    {
        var items = new List<object>(list.Count);
        lock (c.LiveIconsGate)
        {
            foreach (var x in list)
            {
                bool sendIcon = x.Icon.Length > 0 && c.SentLiveIcons.Add(x.IconKey);
                items.Add(new
                {
                    hwnd = x.Hwnd,
                    proc = x.Proc,
                    title = x.Title,
                    iconKey = x.IconKey,
                    icon = sendIcon ? x.Icon : "",
                    min = x.Minimized,
                    active = x.Active,
                });
            }
        }
        return new { t = "live.windows", items };
    }
    static object MacroMsg(MacroState s) => new
    {
        t = "macro.state", running = s.Running, id = s.Id, name = s.Name,
        step = s.Step, totalSteps = s.TotalSteps, loop = s.Loop, totalLoops = s.TotalLoops, label = s.Label,
    };

    static object MixerMsg(List<MixerItem>? items = null)
    {
        var list = (items ?? AudioController.Mixer())
            .Select(x => new { pid = x.Pid, name = x.Name, vol = x.Vol, muted = x.Muted, dev = x.Dev, devId = x.DevId }).ToList();
        return new { t = "mixer", items = list };
    }

    void KickMixer(int delayMs = 0)
    {
        if (delayMs <= 0)
        {
            try { mixerWake.Release(); } catch (SemaphoreFullException) { }
            return;
        }
        _ = Task.Run(async () =>
        {
            try { await Task.Delay(delayMs, cts.Token); } catch { return; }
            try { mixerWake.Release(); } catch (SemaphoreFullException) { }
        });
    }

    async Task MixerLoop()
    {
        List<MixerItem>? last = null;
        List<AudioOutputDevice>? lastOutputs = null;
        long lastOutCheckAt = 0;
        var ct = cts.Token;
        while (!ct.IsCancellationRequested)
        {
            bool anyWatch = clients.Values.Any(x => x.Authed && x.MixerWatch);
            if (!anyWatch)
            {
                last = null;
                lastOutputs = null;
                try { await mixerWake.WaitAsync(ct); }
                catch (OperationCanceledException) { break; }
                continue;
            }

            // Jangan tumpang-tindih dengan geseran slider aktif (tunggu 260 ms tenang sebelum polling ulang)
            bool needInitial = clients.Values.Any(x => x.Authed && x.MixerWatch && x.MixerNeedsInitial);
            long sinceTouch = Environment.TickCount64 - AudioController.LastAppTouchTick;
            if (!needInitial && sinceTouch < 260)
            {
                try { await Task.Delay((int)(260 - sinceTouch), ct); }
                catch (OperationCanceledException) { break; }
                continue;
            }

            try
            {
                var cur = await Task.Run(AudioController.Mixer);
                bool changed = last == null || !cur.SequenceEqual(last);
                if (changed) last = cur;
                if (changed || needInitial)
                {
                    var msg = MixerMsg(cur);
                    foreach (var cl in clients.Values)
                    {
                        if (cl.Authed && cl.MixerWatch && (changed || cl.MixerNeedsInitial))
                        {
                            cl.MixerNeedsInitial = false;
                            _ = SendAsync(cl, msg);
                        }
                    }
                }

                // Auto-refresh daftar perangkat output PC saat colok/cabut earphone atau Bluetooth nyala/mati
                long now = Environment.TickCount64;
                if (outputsDirty || lastOutputs == null || now - lastOutCheckAt >= 1500)
                {
                    outputsDirty = false;
                    lastOutCheckAt = now;
                    var outs = await Task.Run(AudioController.ListOutputs);
                    if (lastOutputs == null || !outs.SequenceEqual(lastOutputs))
                    {
                        lastOutputs = outs;
                        var outMsg = AudioOutputsMsg(outs);
                        foreach (var cl in clients.Values)
                            if (cl.Authed && cl.MixerWatch) _ = SendAsync(cl, outMsg);
                    }
                }
            }
            catch { }

            try
            {
                using var d = CancellationTokenSource.CreateLinkedTokenSource(ct);
                await Task.WhenAny(Task.Delay(350, d.Token), mixerWake.WaitAsync(d.Token));
                d.Cancel();
            }
            catch (OperationCanceledException) { if (ct.IsCancellationRequested) break; }
        }
    }

    async Task SendInitial(Client c)
    {
        try
        {
            var act = WindowControl.GetActiveApp();
            await SendAsync(c, ActiveMsg(act));
            var a = await Task.Run(AudioController.Snapshot);
            await SendAsync(c, AudioMsg(a));
            await SendAsync(c, new { t = "sounds", ids = Soundboard.CachedIds() });
            await SendAsync(c, ScreenTargetMsg(screenStream.CurrentTarget));
            await SendAsync(c, MicStateMsg(VirtualMicManager.GetState()));
            var m = await media.SnapshotAsync();
            c.LastArtId = m.ArtId;
            await SendAsync(c, MediaMsg(m, includeArt: true));
            _ = Task.Run(async () => { try { await SendAsync(c, DriversMsg()); } catch { } });
            _ = Task.Run(async () => { try { await SendAsync(c, SysMsg(await SystemControl.SnapshotAsync(forceRadio: true))); } catch { } });
        }
        catch { }
    }

    void Kick(int delayMs = 0)
    {
        if (delayMs <= 0)
        {
            try { wake.Release(); } catch (SemaphoreFullException) { }
            return;
        }
        _ = Task.Run(async () =>
        {
            try { await Task.Delay(delayMs, cts.Token); } catch { return; }
            try { wake.Release(); } catch (SemaphoreFullException) { }
        });
    }

    static bool SessionsEqual(List<MediaSessionItem> a, List<MediaSessionItem> b)
    {
        if (a.Count != b.Count) return false;
        for (int i = 0; i < a.Count; i++)
            if (a[i] != b[i]) return false;
        return true;
    }

    static bool MediaChanged(MediaSnap? o, MediaSnap n, long now, long sentAt)
    {
        if (o == null) return true;
        if (o.Active != n.Active || o.Title != n.Title || o.Artist != n.Artist || o.App != n.App ||
            o.Playing != n.Playing || o.CanSeek != n.CanSeek || Math.Abs(o.Dur - n.Dur) > 0.5 ||
            o.SessionId != n.SessionId || o.ArtId != n.ArtId || !SessionsEqual(o.Sessions, n.Sessions)) return true;
        double expected = o.Pos + (n.Playing ? (now - sentAt) / 1000.0 : 0);
        if (Math.Abs(expected - n.Pos) > 1.5) return true;       // user melompat (seek)
        return now - sentAt > 8000;                               // koreksi drift berkala
    }

    static bool SysChanged(SysSnap? o, SysSnap n, long now, long sentAt)
    {
        if (o == null) return true;
        if (o.Wifi != n.Wifi || o.Bt != n.Bt || o.Brightness != n.Brightness || o.TimerAction != n.TimerAction) return true;
        if (n.TimerAction.Length > 0)
        {
            int expectedSec = Math.Max(0, o.TimerSec - (int)((now - sentAt) / 1000));
            if (Math.Abs(expectedSec - n.TimerSec) > 3) return true;
        }
        return false;
    }

    void CheckAutoCollapseExt(long now, bool notifyClients)
    {
        if (!DisplayManager.IsActive) return;
        long ab = Volatile.Read(ref extAbandonedAt);
        long det = Volatile.Read(ref extStreamDetachedAt);
        bool abandoned = ab > 0 && now - ab > 12_000;
        bool detached = det > 0 && now - det > 14_000 && !extScreenStream.HasClients;
        if (!abandoned && !detached) return;

        Volatile.Write(ref extAbandonedAt, 0);
        Volatile.Write(ref extStreamDetachedAt, 0);
        Volatile.Write(ref extOwnerClientId, 0);
        foreach (var sc in clients.Values.Where(x => x.IsScreen && x.ScreenMon == 1)) Kill(sc);
        var snap = DisplayManager.Deactivate(forceIfMttVdd: true);
        if (notifyClients)
        {
            Broadcast(ExtMsg(snap));
            Broadcast(DriversMsg());
        }
        Raise();
    }

    async Task StateLoop()
    {
        MediaSnap? lastM = null;
        long lastMAt = 0;
        long lastMediaPollAt = 0;
        AudioSnap? lastA = null;
        long lastAudioPollAt = 0;
        ActiveApp? lastAct = null;
        SysSnap? lastSys = null;
        string lastLiveFp = "";
        long lastSysCheckAt = 0;
        long lastSysSentAt = 0;
        bool hadAuthed = false;
        var ct = cts.Token;

        while (!ct.IsCancellationRequested)
        {
            try
            {
                bool anyLiveWait = clients.Values.Any(x => x.Authed && x.LiveWatch);
                int waitMs = Input.HasHeldButtons ? 400 : (anyLiveWait ? 600 : 1000);
                using var d = CancellationTokenSource.CreateLinkedTokenSource(ct);
                await Task.WhenAny(Task.Delay(waitMs, d.Token), wake.WaitAsync(d.Token));
                d.Cancel();
            }
            catch (OperationCanceledException) { if (ct.IsCancellationRequested) break; }

            try
            {
                long now = Environment.TickCount64;
                foreach (var c in clients.Values)
                {
                    if (now - Volatile.Read(ref c.LastWsSeen) > ((c.Authed || c.IsScreen || c.IsAudio || c.IsWebcam) ? 35000 : 10000))
                    {
                        Kill(c);
                    }
                    else if (Volatile.Read(ref c.HeldBtnMask) != 0)
                    {
                        // Watchdog anti tombol stuck: bila Wi-Fi putus mendadak saat drag (> 6.5 dtk tanpa ping/input), lepas otomatis!
                        long lastSeen = Math.Max(Volatile.Read(ref c.LastWsSeen), Volatile.Read(ref c.LastInputSeen));
                        if (now - lastSeen > 6500)
                        {
                            Interlocked.Exchange(ref c.HeldBtnMask, 0);
                            Input.ReleaseAllHeld();
                        }
                    }
                }

                if (!clients.Values.Any(c => c.Authed))
                {
                    if (Input.HasHeldButtons) Input.ReleaseAllHeld();
                    gamepad.CheckWatchdog();
                    CheckAutoCollapseExt(now, notifyClients: false);
                    lastM = null; lastA = null; lastAct = null; lastSys = null; lastLiveFp = "";
                    lastMediaPollAt = 0; lastAudioPollAt = 0;
                    if (hadAuthed)
                    {
                        hadAuthed = false;
                        AudioController.TrimIdle();
                        Launcher.TrimCache();
                        MemoryTrimmer.ScheduleTrim(2000, compactLoh: true);
                    }
                    continue;
                }
                hadAuthed = true;

                gamepad.CheckWatchdog();
                CheckAutoCollapseExt(now, notifyClients: true);

                var act = WindowControl.GetActiveApp();
                if (act != lastAct) { lastAct = act; Broadcast(ActiveMsg(act)); }

                // Real-time daftar aplikasi terbuka (kategori Live di Launcher Apps Android) — nol beban saat tidak ditonton
                if (clients.Values.Any(x => x.Authed && x.LiveWatch))
                {
                    bool needInit = clients.Values.Any(x => x.Authed && x.LiveWatch && x.LiveNeedsInitial);
                    var liveList = await Task.Run(WindowControl.ListLiveWindows);
                    string fp = LiveFingerprint(liveList);
                    bool changed = fp != lastLiveFp;
                    if (changed) lastLiveFp = fp;
                    if (changed || needInit)
                    {
                        foreach (var cl in clients.Values)
                        {
                            if (cl.Authed && cl.LiveWatch && (changed || cl.LiveNeedsInitial))
                            {
                                cl.LiveNeedsInitial = false;
                                _ = SendAsync(cl, LiveWindowsMsgForClient(cl, liveList));
                            }
                        }
                    }
                }
                else
                {
                    lastLiveFp = "";
                }

                // Event-driven WinRT GSMTC & WASAPI Volume: respon < 5 ms saat berubah, hemat polling saat diam
                if (lastM == null || media.ConsumeDirty() || (lastM.Playing && now - lastMediaPollAt >= 2000) || (now - lastMediaPollAt >= 7000))
                {
                    lastMediaPollAt = now;
                    var m = await media.SnapshotAsync();
                    if (MediaChanged(lastM, m, now, lastMAt)) { lastM = m; lastMAt = now; BroadcastMedia(m); }
                }
                if (lastA == null || AudioController.ConsumeDirty() || (now - lastAudioPollAt >= 6000))
                {
                    lastAudioPollAt = now;
                    var a = await Task.Run(AudioController.Snapshot);
                    if (a != lastA) { lastA = a; Broadcast(AudioMsg(a)); }
                }

                // Live-sync Kecerahan, Wi-Fi, Bluetooth, & Timer tiap 5 detik saat ada HP terhubung
                if (now - lastSysCheckAt >= 5000)
                {
                    lastSysCheckAt = now;
                    var sysSnap = await SystemControl.SnapshotAsync();
                    if (SysChanged(lastSys, sysSnap, now, lastSysSentAt))
                    {
                        lastSys = sysSnap;
                        lastSysSentAt = now;
                        Broadcast(SysMsg(sysSnap));
                    }
                }
            }
            catch { }
        }
    }

    // ------------------------------------------------------------ Audio streaming (PC -> HP)
    // Jalur utama = UDP (PMA2 Opus 160 kbps / PMA1 PCM fallback).
    // Jalur cadangan = koneksi WebSocket TERPISAH (audio.sub / IsAudio).
    // Kanal kontrol WebSocket TIDAK PERNAH dibanjiri paket audio sehingga tombol & trackpad 100% bebas beku!
    bool HasPcmAudioClient() => clients.Values.Any(x => ((x.Authed && x.AudioWant) || x.IsAudio) && !x.AudioOpus);
    bool HasOpusAudioClient() => clients.Values.Any(x => ((x.Authed && x.AudioWant) || x.IsAudio) && x.AudioOpus);

    void SyncAudioStream()
    {
        bool any = clients.Values.Any(x => (x.Authed && x.AudioWant) || x.IsAudio);
        if (any) audioStream.Start(OnAudioPcmPacket, OnAudioOpusPacket, HasPcmAudioClient, HasOpusAudioClient);
        else audioStream.Stop();
    }

    void OnAudioOpusPacket(byte[] opus, int len, int frameSamples)
    {
        if (len <= 0 || len > 1024) return;
        long now = Environment.TickCount64;
        var udp = activeUdp;

        lock (audioPktGate)
        {
            // Paket PMA2 + RED (piggyback frame Opus sebelumnya N-1):
            // Jika 1 paket UDP hilang di Wi-Fi, paket berikutnya langsung memulihkan frame N-1 secara 100% lossless!
            bool attachRed = prevOpusLen > 0 && now - prevOpusTick < 80 && (len + 2 + prevOpusLen) <= 1024;
            int total = 16 + len + (attachRed ? (2 + prevOpusLen) : 0);

            audioPkt[0] = (byte)'P';
            audioPkt[1] = (byte)'M';
            audioPkt[2] = (byte)'A';
            audioPkt[3] = (byte)'2';
            BinaryPrimitives.WriteUInt16LittleEndian(audioPkt.AsSpan(12, 2), (ushort)frameSamples);
            BinaryPrimitives.WriteUInt16LittleEndian(audioPkt.AsSpan(14, 2), (ushort)len);
            Buffer.BlockCopy(opus, 0, audioPkt, 16, len);
            if (attachRed)
            {
                BinaryPrimitives.WriteUInt16LittleEndian(audioPkt.AsSpan(16 + len, 2), (ushort)prevOpusLen);
                Buffer.BlockCopy(prevOpusBuf, 0, audioPkt, 16 + len + 2, prevOpusLen);
            }

            if (len <= prevOpusBuf.Length)
            {
                Buffer.BlockCopy(opus, 0, prevOpusBuf, 0, len);
                prevOpusLen = len;
                prevOpusTick = now;
            }
            else
            {
                prevOpusLen = 0;
            }

            foreach (var c in clients.Values)
            {
                if (!c.AudioOpus) continue;
                if (c.Authed && c.AudioWant)
                {
                    var ep = c.AudioUdpEp;
                    if (ep != null && udp != null && now - Volatile.Read(ref c.AudioUdpLastSeen) < 12000)
                    {
                        BinaryPrimitives.WriteInt32LittleEndian(audioPkt.AsSpan(4, 4), c.UdpSid);
                        BinaryPrimitives.WriteUInt32LittleEndian(audioPkt.AsSpan(8, 4), ++c.AudioSeq);
                        try { udp.Client.SendTo(audioPkt, 0, total, SocketFlags.None, ep); } catch { }
                    }
                }
                else if (c.IsAudio)
                {
                    var sink = c.AudioSink;
                    if (sink != null)
                    {
                        BinaryPrimitives.WriteInt32LittleEndian(audioPkt.AsSpan(4, 4), c.AudioSid);
                        BinaryPrimitives.WriteUInt32LittleEndian(audioPkt.AsSpan(8, 4), ++c.AudioSeq);
                        sink.Enqueue(audioPkt, total);
                    }
                }
            }
        }
    }

    void OnAudioPcmPacket(byte[] pcm, int len, int sampleRate)
    {
        if (len <= 0 || len > 1024) return;
        int total = 16 + len;
        long now = Environment.TickCount64;
        var udp = activeUdp;

        lock (audioPktGate)
        {
            audioPkt[0] = (byte)'P';
            audioPkt[1] = (byte)'M';
            audioPkt[2] = (byte)'A';
            audioPkt[3] = (byte)'1';
            BinaryPrimitives.WriteUInt16LittleEndian(audioPkt.AsSpan(12, 2), (ushort)(sampleRate / 100));
            BinaryPrimitives.WriteUInt16LittleEndian(audioPkt.AsSpan(14, 2), (ushort)len);
            Buffer.BlockCopy(pcm, 0, audioPkt, 16, len);

            foreach (var c in clients.Values)
            {
                if (c.AudioOpus) continue;
                if (c.Authed && c.AudioWant)
                {
                    var ep = c.AudioUdpEp;
                    if (ep != null && udp != null && now - Volatile.Read(ref c.AudioUdpLastSeen) < 12000)
                    {
                        BinaryPrimitives.WriteInt32LittleEndian(audioPkt.AsSpan(4, 4), c.UdpSid);
                        BinaryPrimitives.WriteUInt32LittleEndian(audioPkt.AsSpan(8, 4), ++c.AudioSeq);
                        try { udp.Client.SendTo(audioPkt, 0, total, SocketFlags.None, ep); } catch { }
                    }
                }
                else if (c.IsAudio)
                {
                    var sink = c.AudioSink;
                    if (sink != null)
                    {
                        BinaryPrimitives.WriteInt32LittleEndian(audioPkt.AsSpan(4, 4), c.AudioSid);
                        BinaryPrimitives.WriteUInt32LittleEndian(audioPkt.AsSpan(8, 4), ++c.AudioSeq);
                        sink.Enqueue(audioPkt, total);
                    }
                }
            }
        }
    }

    void HandleUdpAudio(byte[] buf, IPEndPoint ep)
    {
        int sid = BinaryPrimitives.ReadInt32LittleEndian(buf.AsSpan(4, 4));
        if (!udpClients.TryGetValue(sid, out var c) || !c.Authed || c.UdpKey == null) return;

        Span<byte> mac = stackalloc byte[32];
        HMACSHA256.HashData(c.UdpKey, buf.AsSpan(0, 20), mac);
        if (!CryptographicOperations.FixedTimeEquals(mac[..8], buf.AsSpan(20, 8))) return;

        uint seq = BinaryPrimitives.ReadUInt32LittleEndian(buf.AsSpan(8, 4));
        byte cmd = buf[12];
        bool wantOpus = (buf[13] & 1) != 0;
        // JANGAN perbarui c.LastWsSeen dari UDP agar WebSocket yang setengah-mati tetap terdeteksi & segera ditutup!
        if (cmd == 1)
        {
            var prevEp = c.AudioUdpEp;
            bool notify = seq == 1 || !c.AudioWant || prevEp == null || !ep.Equals(prevEp);
            c.AudioOpus = wantOpus;
            c.AudioUdpEp = ep;
            c.AudioUdpEverOk = true;
            Volatile.Write(ref c.AudioUdpLastSeen, Environment.TickCount64);
            c.AudioWant = true;
            SyncAudioStream();
            if (notify)
            {
                _ = SendAsync(c, new { t = "audio.stream", on = true, mode = "udp", codec = wantOpus ? "opus" : "pcm" });
                Raise();
            }
        }
        else
        {
            c.AudioWant = false;
            c.AudioUdpEp = null;
            c.AudioUdpEverOk = false;
            SyncAudioStream();
            _ = SendAsync(c, new { t = "audio.stream", on = false, mode = "" });
        }
    }

    void HandleUdpGamepad(byte[] buf)
    {
        int sid = BinaryPrimitives.ReadInt32LittleEndian(buf.AsSpan(4, 4));
        if (!udpClients.TryGetValue(sid, out var c) || !c.Authed || c.UdpKey == null) return;

        Span<byte> mac = stackalloc byte[32];
        HMACSHA256.HashData(c.UdpKey, buf.AsSpan(0, 24), mac);
        if (!CryptographicOperations.FixedTimeEquals(mac[..8], buf.AsSpan(24, 8))) return;

        uint seq = BinaryPrimitives.ReadUInt32LittleEndian(buf.AsSpan(8, 4));
        if (seq != 0 && unchecked((int)(seq - c.LastGpUdpSeq)) <= 0) return;
        c.LastGpUdpSeq = seq;
        Volatile.Write(ref c.LastInputSeen, Environment.TickCount64);

        ushort buttons = BinaryPrimitives.ReadUInt16LittleEndian(buf.AsSpan(12, 2));
        short lx = BinaryPrimitives.ReadInt16LittleEndian(buf.AsSpan(14, 2));
        short ly = BinaryPrimitives.ReadInt16LittleEndian(buf.AsSpan(16, 2));
        short rx = BinaryPrimitives.ReadInt16LittleEndian(buf.AsSpan(18, 2));
        short ry = BinaryPrimitives.ReadInt16LittleEndian(buf.AsSpan(20, 2));
        byte lt = buf[22];
        byte rt = buf[23];
        gamepad.Update(c.Id, buttons, lx, ly, rx, ry, lt, rt);
    }

    void HandleUdpMic(byte[] buf)
    {
        // Format PMM1: [0..3]='PMM1', [4..7]=sid, [8..11]=seq, [12..13]=samples, [14..15]=opusLen,
        // [16..17]=redLen, [18]=flags(bit0=muted), [19]=0, [20..20+opusLen+redLen-1]=payloads, [last 8]=HMAC
        if (buf.Length < 28) return;
        int sid = BinaryPrimitives.ReadInt32LittleEndian(buf.AsSpan(4, 4));
        if (!udpClients.TryGetValue(sid, out var c) || !c.Authed || c.UdpKey == null) return;

        int opusLen = BinaryPrimitives.ReadUInt16LittleEndian(buf.AsSpan(14, 2));
        int redLen = BinaryPrimitives.ReadUInt16LittleEndian(buf.AsSpan(16, 2));
        int bodyLen = 20 + opusLen + redLen;
        if (opusLen > 512 || redLen > 512 || bodyLen + 8 != buf.Length) return;

        Span<byte> mac = stackalloc byte[32];
        HMACSHA256.HashData(c.UdpKey, buf.AsSpan(0, bodyLen), mac);
        if (!CryptographicOperations.FixedTimeEquals(mac[..8], buf.AsSpan(bodyLen, 8))) return;

        uint seq = BinaryPrimitives.ReadUInt32LittleEndian(buf.AsSpan(8, 4));
        bool muted = (buf[18] & 1) != 0;
        VirtualMicManager.PushVoiceOpus(
            c.Id, seq, buf, 20, opusLen, muted, "udp",
            redLen > 0 ? buf : null, 20 + opusLen, redLen);
    }

    // ------------------------------------------------------------ UDP discovery + low-latency mouse fast-path
    void HandleUdpMouse(byte[] buf)
    {
        int sid = BinaryPrimitives.ReadInt32LittleEndian(buf.AsSpan(4, 4));
        if (!udpClients.TryGetValue(sid, out var c) || !c.Authed || c.UdpKey == null) return;

        Span<byte> mac = stackalloc byte[32];
        HMACSHA256.HashData(c.UdpKey, buf.AsSpan(0, 20), mac);
        if (!CryptographicOperations.FixedTimeEquals(mac[..8], buf.AsSpan(20, 8))) return;

        uint seq = BinaryPrimitives.ReadUInt32LittleEndian(buf.AsSpan(8, 4));
        byte kind = buf[12];
        short dx = BinaryPrimitives.ReadInt16LittleEndian(buf.AsSpan(13, 2));
        short dy = BinaryPrimitives.ReadInt16LittleEndian(buf.AsSpan(15, 2));

        if (kind == 0)
        {
            _ = SendAsync(c, new { t = "udp.ok" });
            return;
        }
        if (seq != 0 && unchecked((int)(seq - c.LastUdpSeq)) <= 0) return;
        c.LastUdpSeq = seq;
        Volatile.Write(ref c.LastInputSeen, Environment.TickCount64);

        if (kind == 1) Input.Move(dx / 4.0, dy / 4.0);
        else if (kind == 2) Input.Scroll(dx, dy);
        else if (kind == 3) Input.MoveLinear(dx / 4.0, dy / 4.0);
    }

    async Task DiscoveryLoop()
    {
        while (!cts.IsCancellationRequested)
        {
            var netTok = CurrentNetToken();
            using var linked = CancellationTokenSource.CreateLinkedTokenSource(cts.Token, netTok);
            try
            {
                using var udp = new UdpClient();
                udp.ExclusiveAddressUse = false;
                try { udp.Client.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true); } catch { }
                udp.Client.Bind(new IPEndPoint(IPAddress.Any, Port));
                udp.EnableBroadcast = true;
                udp.Client.ReceiveBufferSize = 262144;
                udp.Client.SendBufferSize = 262144;
                try { udp.Client.IOControl(-1744830452, new byte[] { 0 }, null); } catch { }   // SIO_UDP_CONNRESET
                activeUdp = udp;
                try
                {
                    while (!linked.Token.IsCancellationRequested)
                    {
                        UdpReceiveResult r;
                        try { r = await udp.ReceiveAsync(linked.Token); }
                        catch (OperationCanceledException)
                        {
                            if (cts.IsCancellationRequested) return;
                            break; // rebind bersih setelah ResetNetwork()
                        }
                        catch (SocketException se)
                        {
                            // Abaikan hanya ConnectionReset; untuk error jaringan (Hibernate/Wi-Fi reset) -> buat ulang UdpClient!
                            if (se.SocketErrorCode == SocketError.ConnectionReset) continue;
                            break;
                        }

                        var b = r.Buffer;
                        if (b.Length == 28 && b[0] == (byte)'P' && b[1] == (byte)'M' && b[2] == (byte)'V' && b[3] == (byte)'2')
                        {
                            HandleUdpMouse(b);
                            continue;
                        }
                        if (b.Length == 28 && b[0] == (byte)'P' && b[1] == (byte)'M' && b[2] == (byte)'A' && b[3] == (byte)'1')
                        {
                            HandleUdpAudio(b, r.RemoteEndPoint);
                            continue;
                        }
                        if (b.Length == 32 && b[0] == (byte)'P' && b[1] == (byte)'M' && b[2] == (byte)'G' && b[3] == (byte)'1')
                        {
                            HandleUdpGamepad(b);
                            continue;
                        }
                        if (b.Length >= 28 && b[0] == (byte)'P' && b[1] == (byte)'M' && b[2] == (byte)'M' && b[3] == (byte)'1')
                        {
                            HandleUdpMic(b);
                            continue;
                        }
                        if (b.Length != 17 || Encoding.ASCII.GetString(b) != "PCREMOTE_DISCOVER") continue;
                        var reply = JsonSerializer.SerializeToUtf8Bytes(new { id = Cfg.ServerId, name = Cfg.Name, port = Port });
                        try { await udp.SendAsync(reply, reply.Length, r.RemoteEndPoint); } catch { }
                    }
                }
                finally
                {
                    if (activeUdp == udp) activeUdp = null;
                }
            }
            catch { }
            if (cts.IsCancellationRequested) break;
            try { await Task.Delay(netTok.IsCancellationRequested ? 150 : 800, cts.Token); } catch { break; }
        }
    }

    public void Dispose()
    {
        if (Interlocked.Exchange(ref disposed, 1) != 0) return;
        try { SystemEvents.PowerModeChanged -= OnPowerModeChanged; } catch { }
        try { NetworkChange.NetworkAddressChanged -= OnNetworkChanged; } catch { }
        try { NetworkChange.NetworkAvailabilityChanged -= OnNetworkAvailabilityChanged; } catch { }
        Soundboard.StateChanged -= OnSoundState;
        SystemControl.BrightnessApplied -= OnBrightnessApplied;
        AudioController.AudioChanged -= OnAudioChanged;
        AudioController.MixerDirty -= OnMixerDirty;
        AudioController.DefaultOutputChanged -= OnDefaultOutputChanged;
        macros.StateChanged -= OnMacroStateChanged;
        media.ArtUpdated -= OnMediaArtUpdated;
        media.StateChanged -= OnMediaStateChanged;
        screenStream.ModeChanged -= OnScreenModeChanged;
        extScreenStream.ModeChanged -= OnExtScreenModeChanged;
        screenStream.IdleStopped -= OnScreenIdleStopped;
        extScreenStream.IdleStopped -= OnScreenIdleStopped;
        screenStream.TargetChanged -= OnScreenTargetChanged;
        VirtualMicManager.StateChanged -= OnVirtualMicStateChanged;
        WebcamManager.StateChanged -= OnWebcamStateChanged;
        MemoryTrimmer.IsBusyCheck = null;
        try { audioWatcher?.Dispose(); } catch { }
        audioWatcher = null;
        cts.Cancel();
        lock (netGate) { try { netCts.Cancel(); } catch { } }
        WebcamManager.Shutdown();
        VirtualMicManager.Shutdown();
        gamepad.Dispose();
        fileReceiver.Dispose();
        audioStream.Dispose();
        screenStream.Dispose();
        extScreenStream.Dispose();
        DisplayManager.Deactivate(forceIfMttVdd: true);
        Soundboard.StopAll();
        Input.ReleaseAllHeld();
        AudioController.TrimIdle();
        Launcher.TrimCache();
        try { listener?.Stop(); } catch { }
        foreach (var c in clients.Values) Kill(c);
    }
}
