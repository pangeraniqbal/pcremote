using System.Buffers.Binary;
using System.Collections.Concurrent;
using System.Diagnostics;
using System.Drawing.Drawing2D;
using System.Drawing.Imaging;
using System.Runtime.InteropServices;

namespace PCRemote;

/// <summary>
/// Kotak surat 1-slot (latest-frame-only) per klien layar.
/// Menjamin klien selalu menerima frame terbaru tanpa pernah menumpuk antrean delay.
/// </summary>
sealed class ScreenSink
{
    public int Id { get; }
    volatile byte[]? latest;
    readonly SemaphoreSlim signal = new(0, 1);

    public ScreenSink(int id) => Id = id;

    public void Publish(byte[] frame)
    {
        Volatile.Write(ref latest, frame);
        try { signal.Release(); } catch { }
    }

    public async Task<byte[]?> WaitFrameAsync(CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            var f = Interlocked.Exchange(ref latest, null);
            if (f != null) return f;
            await signal.WaitAsync(ct);
        }
        return null;
    }

    public void Dispose()
    {
        try { signal.Dispose(); } catch { }
    }
}

/// <summary>
/// Penangkap layar monitor Windows berlatensi rendah (HD 720p, 30 FPS adaptif, lengkap dengan kursor asli):
/// - BitBlt langsung ke Bitmap persisten (minim alokasi GC & kompatibel 100% dengan laptop dual-GPU Optimus).
/// - Menggambar kursor Windows asli via GetCursorInfo + DrawIconEx (bebas kebocoran handle GDI).
/// - Skip frame identik via sampling hash 64-bit (< 0.1 ms) agar hemat CPU & Wi-Fi saat layar diam.
/// - Kualitas JPEG & FPS adaptif otomatis mengikuti kecepatan jaringan agar tetap real-time tanpa patah-patah.
/// </summary>
sealed class ScreenStreamer : IDisposable
{
    const int MaxWidth = 1280; // HD 720p pada layar 16:9

    readonly object gate = new();
    readonly ConcurrentDictionary<int, ScreenSink> sinks = new();
    CancellationTokenSource? runCts;
    Thread? worker;
    long smoothedSendMs = 8;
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

    public void ReportSendTime(long ms)
    {
        ms = Math.Clamp(ms, 0, 500);
        long prev = Volatile.Read(ref smoothedSendMs);
        Volatile.Write(ref smoothedSendMs, (prev * 3 + ms) / 4);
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

    static ulong DrawCursor(IntPtr hdc, int originX, int originY)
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

    static ulong FastFrameHash(Bitmap bmp)
    {
        int w = bmp.Width;
        int h = bmp.Height;
        var rect = new Rectangle(0, 0, w, h);
        BitmapData? bd = null;
        try
        {
            bd = bmp.LockBits(rect, ImageLockMode.ReadOnly, PixelFormat.Format24bppRgb);
            ulong hash = 14695981039346656037UL;
            int stride = bd.Stride;
            int rowStep = Math.Max(1, h / 16);
            int colStep = Math.Max(1, w / 16);
            IntPtr basePtr = bd.Scan0;
            for (int y = rowStep / 2; y < h; y += rowStep)
            {
                IntPtr rowPtr = basePtr + y * stride;
                for (int x = colStep / 2; x < w; x += colStep)
                {
                    int off = x * 3;
                    if (off + 4 <= stride)
                    {
                        uint v = (uint)Marshal.ReadInt32(rowPtr, off);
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

    void CaptureLoop(CancellationTokenSource ownCts)
    {
        var ct = ownCts.Token;
        var jpegCodec = GetJpegCodec();
        if (jpegCodec == null)
        {
            try { ownCts.Dispose(); } catch { }
            return;
        }

        IntPtr hTimer = Native.CreateWaitableTimerExW(
            IntPtr.Zero, null, Native.CREATE_WAITABLE_TIMER_HIGH_RESOLUTION, Native.TIMER_ALL_ACCESS);
        bool highRes = hTimer != IntPtr.Zero;

        Bitmap? rawBmp = null;
        Graphics? rawG = null;
        Bitmap? scaledBmp = null;
        Graphics? scaledG = null;
        int curSrcW = 0, curSrcH = 0, curOutW = 0, curOutH = 0;

        using var ms = new MemoryStream(131072);
        using var encParams = new EncoderParameters(1);
        long lastQual = 74;
        encParams.Param[0] = new EncoderParameter(System.Drawing.Imaging.Encoder.Quality, lastQual);

        ulong lastHash = 0;
        long lastSentAt = 0;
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
                    // Pastikan genap agar nyaman untuk decoder JPEG & tampilan HD
                    outW = Math.Max(320, outW & ~1);
                    outH = Math.Max(180, outH & ~1);

                    if (rawBmp == null || curSrcW != srcW || curSrcH != srcH)
                    {
                        rawG?.Dispose(); rawBmp?.Dispose();
                        rawBmp = new Bitmap(srcW, srcH, PixelFormat.Format24bppRgb);
                        rawG = Graphics.FromImage(rawBmp);
                        curSrcW = srcW; curSrcH = srcH;
                        lastHash = 0;
                    }

                    bool needScale = outW != srcW || outH != srcH;
                    if (needScale && (scaledBmp == null || curOutW != outW || curOutH != outH))
                    {
                        scaledG?.Dispose(); scaledBmp?.Dispose();
                        scaledBmp = new Bitmap(outW, outH, PixelFormat.Format24bppRgb);
                        scaledG = Graphics.FromImage(scaledBmp);
                        scaledG.CompositingMode = CompositingMode.SourceCopy;
                        scaledG.CompositingQuality = CompositingQuality.HighSpeed;
                        scaledG.InterpolationMode = InterpolationMode.Bilinear;
                        scaledG.PixelOffsetMode = PixelOffsetMode.HighSpeed;
                        scaledG.SmoothingMode = SmoothingMode.None;
                        curOutW = outW; curOutH = outH;
                        lastHash = 0;
                    }

                    bool captured = false;
                    ulong cursorHash = 0;
                    IntPtr srcDc = Native.GetDC(IntPtr.Zero);
                    if (srcDc != IntPtr.Zero)
                    {
                        IntPtr dstDc = IntPtr.Zero;
                        try
                        {
                            dstDc = rawG!.GetHdc();
                            captured = Native.BitBlt(dstDc, 0, 0, srcW, srcH, srcDc, srcX, srcY, Native.SRCCOPY);
                            if (captured) cursorHash = DrawCursor(dstDc, srcX, srcY);
                        }
                        finally
                        {
                            if (dstDc != IntPtr.Zero) { try { rawG!.ReleaseHdc(dstDc); } catch { } }
                            Native.ReleaseDC(IntPtr.Zero, srcDc);
                        }
                    }

                    if (captured)
                    {
                        Bitmap outBmp = rawBmp;
                        if (needScale)
                        {
                            scaledG!.DrawImage(rawBmp, 0, 0, outW, outH);
                            outBmp = scaledBmp!;
                        }

                        long now = Environment.TickCount64;
                        int gen = Volatile.Read(ref registerGen);
                        ulong hash = FastFrameHash(outBmp) ^ (cursorHash * 1099511628211UL);
                        bool forceSend = gen != lastGen || now - lastSentAt >= 1000;
                        lastGen = gen;

                        if (forceSend || hash != lastHash)
                        {
                            lastHash = hash;
                            lastSentAt = now;

                            // Kualitas JPEG adaptif berdasarkan kecepatan pengiriman aktual agar selalu real-time & HD
                            long sendMs = Volatile.Read(ref smoothedSendMs);
                            long targetQual = sendMs < 18 ? 76 : sendMs < 35 ? 64 : sendMs < 60 ? 54 : 46;
                            if (targetQual != lastQual)
                            {
                                lastQual = targetQual;
                                encParams.Param[0]?.Dispose();
                                encParams.Param[0] = new EncoderParameter(System.Drawing.Imaging.Encoder.Quality, lastQual);
                            }

                            ms.SetLength(0);
                            outBmp.Save(ms, jpegCodec, encParams);

                            int jpegLen = (int)ms.Length;
                            if (jpegLen > 0)
                            {
                                var pkt = new byte[12 + jpegLen];
                                pkt[0] = (byte)'P';
                                pkt[1] = (byte)'S';
                                pkt[2] = (byte)'C';
                                pkt[3] = (byte)'1';
                                BinaryPrimitives.WriteUInt16LittleEndian(pkt.AsSpan(4, 2), (ushort)outW);
                                BinaryPrimitives.WriteUInt16LittleEndian(pkt.AsSpan(6, 2), (ushort)outH);
                                BinaryPrimitives.WriteUInt32LittleEndian(pkt.AsSpan(8, 4), ++frameSeq);
                                Buffer.BlockCopy(ms.GetBuffer(), 0, pkt, 12, jpegLen);

                                foreach (var s in sinks.Values)
                                    s.Publish(pkt);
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

                // Target 30 FPS (33 ms) saat jaringan lancar, turun halus ke ~20 FPS bila Wi-Fi padat
                long avgSend = Volatile.Read(ref smoothedSendMs);
                int targetMs = avgSend < 28 ? 33 : avgSend < 55 ? 42 : 55;
                int sleepMs = targetMs - (int)sw.ElapsedMilliseconds;
                if (sleepMs > 1) WaitMs(hTimer, highRes, sleepMs);
            }
        }
        finally
        {
            rawG?.Dispose();
            rawBmp?.Dispose();
            scaledG?.Dispose();
            scaledBmp?.Dispose();
            if (highRes) Native.CloseHandle(hTimer);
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
