using System.Buffers.Binary;
using System.Collections.Concurrent;
using System.Diagnostics;
using System.Drawing.Imaging;
using System.Runtime.InteropServices;

namespace PCRemote;

/// <summary>
/// Kotak surat 1-slot (latest-frame-only) ber-pacing ACK per klien layar.
/// Menjaga maks 2 frame dalam perjalanan (in-flight) agar buffer TCP tidak pernah menumpuk (bebas delay & patah-patah),
/// dengan timeout pengaman 160 ms agar tidak pernah macet meski ACK tertunda.
/// </summary>
sealed class ScreenSink
{
    const int MaxInFlight = 2;
    const int AckTimeoutMs = 160;

    sealed record FramePacket(uint Seq, byte[] Data);

    public int Id { get; }
    readonly object gate = new();
    FramePacket? latest;
    uint lastSentSeq;
    uint lastAckSeq;
    long lastSentAt;
    readonly uint[] ringSeq = new uint[8];
    readonly long[] ringTick = new long[8];
    int ringPos;
    readonly SemaphoreSlim signal = new(0, 1);

    public ScreenSink(int id) => Id = id;

    void Wake()
    {
        try { signal.Release(); } catch { }
    }

    public void Publish(uint seq, byte[] frame)
    {
        lock (gate) latest = new FramePacket(seq, frame);
        Wake();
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

    public async Task<byte[]?> WaitFrameAsync(CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            FramePacket? f = null;
            int waitMs = -1;
            lock (gate)
            {
                if (latest != null)
                {
                    long now = Environment.TickCount64;
                    int inFlight = unchecked((int)(lastSentSeq - lastAckSeq));
                    long sinceSend = lastSentAt == 0 ? AckTimeoutMs : now - lastSentAt;
                    if (inFlight < MaxInFlight || sinceSend >= AckTimeoutMs)
                    {
                        f = latest;
                        latest = null;
                        lastSentSeq = f.Seq;
                        lastSentAt = now;
                        ringSeq[ringPos] = f.Seq;
                        ringTick[ringPos] = now;
                        ringPos = (ringPos + 1) & 7;
                    }
                    else
                    {
                        waitMs = (int)Math.Max(4, AckTimeoutMs - sinceSend);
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
        try { signal.Dispose(); } catch { }
    }
}

/// <summary>
/// Penangkap layar monitor Windows ultra-mulus berlatensi rendah (hingga 50 FPS adaptif + auto-tajam saat diam):
/// - Single-pass GDI StretchBlt langsung ke Bitmap 32bpp native DWM (hapus tahap salin 1080p + GDI+ DrawImage).
/// - Pipeline paralel 2-tahap (Capture Thread || Encode Thread) dengan swapchain 3-slot bebas alokasi GC.
/// - Kualitas JPEG adaptif mengikuti RTT ACK aktual saat layar bergerak, lalu 1 frame HALFTONE Q=82 saat diam agar teks tajam.
/// - Kompatibel 100% dengan laptop dual-GPU Optimus & menggambar kursor Windows asli secara proporsional.
/// </summary>
sealed class ScreenStreamer : IDisposable
{
    const int MaxWidth = 1152; // 1152x648 (kelipatan 16 untuk DCT JPEG): tajam di layar HP & jauh lebih ringan

    sealed class CaptureSlot : IDisposable
    {
        public Bitmap? Bmp;
        public Graphics? G;
        public int W;
        public int H;
        public bool Refine;

        public void EnsureSize(int w, int h)
        {
            if (Bmp != null && W == w && H == h) return;
            Dispose();
            Bmp = new Bitmap(w, h, PixelFormat.Format32bppRgb);
            G = Graphics.FromImage(Bmp);
            W = w;
            H = h;
        }

        public void Dispose()
        {
            try { G?.Dispose(); } catch { }
            try { Bmp?.Dispose(); } catch { }
            G = null;
            Bmp = null;
            W = 0;
            H = 0;
        }
    }

    readonly object gate = new();
    readonly ConcurrentDictionary<int, ScreenSink> sinks = new();
    CancellationTokenSource? runCts;
    Thread? worker;
    long smoothedRttMs = 14;
    long lastRttAt;
    uint frameSeq;
    int registerGen;

    public ScreenSink Register(int id)
    {
        var sink = new ScreenSink(id);
        sinks[id] = sink;
        Interlocked.Increment(ref registerGen);
        EnsureRunning();
        return sink;
    }

    public void Unregister(int id)
    {
        if (sinks.TryRemove(id, out var sink))
            sink.Dispose();
        if (sinks.IsEmpty) Stop();
    }

    /// <summary>Laporkan durasi kirim socket sebagai sinyal cadangan bila klien belum mengirim s.ack.</summary>
    public void ReportSendTime(long ms)
    {
        long now = Environment.TickCount64;
        if (now - Volatile.Read(ref lastRttAt) < 1500) return; // prioritaskan RTT end-to-end dari ACK bila tersedia
        ms = Math.Clamp(ms, 2, 400);
        long prev = Volatile.Read(ref smoothedRttMs);
        Volatile.Write(ref smoothedRttMs, (prev * 3 + ms) / 4);
    }

    /// <summary>Laporkan RTT end-to-end aktual (kirim PC -> terima & decode Android -> ACK) untuk pacing adaptif akurat.</summary>
    public void ReportAckRtt(long rttMs)
    {
        if (rttMs <= 0) return;
        rttMs = Math.Clamp(rttMs, 2, 400);
        Volatile.Write(ref lastRttAt, Environment.TickCount64);
        long prev = Volatile.Read(ref smoothedRttMs);
        Volatile.Write(ref smoothedRttMs, (prev * 3 + rttMs) / 4);
    }

    void EnsureRunning()
    {
        lock (gate)
        {
            if (sinks.IsEmpty) return;
            if (runCts != null && !runCts.IsCancellationRequested && worker != null && worker.IsAlive) return;
            try { runCts?.Cancel(); } catch { }
            var cts = new CancellationTokenSource();
            runCts = cts;
            var th = new Thread(() => CaptureLoop(cts))
            {
                Name = "PCRemote.ScreenCapture",
                IsBackground = true,
                Priority = ThreadPriority.AboveNormal,
            };
            worker = th;
            th.Start();
        }
    }

    public void Stop()
    {
        CancellationTokenSource? old;
        lock (gate)
        {
            old = runCts;
            runCts = null;
        }
        if (old != null)
        {
            try { old.Cancel(); } catch { }
        }
    }

    static ImageCodecInfo? GetJpegCodec() =>
        ImageCodecInfo.GetImageEncoders().FirstOrDefault(c => c.FormatID == ImageFormat.Jpeg.Guid);

    static ulong DrawCursorScaled(IntPtr hdc, int originX, int originY, int srcW, int srcH, int outW, int outH)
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

        if (outW == srcW && outH == srcH)
        {
            Native.DrawIconEx(hdc, x, y, ci.hCursor, 0, 0, 0, IntPtr.Zero, Native.DI_NORMAL);
        }
        else
        {
            double sx = (double)outW / srcW;
            double sy = (double)outH / srcH;
            int dx = (int)Math.Round(x * sx);
            int dy = (int)Math.Round(y * sy);
            int baseW = Math.Max(16, Native.GetSystemMetrics(Native.SM_CXCURSOR));
            int baseH = Math.Max(16, Native.GetSystemMetrics(Native.SM_CYCURSOR));
            int cw = Math.Max(14, (int)Math.Round(baseW * sx));
            int ch = Math.Max(14, (int)Math.Round(baseH * sy));
            Native.DrawIconEx(hdc, dx, dy, ci.hCursor, cw, ch, 0, IntPtr.Zero, Native.DI_NORMAL);
        }
        return ((ulong)(uint)x << 32) ^ (uint)y ^ (ulong)ci.hCursor.ToInt64();
    }

    static ulong FastFrameHash(Bitmap bmp)
    {
        int w = bmp.Width;
        int h = bmp.Height;
        var rect = new Rectangle(0, 0, w, h);
        BitmapData? bd = null;
        try
        {
            bd = bmp.LockBits(rect, ImageLockMode.ReadOnly, PixelFormat.Format32bppRgb);
            ulong hash = 14695981039346656037UL;
            int stride = bd.Stride;
            int rowStep = Math.Max(1, h / 16);
            int colStep = Math.Max(1, w / 20);
            IntPtr basePtr = bd.Scan0;
            for (int y = rowStep / 2; y < h; y += rowStep)
            {
                IntPtr rowPtr = basePtr + y * stride;
                for (int x = colStep / 2; x < w; x += colStep)
                {
                    int off = x * 4;
                    if (off + 4 <= stride)
                    {
                        uint v = (uint)Marshal.ReadInt32(rowPtr, off) & 0x00FFFFFFu;
                        hash = (hash ^ v) * 1099511628211UL;
                    }
                }
            }
            return hash;
        }
        catch { return (ulong)Environment.TickCount64; }
        finally
        {
            if (bd != null) { try { bmp.UnlockBits(bd); } catch { } }
        }
    }

    static bool CaptureInto(CaptureSlot slot, int srcX, int srcY, int srcW, int srcH, int outW, int outH, bool halftone, out ulong cursorHash)
    {
        cursorHash = 0;
        slot.EnsureSize(outW, outH);
        IntPtr srcDc = Native.GetDC(IntPtr.Zero);
        if (srcDc == IntPtr.Zero) return false;
        IntPtr dstDc = IntPtr.Zero;
        try
        {
            dstDc = slot.G!.GetHdc();
            bool ok;
            if (outW == srcW && outH == srcH)
            {
                ok = Native.BitBlt(dstDc, 0, 0, outW, outH, srcDc, srcX, srcY, Native.SRCCOPY);
            }
            else
            {
                if (halftone)
                {
                    Native.SetStretchBltMode(dstDc, Native.STRETCH_HALFTONE);
                    Native.SetBrushOrgEx(dstDc, 0, 0, IntPtr.Zero);
                }
                else
                {
                    Native.SetStretchBltMode(dstDc, Native.STRETCH_DELETESCANS);
                }
                ok = Native.StretchBlt(dstDc, 0, 0, outW, outH, srcDc, srcX, srcY, srcW, srcH, Native.SRCCOPY);
            }
            if (ok) cursorHash = DrawCursorScaled(dstDc, srcX, srcY, srcW, srcH, outW, outH);
            return ok;
        }
        finally
        {
            if (dstDc != IntPtr.Zero) { try { slot.G!.ReleaseHdc(dstDc); } catch { } }
            Native.ReleaseDC(IntPtr.Zero, srcDc);
        }
    }

    void CaptureLoop(CancellationTokenSource ownCts)
    {
        var ct = ownCts.Token;
        var jpegCodec = GetJpegCodec();
        if (jpegCodec == null)
        {
            try { ownCts.Dispose(); } catch { }
            return;
        }

        // MMCSS mencegah Windows EcoQoS menurunkan prioritas capture saat PC Remote berjalan di tray
        uint mmTask = 0;
        IntPtr mmHandle = IntPtr.Zero;
        try { mmHandle = Native.AvSetMmThreadCharacteristicsW("Playback", ref mmTask); } catch { }

        IntPtr hTimer = Native.CreateWaitableTimerExW(
            IntPtr.Zero, null, Native.CREATE_WAITABLE_TIMER_HIGH_RESOLUTION, Native.TIMER_ALL_ACCESS);
        bool highRes = hTimer != IntPtr.Zero;

        // Swapchain 3-slot bebas race & bebas blocking antara Capture Thread dan Encode Thread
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
            long lastQual = 64;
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
                        if (slot.Bmp != null && !sinks.IsEmpty)
                        {
                            long rtt = Volatile.Read(ref smoothedRttMs);
                            long targetQual = slot.Refine
                                ? 82
                                : (rtt < 26 ? 66 : rtt < 45 ? 58 : rtt < 75 ? 50 : 42);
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
                                uint seq = Interlocked.Increment(ref frameSeq);
                                var pkt = new byte[12 + jpegLen];
                                pkt[0] = (byte)'P';
                                pkt[1] = (byte)'S';
                                pkt[2] = (byte)'C';
                                pkt[3] = (byte)'1';
                                BinaryPrimitives.WriteUInt16LittleEndian(pkt.AsSpan(4, 2), (ushort)slot.W);
                                BinaryPrimitives.WriteUInt16LittleEndian(pkt.AsSpan(6, 2), (ushort)slot.H);
                                BinaryPrimitives.WriteUInt32LittleEndian(pkt.AsSpan(8, 4), seq);
                                Buffer.BlockCopy(ms.GetBuffer(), 0, pkt, 12, jpegLen);

                                foreach (var s in sinks.Values)
                                    s.Publish(seq, pkt);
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
            Name = "PCRemote.ScreenEncode",
            IsBackground = true,
            Priority = ThreadPriority.AboveNormal,
        };
        encodeThread.Start();

        ulong lastHash = 0;
        long lastSentAt = 0;
        long lastChangeAt = 0;
        bool needsRefine = false;
        int lastGen = -1;
        var sw = new Stopwatch();

        try
        {
            while (!ct.IsCancellationRequested)
            {
                if (sinks.IsEmpty) break;
                sw.Restart();

                try
                {
                    var bounds = Screen.PrimaryScreen?.Bounds ?? new Rectangle(0, 0, 1920, 1080);
                    int srcX = bounds.X, srcY = bounds.Y;
                    int srcW = Math.Max(320, bounds.Width);
                    int srcH = Math.Max(200, bounds.Height);

                    int outW = srcW > MaxWidth ? MaxWidth : srcW;
                    int outH = (int)Math.Round(srcH * (double)outW / srcW);
                    // Kelipatan 8 agar selaras sempurna dengan blok 8x8 DCT JPEG
                    outW = Math.Max(320, outW & ~7);
                    outH = Math.Max(180, outH & ~7);

                    bool captured = CaptureInto(captureSlot, srcX, srcY, srcW, srcH, outW, outH, halftone: false, out ulong cursorHash);
                    if (captured && captureSlot.Bmp != null)
                    {
                        long now = Environment.TickCount64;
                        int gen = Volatile.Read(ref registerGen);
                        ulong hash = FastFrameHash(captureSlot.Bmp) ^ (cursorHash * 1099511628211UL);
                        bool forceSend = gen != lastGen || now - lastSentAt >= 2500;
                        lastGen = gen;

                        if (forceSend || hash != lastHash)
                        {
                            lastHash = hash;
                            lastSentAt = now;
                            lastChangeAt = now;
                            needsRefine = true;
                            captureSlot.Refine = false;

                            lock (pipeGate)
                            {
                                if (pendingSlot != null) freeStack.Push(pendingSlot);
                                pendingSlot = captureSlot;
                                captureSlot = freeStack.Pop();
                            }
                            try { encodeSig.Release(); } catch { }
                        }
                        else if (needsRefine && now - lastChangeAt >= 220)
                        {
                            // Layar berhenti bergerak: kirim 1 frame tajam HALFTONE Q=82 agar teks super jernih
                            needsRefine = false;
                            if (CaptureInto(captureSlot, srcX, srcY, srcW, srcH, outW, outH, halftone: true, out _))
                            {
                                lastSentAt = now;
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
                }
                catch
                {
                    if (ct.IsCancellationRequested) break;
                    try { ct.WaitHandle.WaitOne(200); } catch { break; }
                    continue;
                }

                // Target 50 FPS (20 ms) saat jaringan lancar, beradaptasi halus ke 38/28/20 FPS saat Wi-Fi padat
                long rtt = Volatile.Read(ref smoothedRttMs);
                int targetMs = rtt < 28 ? 20 : rtt < 48 ? 26 : rtt < 75 ? 35 : 50;
                int sleepMs = targetMs - (int)sw.ElapsedMilliseconds;
                if (sleepMs > 1) WaitMs(hTimer, highRes, sleepMs);
            }
        }
        finally
        {
            lock (pipeGate) pipeDone = true;
            try { encodeSig.Release(); } catch { }
            try { encodeThread.Join(600); } catch { }
            foreach (var s in allSlots) s.Dispose();
            try { encodeSig.Dispose(); } catch { }
            if (highRes) Native.CloseHandle(hTimer);
            if (mmHandle != IntPtr.Zero) { try { Native.AvRevertMmThreadCharacteristics(mmHandle); } catch { } }
            try { ownCts.Dispose(); } catch { }
        }
    }

    static void WaitMs(IntPtr hTimer, bool highRes, int ms)
    {
        if (highRes)
        {
            long due = -(long)ms * 10_000L;
            Native.SetWaitableTimer(hTimer, ref due, 0, IntPtr.Zero, IntPtr.Zero, false);
            Native.WaitForSingleObject(hTimer, (uint)(ms + 20));
        }
        else
        {
            Thread.Sleep(ms);
        }
    }

    public void Dispose()
    {
        Stop();
        foreach (var kv in sinks)
            if (sinks.TryRemove(kv.Key, out var s)) s.Dispose();
    }
}
