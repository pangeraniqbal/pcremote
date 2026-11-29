using System.Buffers.Binary;
using System.Collections.Concurrent;
using System.Diagnostics;
using System.Drawing.Imaging;
using System.Runtime.InteropServices;

namespace PCRemote;

/// <summary>
/// Kotak surat 1-slot (latest-frame-only) ber-pacing ACK per klien layar.
/// Menjaga maks 3 frame in-flight agar tetap tahan jitter Wi-Fi kecil tanpa menumpuk buffer TCP,
/// dengan timeout pengaman 150 ms agar tidak pernah macet meski ACK tertunda.
/// </summary>
sealed class ScreenSink
{
    const int MaxInFlight = 3;
    const int AckTimeoutMs = 150;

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
        try { signal.Dispose(); } catch { }
    }
}

/// <summary>
/// Penangkap layar monitor Windows 11 ultra-halus (dioptimalkan untuk i5-1135G7 / Intel Iris Xe 1920x1080 60Hz -> layar 60/120Hz):
/// - Fast 1:1 BitBlt ke DIBSection 32bpp persisten (melepas DWM desktop lock seketika tanpa stall StretchBlt).
/// - Kursor Windows digambar 1:1 native sebelum downscale sehingga tetap halus dan akurat.
/// - Exact 2x2 Box Anti-Aliased Downsample (1920x1080 -> 960x540) + hash perubahan dalam 1 pass SWAR (~1.2 ms, bebas shimmer teks).
/// - Pipeline paralel 2-tahap (Capture Thread || Encode Thread) dengan swapchain 3-slot &amp; pacing sinkron 60/30 FPS bebas judder.
/// - Auto-tajam Q=88 saat layar diam > 180 ms tanpa perlu capture ulang.
/// </summary>
sealed class ScreenStreamer : IDisposable
{
    const int FallbackMaxWidth = 1024;

    sealed class DibSurface : IDisposable
    {
        public IntPtr MemDc;
        public IntPtr HBitmap;
        public IntPtr OldObj;
        public IntPtr BitsPtr;
        public int W;
        public int H;

        public bool Ensure(IntPtr refDc, int w, int h)
        {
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
                    biHeight = -h, // top-down DIB: baris 0 = atas, stride tepat w * 4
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
        if (now - Volatile.Read(ref lastRttAt) < 1500) return;
        ms = Math.Clamp(ms, 2, 400);
        long prev = Volatile.Read(ref smoothedRttMs);
        Volatile.Write(ref smoothedRttMs, (prev * 3 + ms) / 4);
    }

    /// <summary>Laporkan RTT end-to-end aktual (kirim PC -> terima &amp; decode Android -> ACK) untuk pacing adaptif akurat.</summary>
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

    static ulong DrawCursorNative(IntPtr hdc, int originX, int originY)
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

    /// <summary>Rata-rata dua piksel 32bpp RGB (SWAR bebas overflow &amp; tanpa float).</summary>
    static uint Avg2(uint a, uint b) =>
        ((a & b) & 0x00FFFFFFu) + (((a ^ b) & 0x00FEFEFEu) >> 1);

    /// <summary>
    /// Exact 2x2 Box Anti-Aliased Downsample (mis. 1920x1080 -> 960x540) sekaligus menghitung hash perubahan FNV-1a 64-bit.
    /// Menghasilkan teks yang sangat bersih tanpa artefak shimmer dan selesai dalam ~1.2 ms pada i5-1135G7.
    /// </summary>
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

    /// <summary>Fallback downscale cepat untuk resolusi non-1080p atau monitor berukuran kecil.</summary>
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

    void CaptureLoop(CancellationTokenSource ownCts)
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

        using var dib = new DibSurface();
        int[] srcPixels = Array.Empty<int>();
        int[] dstPixels = Array.Empty<int>();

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
                        if (slot.Bmp != null && !sinks.IsEmpty)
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
        int lastOutW = 0, lastOutH = 0;
        double ticksPerMs = Stopwatch.Frequency / 1000.0;
        long nextDueTs = Stopwatch.GetTimestamp();

        try
        {
            while (!ct.IsCancellationRequested)
            {
                if (sinks.IsEmpty) break;

                try
                {
                    var bounds = Screen.PrimaryScreen?.Bounds ?? new Rectangle(0, 0, 1920, 1080);
                    int srcX = bounds.X, srcY = bounds.Y;
                    int srcW = Math.Max(320, bounds.Width);
                    int srcH = Math.Max(200, bounds.Height);

                    // Exact 2:1 box anti-aliased downsample pada 1920x1080 (960x540) atau layar >= 1600px genap
                    bool use2xBox = srcW >= 1600 && (srcW & 1) == 0 && (srcH & 1) == 0 && srcW / 2 <= 1280;
                    int outW, outH;
                    if (use2xBox)
                    {
                        outW = srcW >> 1;
                        outH = srcH >> 1;
                    }
                    else
                    {
                        outW = srcW > FallbackMaxWidth ? FallbackMaxWidth : srcW;
                        outH = (int)Math.Round(srcH * (double)outW / srcW);
                        outW = Math.Max(320, outW & ~7);
                        outH = Math.Max(176, outH & ~7);
                    }

                    bool captured = false;
                    ulong cursorHash = 0;
                    IntPtr srcDc = Native.GetDC(IntPtr.Zero);
                    if (srcDc != IntPtr.Zero)
                    {
                        try
                        {
                            if (dib.Ensure(srcDc, srcW, srcH))
                            {
                                captured = Native.BitBlt(dib.MemDc, 0, 0, srcW, srcH, srcDc, srcX, srcY, Native.SRCCOPY);
                                if (captured) cursorHash = DrawCursorNative(dib.MemDc, srcX, srcY);
                            }
                        }
                        finally
                        {
                            Native.ReleaseDC(IntPtr.Zero, srcDc);
                        }
                    }

                    if (captured && dib.BitsPtr != IntPtr.Zero)
                    {
                        int srcCount = srcW * srcH;
                        if (srcPixels.Length < srcCount) srcPixels = new int[srcCount];
                        Marshal.Copy(dib.BitsPtr, srcPixels, 0, srcCount);

                        int dstCount = outW * outH;
                        if (dstPixels.Length < dstCount) dstPixels = new int[dstCount];

                        ulong hash = use2xBox
                            ? Downscale2xBoxAndHash(srcPixels, srcW, dstPixels, outW, outH)
                            : ScaleGeneralAndHash(srcPixels, srcW, srcH, dstPixels, outW, outH);
                        hash ^= cursorHash * 1099511628211UL;

                        long now = Environment.TickCount64;
                        int gen = Volatile.Read(ref registerGen);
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
                            // Layar berhenti bergerak: kirim 1 frame tajam Q=88 dari hasil 2x2 anti-aliasing terakhir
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

                // Pacing kelipatan pas 60Hz/120Hz (60 FPS = 16.67 ms, 30 FPS = 33.33 ms, 20 FPS = 50 ms) -> bebas judder 3:2!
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
