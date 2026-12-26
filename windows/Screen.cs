using System.Buffers;
using System.Buffers.Binary;
using System.Collections.Concurrent;
using System.Diagnostics;
using System.Drawing.Imaging;
using System.Runtime.InteropServices;

namespace PCRemote;

/// <summary>
/// Buffer paket frame berbasis ArrayPool&lt;byte&gt; ber-refcount agar streaming 1080p 60 FPS tidak membuat alokasi LOH
/// (85–280 KB) setiap frame dan langsung mengembalikan memori begitu selesai dikirim ke HP.
/// </summary>
sealed class FrameBuf
{
    byte[]? data;
    public int Length { get; }
    int refs = 1;

    public FrameBuf(byte[] rented, int length)
    {
        data = rented;
        Length = length;
    }

    public byte[]? Data => Volatile.Read(ref data);

    public bool TryAddRef()
    {
        while (true)
        {
            int cur = Volatile.Read(ref refs);
            if (cur <= 0) return false;
            if (Interlocked.CompareExchange(ref refs, cur + 1, cur) == cur) return true;
        }
    }

    public void Release()
    {
        if (Interlocked.Decrement(ref refs) == 0)
        {
            var arr = Interlocked.Exchange(ref data, null);
            if (arr != null) ArrayPool<byte>.Shared.Return(arr);
        }
    }
}

sealed record ScreenTarget(
    string Kind,
    long Hwnd = 0,
    string Title = "",
    string Proc = "",
    double CropX = 0,
    double CropY = 0,
    double CropW = 1,
    double CropH = 1,
    bool Minimized = false)
{
    public static readonly ScreenTarget Full = new("full");
    public bool IsWindow => Kind == "window" && Hwnd != 0;
    public bool IsCrop => Kind == "crop" && CropW >= 0.05 && CropH >= 0.05;
}

sealed class ScreenDibSurface : IDisposable
{
    public IntPtr MemDc;
    public IntPtr HBitmap;
    public IntPtr OldObj;
    public IntPtr BitsPtr;
    public int W;
    public int H;

    public bool Ensure(IntPtr refDc, int w, int h)
    {
        if (w < 1 || h < 1) return false;
        if (MemDc != IntPtr.Zero && HBitmap != IntPtr.Zero && W == w && H == h) return true;
        Dispose();
        MemDc = Native.CreateCompatibleDC(refDc);
        if (MemDc == IntPtr.Zero) return false;

        var bi = new Native.BITMAPINFO
        {
            bmiHeader = new Native.BITMAPINFOHEADER
            {
                biSize = (uint)Marshal.SizeOf<Native.BITMAPINFOHEADER>(),
                biWidth = w,
                biHeight = -h,
                biPlanes = 1,
                biBitCount = 32,
                biCompression = Native.BI_RGB,
            },
        };
        HBitmap = Native.CreateDIBSection(MemDc, ref bi, Native.DIB_RGB_COLORS, out BitsPtr, IntPtr.Zero, 0);
        if (HBitmap == IntPtr.Zero || BitsPtr == IntPtr.Zero)
        {
            Dispose();
            return false;
        }
        OldObj = Native.SelectObject(MemDc, HBitmap);
        W = w;
        H = h;
        return true;
    }

    public void Dispose()
    {
        if (MemDc != IntPtr.Zero && OldObj != IntPtr.Zero)
        {
            try { Native.SelectObject(MemDc, OldObj); } catch { }
            OldObj = IntPtr.Zero;
        }
        if (HBitmap != IntPtr.Zero)
        {
            try { Native.DeleteObject(HBitmap); } catch { }
            HBitmap = IntPtr.Zero;
        }
        if (MemDc != IntPtr.Zero)
        {
            try { Native.DeleteDC(MemDc); } catch { }
            MemDc = IntPtr.Zero;
        }
        BitsPtr = IntPtr.Zero;
        W = 0;
        H = 0;
    }
}

static class ScreenHelpers
{
    public static ulong DrawCursor(IntPtr hdc, int originX, int originY)
    {
        var ci = new Native.CURSORINFO { cbSize = Marshal.SizeOf<Native.CURSORINFO>() };
        if (!Native.GetCursorInfo(ref ci) || (ci.flags & Native.CURSOR_SHOWING) == 0 || ci.hCursor == IntPtr.Zero)
            return 0;

        int x = ci.ptScreenPos.X - originX;
        int y = ci.ptScreenPos.Y - originY;
        if (Native.GetIconInfo(ci.hCursor, out var ii))
        {
            try
            {
                x -= ii.xHotspot;
                y -= ii.yHotspot;
            }
            finally
            {
                if (ii.hbmMask != IntPtr.Zero) Native.DeleteObject(ii.hbmMask);
                if (ii.hbmColor != IntPtr.Zero) Native.DeleteObject(ii.hbmColor);
            }
        }
        Native.DrawIconEx(hdc, x, y, ci.hCursor, 0, 0, 0, IntPtr.Zero, Native.DI_NORMAL);
        return ((ulong)(uint)x << 32) ^ (uint)y ^ (ulong)ci.hCursor.ToInt64();
    }

    public static ulong GetCursorHashInside(int originX, int originY, int width, int height)
    {
        var ci = new Native.CURSORINFO { cbSize = Marshal.SizeOf<Native.CURSORINFO>() };
        if (!Native.GetCursorInfo(ref ci) || (ci.flags & Native.CURSOR_SHOWING) == 0 || ci.hCursor == IntPtr.Zero)
            return 0;
        int x = ci.ptScreenPos.X - originX;
        int y = ci.ptScreenPos.Y - originY;
        if (x < -32 || y < -32 || x >= width + 32 || y >= height + 32) return 0;
        return ((ulong)(uint)x << 32) ^ (uint)y ^ (ulong)ci.hCursor.ToInt64();
    }

    public static ulong DrawCursorIfInside(IntPtr hdc, int originX, int originY, int width, int height)
    {
        var ci = new Native.CURSORINFO { cbSize = Marshal.SizeOf<Native.CURSORINFO>() };
        if (!Native.GetCursorInfo(ref ci) || (ci.flags & Native.CURSOR_SHOWING) == 0 || ci.hCursor == IntPtr.Zero)
            return 0;
        int rx = ci.ptScreenPos.X - originX;
        int ry = ci.ptScreenPos.Y - originY;
        if (rx < -32 || ry < -32 || rx >= width + 32 || ry >= height + 32) return 0;
        int x = rx, y = ry;
        if (Native.GetIconInfo(ci.hCursor, out var ii))
        {
            try { x -= ii.xHotspot; y -= ii.yHotspot; }
            finally
            {
                if (ii.hbmMask != IntPtr.Zero) Native.DeleteObject(ii.hbmMask);
                if (ii.hbmColor != IntPtr.Zero) Native.DeleteObject(ii.hbmColor);
            }
        }
        Native.DrawIconEx(hdc, x, y, ci.hCursor, 0, 0, 0, IntPtr.Zero, Native.DI_NORMAL);
        return ((ulong)(uint)rx << 32) ^ (uint)ry ^ (ulong)ci.hCursor.ToInt64();
    }

    /// <summary>Hash cepat 16x16 titik (~0.005 ms, 0 alokasi) langsung dari DIB 32-bit untuk mendeteksi perubahan Window Peek.</summary>
    public static unsafe ulong ComputeSparseHashRect(IntPtr bitsPtr, int stridePx, int totalH, int offX, int offY, int w, int h)
    {
        if (bitsPtr == IntPtr.Zero || w <= 0 || h <= 0 || stridePx <= 0 || totalH <= 0) return 0;
        ulong hash = 14695981039346656037UL;
        uint* p = (uint*)bitsPtr;
        int stepX = Math.Max(1, w / 16);
        int stepY = Math.Max(1, h / 16);
        int maxY = Math.Min(totalH, offY + h);
        int maxX = Math.Min(stridePx, offX + w);
        for (int y = offY + stepY / 2; y < maxY; y += stepY)
        {
            uint* row = p + y * stridePx;
            for (int x = offX + stepX / 2; x < maxX; x += stepX)
                hash = (hash ^ (row[x] & 0x00FFFFFFu)) * 1099511628211UL;
        }
        return hash;
    }
}

/// <summary>
/// Antrean frame per klien layar yang mendukung 2 mode codec secara mulus:
/// - Mode H.264 (PSH1): antrean FIFO terbatas (maks 6 frame = ~100 ms) ber-gerbang IDR.
///   TIDAK PERNAH membuang P-frame di tengah jalan (anti korup/artefak hijau). Bila Wi-Fi macet &gt; 6 frame,
///   antrean dibersihkan total dan langsung meminta IDR baru dari Intel QuickSync (&lt; 16 ms pulih bersih).
/// - Mode JPEG (PSC1): kotak surat 1-slot (latest-frame-only) ber-pacing ACK.
/// </summary>
sealed class ScreenSink
{
    const int MaxInFlightJpeg = 3;
    const int AckTimeoutMs = 150;
    volatile int maxH264Queue = 20;

    sealed record FramePacket(uint Seq, FrameBuf Data, bool IsIdr);

    public int Id { get; }
    volatile bool useH264;
    public bool UseH264 => useH264;

    readonly Action onNeedIdr;
    readonly Action? onSwitchedToJpeg;
    readonly object gate = new();
    FramePacket? latestJpeg;
    readonly Queue<FramePacket> h264Queue = new(32);
    bool awaitingIdr = true;
    uint lastSentSeq;
    uint lastAckSeq;
    long lastSentAt;
    readonly uint[] ringSeq = new uint[16];
    readonly long[] ringTick = new long[16];
    int ringPos;
    readonly SemaphoreSlim signal = new(0, 1);

    void ClearH264Locked()
    {
        while (h264Queue.Count > 0)
            h264Queue.Dequeue().Data.Release();
    }

    void ClearJpegLocked()
    {
        var old = latestJpeg;
        latestJpeg = null;
        old?.Data.Release();
    }

    public ScreenSink(int id, bool h264, Action onNeedIdr, Action? onSwitchedToJpeg = null)
    {
        Id = id;
        useH264 = h264;
        this.onNeedIdr = onNeedIdr;
        this.onSwitchedToJpeg = onSwitchedToJpeg;
    }

    public int QueuedH264Count
    {
        get { lock (gate) return useH264 ? h264Queue.Count : 0; }
    }

    public void SetMaxH264Queue(int max) => maxH264Queue = Math.Clamp(max, 10, 32);

    void Wake()
    {
        try { signal.Release(); } catch { }
    }

    public void MarkAwaitingIdr()
    {
        lock (gate)
        {
            if (!useH264) return;
            ClearH264Locked();
            awaitingIdr = true;
        }
    }

    public void SwitchToJpeg()
    {
        bool changed = false;
        lock (gate)
        {
            if (useH264)
            {
                useH264 = false;
                ClearH264Locked();
                ClearJpegLocked();
                lastSentSeq = 0;
                lastAckSeq = 0;
                lastSentAt = 0;
                changed = true;
            }
        }
        if (changed)
        {
            Wake();
            try { onSwitchedToJpeg?.Invoke(); } catch { }
        }
    }

    public void PublishJpeg(uint seq, FrameBuf frame)
    {
        if (useH264) return;
        lock (gate)
        {
            if (useH264) return;
            if (!frame.TryAddRef()) return;
            ClearJpegLocked();
            latestJpeg = new FramePacket(seq, frame, true);
        }
        Wake();
    }

    public void PublishH264(uint seq, FrameBuf frame, bool isIdr)
    {
        if (!useH264) return;
        bool needNewIdr = false;
        lock (gate)
        {
            if (!useH264) return;
            if (awaitingIdr)
            {
                if (!isIdr) return;
                if (!frame.TryAddRef()) return;
                awaitingIdr = false;
                ClearH264Locked();
                h264Queue.Enqueue(new FramePacket(seq, frame, true));
            }
            else if (isIdr)
            {
                if (!frame.TryAddRef()) return;
                // Di mode Realtime (cap<=12) atau saat antrean menumpuk, bersihkan frame usang agar langsung segar.
                // Di mode Seimbang/Mulus saat aliran sehat, antrekan IDR secara FIFO agar pacing 60fps Android tidak lompat.
                int cap = maxH264Queue;
                if (cap <= 12 || h264Queue.Count > cap / 2)
                    ClearH264Locked();
                h264Queue.Enqueue(new FramePacket(seq, frame, true));
            }
            else if (h264Queue.Count >= maxH264Queue)
            {
                // Wi-Fi macet: jangan buang 1 P-frame (bikin korup!), tapi reset bersih & minta IDR segar!
                ClearH264Locked();
                awaitingIdr = true;
                needNewIdr = true;
            }
            else
            {
                if (!frame.TryAddRef()) return;
                h264Queue.Enqueue(new FramePacket(seq, frame, false));
            }
        }
        if (needNewIdr) onNeedIdr();
        else Wake();
    }

    /// <summary>Catat ACK dari Android dan kembalikan RTT end-to-end (ms), atau -1 jika tidak cocok.</summary>
    public long Ack(uint seq)
    {
        long rtt = -1;
        long now = Environment.TickCount64;
        lock (gate)
        {
            if (unchecked((int)(seq - lastAckSeq)) > 0) lastAckSeq = seq;
            for (int i = 0; i < ringSeq.Length; i++)
            {
                if (ringSeq[i] == seq && ringTick[i] > 0)
                {
                    rtt = Math.Clamp(now - ringTick[i], 1, 500);
                    ringTick[i] = 0;
                    break;
                }
            }
        }
        Wake();
        return rtt;
    }

    public async Task<FrameBuf?> WaitFrameAsync(CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            FramePacket? f = null;
            int waitMs = -1;
            lock (gate)
            {
                long now = Environment.TickCount64;
                if (useH264)
                {
                    if (h264Queue.Count > 0)
                    {
                        // H.264 dikirim langsung tanpa ditahan jeda ACK (TCP flow-control + backpressure di H264Loop mencegah badai IDR!)
                        f = h264Queue.Dequeue();
                        lastSentSeq = f.Seq;
                        lastSentAt = now;
                        ringSeq[ringPos] = f.Seq;
                        ringTick[ringPos] = now;
                        ringPos = (ringPos + 1) & 15;
                    }
                }
                else if (latestJpeg != null)
                {
                    int inFlight = unchecked((int)(lastSentSeq - lastAckSeq));
                    long sinceSend = lastSentAt == 0 ? AckTimeoutMs : now - lastSentAt;
                    if (inFlight < MaxInFlightJpeg || sinceSend >= AckTimeoutMs)
                    {
                        f = latestJpeg;
                        latestJpeg = null;
                        lastSentSeq = f.Seq;
                        lastSentAt = now;
                        ringSeq[ringPos] = f.Seq;
                        ringTick[ringPos] = now;
                        ringPos = (ringPos + 1) & 15;
                    }
                    else
                    {
                        waitMs = (int)Math.Max(3, AckTimeoutMs - sinceSend);
                    }
                }
            }
            if (f != null) return f.Data;
            if (waitMs > 0) await signal.WaitAsync(waitMs, ct);
            else await signal.WaitAsync(ct);
        }
        return null;
    }

    public void Dispose()
    {
        lock (gate)
        {
            ClearH264Locked();
            ClearJpegLocked();
        }
        try { signal.Dispose(); } catch { }
    }
}

/// <summary>
/// Pengelola streaming layar Windows v18.0:
/// - Jalur Utama: DXGI Desktop Duplication + Intel QuickSync H.264 Hardware MFT (1080p 60 FPS, PSH1).
/// - Jalur Cadangan Otomatis: 2x2 Box Anti-Aliased JPEG (PSC1) bila klien versi lama, H.264 tidak tersedia,
///   atau Android mengirim sinyal fallback ("s.fallback").
/// Kedua jalur hanya berjalan bila ada klien aktif di mode tersebut (0% CPU/GPU saat idle!).
/// </summary>
sealed class ScreenStreamer : IDisposable
{
    const int FallbackMaxWidth = 1024;

    sealed class CaptureSlot : IDisposable
    {
        public Bitmap? Bmp;
        public int W;
        public int H;
        public bool Refine;

        public void LoadPixels(int[] pixels, int w, int h)
        {
            if (Bmp == null || W != w || H != h)
            {
                Dispose();
                Bmp = new Bitmap(w, h, PixelFormat.Format32bppRgb);
                W = w;
                H = h;
            }
            var bd = Bmp.LockBits(new Rectangle(0, 0, w, h), ImageLockMode.WriteOnly, PixelFormat.Format32bppRgb);
            try
            {
                int rowBytes = w * 4;
                if (bd.Stride == rowBytes)
                {
                    Marshal.Copy(pixels, 0, bd.Scan0, w * h);
                }
                else
                {
                    for (int y = 0; y < h; y++)
                        Marshal.Copy(pixels, y * w, bd.Scan0 + y * bd.Stride, w);
                }
            }
            finally
            {
                Bmp.UnlockBits(bd);
            }
        }

        public void Dispose()
        {
            try { Bmp?.Dispose(); } catch { }
            Bmp = null;
            W = 0;
            H = 0;
        }
    }

    readonly int monitorIndex;
    readonly object gate = new();
    readonly ConcurrentDictionary<int, ScreenSink> sinks = new();
    CancellationTokenSource? h264Cts;
    Thread? h264Worker;
    CancellationTokenSource? jpegCts;
    Thread? jpegWorker;
    long h264BackoffUntil;
    int idrRequested;
    int rebuildRequested;
    long smoothedRttMs = 14;
    long lastRttAt;
    uint jpegFrameSeq;
    int jpegRegGen;
    volatile int smoothLevel = 1; // 0 = realtime, 1 = balanced, 2 = smooth
    volatile string activeMode = "";
    ScreenTarget currentTarget = ScreenTarget.Full;
    Rectangle liveInputBounds = Rectangle.Empty;
    public bool HasClients => !sinks.IsEmpty;
    public string ActiveMode => sinks.IsEmpty ? "" : activeMode;
    public ScreenTarget CurrentTarget { get { lock (gate) return currentTarget; } }
    public event Action? ModeChanged;
    public event Action? IdleStopped;
    public event Action<ScreenTarget, string>? TargetChanged;

    public ScreenStreamer(int monitorIndex = 0)
    {
        this.monitorIndex = monitorIndex;
    }

    public ScreenTarget SetTarget(string? kind, long hwnd, double cx, double cy, double cw, double ch, out string err)
    {
        err = "";
        if (monitorIndex != 0) return ScreenTarget.Full;

        string k = (kind ?? "full").Trim().ToLowerInvariant();
        ScreenTarget next;
        Rectangle initBounds = Rectangle.Empty;

        if (k == "window" && hwnd != 0)
        {
            var h = new IntPtr(hwnd);
            if (!WindowControl.TryGetWindowInfo(h, out var proc, out var title))
            {
                err = "Window is no longer available";
                return CurrentTarget;
            }
            if (Native.IsIconic(h))
                WindowControl.RestoreWindow(h);
            if (WindowControl.TryGetWindowCaptureRects(h, out _, out var vr, out _))
                initBounds = vr;
            next = new ScreenTarget("window", hwnd, title, proc, 0, 0, 1, 1, false);
        }
        else if (k == "crop")
        {
            double nw = Math.Clamp(cw, 0.08, 1.0);
            double nh = Math.Clamp(ch, 0.08, 1.0);
            double nx = Math.Clamp(cx, 0.0, 1.0 - nw);
            double ny = Math.Clamp(cy, 0.0, 1.0 - nh);
            if (nw >= 0.985 && nh >= 0.985)
            {
                next = ScreenTarget.Full;
            }
            else
            {
                next = new ScreenTarget("crop", 0, "", "", nx, ny, nw, nh, false);
                var pb = Screen.PrimaryScreen?.Bounds ?? new Rectangle(0, 0, 1920, 1080);
                int pxW = Math.Clamp(((int)Math.Round(nw * pb.Width)) & ~1, 128, pb.Width & ~1);
                int pxH = Math.Clamp(((int)Math.Round(nh * pb.Height)) & ~1, 128, pb.Height & ~1);
                int pxX = Math.Clamp(((int)Math.Round(nx * pb.Width)) & ~1, 0, Math.Max(0, pb.Width - pxW));
                int pxY = Math.Clamp(((int)Math.Round(ny * pb.Height)) & ~1, 0, Math.Max(0, pb.Height - pxH));
                initBounds = new Rectangle(pb.Left + pxX, pb.Top + pxY, pxW, pxH);
            }
        }
        else
        {
            next = ScreenTarget.Full;
        }

        lock (gate)
        {
            currentTarget = next;
            liveInputBounds = initBounds;
        }
        RequestRebuild();
        Interlocked.Increment(ref jpegRegGen);
        try { TargetChanged?.Invoke(next, ""); } catch { }
        return next;
    }

    public void ResetTargetToFull(string note = "")
    {
        if (monitorIndex != 0) return;
        bool changed;
        lock (gate)
        {
            changed = currentTarget.Kind != "full";
            currentTarget = ScreenTarget.Full;
            liveInputBounds = Rectangle.Empty;
        }
        if (changed)
        {
            RequestRebuild();
            Interlocked.Increment(ref jpegRegGen);
            try { TargetChanged?.Invoke(ScreenTarget.Full, note); } catch { }
        }
    }

    void UpdateLiveInputBounds(Rectangle r)
    {
        lock (gate) liveInputBounds = r;
    }

    void UpdateWindowMinimized(bool min)
    {
        ScreenTarget? updated = null;
        lock (gate)
        {
            if (currentTarget.IsWindow && currentTarget.Minimized != min)
            {
                currentTarget = currentTarget with { Minimized = min };
                updated = currentTarget;
            }
        }
        if (updated != null)
        {
            try { TargetChanged?.Invoke(updated, ""); } catch { }
        }
    }

    /// <summary>Menghitung persegi panjang desktop aktif (Full / Crop / Window Peek) + HWND untuk Direct Touch 1:1.</summary>
    public void TryGetDirectTouchTarget(out Rectangle bounds, out IntPtr focusHwnd)
    {
        ScreenTarget t;
        Rectangle b;
        lock (gate)
        {
            t = currentTarget;
            b = liveInputBounds;
        }

        if (t.IsWindow)
        {
            var h = new IntPtr(t.Hwnd);
            if (WindowControl.TryGetWindowCaptureRects(h, out _, out var vr, out bool isMin) && !isMin && vr.Width >= 16 && vr.Height >= 16)
            {
                bounds = vr;
                focusHwnd = h;
                return;
            }
            if (b.Width >= 16 && b.Height >= 16)
            {
                bounds = b;
                focusHwnd = h;
                return;
            }
        }
        else if (t.IsCrop)
        {
            if (b.Width >= 16 && b.Height >= 16)
            {
                bounds = b;
                focusHwnd = IntPtr.Zero;
                return;
            }
            var pb = Screen.PrimaryScreen?.Bounds ?? new Rectangle(0, 0, 1920, 1080);
            int pxW = Math.Clamp(((int)Math.Round(t.CropW * pb.Width)) & ~1, 128, pb.Width & ~1);
            int pxH = Math.Clamp(((int)Math.Round(t.CropH * pb.Height)) & ~1, 128, pb.Height & ~1);
            int pxX = Math.Clamp(((int)Math.Round(t.CropX * pb.Width)) & ~1, 0, Math.Max(0, pb.Width - pxW));
            int pxY = Math.Clamp(((int)Math.Round(t.CropY * pb.Height)) & ~1, 0, Math.Max(0, pb.Height - pxH));
            bounds = new Rectangle(pb.Left + pxX, pb.Top + pxY, pxW, pxH);
            focusHwnd = IntPtr.Zero;
            return;
        }

        if (!DisplayManager.TryGetMonitor(monitorIndex, out bounds, out _))
            bounds = Screen.PrimaryScreen?.Bounds ?? new Rectangle(0, 0, 1920, 1080);
        focusHwnd = IntPtr.Zero;
    }

    public void RequestRebuild()
    {
        Volatile.Write(ref rebuildRequested, 1);
        Volatile.Write(ref idrRequested, 1);
    }

    public void SetStreamMode(string? mode)
    {
        int lvl = string.Equals(mode, "smooth", StringComparison.OrdinalIgnoreCase) ? 2
                : string.Equals(mode, "realtime", StringComparison.OrdinalIgnoreCase) ? 0
                : 1;
        smoothLevel = lvl;
        int qCap = lvl == 2 ? 28 : lvl == 0 ? 12 : 20;
        foreach (var s in sinks.Values) s.SetMaxH264Queue(qCap);
    }

    void SetMode(string m)
    {
        if (activeMode == m) return;
        activeMode = m;
        try { ModeChanged?.Invoke(); } catch { }
    }

    public bool CanTryH264(bool preferH264) =>
        preferH264 && Environment.TickCount64 >= Volatile.Read(ref h264BackoffUntil);

    public (ScreenSink Sink, bool ActualH264) Register(int id, bool preferH264, Action? onSwitchedToJpeg = null)
    {
        bool useH264 = CanTryH264(preferH264);
        var sink = new ScreenSink(id, useH264, () => RequestKeyFrame(), onSwitchedToJpeg);
        sink.SetMaxH264Queue(smoothLevel == 2 ? 28 : smoothLevel == 0 ? 12 : 20);
        sinks[id] = sink;
        if (useH264)
            Volatile.Write(ref idrRequested, 1);
        else
            Interlocked.Increment(ref jpegRegGen);
        SyncLoops();
        return (sink, useH264);
    }

    public void Unregister(int id)
    {
        if (sinks.TryRemove(id, out var sink))
            sink.Dispose();
        SyncLoops();
    }

    public void RequestKeyFrame(int? sinkId = null)
    {
        if (sinkId.HasValue && sinks.TryGetValue(sinkId.Value, out var s))
            s.MarkAwaitingIdr();
        Volatile.Write(ref idrRequested, 1);
    }

    public void SwitchSinkToJpeg(int id)
    {
        if (sinks.TryGetValue(id, out var s))
        {
            s.SwitchToJpeg();
            Interlocked.Increment(ref jpegRegGen);
            SyncLoops();
        }
    }

    public void ReportSendTime(long ms)
    {
        long now = Environment.TickCount64;
        if (now - Volatile.Read(ref lastRttAt) < 1500) return;
        ms = Math.Clamp(ms, 2, 400);
        long prev = Volatile.Read(ref smoothedRttMs);
        Volatile.Write(ref smoothedRttMs, (prev * 3 + ms) / 4);
    }

    public void ReportAckRtt(long rttMs)
    {
        if (rttMs <= 0) return;
        rttMs = Math.Clamp(rttMs, 2, 400);
        Volatile.Write(ref lastRttAt, Environment.TickCount64);
        long prev = Volatile.Read(ref smoothedRttMs);
        Volatile.Write(ref smoothedRttMs, (prev * 3 + rttMs) / 4);
    }

    void SyncLoops()
    {
        bool needH264 = false;
        bool needJpeg = false;
        foreach (var s in sinks.Values)
        {
            if (s.UseH264) needH264 = true;
            else needJpeg = true;
        }

        CancellationTokenSource? cancelH264 = null;
        CancellationTokenSource? cancelJpeg = null;

        lock (gate)
        {
            if (needH264)
            {
                if (h264Cts == null || h264Cts.IsCancellationRequested || h264Worker == null || !h264Worker.IsAlive)
                {
                    cancelH264 = h264Cts;
                    var cts = new CancellationTokenSource();
                    h264Cts = cts;
                    var th = new Thread(() => H264Loop(cts))
                    {
                        Name = "PCRemote.ScreenH264",
                        IsBackground = true,
                        Priority = ThreadPriority.AboveNormal,
                    };
                    try { th.SetApartmentState(ApartmentState.MTA); } catch { }
                    h264Worker = th;
                    th.Start();
                }
            }
            else if (h264Cts != null)
            {
                cancelH264 = h264Cts;
                h264Cts = null;
            }

            if (needJpeg)
            {
                if (jpegCts == null || jpegCts.IsCancellationRequested || jpegWorker == null || !jpegWorker.IsAlive)
                {
                    cancelJpeg = jpegCts;
                    var cts = new CancellationTokenSource();
                    jpegCts = cts;
                    var th = new Thread(() => JpegCaptureLoop(cts))
                    {
                        Name = "PCRemote.ScreenJpeg",
                        IsBackground = true,
                        Priority = ThreadPriority.AboveNormal,
                    };
                    jpegWorker = th;
                    th.Start();
                }
            }
            else if (jpegCts != null)
            {
                cancelJpeg = jpegCts;
                jpegCts = null;
            }
        }

        if (cancelH264 != null) { try { cancelH264.Cancel(); } catch { } }
        if (cancelJpeg != null) { try { cancelJpeg.Cancel(); } catch { } }
    }

    void FallbackAllH264ToJpeg()
    {
        Volatile.Write(ref h264BackoffUntil, Environment.TickCount64 + 30_000);
        bool any = false;
        foreach (var s in sinks.Values)
        {
            if (s.UseH264)
            {
                s.SwitchToJpeg();
                any = true;
            }
        }
        if (any)
        {
            Interlocked.Increment(ref jpegRegGen);
            SyncLoops();
        }
    }

    void H264Loop(CancellationTokenSource ownCts)
    {
        var ct = ownCts.Token;
        uint mmTask = 0;
        IntPtr mmHandle = IntPtr.Zero;
        try { mmHandle = Native.AvSetMmThreadCharacteristicsW("Playback", ref mmTask); } catch { }

        IntPtr hTimer = Native.CreateWaitableTimerExW(
            IntPtr.Zero, null, Native.CREATE_WAITABLE_TIMER_HIGH_RESOLUTION, Native.TIMER_ALL_ACCESS);
        bool highRes = hTimer != IntPtr.Zero;

        double ticksPerMs = Stopwatch.Frequency / 1000.0;
        long nextDueTs = Stopwatch.GetTimestamp();
        int rebuildCount = 0;

        try
        {
            while (!ct.IsCancellationRequested)
            {
                if (!sinks.Values.Any(s => s.UseH264)) break;

                if (monitorIndex > 0 && !DisplayManager.TryGetMonitor(monitorIndex, out _, out _))
                {
                    // Monitor eksternal sedang diinisialisasi oleh Windows — tunggu sebentar tanpa mematikan H.264
                    try { ct.WaitHandle.WaitOne(220); } catch { break; }
                    continue;
                }

                Interlocked.Exchange(ref rebuildRequested, 0);
                var curTarget = monitorIndex == 0 ? CurrentTarget : ScreenTarget.Full;
                using var engine = new H264ScreenEngine(monitorIndex, curTarget, UpdateLiveInputBounds, UpdateWindowMinimized);
                if (!engine.Init())
                {
                    if (curTarget.IsWindow)
                    {
                        if (engine.WindowClosed)
                        {
                            ResetTargetToFull("Window closed");
                            continue;
                        }
                        if (rebuildCount < 1)
                        {
                            rebuildCount++;
                            try { ct.WaitHandle.WaitOne(180); } catch { break; }
                            continue;
                        }
                        rebuildCount = 0;
                        ResetTargetToFull("Unable to capture window");
                        continue;
                    }
                    if (monitorIndex > 0 && rebuildCount < 3)
                    {
                        rebuildCount++;
                        try { ct.WaitHandle.WaitOne(280); } catch { break; }
                        continue;
                    }
                    FallbackAllH264ToJpeg();
                    break;
                }
                SetMode(engine.ModeLabel);

                // Klien baru wajib menerima IDR pertama
                Volatile.Write(ref idrRequested, 1);
                nextDueTs = Stopwatch.GetTimestamp();
                long lastIdrTick = 0;
                long lastMotionTick = 0;
                long startupKickAt = 0;
                bool staticRefinePending = false;
                int idrFlushLeft = 0;

                while (!ct.IsCancellationRequested && sinks.Values.Any(s => s.UseH264))
                {
                    if (Interlocked.Exchange(ref rebuildRequested, 0) != 0)
                    {
                        foreach (var s in sinks.Values)
                            if (s.UseH264) s.MarkAwaitingIdr();
                        break;
                    }
                    // Upstream backpressure adaptif sesuai mode (Realtime=2, Seimbang=3, Mulus=5):
                    // menjaga pacing 60fps mulus tanpa memicu badai IDR.
                    int lvl = smoothLevel;
                    int bpCap = lvl == 2 ? 5 : lvl == 0 ? 2 : 3;
                    int maxQueued = 0;
                    foreach (var s in sinks.Values)
                        if (s.UseH264 && s.QueuedH264Count > maxQueued) maxQueued = s.QueuedH264Count;
                    if (maxQueued >= bpCap && Volatile.Read(ref idrRequested) == 0)
                    {
                        Wait100ns(hTimer, highRes, 50_000); // 5 ms
                        continue;
                    }

                    long rtt = Volatile.Read(ref smoothedRttMs);
                    engine.AdjustBitrate(rtt);

                    long nowTick = Environment.TickCount64;
                    bool freshIdrReq = Interlocked.Exchange(ref idrRequested, 0) != 0;
                    if (freshIdrReq)
                    {
                        idrFlushLeft = 3;
                        startupKickAt = nowTick + 75;
                    }
                    // Startup flush: 75 ms setelah IDR pertama pada layar diam, kirim 1 frame pendorong agar MediaCodec
                    // (MediaTek/Snapdragon) langsung mengeluarkan frame pertama walau desktop/Monitor #2 100% statis!
                    bool doStartupKick = startupKickAt > 0 && nowTick >= startupKickAt;
                    if (doStartupKick) startupKickAt = 0;
                    // Static Sharp Refine: 240 ms setelah layar berhenti bergerak, kirim 1 IDR tajam agar teks langsung kristal!
                    bool doStaticRefine = staticRefinePending && lastMotionTick > 0 && (nowTick - lastMotionTick >= 240);
                    if (doStaticRefine) staticRefinePending = false;
                    bool wantIdr = freshIdrReq || lastIdrTick == 0 || idrFlushLeft > 0 || doStaticRefine || doStartupKick;
                    bool isIdleScreen = lastMotionTick > 0 && (nowTick - lastMotionTick >= 1000) && !wantIdr;
                    bool gotIdrThisCall = false;

                    bool gotFrame = engine.CaptureAndEncode(
                        forceIdr: wantIdr,
                        waitTimeoutMs: isIdleScreen ? 32 : 14,
                        onFrame: f =>
                        {
                            try
                            {
                                if (f.IsIdr)
                                {
                                    lastIdrTick = Environment.TickCount64;
                                    gotIdrThisCall = true;
                                    idrFlushLeft = 0;
                                }
                                foreach (var s in sinks.Values)
                                    if (s.UseH264) s.PublishH264(f.Seq, f.Packet, f.IsIdr);
                            }
                            finally
                            {
                                f.Packet.Release();
                            }
                        },
                        out bool fatalErr,
                        out bool needRebuild);

                    if (gotFrame && !doStaticRefine && !doStartupKick)
                    {
                        lastMotionTick = Environment.TickCount64;
                        staticRefinePending = !gotIdrThisCall;
                    }
                    if (wantIdr && !gotIdrThisCall && idrFlushLeft > 0) idrFlushLeft--;
                    SetMode(engine.ModeLabel);

                    if (engine.WindowClosed)
                    {
                        foreach (var s in sinks.Values)
                            if (s.UseH264) s.MarkAwaitingIdr();
                        ResetTargetToFull("Window closed");
                        break;
                    }
                    if (needRebuild)
                    {
                        foreach (var s in sinks.Values)
                            if (s.UseH264) s.MarkAwaitingIdr();
                        break; // keluar loop dalam -> bangun ulang H264ScreenEngine untuk resolusi baru!
                    }
                    if (fatalErr)
                    {
                        rebuildCount++;
                        if (rebuildCount >= 2)
                        {
                            FallbackAllH264ToJpeg();
                            return;
                        }
                        foreach (var s in sinks.Values)
                            if (s.UseH264) s.MarkAwaitingIdr();
                        try { ct.WaitHandle.WaitOne(200); } catch { return; }
                        break;
                    }
                    if (gotFrame) rebuildCount = 0;

                    // Biarkan DXGI VSync 60 Hz menjadi pacing alami tanpa beat-frequency judder!
                    // Hanya batasi 30 FPS bila Wi-Fi benar-benar macet (sesuai profil aktif), atau jeda ringan 6 ms saat layar diam.
                    long throttleRtt = lvl == 2 ? 180 : lvl == 0 ? 110 : 140;
                    if (rtt > throttleRtt && gotFrame && Volatile.Read(ref idrRequested) == 0)
                    {
                        double periodMs = 33.3333;
                        long periodTicks = (long)Math.Round(periodMs * ticksPerMs);
                        long nowTs = Stopwatch.GetTimestamp();
                        nextDueTs += periodTicks;
                        if (nextDueTs < nowTs - periodTicks) nextDueTs = nowTs;
                        long remTicks = nextDueTs - nowTs;
                        if (remTicks > (long)(1.5 * ticksPerMs))
                            Wait100ns(hTimer, highRes, (long)(remTicks * 10_000_000.0 / Stopwatch.Frequency));
                    }
                    else if (!gotFrame && Volatile.Read(ref idrRequested) == 0)
                    {
                        Wait100ns(hTimer, highRes, isIdleScreen ? 100_000 : 60_000); // 10 ms saat statis > 1 dtk, 6 ms saat aktif
                    }
                }
            }
        }
        catch
        {
            FallbackAllH264ToJpeg();
        }
        finally
        {
            bool idle = sinks.IsEmpty;
            if (idle)
            {
                SetMode("");
                if (monitorIndex == 0)
                {
                    lock (gate) { currentTarget = ScreenTarget.Full; liveInputBounds = Rectangle.Empty; }
                }
            }
            if (highRes) Native.CloseHandle(hTimer);
            if (mmHandle != IntPtr.Zero) { try { Native.AvRevertMmThreadCharacteristics(mmHandle); } catch { } }
            try { ownCts.Dispose(); } catch { }
            if (idle) { try { IdleStopped?.Invoke(); } catch { } }
        }
    }

    public void Stop()
    {
        CancellationTokenSource? oldH, oldJ;
        lock (gate)
        {
            oldH = h264Cts; h264Cts = null;
            oldJ = jpegCts; jpegCts = null;
        }
        if (oldH != null) { try { oldH.Cancel(); } catch { } }
        if (oldJ != null) { try { oldJ.Cancel(); } catch { } }
    }

    static ImageCodecInfo? GetJpegCodec() =>
        ImageCodecInfo.GetImageEncoders().FirstOrDefault(c => c.FormatID == ImageFormat.Jpeg.Guid);

    static uint Avg2(uint a, uint b) =>
        ((a & b) & 0x00FFFFFFu) + (((a ^ b) & 0x00FEFEFEu) >> 1);

    static ulong Downscale2xBoxAndHash(int[] src, int srcW, int[] dst, int outW, int outH)
    {
        ulong hash = 14695981039346656037UL;
        int rowStep = Math.Max(1, outH / 16);
        int colStep = Math.Max(1, outW / 20);

        for (int y = 0; y < outH; y++)
        {
            int sy0 = (y << 1) * srcW;
            int sy1 = sy0 + srcW;
            int dy = y * outW;
            bool sampleRow = (y % rowStep) == (rowStep >> 1);

            for (int x = 0; x < outW; x++)
            {
                int sx = x << 1;
                uint p00 = (uint)src[sy0 + sx];
                uint p01 = (uint)src[sy0 + sx + 1];
                uint p10 = (uint)src[sy1 + sx];
                uint p11 = (uint)src[sy1 + sx + 1];
                uint avg = Avg2(Avg2(p00, p01), Avg2(p10, p11));
                dst[dy + x] = unchecked((int)(avg | 0xFF000000u));

                if (sampleRow && (x % colStep) == (colStep >> 1))
                    hash = (hash ^ avg) * 1099511628211UL;
            }
        }
        return hash;
    }

    static ulong ScaleGeneralAndHash(int[] src, int srcW, int srcH, int[] dst, int outW, int outH)
    {
        ulong hash = 14695981039346656037UL;
        int rowStep = Math.Max(1, outH / 16);
        int colStep = Math.Max(1, outW / 20);

        if (srcW == outW && srcH == outH)
        {
            Array.Copy(src, dst, outW * outH);
            for (int y = rowStep / 2; y < outH; y += rowStep)
            {
                int dy = y * outW;
                for (int x = colStep / 2; x < outW; x += colStep)
                    hash = (hash ^ ((uint)dst[dy + x] & 0x00FFFFFFu)) * 1099511628211UL;
            }
            return hash;
        }

        int stepX = (srcW << 16) / outW;
        int stepY = (srcH << 16) / outH;
        for (int y = 0; y < outH; y++)
        {
            int sy = Math.Min(srcH - 1, (y * stepY) >> 16);
            int sRow = sy * srcW;
            int dRow = y * outW;
            bool sampleRow = (y % rowStep) == (rowStep >> 1);
            int accX = 0;
            for (int x = 0; x < outW; x++)
            {
                int sx = Math.Min(srcW - 1, accX >> 16);
                accX += stepX;
                uint px = (uint)src[sRow + sx] & 0x00FFFFFFu;
                dst[dRow + x] = unchecked((int)(px | 0xFF000000u));
                if (sampleRow && (x % colStep) == (colStep >> 1))
                    hash = (hash ^ px) * 1099511628211UL;
            }
        }
        return hash;
    }

    void JpegCaptureLoop(CancellationTokenSource ownCts)
    {
        var ct = ownCts.Token;
        var jpegCodec = GetJpegCodec();
        if (jpegCodec == null)
        {
            try { ownCts.Dispose(); } catch { }
            return;
        }

        uint mmTask = 0;
        IntPtr mmHandle = IntPtr.Zero;
        try { mmHandle = Native.AvSetMmThreadCharacteristicsW("Playback", ref mmTask); } catch { }

        IntPtr hTimer = Native.CreateWaitableTimerExW(
            IntPtr.Zero, null, Native.CREATE_WAITABLE_TIMER_HIGH_RESOLUTION, Native.TIMER_ALL_ACCESS);
        bool highRes = hTimer != IntPtr.Zero;

        using var dib = new ScreenDibSurface();
        using var winRawDib = new ScreenDibSurface();
        int[]? srcPixels = null;
        int[]? dstPixels = null;

        var allSlots = new[] { new CaptureSlot(), new CaptureSlot(), new CaptureSlot() };
        var pipeGate = new object();
        var freeStack = new Stack<CaptureSlot>(2);
        freeStack.Push(allSlots[1]);
        freeStack.Push(allSlots[2]);
        CaptureSlot captureSlot = allSlots[0];
        CaptureSlot? pendingSlot = null;
        bool pipeDone = false;
        var encodeSig = new SemaphoreSlim(0, 1);

        var encodeThread = new Thread(() =>
        {
            uint encTask = 0;
            IntPtr encMm = IntPtr.Zero;
            try { encMm = Native.AvSetMmThreadCharacteristicsW("Playback", ref encTask); } catch { }

            using var ms = new MemoryStream(98304);
            using var encParams = new EncoderParameters(1);
            long lastQual = 66;
            encParams.Param[0] = new EncoderParameter(System.Drawing.Imaging.Encoder.Quality, lastQual);

            try
            {
                while (!ct.IsCancellationRequested)
                {
                    CaptureSlot? slot;
                    lock (pipeGate)
                    {
                        slot = pendingSlot;
                        pendingSlot = null;
                        if (slot == null && pipeDone) break;
                    }
                    if (slot == null)
                    {
                        try { encodeSig.Wait(ct); }
                        catch { break; }
                        continue;
                    }

                    try
                    {
                        if (slot.Bmp != null && sinks.Values.Any(s => !s.UseH264))
                        {
                            long rtt = Volatile.Read(ref smoothedRttMs);
                            long targetQual = slot.Refine
                                ? 88
                                : (rtt < 24 ? 68 : rtt < 42 ? 60 : rtt < 70 ? 52 : 44);
                            if (targetQual != lastQual)
                            {
                                lastQual = targetQual;
                                encParams.Param[0]?.Dispose();
                                encParams.Param[0] = new EncoderParameter(System.Drawing.Imaging.Encoder.Quality, lastQual);
                            }

                            ms.SetLength(0);
                            slot.Bmp.Save(ms, jpegCodec, encParams);

                            int jpegLen = (int)ms.Length;
                            if (jpegLen > 0)
                            {
                                uint seq = Interlocked.Increment(ref jpegFrameSeq);
                                int totalLen = 12 + jpegLen;
                                var pkt = ArrayPool<byte>.Shared.Rent(totalLen);
                                pkt[0] = (byte)'P';
                                pkt[1] = (byte)'S';
                                pkt[2] = (byte)'C';
                                pkt[3] = (byte)'1';
                                BinaryPrimitives.WriteUInt16LittleEndian(pkt.AsSpan(4, 2), (ushort)slot.W);
                                BinaryPrimitives.WriteUInt16LittleEndian(pkt.AsSpan(6, 2), (ushort)slot.H);
                                BinaryPrimitives.WriteUInt32LittleEndian(pkt.AsSpan(8, 4), seq);
                                Buffer.BlockCopy(ms.GetBuffer(), 0, pkt, 12, jpegLen);

                                var fb = new FrameBuf(pkt, totalLen);
                                try
                                {
                                    foreach (var s in sinks.Values)
                                        if (!s.UseH264) s.PublishJpeg(seq, fb);
                                }
                                finally
                                {
                                    fb.Release();
                                }
                            }
                        }
                    }
                    catch { }
                    finally
                    {
                        lock (pipeGate) freeStack.Push(slot);
                    }
                }
            }
            finally
            {
                if (encMm != IntPtr.Zero) { try { Native.AvRevertMmThreadCharacteristics(encMm); } catch { } }
            }
        })
        {
            Name = "PCRemote.ScreenJpegEncode",
            IsBackground = true,
            Priority = ThreadPriority.AboveNormal,
        };
        encodeThread.Start();

        ulong lastHash = 0;
        long lastSentAt = 0;
        long lastChangeAt = 0;
        bool needsRefine = false;
        int lastGen = -1;
        int lastOutW = 0, lastOutH = 0;
        double ticksPerMs = Stopwatch.Frequency / 1000.0;
        long nextDueTs = Stopwatch.GetTimestamp();

        try
        {
            SetMode("JPEG");
            while (!ct.IsCancellationRequested)
            {
                if (!sinks.Values.Any(s => !s.UseH264)) break;

                try
                {
                    var curTarget = monitorIndex == 0 ? CurrentTarget : ScreenTarget.Full;
                    int srcX = 0, srcY = 0, srcW = 0, srcH = 0;
                    bool captured = false;
                    ulong cursorHash = 0;

                    if (curTarget.IsWindow)
                    {
                        var hwnd = new IntPtr(curTarget.Hwnd);
                        if (!WindowControl.TryGetWindowCaptureRects(hwnd, out var wr, out var vr, out bool isMin))
                        {
                            ResetTargetToFull("Window closed");
                            continue;
                        }
                        UpdateWindowMinimized(isMin);
                        if (isMin)
                        {
                            try { ct.WaitHandle.WaitOne(160); } catch { break; }
                            continue;
                        }
                        UpdateLiveInputBounds(vr);
                        srcW = Math.Clamp((vr.Width + 1) & ~1, 128, 3840);
                        srcH = Math.Clamp((vr.Height + 1) & ~1, 128, 2160);

                        IntPtr srcDc = Native.GetDC(IntPtr.Zero);
                        if (srcDc != IntPtr.Zero)
                        {
                            try
                            {
                                if (winRawDib.Ensure(srcDc, wr.Width, wr.Height) && dib.Ensure(srcDc, srcW, srcH))
                                {
                                    bool pwOk = Native.PrintWindow(hwnd, winRawDib.MemDc, Native.PW_RENDERFULLCONTENT);
                                    if (!pwOk) pwOk = Native.PrintWindow(hwnd, winRawDib.MemDc, 0);
                                    if (pwOk)
                                    {
                                        int offX = Math.Clamp(vr.Left - wr.Left, 0, Math.Max(0, wr.Width - 1));
                                        int offY = Math.Clamp(vr.Top - wr.Top, 0, Math.Max(0, wr.Height - 1));
                                        int copyW = Math.Min(srcW, Math.Min(vr.Width, wr.Width - offX));
                                        int copyH = Math.Min(srcH, Math.Min(vr.Height, wr.Height - offY));
                                        if (copyW < srcW || copyH < srcH)
                                            Native.BitBlt(dib.MemDc, 0, 0, srcW, srcH, IntPtr.Zero, 0, 0, Native.BLACKNESS);
                                        captured = Native.BitBlt(dib.MemDc, 0, 0, copyW, copyH, winRawDib.MemDc, offX, offY, Native.SRCCOPY);
                                        if (captured) cursorHash = ScreenHelpers.DrawCursorIfInside(dib.MemDc, vr.Left, vr.Top, copyW, copyH);
                                    }
                                }
                            }
                            finally { Native.ReleaseDC(IntPtr.Zero, srcDc); }
                        }
                    }
                    else
                    {
                        if (!DisplayManager.TryGetMonitor(monitorIndex, out var bounds, out _))
                        {
                            if (monitorIndex > 0)
                            {
                                try { ct.WaitHandle.WaitOne(200); } catch { break; }
                                continue;
                            }
                            bounds = Screen.PrimaryScreen?.Bounds ?? new Rectangle(0, 0, 1920, 1080);
                        }
                        if (curTarget.IsCrop && bounds.Width >= 128 && bounds.Height >= 128)
                        {
                            int cw = Math.Clamp(((int)Math.Round(curTarget.CropW * bounds.Width)) & ~1, 128, bounds.Width & ~1);
                            int ch = Math.Clamp(((int)Math.Round(curTarget.CropH * bounds.Height)) & ~1, 128, bounds.Height & ~1);
                            int cx = Math.Clamp(((int)Math.Round(curTarget.CropX * bounds.Width)) & ~1, 0, Math.Max(0, bounds.Width - cw));
                            int cy = Math.Clamp(((int)Math.Round(curTarget.CropY * bounds.Height)) & ~1, 0, Math.Max(0, bounds.Height - ch));
                            srcX = bounds.X + cx;
                            srcY = bounds.Y + cy;
                            srcW = cw;
                            srcH = ch;
                            UpdateLiveInputBounds(new Rectangle(srcX, srcY, srcW, srcH));
                        }
                        else
                        {
                            srcX = bounds.X;
                            srcY = bounds.Y;
                            srcW = Math.Max(128, bounds.Width);
                            srcH = Math.Max(128, bounds.Height);
                            UpdateLiveInputBounds(new Rectangle(srcX, srcY, srcW, srcH));
                        }

                        IntPtr srcDc = Native.GetDC(IntPtr.Zero);
                        if (srcDc != IntPtr.Zero)
                        {
                            try
                            {
                                if (dib.Ensure(srcDc, srcW, srcH))
                                {
                                    captured = Native.BitBlt(dib.MemDc, 0, 0, srcW, srcH, srcDc, srcX, srcY, Native.SRCCOPY);
                                    if (captured) cursorHash = ScreenHelpers.DrawCursor(dib.MemDc, srcX, srcY);
                                }
                            }
                            finally
                            {
                                Native.ReleaseDC(IntPtr.Zero, srcDc);
                            }
                        }
                    }

                    bool use2xBox = srcW >= 1600 && (srcW & 1) == 0 && (srcH & 1) == 0 && srcW / 2 <= 1280;
                    int outW, outH;
                    if (use2xBox)
                    {
                        outW = srcW >> 1;
                        outH = srcH >> 1;
                    }
                    else
                    {
                        double sc = Math.Min(1.0, (double)FallbackMaxWidth / Math.Max(srcW, srcH));
                        outW = Math.Max(128, ((int)Math.Round(srcW * sc)) & ~7);
                        outH = Math.Max(128, ((int)Math.Round(srcH * sc)) & ~7);
                    }

                    if (captured && dib.BitsPtr != IntPtr.Zero)
                    {
                        int srcCount = srcW * srcH;
                        if (srcPixels == null || srcPixels.Length < srcCount)
                        {
                            if (srcPixels != null) ArrayPool<int>.Shared.Return(srcPixels);
                            srcPixels = ArrayPool<int>.Shared.Rent(srcCount);
                        }
                        Marshal.Copy(dib.BitsPtr, srcPixels, 0, srcCount);

                        int dstCount = outW * outH;
                        if (dstPixels == null || dstPixels.Length < dstCount)
                        {
                            if (dstPixels != null) ArrayPool<int>.Shared.Return(dstPixels);
                            dstPixels = ArrayPool<int>.Shared.Rent(dstCount);
                        }

                        ulong hash = use2xBox
                            ? Downscale2xBoxAndHash(srcPixels, srcW, dstPixels, outW, outH)
                            : ScaleGeneralAndHash(srcPixels, srcW, srcH, dstPixels, outW, outH);
                        hash ^= cursorHash * 1099511628211UL;

                        long now = Environment.TickCount64;
                        int gen = Volatile.Read(ref jpegRegGen);
                        bool sizeChanged = outW != lastOutW || outH != lastOutH;
                        bool forceSend = sizeChanged || gen != lastGen || now - lastSentAt >= 2500;
                        lastGen = gen;

                        if (forceSend || hash != lastHash)
                        {
                            lastHash = hash;
                            lastSentAt = now;
                            lastChangeAt = now;
                            lastOutW = outW;
                            lastOutH = outH;
                            needsRefine = true;

                            captureSlot.LoadPixels(dstPixels, outW, outH);
                            captureSlot.Refine = false;

                            lock (pipeGate)
                            {
                                if (pendingSlot != null) freeStack.Push(pendingSlot);
                                pendingSlot = captureSlot;
                                captureSlot = freeStack.Pop();
                            }
                            try { encodeSig.Release(); } catch { }
                        }
                        else if (needsRefine && now - lastChangeAt >= 180 && lastOutW == outW && lastOutH == outH)
                        {
                            needsRefine = false;
                            lastSentAt = now;
                            captureSlot.LoadPixels(dstPixels, outW, outH);
                            captureSlot.Refine = true;

                            lock (pipeGate)
                            {
                                if (pendingSlot != null) freeStack.Push(pendingSlot);
                                pendingSlot = captureSlot;
                                captureSlot = freeStack.Pop();
                            }
                            try { encodeSig.Release(); } catch { }
                        }
                    }
                }
                catch
                {
                    if (ct.IsCancellationRequested) break;
                    try { ct.WaitHandle.WaitOne(200); } catch { break; }
                    nextDueTs = Stopwatch.GetTimestamp();
                    continue;
                }

                long rtt = Volatile.Read(ref smoothedRttMs);
                double periodMs = rtt < 26 ? 16.6667 : rtt < 55 ? 33.3333 : 50.0;
                long periodTicks = (long)Math.Round(periodMs * ticksPerMs);
                long nowTs = Stopwatch.GetTimestamp();
                nextDueTs += periodTicks;
                if (nextDueTs < nowTs - periodTicks) nextDueTs = nowTs;
                long remTicks = nextDueTs - nowTs;
                if (remTicks > (long)(1.2 * ticksPerMs))
                {
                    long wait100ns = (long)(remTicks * 10_000_000.0 / Stopwatch.Frequency);
                    Wait100ns(hTimer, highRes, wait100ns);
                }
            }
        }
        finally
        {
            bool idle = sinks.IsEmpty;
            if (idle)
            {
                SetMode("");
                if (monitorIndex == 0)
                {
                    lock (gate) { currentTarget = ScreenTarget.Full; liveInputBounds = Rectangle.Empty; }
                }
            }
            lock (pipeGate) pipeDone = true;
            try { encodeSig.Release(); } catch { }
            try { encodeThread.Join(600); } catch { }
            foreach (var s in allSlots) s.Dispose();
            if (srcPixels != null) { ArrayPool<int>.Shared.Return(srcPixels); srcPixels = null; }
            if (dstPixels != null) { ArrayPool<int>.Shared.Return(dstPixels); dstPixels = null; }
            try { encodeSig.Dispose(); } catch { }
            if (highRes) Native.CloseHandle(hTimer);
            if (mmHandle != IntPtr.Zero) { try { Native.AvRevertMmThreadCharacteristics(mmHandle); } catch { } }
            try { ownCts.Dispose(); } catch { }
            if (idle) { try { IdleStopped?.Invoke(); } catch { } }
        }
    }

    static void Wait100ns(IntPtr hTimer, bool highRes, long duration100ns)
    {
        if (duration100ns <= 0) return;
        if (highRes)
        {
            long due = -duration100ns;
            Native.SetWaitableTimer(hTimer, ref due, 0, IntPtr.Zero, IntPtr.Zero, false);
            uint timeoutMs = (uint)Math.Clamp(duration100ns / 10_000L + 20L, 20L, 500L);
            Native.WaitForSingleObject(hTimer, timeoutMs);
        }
        else
        {
            int ms = (int)(duration100ns / 10_000L);
            if (ms > 0) Thread.Sleep(ms);
        }
    }

    public void Dispose()
    {
        Stop();
        foreach (var kv in sinks)
            if (sinks.TryRemove(kv.Key, out var s)) s.Dispose();
    }
}
