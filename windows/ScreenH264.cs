using System.Buffers;
using System.Buffers.Binary;
using System.Diagnostics;
using System.Runtime.InteropServices;

namespace PCRemote;

/// <summary>
/// Mesin tangkap layar DXGI Desktop Duplication + konversi warna GPU (Video Processor MFT) +
/// encoder H.264 akselerasi perangkat keras (Intel QuickSync / NVENC / AMF) dengan fallback bertingkat:
/// 1) DXGI GPU -&gt; VideoProcessorMFT GPU NV12 -&gt; Hardware H.264 MFT (1080p 60 FPS, ~1-3% CPU)
/// 2) DXGI/GDI -&gt; Fast CPU NV12 -&gt; Hardware H.264 MFT (1080p 60 FPS)
/// 3) DXGI/GDI -&gt; Fast CPU NV12 -&gt; Software H.264 MFT (720p 30-60 FPS)
/// Bila semua H.264 gagal diinisialisasi, ScreenStreamer otomatis turun ke JPEG (PSC1).
/// </summary>
sealed class H264ScreenEngine : IDisposable
{
    public readonly record struct EncodedFrame(FrameBuf Packet, int Width, int Height, bool IsIdr, uint Seq);

    bool mfStarted;
    DxMf.ID3D11Device? d3dDev;
    DxMf.ID3D11DeviceContext? d3dCtx;
    DxMf.IMFDXGIDeviceManager? dxgiMgr;
    DxMf.IDXGIOutputDuplication? dup;
    DxMf.ID3D11Texture2D? cleanTex;
    DxMf.ID3D11Texture2D? bgraTex;
    DxMf.ID3D11Texture2D? xvpInTex;
    DxMf.ID3D11Texture2D? stagingTex;
    DxMf.ID3D11Texture2D? xvpNv12Tex;
    readonly ScreenDibSurface winDib = new();
    readonly ScreenDibSurface gdiDib = new();
    bool canGdiCursor;
    IntPtr hWaitTimer;
    bool highResWait;

    DxMf.IMFTransform? xvpMft;
    DxMf.IMFMediaBuffer? xvpInBuf;
    DxMf.IMFSample? xvpInSample;
    bool xvpProvidesSamples;
    uint xvpOutBufSize;

    DxMf.IMFActivate? encActivate; // Dipertahankan agar ShutdownObject() selalu mematikan worker thread & surface pool Intel QuickSync!
    DxMf.IMFTransform? encMft;
    DxMf.IMFMediaEventGenerator? encEvents;
    DxMf.ICodecAPI? encCodecApi;
    DxMf.IMFMediaBuffer? encPreBuf;
    DxMf.IMFSample? encPreSample;
    IntPtr encPreRaw;
    uint encPreCap;
    bool encIsHardware;
    bool encIsAsync;
    bool encUsesGpuInput;
    bool encProvidesSamples;
    uint encOutBufSize;
    uint encInId, encOutId;
    int needInputCount;

    byte[]? cachedSps;
    byte[]? cachedPps;
    byte[]? nv12CpuBuf;
    byte[]? encScratch;

    readonly int monitorIndex;
    readonly ScreenTarget target;
    readonly Action<Rectangle>? onInputBounds;
    readonly Action<bool>? onMinimized;
    readonly bool isWindow;
    readonly bool isCrop;
    readonly IntPtr targetHwnd;
    string targetDevName = "";
    long lastBoundsCheckTick;
    int monLeft, monTop, monW, monH, cropX, cropY, srcW, srcH, outW, outH;
    int winVisW, winVisH;
    long pendingResizeSince;
    long lastWinPollTick;
    long lastWinChangeTick;
    ulong lastWinHash;
    long lastGdiPollTick;
    long lastGdiChangeTick;
    ulong lastGdiHash;
    bool lastWinMinimized;
    Rectangle lastReportedBounds;
    public bool WindowClosed { get; private set; }

    public H264ScreenEngine(
        int monitorIndex = 0,
        ScreenTarget? target = null,
        Action<Rectangle>? onInputBounds = null,
        Action<bool>? onMinimized = null)
    {
        this.monitorIndex = monitorIndex;
        this.target = monitorIndex == 0 && target != null ? target : ScreenTarget.Full;
        this.onInputBounds = onInputBounds;
        this.onMinimized = onMinimized;
        isWindow = this.target.IsWindow;
        isCrop = !isWindow && this.target.IsCrop;
        targetHwnd = isWindow ? new IntPtr(this.target.Hwnd) : IntPtr.Zero;
    }
    int curBitrate = 12_000_000;
    long lastBitrateAdjustTick;
    long lastDupRetryTick;
    long sampleTime100Ns;
    bool hasValidClean;
    bool hasValidBgra;
    bool resolutionChanged;
    bool isRotatedMonitor;
    int lastCurX = int.MinValue, lastCurY = int.MinValue;
    bool lastCurVis;
    uint frameSeq;
    int consecEncErrors;
    bool disposed;

    public bool IsHardware => encIsHardware;
    public bool UsesGpuPipeline => encIsHardware && encUsesGpuInput && xvpMft != null;
    public string ModeLabel => encIsHardware
        ? (UsesGpuPipeline ? "H.264 GPU" : "H.264 HW")
        : "H.264 SW";
    public int Width => outW;
    public int Height => outH;

    public bool Init()
    {
        try
        {
            hWaitTimer = Native.CreateWaitableTimerExW(
                IntPtr.Zero, null, Native.CREATE_WAITABLE_TIMER_HIGH_RESOLUTION, Native.TIMER_ALL_ACCESS);
            highResWait = hWaitTimer != IntPtr.Zero;

            if (DxMf.MFStartup(DxMf.MF_VERSION, DxMf.MFSTARTUP_NOSOCKET) < 0) return false;
            mfStarted = true;

            if (isWindow)
            {
                if (!WindowControl.TryGetWindowCaptureRects(targetHwnd, out _, out var vr, out bool isMin))
                {
                    WindowClosed = true;
                    return false;
                }
                if (isMin)
                {
                    // Bila jendela sempat diminimize tepat saat mulai Peek, kembalikan ke normal agar segera tampil
                    WindowControl.RestoreWindow(targetHwnd);
                    Thread.Sleep(90);
                    if (!WindowControl.TryGetWindowCaptureRects(targetHwnd, out _, out vr, out isMin) || isMin)
                    {
                        if (!Native.IsWindow(targetHwnd)) WindowClosed = true;
                        return false;
                    }
                }
                if (!InitD3D11()) return false;
                winVisW = vr.Width;
                winVisH = vr.Height;
                monLeft = vr.Left;
                monTop = vr.Top;
                monW = Math.Clamp((vr.Width + 1) & ~1, 128, 3840);
                monH = Math.Clamp((vr.Height + 1) & ~1, 128, 2160);
                srcW = monW;
                srcH = monH;
                lastReportedBounds = vr;
                try { onInputBounds?.Invoke(vr); } catch { }
            }
            else if (monitorIndex > 0)
            {
                if (!DisplayManager.TryGetMonitor(monitorIndex, out var monB, out var devName))
                    return false;
                targetDevName = devName;
                monLeft = monB.Left;
                monTop = monB.Top;
                monW = monB.Width;
                monH = monB.Height;
                isRotatedMonitor = monH > monW;
                // Pada monitor terotasi Portrait (DMDO_90), DXGI AcquireNextFrame mengirim tekstur Landscape belum terotasi
                // (ukuran tidak cocok dengan cleanTex Portrait sehingga CopyResource gagal diam-diam -> layar hitam).
                // Langsung pakai GPU utama (Intel QuickSync) + GDI BitBlt tegak lurus 60 FPS!
                if (isRotatedMonitor)
                {
                    if (!InitD3D11()) return false;
                }
                else if (!InitD3D11ForSecondaryMonitor(devName))
                {
                    if (!InitD3D11()) return false;
                }
            }
            else
            {
                if (!InitD3D11()) return false;
                InitDuplication(); // boleh gagal sementara (mis. UAC/Lock Screen): fallback GDI tetap aktif
            }

            DetermineDimensions();
            if (srcW < 64 || srcH < 64) return false;

            if (!CreateCaptureTextures()) return false;
            if (isWindow && !canGdiCursor) return false;

            // Coba Tier 1 & 2: Hardware H.264 MFT (Intel QuickSync / NVENC / AMF)
            bool ok = TryInitHardwarePipeline();
            // Bila monitor ke-2 berada di adaptor sekunder tanpa Hardware H.264, pindah device D3D11 ke GPU utama (Intel QuickSync) + GDI BitBlt!
            if (!ok && monitorIndex > 0 && dup != null)
            {
                DxMf.SafeFinalRelease(ref dup);
                DxMf.SafeFinalRelease(ref stagingTex);
                DxMf.SafeFinalRelease(ref xvpInTex);
                DxMf.SafeFinalRelease(ref bgraTex);
                DxMf.SafeFinalRelease(ref cleanTex);
                DxMf.SafeFinalRelease(ref dxgiMgr);
                DxMf.ClearAndFlushContext(d3dCtx);
                DxMf.SafeFinalRelease(ref d3dCtx);
                DxMf.SafeFinalRelease(ref d3dDev);
                if (InitD3D11() && CreateCaptureTextures())
                    ok = TryInitHardwarePipeline();
            }
            // Fallback Tier 3: Software H.264 MFT (CLSID_CMSH264EncoderMFT) pada 720p
            if (!ok) ok = TryInitSoftwarePipeline();
            if (!ok) return false;

            lastBitrateAdjustTick = Environment.TickCount64;
            lastBoundsCheckTick = lastBitrateAdjustTick;
            return true;
        }
        catch
        {
            Dispose();
            return false;
        }
    }

    bool InitD3D11(IntPtr specificAdapter = default)
    {
        uint[] levels = { 0xb100, 0xb000, 0xa100, 0xa000 }; // 11_1, 11_0, 10_1, 10_0
        int driverType = specificAdapter != IntPtr.Zero ? DxMf.D3D_DRIVER_TYPE_UNKNOWN : DxMf.D3D_DRIVER_TYPE_HARDWARE;
        int hr = DxMf.D3D11CreateDevice(
            specificAdapter,
            driverType,
            IntPtr.Zero,
            DxMf.D3D11_CREATE_DEVICE_BGRA_SUPPORT | DxMf.D3D11_CREATE_DEVICE_VIDEO_SUPPORT,
            levels, (uint)levels.Length, DxMf.D3D11_SDK_VERSION,
            out d3dDev, out _, out d3dCtx);

        if (hr < 0 || d3dDev == null || d3dCtx == null)
        {
            hr = DxMf.D3D11CreateDevice(
                specificAdapter,
                driverType,
                IntPtr.Zero,
                DxMf.D3D11_CREATE_DEVICE_BGRA_SUPPORT,
                levels, (uint)levels.Length, DxMf.D3D11_SDK_VERSION,
                out d3dDev, out _, out d3dCtx);
        }
        if (hr < 0 || d3dDev == null || d3dCtx == null) return false;

        // Wajib aktifkan Multithread Protection untuk DXGI + Media Foundation GPU pipeline!
        try
        {
            var mt = (DxMf.ID3D10Multithread)d3dDev;
            mt.SetMultithreadProtected(true);
        }
        catch { }

        if (DxMf.MFCreateDXGIDeviceManager(out uint resetToken, out dxgiMgr) >= 0 && dxgiMgr != null)
        {
            if (dxgiMgr.ResetDevice(d3dDev, resetToken) < 0)
            {
                DxMf.SafeFinalRelease(ref dxgiMgr);
            }
        }
        return true;
    }

    /// <summary>Memindai semua adaptor DXGI untuk menemukan output monitor ke-2 (fisik maupun Virtual Display MttVDD).</summary>
    bool InitD3D11ForSecondaryMonitor(string devName)
    {
        DxMf.IDXGIFactory1? factory = null;
        var iidFactory = DxMf.IID_IDXGIFactory1;
        if (DxMf.CreateDXGIFactory1(ref iidFactory, out factory) < 0 || factory == null)
            return false;

        try
        {
            for (uint aIdx = 0; aIdx < 8; aIdx++)
            {
                IntPtr adapPtr = IntPtr.Zero;
                if (factory.EnumAdapters1(aIdx, out adapPtr) < 0 || adapPtr == IntPtr.Zero) break;
                DxMf.IDXGIAdapter? adapter = null;
                try
                {
                    adapter = Marshal.GetObjectForIUnknown(adapPtr) as DxMf.IDXGIAdapter;
                    if (adapter == null) continue;

                    for (uint oIdx = 0; oIdx < 8; oIdx++)
                    {
                        IntPtr outPtr = IntPtr.Zero;
                        if (adapter.EnumOutputs(oIdx, out outPtr) < 0 || outPtr == IntPtr.Zero) break;
                        DxMf.IDXGIOutput1? output1 = null;
                        try
                        {
                            output1 = Marshal.GetObjectForIUnknown(outPtr) as DxMf.IDXGIOutput1;
                            if (output1 == null) continue;
                            if (output1.GetDesc(out var desc) < 0) continue;
                            if (desc.AttachedToDesktop == 0) continue;
                            if (!string.Equals(desc.DeviceName, devName, StringComparison.OrdinalIgnoreCase)) continue;
                            int dw = desc.Right - desc.Left;
                            int dh = desc.Bottom - desc.Top;
                            if (desc.Rotation > 1 || dh > dw)
                            {
                                isRotatedMonitor = true;
                                if (dw >= 64 && dh >= 64) { monLeft = desc.Left; monTop = desc.Top; monW = dw; monH = dh; }
                                return false;
                            }

                            if (!InitD3D11(adapPtr)) continue;

                            IntPtr devPtr = Marshal.GetIUnknownForObject(d3dDev!);
                            try
                            {
                                if (output1.DuplicateOutput(devPtr, out dup) >= 0 && dup != null)
                                {
                                    monLeft = desc.Left;
                                    monTop = desc.Top;
                                    int w = desc.Right - desc.Left;
                                    int h = desc.Bottom - desc.Top;
                                    if (w >= 64 && h >= 64) { monW = w; monH = h; }
                                    return true;
                                }
                            }
                            finally { Marshal.Release(devPtr); }

                            // DuplicateOutput ditolak pada adaptor ini -> lepas device & biarkan fallback ke GPU utama + GDI BitBlt
                            DxMf.SafeFinalRelease(ref dup);
                            DxMf.SafeFinalRelease(ref dxgiMgr);
                            DxMf.SafeFinalRelease(ref d3dCtx);
                            DxMf.SafeFinalRelease(ref d3dDev);
                            return false;
                        }
                        finally
                        {
                            if (outPtr != IntPtr.Zero) Marshal.Release(outPtr);
                            DxMf.SafeRelease(ref output1);
                        }
                    }
                }
                finally
                {
                    if (adapPtr != IntPtr.Zero) Marshal.Release(adapPtr);
                    DxMf.SafeRelease(ref adapter);
                }
            }
        }
        finally
        {
            DxMf.SafeRelease(ref factory);
        }
        return false;
    }

    bool InitDuplication()
    {
        if (monitorIndex > 0) return InitDuplicationSecondaryOnCurrentDevice();
        DxMf.SafeFinalRelease(ref dup);
        if (d3dDev == null) return false;
        DxMf.IDXGIAdapter? adapter = null;
        DxMf.IDXGIOutput1? output1 = null;
        IntPtr outPtr = IntPtr.Zero;
        IntPtr devPtr = IntPtr.Zero;
        try
        {
            var dxgiDev = (DxMf.IDXGIDevice)d3dDev;
            if (dxgiDev.GetAdapter(out adapter) < 0 || adapter == null) return false;
            if (adapter.EnumOutputs(0, out outPtr) < 0 || outPtr == IntPtr.Zero) return false;
            output1 = Marshal.GetObjectForIUnknown(outPtr) as DxMf.IDXGIOutput1;
            if (output1 == null) return false;

            if (output1.GetDesc(out var desc) >= 0)
            {
                monLeft = desc.Left;
                monTop = desc.Top;
                int w = desc.Right - desc.Left;
                int h = desc.Bottom - desc.Top;
                if (w >= 64 && h >= 64) { monW = w; monH = h; }
                if (desc.Rotation > 1 || h > w)
                {
                    isRotatedMonitor = true;
                    return false;
                }
            }

            devPtr = Marshal.GetIUnknownForObject(d3dDev);
            if (output1.DuplicateOutput(devPtr, out dup) < 0 || dup == null)
            {
                dup = null;
                return false;
            }
            return true;
        }
        catch
        {
            DxMf.SafeFinalRelease(ref dup);
            return false;
        }
        finally
        {
            if (devPtr != IntPtr.Zero) Marshal.Release(devPtr);
            if (outPtr != IntPtr.Zero) Marshal.Release(outPtr);
            DxMf.SafeRelease(ref output1);
            DxMf.SafeRelease(ref adapter);
        }
    }

    bool InitDuplicationSecondaryOnCurrentDevice()
    {
        DxMf.SafeFinalRelease(ref dup);
        if (d3dDev == null || string.IsNullOrEmpty(targetDevName)) return false;
        DxMf.IDXGIAdapter? adapter = null;
        IntPtr devPtr = IntPtr.Zero;
        try
        {
            var dxgiDev = (DxMf.IDXGIDevice)d3dDev;
            if (dxgiDev.GetAdapter(out adapter) < 0 || adapter == null) return false;
            devPtr = Marshal.GetIUnknownForObject(d3dDev);

            for (uint oIdx = 0; oIdx < 8; oIdx++)
            {
                IntPtr outPtr = IntPtr.Zero;
                if (adapter.EnumOutputs(oIdx, out outPtr) < 0 || outPtr == IntPtr.Zero) break;
                DxMf.IDXGIOutput1? output1 = null;
                try
                {
                    output1 = Marshal.GetObjectForIUnknown(outPtr) as DxMf.IDXGIOutput1;
                    if (output1 == null) continue;
                    if (output1.GetDesc(out var desc) < 0) continue;
                    if (!string.Equals(desc.DeviceName, targetDevName, StringComparison.OrdinalIgnoreCase)) continue;
                    int dw = desc.Right - desc.Left;
                    int dh = desc.Bottom - desc.Top;
                    if (desc.Rotation > 1 || dh > dw)
                    {
                        isRotatedMonitor = true;
                        if (dw >= 64 && dh >= 64) { monLeft = desc.Left; monTop = desc.Top; monW = dw; monH = dh; }
                        return false;
                    }
                    if (output1.DuplicateOutput(devPtr, out dup) >= 0 && dup != null)
                    {
                        monLeft = desc.Left;
                        monTop = desc.Top;
                        int w = desc.Right - desc.Left;
                        int h = desc.Bottom - desc.Top;
                        if (w >= 64 && h >= 64) { monW = w; monH = h; }
                        return true;
                    }
                    dup = null;
                    return false;
                }
                finally
                {
                    if (outPtr != IntPtr.Zero) Marshal.Release(outPtr);
                    DxMf.SafeRelease(ref output1);
                }
            }
            return false;
        }
        catch
        {
            DxMf.SafeFinalRelease(ref dup);
            return false;
        }
        finally
        {
            if (devPtr != IntPtr.Zero) Marshal.Release(devPtr);
            DxMf.SafeRelease(ref adapter);
        }
    }

    void DetermineDimensions()
    {
        if (!isWindow)
        {
            if (monW < 64 || monH < 64)
            {
                if (DisplayManager.TryGetMonitor(monitorIndex, out var b, out _))
                {
                    monLeft = b.Left; monTop = b.Top; monW = b.Width; monH = b.Height;
                }
                else if (monitorIndex == 0)
                {
                    var p = Screen.PrimaryScreen?.Bounds ?? new Rectangle(0, 0, 1920, 1080);
                    monLeft = p.Left; monTop = p.Top; monW = p.Width; monH = p.Height;
                }
            }
            if (isCrop && monW >= 128 && monH >= 128)
            {
                int cw = Math.Clamp(((int)Math.Round(target.CropW * monW)) & ~1, 128, monW & ~1);
                int ch = Math.Clamp(((int)Math.Round(target.CropH * monH)) & ~1, 128, monH & ~1);
                int cx = Math.Clamp(((int)Math.Round(target.CropX * monW)) & ~1, 0, Math.Max(0, monW - cw));
                int cy = Math.Clamp(((int)Math.Round(target.CropY * monH)) & ~1, 0, Math.Max(0, monH - ch));
                cropX = cx;
                cropY = cy;
                srcW = cw;
                srcH = ch;
                var cropBounds = new Rectangle(monLeft + cx, monTop + cy, cw, ch);
                lastReportedBounds = cropBounds;
                try { onInputBounds?.Invoke(cropBounds); } catch { }
            }
            else
            {
                cropX = 0;
                cropY = 0;
                srcW = monW;
                srcH = monH;
                var fullBounds = new Rectangle(monLeft, monTop, monW, monH);
                lastReportedBounds = fullBounds;
                try { onInputBounds?.Invoke(fullBounds); } catch { }
            }
        }
        // Pastikan dimensi genap untuk NV12/H.264: Landscape tajam hingga 2400x1080 (20:9),
        // Portrait dibatasi maxH = 1920 (mis. 864x1920 untuk 9:20) agar 100% aman di H.264 Level 4.2 QuickSync & MediaCodec!
        bool port = srcH > srcW;
        int maxW = port ? 1080 : (srcW > 1920 && srcH <= 1120 ? 2400 : 1920);
        int maxH = port ? 1920 : 1080;
        ComputeOutputSize(srcW, srcH, maxW, maxH, out outW, out outH);
    }

    static void ComputeOutputSize(int w, int h, int maxW, int maxH, out int ow, out int oh)
    {
        double scale = Math.Min(1.0, Math.Min((double)maxW / Math.Max(1, w), (double)maxH / Math.Max(1, h)));
        ow = Math.Max(128, ((int)Math.Round(w * scale)) & ~1);
        oh = Math.Max(128, ((int)Math.Round(h * scale)) & ~1);
    }

    bool CreateCaptureTextures()
    {
        if (d3dDev == null) return false;
        DxMf.SafeFinalRelease(ref cleanTex);
        DxMf.SafeFinalRelease(ref bgraTex);
        DxMf.SafeFinalRelease(ref xvpInTex);
        DxMf.SafeFinalRelease(ref stagingTex);
        hasValidClean = false;
        hasValidBgra = false;

        int capTexW = isWindow ? srcW : monW;
        int capTexH = isWindow ? srcH : monH;

        if (!isWindow)
        {
            var cleanDesc = new DxMf.D3D11_TEXTURE2D_DESC
            {
                Width = (uint)capTexW,
                Height = (uint)capTexH,
                MipLevels = 1,
                ArraySize = 1,
                Format = DxMf.DXGI_FORMAT_B8G8R8A8_UNORM,
                SampleDesc = new DxMf.DXGI_SAMPLE_DESC { Count = 1, Quality = 0 },
                Usage = DxMf.D3D11_USAGE_DEFAULT,
                BindFlags = DxMf.D3D11_BIND_SHADER_RESOURCE,
                CPUAccessFlags = 0,
                MiscFlags = 0,
            };
            if (d3dDev.CreateTexture2D(ref cleanDesc, IntPtr.Zero, out cleanTex) < 0 || cleanTex == null)
                return false;
        }

        // Tekstur input bersih khusus VideoProcessorMFT (ukuran srcW x srcH -> 1:1 untuk Full, Crop, maupun Window Peek!)
        var xvpDesc = new DxMf.D3D11_TEXTURE2D_DESC
        {
            Width = (uint)srcW,
            Height = (uint)srcH,
            MipLevels = 1,
            ArraySize = 1,
            Format = DxMf.DXGI_FORMAT_B8G8R8A8_UNORM,
            SampleDesc = new DxMf.DXGI_SAMPLE_DESC { Count = 1, Quality = 0 },
            Usage = DxMf.D3D11_USAGE_DEFAULT,
            BindFlags = DxMf.D3D11_BIND_RENDER_TARGET | DxMf.D3D11_BIND_SHADER_RESOURCE,
            CPUAccessFlags = 0,
            MiscFlags = 0,
        };
        if (d3dDev.CreateTexture2D(ref xvpDesc, IntPtr.Zero, out xvpInTex) < 0 || xvpInTex == null)
            return false;

        var bgraDesc = new DxMf.D3D11_TEXTURE2D_DESC
        {
            Width = (uint)capTexW,
            Height = (uint)capTexH,
            MipLevels = 1,
            ArraySize = 1,
            Format = DxMf.DXGI_FORMAT_B8G8R8A8_UNORM,
            SampleDesc = new DxMf.DXGI_SAMPLE_DESC { Count = 1, Quality = 0 },
            Usage = DxMf.D3D11_USAGE_DEFAULT,
            BindFlags = DxMf.D3D11_BIND_RENDER_TARGET | DxMf.D3D11_BIND_SHADER_RESOURCE,
            CPUAccessFlags = 0,
            MiscFlags = DxMf.D3D11_RESOURCE_MISC_GDI_COMPATIBLE,
        };
        if (d3dDev.CreateTexture2D(ref bgraDesc, IntPtr.Zero, out bgraTex) >= 0 && bgraTex != null)
        {
            canGdiCursor = true;
            return true;
        }

        // Fallback tanpa GDI_COMPATIBLE bila driver menolak
        bgraDesc.MiscFlags = 0;
        if (d3dDev.CreateTexture2D(ref bgraDesc, IntPtr.Zero, out bgraTex) < 0 || bgraTex == null)
            return false;
        canGdiCursor = false;
        return true;
    }

    bool EnsureStagingTexture()
    {
        if (stagingTex != null) return true;
        if (d3dDev == null) return false;
        var desc = new DxMf.D3D11_TEXTURE2D_DESC
        {
            Width = (uint)srcW,
            Height = (uint)srcH,
            MipLevels = 1,
            ArraySize = 1,
            Format = DxMf.DXGI_FORMAT_B8G8R8A8_UNORM,
            SampleDesc = new DxMf.DXGI_SAMPLE_DESC { Count = 1, Quality = 0 },
            Usage = DxMf.D3D11_USAGE_STAGING,
            BindFlags = 0,
            CPUAccessFlags = DxMf.D3D11_CPU_ACCESS_READ,
            MiscFlags = 0,
        };
        return d3dDev.CreateTexture2D(ref desc, IntPtr.Zero, out stagingTex) >= 0 && stagingTex != null;
    }

    bool TryInitHardwarePipeline()
    {
        var outTypeInfo = new DxMf.MFT_REGISTER_TYPE_INFO
        {
            guidMajorType = DxMf.MFMediaType_Video,
            guidSubtype = DxMf.MFVideoFormat_H264,
        };

        IntPtr ppAct = IntPtr.Zero;
        uint count = 0;
        int hr = DxMf.MFTEnumEx(
            DxMf.MFT_CATEGORY_VIDEO_ENCODER,
            DxMf.MFT_ENUM_FLAG_HARDWARE | DxMf.MFT_ENUM_FLAG_ASYNCMFT | DxMf.MFT_ENUM_FLAG_SORTANDFILTER,
            IntPtr.Zero,
            ref outTypeInfo,
            out ppAct,
            out count);

        if (hr < 0 || count == 0 || ppAct == IntPtr.Zero)
        {
            if (ppAct != IntPtr.Zero) { Marshal.FreeCoTaskMem(ppAct); ppAct = IntPtr.Zero; }
            hr = DxMf.MFTEnumEx(
                DxMf.MFT_CATEGORY_VIDEO_ENCODER,
                DxMf.MFT_ENUM_FLAG_HARDWARE | DxMf.MFT_ENUM_FLAG_SORTANDFILTER,
                IntPtr.Zero,
                ref outTypeInfo,
                out ppAct,
                out count);
        }

        if (hr < 0 || count == 0 || ppAct == IntPtr.Zero)
        {
            if (ppAct != IntPtr.Zero) Marshal.FreeCoTaskMem(ppAct);
            return false;
        }

        var rawPtrs = new IntPtr[count];
        for (int i = 0; i < count; i++)
            rawPtrs[i] = Marshal.ReadIntPtr(ppAct, i * IntPtr.Size);
        Marshal.FreeCoTaskMem(ppAct);

        bool initialized = false;
        try
        {
            for (int i = 0; i < rawPtrs.Length; i++)
            {
                if (rawPtrs[i] == IntPtr.Zero) continue;
                DxMf.IMFActivate? act = null;
                try
                {
                    act = Marshal.GetObjectForIUnknown(rawPtrs[i]) as DxMf.IMFActivate;
                    if (act == null) continue;
                    var iidMft = DxMf.IID_IMFTransform;
                    if (act.ActivateObject(ref iidMft, out var obj) < 0 || obj is not DxMf.IMFTransform mft)
                        continue;

                    if (ConfigureEncoderMft(mft, isHardware: true, bitrate: 12_000_000))
                    {
                        // JANGAN panggil DetachObject(): Intel QuickSync MFT hanya membebaskan thread & surface pool
                        // lewat act.ShutdownObject() saat ReleaseEncoderOnly()!
                        encActivate = act;
                        act = null;
                        initialized = true;
                        break;
                    }
                    else
                    {
                        ReleaseEncoderOnly();
                        try { act.ShutdownObject(); } catch { }
                    }
                }
                catch
                {
                    ReleaseEncoderOnly();
                }
                finally
                {
                    DxMf.SafeRelease(ref act);
                }
            }
        }
        finally
        {
            for (int i = 0; i < rawPtrs.Length; i++)
                if (rawPtrs[i] != IntPtr.Zero) Marshal.Release(rawPtrs[i]);
        }

        if (!initialized) return false;

        // Coba siapkan Video Processor MFT GPU (BGRA -> NV12 zero-copy) bila encoder menerima D3D11 GPU surface
        if (encUsesGpuInput && dxgiMgr != null)
        {
            if (!TryInitGpuVideoProcessor())
            {
                // Fallback mulus: encoder HW tetap jalan dengan input CPU NV12 cepat!
                ReleaseXvpOnly();
                encUsesGpuInput = false;
            }
        }
        if (!encUsesGpuInput)
        {
            if (!EnsureStagingTexture()) { ReleaseEncoderOnly(); return false; }
        }
        return true;
    }

    bool TryInitSoftwarePipeline()
    {
        ReleaseEncoderOnly();
        ReleaseXvpOnly();
        // Software H.264 pada maks 1280x720 (atau 720x1280 untuk Portrait) agar CPU tetap ringan & 30-60 FPS mulus
        bool port = srcH > srcW;
        ComputeOutputSize(srcW, srcH, port ? 720 : 1280, port ? 1280 : 720, out outW, out outH);

        var clsid = DxMf.CLSID_CMSH264EncoderMFT;
        var iid = DxMf.IID_IMFTransform;
        if (DxMf.CoCreateInstance(ref clsid, IntPtr.Zero, DxMf.CLSCTX_INPROC_SERVER, ref iid, out var obj) < 0 ||
            obj is not DxMf.IMFTransform mft)
            return false;

        if (!ConfigureEncoderMft(mft, isHardware: false, bitrate: 3_000_000))
        {
            ReleaseEncoderOnly();
            return false;
        }
        if (!EnsureStagingTexture())
        {
            ReleaseEncoderOnly();
            return false;
        }
        return true;
    }

    bool ConfigureEncoderMft(DxMf.IMFTransform mft, bool isHardware, int bitrate)
    {
        encMft = mft;
        encIsHardware = isHardware;
        encIsAsync = false;
        encUsesGpuInput = false;
        encEvents = null;
        encCodecApi = null;
        needInputCount = 0;
        cachedSps = null;
        cachedPps = null;
        curBitrate = bitrate;

        // 1. Cek & buka kunci Asynchronous MFT (Intel QuickSync / NVENC / AMF)
        DxMf.IMFAttributes? attrs = null;
        try
        {
            if (mft.GetAttributes(out attrs) >= 0 && attrs != null)
            {
                var kAsync = DxMf.MF_TRANSFORM_ASYNC;
                if (attrs.GetUINT32(ref kAsync, out uint isAsync) >= 0 && isAsync != 0)
                {
                    var kUnlock = DxMf.MF_TRANSFORM_ASYNC_UNLOCK;
                    if (attrs.SetUINT32(ref kUnlock, 1) < 0) return false;
                    encIsAsync = true;
                }
                if (isHardware && dxgiMgr != null)
                {
                    var kD3d = DxMf.MF_SA_D3D11_AWARE;
                    if (attrs.GetUINT32(ref kD3d, out uint d3dAware) >= 0 && d3dAware != 0)
                    {
                        IntPtr mgrPtr = Marshal.GetIUnknownForObject(dxgiMgr);
                        try
                        {
                            if (mft.ProcessMessage(DxMf.MFT_MESSAGE_SET_D3D_MANAGER, (UIntPtr)(ulong)mgrPtr.ToInt64()) >= 0)
                                encUsesGpuInput = true;
                        }
                        finally { Marshal.Release(mgrPtr); }
                    }
                }
            }
        }
        finally { DxMf.SafeRelease(ref attrs); }

        if (encIsAsync)
        {
            encEvents = mft as DxMf.IMFMediaEventGenerator;
            if (encEvents == null) return false;
        }

        // 2. Ambil stream ID (biasanya 0,0)
        encInId = 0; encOutId = 0;
        var inIds = new uint[1];
        var outIds = new uint[1];
        if (mft.GetStreamIDs(1, inIds, 1, outIds) >= 0)
        {
            encInId = inIds[0];
            encOutId = outIds[0];
        }

        // 3. Konfigurasi ICodecAPI (Low-Latency, 0 B-Frames, Rate Control, QualityVsSpeed, GOP) sebelum SetOutputType
        encCodecApi = mft as DxMf.ICodecAPI;
        if (encCodecApi != null)
        {
            SetCodecBool(DxMf.CODECAPI_AVLowLatencyMode, true);
            SetCodecUInt(DxMf.CODECAPI_AVEncMPVDefaultBPictureCount, 0);
            if (!SetCodecUInt(DxMf.CODECAPI_AVEncCommonRateControlMode, DxMf.eAVEncCommonRateControlMode_LowDelayVBR))
                SetCodecUInt(DxMf.CODECAPI_AVEncCommonRateControlMode, DxMf.eAVEncCommonRateControlMode_CBR);
            SetCodecUInt(DxMf.CODECAPI_AVEncCommonMeanBitRate, (uint)bitrate);
            SetCodecUInt(DxMf.CODECAPI_AVEncCommonQualityVsSpeed, 65);
            SetCodecUInt(DxMf.CODECAPI_AVEncMPVGOPSize, 300);
        }

        // 4. Set Output Type (H.264 High Profile 8x8 DCT + CABAC untuk teks desktop super tajam, fallback Main/Base)
        if (!TrySetH264OutputType(mft, DxMf.eAVEncH264VProfile_High, bitrate))
        {
            if (!TrySetH264OutputType(mft, DxMf.eAVEncH264VProfile_Main, bitrate))
            {
                if (!TrySetH264OutputType(mft, DxMf.eAVEncH264VProfile_Base, bitrate))
                {
                    if (!TrySetH264OutputType(mft, 0, bitrate))
                        return false;
                }
            }
        }

        // 5. Set Input Type (NV12)
        if (!TrySetNv12InputType(mft))
            return false;

        // 6. Coba ulang properti ICodecAPI yang kadang hanya diterima setelah media type disetel
        if (encCodecApi != null)
        {
            SetCodecBool(DxMf.CODECAPI_AVLowLatencyMode, true);
            SetCodecUInt(DxMf.CODECAPI_AVEncMPVDefaultBPictureCount, 0);
            SetCodecUInt(DxMf.CODECAPI_AVEncCommonMeanBitRate, (uint)bitrate);
            SetCodecUInt(DxMf.CODECAPI_AVEncCommonQualityVsSpeed, 65);
            SetCodecUInt(DxMf.CODECAPI_AVEncMPVGOPSize, 300);
        }

        // 7. Ambil info buffer output & ekstrak SPS/PPS awal (bila sudah tersedia di output type)
        RefreshEncoderOutputInfo();
        ExtractSequenceHeaderFromMft();

        // 8. Mulai streaming
        int hr = mft.ProcessMessage(DxMf.MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, UIntPtr.Zero);
        if (hr < 0 && hr != unchecked((int)0x80004001)) return false; // abaikan E_NOTIMPL
        hr = mft.ProcessMessage(DxMf.MFT_MESSAGE_NOTIFY_START_OF_STREAM, UIntPtr.Zero);
        if (hr < 0 && hr != unchecked((int)0x80004001)) return false;

        return true;
    }

    bool TrySetH264OutputType(DxMf.IMFTransform mft, uint profile, int bitrate)
    {
        DxMf.IMFMediaType? mt = null;
        try
        {
            if (DxMf.MFCreateMediaType(out mt) < 0 || mt == null) return false;
            var kMaj = DxMf.MF_MT_MAJOR_TYPE; var vVid = DxMf.MFMediaType_Video;
            var kSub = DxMf.MF_MT_SUBTYPE; var vH264 = DxMf.MFVideoFormat_H264;
            var kBr = DxMf.MF_MT_AVG_BITRATE;
            var kInt = DxMf.MF_MT_INTERLACE_MODE;
            var kSz = DxMf.MF_MT_FRAME_SIZE;
            var kFps = DxMf.MF_MT_FRAME_RATE;
            var kPar = DxMf.MF_MT_PIXEL_ASPECT_RATIO;
            var kProf = DxMf.MF_MT_MPEG2_PROFILE;

            mt.SetGUID(ref kMaj, ref vVid);
            mt.SetGUID(ref kSub, ref vH264);
            mt.SetUINT32(ref kBr, (uint)bitrate);
            mt.SetUINT32(ref kInt, DxMf.MFVideoInterlace_Progressive);
            mt.SetUINT64(ref kSz, DxMf.PackU64((uint)outW, (uint)outH));
            mt.SetUINT64(ref kFps, DxMf.PackU64(60, 1));
            mt.SetUINT64(ref kPar, DxMf.PackU64(1, 1));
            if (profile != 0) mt.SetUINT32(ref kProf, profile);

            return mft.SetOutputType(encOutId, mt, 0) >= 0;
        }
        finally { DxMf.SafeRelease(ref mt); }
    }

    bool TrySetNv12InputType(DxMf.IMFTransform mft)
    {
        DxMf.IMFMediaType? mt = null;
        try
        {
            if (DxMf.MFCreateMediaType(out mt) < 0 || mt == null) return false;
            var kMaj = DxMf.MF_MT_MAJOR_TYPE; var vVid = DxMf.MFMediaType_Video;
            var kSub = DxMf.MF_MT_SUBTYPE; var vNv12 = DxMf.MFVideoFormat_NV12;
            var kInt = DxMf.MF_MT_INTERLACE_MODE;
            var kSz = DxMf.MF_MT_FRAME_SIZE;
            var kFps = DxMf.MF_MT_FRAME_RATE;
            var kPar = DxMf.MF_MT_PIXEL_ASPECT_RATIO;
            var kInd = DxMf.MF_MT_ALL_SAMPLES_INDEPENDENT;

            mt.SetGUID(ref kMaj, ref vVid);
            mt.SetGUID(ref kSub, ref vNv12);
            mt.SetUINT32(ref kInt, DxMf.MFVideoInterlace_Progressive);
            mt.SetUINT64(ref kSz, DxMf.PackU64((uint)outW, (uint)outH));
            mt.SetUINT64(ref kFps, DxMf.PackU64(60, 1));
            mt.SetUINT64(ref kPar, DxMf.PackU64(1, 1));
            mt.SetUINT32(ref kInd, 1);
            if (!encUsesGpuInput)
            {
                var kStride = DxMf.MF_MT_DEFAULT_STRIDE;
                mt.SetUINT32(ref kStride, (uint)outW);
            }

            if (mft.SetInputType(encInId, mt, 0) >= 0) return true;
        }
        finally { DxMf.SafeRelease(ref mt); }

        // Beberapa driver Intel/AMD mengharuskan memodifikasi template dari GetInputAvailableType
        for (uint idx = 0; idx < 16; idx++)
        {
            DxMf.IMFMediaType? avail = null;
            try
            {
                if (mft.GetInputAvailableType(encInId, idx, out avail) < 0 || avail == null) break;
                var kSub = DxMf.MF_MT_SUBTYPE;
                if (avail.GetGUID(ref kSub, out var sub) >= 0 && sub == DxMf.MFVideoFormat_NV12)
                {
                    var kSz = DxMf.MF_MT_FRAME_SIZE;
                    var kFps = DxMf.MF_MT_FRAME_RATE;
                    var kInt = DxMf.MF_MT_INTERLACE_MODE;
                    avail.SetUINT64(ref kSz, DxMf.PackU64((uint)outW, (uint)outH));
                    avail.SetUINT64(ref kFps, DxMf.PackU64(60, 1));
                    avail.SetUINT32(ref kInt, DxMf.MFVideoInterlace_Progressive);
                    if (mft.SetInputType(encInId, avail, 0) >= 0) return true;
                }
            }
            finally { DxMf.SafeRelease(ref avail); }
        }
        return false;
    }

    bool TryInitGpuVideoProcessor()
    {
        if (d3dDev == null || dxgiMgr == null) return false;
        ReleaseXvpOnly();
        var clsid = DxMf.CLSID_VideoProcessorMFT;
        var iid = DxMf.IID_IMFTransform;
        if (DxMf.CoCreateInstance(ref clsid, IntPtr.Zero, DxMf.CLSCTX_INPROC_SERVER, ref iid, out var obj) < 0 ||
            obj is not DxMf.IMFTransform xvp)
            return false;
        xvpMft = xvp;

        // Matikan frame-rate conversion agar 1 frame input = tepat 1 frame output (0 delay)
        DxMf.IMFAttributes? attrs = null;
        try
        {
            if (xvp.GetAttributes(out attrs) >= 0 && attrs != null)
            {
                var kNoFrc = DxMf.MF_XVP_DISABLE_FRC;
                attrs.SetUINT32(ref kNoFrc, 1);
            }
        }
        finally { DxMf.SafeRelease(ref attrs); }

        IntPtr mgrPtr = Marshal.GetIUnknownForObject(dxgiMgr);
        int hrMgr;
        try { hrMgr = xvp.ProcessMessage(DxMf.MFT_MESSAGE_SET_D3D_MANAGER, (UIntPtr)(ulong)mgrPtr.ToInt64()); }
        finally { Marshal.Release(mgrPtr); }
        if (hrMgr < 0) return false;

        DxMf.IMFMediaType? inMt = null;
        DxMf.IMFMediaType? outMt = null;
        try
        {
            if (DxMf.MFCreateMediaType(out inMt) < 0 || inMt == null) return false;
            var kMaj = DxMf.MF_MT_MAJOR_TYPE; var vVid = DxMf.MFMediaType_Video;
            var kSub = DxMf.MF_MT_SUBTYPE; var vArgb = DxMf.MFVideoFormat_ARGB32; var vNv12 = DxMf.MFVideoFormat_NV12;
            var kInt = DxMf.MF_MT_INTERLACE_MODE;
            var kSz = DxMf.MF_MT_FRAME_SIZE;
            var kFps = DxMf.MF_MT_FRAME_RATE;
            var kPar = DxMf.MF_MT_PIXEL_ASPECT_RATIO;
            var kInd = DxMf.MF_MT_ALL_SAMPLES_INDEPENDENT;

            inMt.SetGUID(ref kMaj, ref vVid);
            // Gunakan RGB32 (XRGB, mengabaikan kanal alpha) lebih dulu agar tekstur DXGI/GDI/MttVDD
            // dengan byte alpha=0 tidak pernah diblend menjadi hitam oleh VideoProcessorMFT!
            var vRgb = DxMf.MFVideoFormat_RGB32;
            inMt.SetGUID(ref kSub, ref vRgb);
            inMt.SetUINT32(ref kInt, DxMf.MFVideoInterlace_Progressive);
            inMt.SetUINT64(ref kSz, DxMf.PackU64((uint)srcW, (uint)srcH));
            inMt.SetUINT64(ref kFps, DxMf.PackU64(60, 1));
            inMt.SetUINT64(ref kPar, DxMf.PackU64(1, 1));
            inMt.SetUINT32(ref kInd, 1);
            if (xvp.SetInputType(0, inMt, 0) < 0)
            {
                inMt.SetGUID(ref kSub, ref vArgb);
                if (xvp.SetInputType(0, inMt, 0) < 0) return false;
            }

            if (DxMf.MFCreateMediaType(out outMt) < 0 || outMt == null) return false;
            outMt.SetGUID(ref kMaj, ref vVid);
            outMt.SetGUID(ref kSub, ref vNv12);
            outMt.SetUINT32(ref kInt, DxMf.MFVideoInterlace_Progressive);
            outMt.SetUINT64(ref kSz, DxMf.PackU64((uint)outW, (uint)outH));
            outMt.SetUINT64(ref kFps, DxMf.PackU64(60, 1));
            outMt.SetUINT64(ref kPar, DxMf.PackU64(1, 1));
            outMt.SetUINT32(ref kInd, 1);
            if (xvp.SetOutputType(0, outMt, 0) < 0) return false;
        }
        finally
        {
            DxMf.SafeRelease(ref inMt);
            DxMf.SafeRelease(ref outMt);
        }

        if (xvp.GetOutputStreamInfo(0, out var osi) >= 0)
        {
            xvpProvidesSamples = (osi.dwFlags & (DxMf.MFT_OUTPUT_STREAM_PROVIDES_SAMPLES | DxMf.MFT_OUTPUT_STREAM_CAN_PROVIDE_SAMPLES)) != 0;
            xvpOutBufSize = osi.cbSize;
        }

        if (!xvpProvidesSamples)
        {
            // Buat tekstur GPU NV12 (BindFlags = 0 agar valid di semua driver D3D11 Intel/NVIDIA/AMD!)
            var nvDesc = new DxMf.D3D11_TEXTURE2D_DESC
            {
                Width = (uint)outW,
                Height = (uint)outH,
                MipLevels = 1,
                ArraySize = 1,
                Format = DxMf.DXGI_FORMAT_NV12,
                SampleDesc = new DxMf.DXGI_SAMPLE_DESC { Count = 1, Quality = 0 },
                Usage = DxMf.D3D11_USAGE_DEFAULT,
                BindFlags = 0,
                CPUAccessFlags = 0,
                MiscFlags = 0,
            };
            if (d3dDev.CreateTexture2D(ref nvDesc, IntPtr.Zero, out xvpNv12Tex) < 0 || xvpNv12Tex == null)
                return false;
        }

        xvp.ProcessMessage(DxMf.MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, UIntPtr.Zero);
        xvp.ProcessMessage(DxMf.MFT_MESSAGE_NOTIFY_START_OF_STREAM, UIntPtr.Zero);

        // Siapkan 1 IMFSample + DXGISurfaceBuffer tetap untuk xvpInTex (dipakai ulang 60x/dtk tanpa alokasi COM tiap frame!)
        if (xvpInTex != null)
        {
            IntPtr inPtr = DxMf.GetTexPtr(xvpInTex);
            try
            {
                var iidTex = DxMf.IID_ID3D11Texture2D;
                if (DxMf.MFCreateDXGISurfaceBuffer(ref iidTex, inPtr, 0, false, out xvpInBuf) >= 0 && xvpInBuf != null)
                {
                    var b2d = (DxMf.IMF2DBuffer)xvpInBuf;
                    if (b2d.GetContiguousLength(out uint inLen) >= 0) xvpInBuf.SetCurrentLength(inLen);
                    if (DxMf.MFCreateSample(out xvpInSample) >= 0 && xvpInSample != null)
                    {
                        xvpInSample.AddBuffer(xvpInBuf);
                    }
                    else
                    {
                        DxMf.SafeRelease(ref xvpInBuf);
                    }
                }
            }
            finally { Marshal.Release(inPtr); }
        }
        return true;
    }

    void RefreshEncoderOutputInfo()
    {
        if (encMft == null) return;
        if (encMft.GetOutputStreamInfo(encOutId, out var osi) >= 0)
        {
            encProvidesSamples = (osi.dwFlags & (DxMf.MFT_OUTPUT_STREAM_PROVIDES_SAMPLES | DxMf.MFT_OUTPUT_STREAM_CAN_PROVIDE_SAMPLES)) != 0;
            encOutBufSize = Math.Max(osi.cbSize, 512 * 1024u);
        }
        else
        {
            encProvidesSamples = false;
            encOutBufSize = 512 * 1024u;
        }
    }

    void ExtractSequenceHeaderFromMft()
    {
        if (encMft == null) return;
        DxMf.IMFMediaType? mt = null;
        try
        {
            if (encMft.GetOutputCurrentType(encOutId, out mt) < 0 || mt == null) return;
            var kHdr = DxMf.MF_MT_MPEG_SEQUENCE_HEADER;
            if (mt.GetBlobSize(ref kHdr, out uint sz) >= 0 && sz > 4 && sz < 4096)
            {
                var blob = new byte[sz];
                if (mt.GetBlob(ref kHdr, blob, sz, out uint got) >= 0 && got > 4)
                    ScanAndCacheSpsPps(blob, (int)got, out _, out _, out _);
            }
        }
        finally { DxMf.SafeRelease(ref mt); }
    }

    bool SetCodecBool(Guid api, bool val)
    {
        if (encCodecApi == null) return false;
        try
        {
            object v = val;
            return encCodecApi.SetValue(ref api, ref v) >= 0;
        }
        catch { return false; }
    }

    bool SetCodecUInt(Guid api, uint val)
    {
        if (encCodecApi == null) return false;
        try
        {
            object v = val;
            return encCodecApi.SetValue(ref api, ref v) >= 0;
        }
        catch { return false; }
    }

    /// <summary>Menyesuaikan bitrate encoder H.264 secara adaptif berdasarkan RTT ACK jaringan Wi-Fi.</summary>
    public void AdjustBitrate(long rttMs)
    {
        if (encCodecApi == null || rttMs <= 0) return;
        long now = Environment.TickCount64;
        if (now - lastBitrateAdjustTick < 2200) return;

        int target = encIsHardware
            ? (rttMs < 22 ? 16_000_000 : rttMs < 45 ? 11_000_000 : rttMs < 85 ? 7_000_000 : 4_000_000)
            : (rttMs < 25 ? 5_000_000 : rttMs < 65 ? 3_200_000 : 2_000_000);

        if (target == curBitrate) return;
        lastBitrateAdjustTick = now;
        if (SetCodecUInt(DxMf.CODECAPI_AVEncCommonMeanBitRate, (uint)target))
            curBitrate = target;
    }

    /// <summary>
    /// Menangkap 1 frame layar (DXGI zero-copy, otomatis fallback GDI saat UAC/Lock Screen atau frame awal statis)
    /// lalu encode ke H.264 PSH1. Memanggil onFrame untuk setiap Access Unit dalam urutan kronologis ketat (0 dropped P-frames).
    /// </summary>
    public bool CaptureAndEncode(
        bool forceIdr,
        int waitTimeoutMs,
        Action<EncodedFrame> onFrame,
        out bool fatalEncoderError,
        out bool needRebuild)
    {
        fatalEncoderError = false;
        needRebuild = false;
        if (disposed || d3dCtx == null || bgraTex == null || (!isWindow && cleanTex == null) || encMft == null)
        {
            fatalEncoderError = true;
            return false;
        }

        // 1. Tangkap layar / jendela Peek terbaru ke bgraTex (+ kursor presisi)
        bool dirty = isWindow ? CaptureWindowToBgraTex(forceIdr) : CaptureFrameToBgraTex(waitTimeoutMs, forceIdr);
        if (WindowClosed)
            return false;
        if (resolutionChanged)
        {
            needRebuild = true;
            return false;
        }
        if (!dirty && !forceIdr) return false;
        if (isWindow)
        {
            if (!hasValidBgra) return false;
        }
        else
        {
            if (!hasValidClean) return false;
            if (!hasValidBgra)
            {
                // Pastikan bgraTex selalu terisi dari cleanTex sebelum encode IDR (anti frame awal hitam)
                CopyCleanToBgraWithCursor();
            }
        }

        // 2. Paksa IDR Keyframe seketika bila diminta klien baru / rotasi / fullscreen / recovery
        if (forceIdr)
            SetCodecUInt(DxMf.CODECAPI_AVEncVideoForceKeyFrame, 1);

        // 3. Konversi BGRA -> NV12 (GPU VideoProcessorMFT atau CPU fallback cepat) lalu encode ke H.264
        try
        {
            int emitted = EncodeCurrentBgra(forceIdr, onFrame);
            if (emitted > 0) consecEncErrors = 0;
            return emitted > 0;
        }
        catch
        {
            consecEncErrors++;
            if (consecEncErrors >= 5) fatalEncoderError = true;
            return false;
        }
    }

    bool CaptureFrameToBgraTex(int waitTimeoutMs, bool forceIdr)
    {
        if (d3dCtx == null || cleanTex == null || bgraTex == null) return false;

        // Pantau perubahan resolusi/orientasi/posisi monitor ke-2 (mis. ganti resolusi atau Putar di HP)
        long now = Environment.TickCount64;
        if (monitorIndex > 0 && now - lastBoundsCheckTick >= 400)
        {
            lastBoundsCheckTick = now;
            if (!DisplayManager.TryGetMonitor(monitorIndex, out var mb, out var dn) ||
                mb.Left != monLeft || mb.Top != monTop || mb.Width != monW || mb.Height != monH ||
                !string.Equals(dn, targetDevName, StringComparison.OrdinalIgnoreCase))
            {
                resolutionChanged = true;
                return false;
            }
        }

        // Bila DXGI sebelumnya putus (UAC / Win+L / ganti resolusi), coba hidupkan lagi tiap 350 ms
        // (lewati bila monitor sedang Portrait/terotasi karena DXGI mengirim tekstur belum terotasi)
        if (dup == null && !isRotatedMonitor && now - lastDupRetryTick >= 350)
        {
            lastDupRetryTick = now;
            int prevW = monW, prevH = monH;
            if (InitDuplication() && (monW != prevW || monH != prevH))
            {
                resolutionChanged = true;
                return false;
            }
        }

        bool desktopChanged = false;
        if (dup != null)
        {
            IntPtr desktopRes = IntPtr.Zero;
            int hr = dup.AcquireNextFrame((uint)Math.Clamp(waitTimeoutMs, 1, 33), out var info, out desktopRes);
            if (hr >= 0)
            {
                try
                {
                    if (desktopRes != IntPtr.Zero)
                    {
                        bool hasDesktopUpdate = info.AccumulatedFrames > 0 || info.LastPresentTime != 0;
                        if (hasDesktopUpdate)
                        {
                            var iidTex = DxMf.IID_ID3D11Texture2D;
                            if (Marshal.QueryInterface(desktopRes, ref iidTex, out IntPtr texPtr) >= 0 && texPtr != IntPtr.Zero)
                            {
                                IntPtr cleanPtr = DxMf.GetTexPtr(cleanTex);
                                try
                                {
                                    d3dCtx.CopyResource(cleanPtr, texPtr);
                                    hasValidClean = true;
                                    desktopChanged = true;
                                }
                                finally
                                {
                                    Marshal.Release(cleanPtr);
                                    Marshal.Release(texPtr);
                                }
                            }
                        }
                    }
                }
                finally
                {
                    if (desktopRes != IntPtr.Zero) Marshal.Release(desktopRes);
                    try { dup.ReleaseFrame(); } catch { }
                }
            }
            else if (hr == DxMf.DXGI_ERROR_WAIT_TIMEOUT)
            {
                // Layar statis — bila belum ada frame awal sama sekali, tangkap instan via GDI agar layar tidak hitam!
            }
            else if (hr == DxMf.DXGI_ERROR_ACCESS_LOST || hr == DxMf.E_ACCESSDENIED || hr == DxMf.DXGI_ERROR_INVALID_CALL)
            {
                DxMf.SafeFinalRelease(ref dup);
                lastDupRetryTick = now;
            }
        }

        // Jika DXGI sedang tidak tersedia (Portrait / UAC / transisi layar) ATAU frame awal layar masih kosong:
        // tangkap bersih via GDI BitBlt + hash 256-titik (0% encode GPU/CPU saat layar Portrait diam!).
        if (dup == null || !hasValidClean)
        {
            if (CaptureGdiToCleanAndBgra(forceIdr || !hasValidClean))
            {
                hasValidClean = true;
                hasValidBgra = true;
                CheckCursorMoved(); // sinkronkan posisi kursor awal
                return true;
            }
            return false;
        }

        // Cek pergerakan kursor walaupun desktop statis (agar gerak trackpad tetap 60 FPS halus!)
        bool cursorMoved = CheckCursorMoved();
        if (!desktopChanged && !cursorMoved && hasValidBgra)
            return false;

        // Salin cleanTex -> bgraTex (GPU blit < 0.05 ms) lalu gambar kursor asli Windows tanpa jejak ganda!
        CopyCleanToBgraWithCursor();
        return true;
    }

    void CopyCleanToBgraWithCursor()
    {
        if (d3dCtx == null || bgraTex == null || cleanTex == null) return;
        IntPtr dstPtr = DxMf.GetTexPtr(bgraTex);
        IntPtr srcPtr = DxMf.GetTexPtr(cleanTex);
        try
        {
            d3dCtx.CopyResource(dstPtr, srcPtr);
            hasValidBgra = true;
        }
        finally
        {
            Marshal.Release(srcPtr);
            Marshal.Release(dstPtr);
        }

        if (canGdiCursor)
            DrawCursorOnBgraTex();
    }

    bool CheckCursorMoved()
    {
        var ci = new Native.CURSORINFO { cbSize = Marshal.SizeOf<Native.CURSORINFO>() };
        bool vis = Native.GetCursorInfo(ref ci) && (ci.flags & Native.CURSOR_SHOWING) != 0;
        int cx = vis ? ci.ptScreenPos.X : int.MinValue;
        int cy = vis ? ci.ptScreenPos.Y : int.MinValue;
        if (vis != lastCurVis || cx != lastCurX || cy != lastCurY)
        {
            lastCurVis = vis;
            lastCurX = cx;
            lastCurY = cy;
            return true;
        }
        return false;
    }

    void DrawCursorOnBgraTex()
    {
        if (bgraTex == null) return;
        try
        {
            var surf = (DxMf.IDXGISurface1)bgraTex;
            if (surf.GetDC(false, out IntPtr hdc) >= 0 && hdc != IntPtr.Zero)
            {
                try { ScreenHelpers.DrawCursor(hdc, monLeft, monTop); }
                finally { surf.ReleaseDC(IntPtr.Zero); }
            }
        }
        catch { }
    }

    bool CaptureGdiToCleanAndBgra(bool forceCapture)
    {
        if (!canGdiCursor || d3dCtx == null || bgraTex == null || cleanTex == null) return false;
        long now = Environment.TickCount64;
        long minGap = (now - lastGdiChangeTick < 1200) ? 14 : 34;
        if (!forceCapture && hasValidBgra && now - lastGdiPollTick < minGap)
            return false;
        lastGdiPollTick = now;

        try
        {
            IntPtr scrDc = Native.GetDC(IntPtr.Zero);
            if (scrDc == IntPtr.Zero) return false;
            bool ok = false;
            try
            {
                if (!gdiDib.Ensure(scrDc, monW, monH)) return false;
                ok = Native.BitBlt(gdiDib.MemDc, 0, 0, monW, monH, scrDc, monLeft, monTop, Native.SRCCOPY);
            }
            finally { Native.ReleaseDC(IntPtr.Zero, scrDc); }
            if (!ok || gdiDib.BitsPtr == IntPtr.Zero) return false;

            // Hash cepat 256-titik (~0.005 ms) + posisi kursor: saat monitor Portrait/GDI diam -> 0% encode GPU/CPU & 0 KB/s Wi-Fi!
            ulong curHash = ScreenHelpers.GetCursorHashInside(monLeft, monTop, monW, monH);
            ulong pixHash = ScreenHelpers.ComputeSparseHashRect(gdiDib.BitsPtr, monW, monH, 0, 0, monW, monH)
                ^ (curHash * 1099511628211UL);
            if (!forceCapture && hasValidBgra && pixHash == lastGdiHash)
                return false;

            lastGdiHash = pixHash;
            lastGdiChangeTick = now;

            var surf = (DxMf.IDXGISurface1)bgraTex;
            if (surf.GetDC(true, out IntPtr dstDc) < 0 || dstDc == IntPtr.Zero) return false;
            try
            {
                ok = Native.BitBlt(dstDc, 0, 0, monW, monH, gdiDib.MemDc, 0, 0, Native.SRCCOPY);
            }
            finally { surf.ReleaseDC(IntPtr.Zero); }
            if (!ok) return false;

            // Simpan salinan bersih tanpa kursor ke cleanTex, lalu gambar kursor di bgraTex
            IntPtr cPtr = DxMf.GetTexPtr(cleanTex);
            IntPtr bPtr = DxMf.GetTexPtr(bgraTex);
            try { d3dCtx.CopyResource(cPtr, bPtr); }
            finally
            {
                Marshal.Release(bPtr);
                Marshal.Release(cPtr);
            }
            hasValidBgra = true;
            DrawCursorOnBgraTex();
            return true;
        }
        catch { return false; }
    }

    /// <summary>
    /// Menangkap jendela tunggal (Window Peek) secara anti-tertutup via DWM PrintWindow(PW_RENDERFULLCONTENT),
    /// memangkas margin bayangan Win11, dan mendeteksi perubahan piksel 256-titik agar 0% GPU/Wi-Fi saat diam.
    /// </summary>
    bool CaptureWindowToBgraTex(bool forceIdr)
    {
        if (d3dCtx == null || bgraTex == null || !canGdiCursor) return false;
        if (!WindowControl.TryGetWindowCaptureRects(targetHwnd, out var wr, out var vr, out bool isMin))
        {
            WindowClosed = true;
            return false;
        }
        if (isMin != lastWinMinimized)
        {
            lastWinMinimized = isMin;
            try { onMinimized?.Invoke(isMin); } catch { }
        }
        if (isMin) return false;

        long now = Environment.TickCount64;
        if (vr != lastReportedBounds)
        {
            lastReportedBounds = vr;
            try { onInputBounds?.Invoke(vr); } catch { }
        }

        if (Math.Abs(vr.Width - winVisW) >= 4 || Math.Abs(vr.Height - winVisH) >= 4)
        {
            if (pendingResizeSince == 0) pendingResizeSince = now;
            else if (now - pendingResizeSince >= 320)
            {
                resolutionChanged = true;
                return false;
            }
        }
        else
        {
            pendingResizeSince = 0;
        }

        long minGap = (now - lastWinChangeTick < 1200) ? 20 : 55;
        if (!forceIdr && hasValidBgra && now - lastWinPollTick < minGap)
            return false;
        lastWinPollTick = now;

        IntPtr scrDc = Native.GetDC(IntPtr.Zero);
        if (scrDc == IntPtr.Zero) return false;
        bool pwOk = false;
        try
        {
            if (!winDib.Ensure(scrDc, wr.Width, wr.Height)) return false;
            pwOk = Native.PrintWindow(targetHwnd, winDib.MemDc, Native.PW_RENDERFULLCONTENT);
            if (!pwOk) pwOk = Native.PrintWindow(targetHwnd, winDib.MemDc, 0);
        }
        finally { Native.ReleaseDC(IntPtr.Zero, scrDc); }
        if (!pwOk || winDib.BitsPtr == IntPtr.Zero) return false;

        int offX = Math.Clamp(vr.Left - wr.Left, 0, Math.Max(0, wr.Width - 1));
        int offY = Math.Clamp(vr.Top - wr.Top, 0, Math.Max(0, wr.Height - 1));
        int copyW = Math.Min(srcW, Math.Min(vr.Width, wr.Width - offX));
        int copyH = Math.Min(srcH, Math.Min(vr.Height, wr.Height - offY));
        if (copyW < 8 || copyH < 8) return false;

        ulong curHash = ScreenHelpers.GetCursorHashInside(vr.Left, vr.Top, copyW, copyH);
        ulong pixHash = ScreenHelpers.ComputeSparseHashRect(winDib.BitsPtr, wr.Width, wr.Height, offX, offY, copyW, copyH)
            ^ (curHash * 1099511628211UL);
        if (!forceIdr && hasValidBgra && pixHash == lastWinHash)
            return false;

        lastWinHash = pixHash;
        lastWinChangeTick = now;

        try
        {
            var surf = (DxMf.IDXGISurface1)bgraTex;
            if (surf.GetDC(true, out IntPtr dstDc) < 0 || dstDc == IntPtr.Zero) return false;
            try
            {
                if (copyW < srcW || copyH < srcH)
                    Native.BitBlt(dstDc, 0, 0, srcW, srcH, IntPtr.Zero, 0, 0, Native.BLACKNESS);
                Native.BitBlt(dstDc, 0, 0, copyW, copyH, winDib.MemDc, offX, offY, Native.SRCCOPY);
                ScreenHelpers.DrawCursorIfInside(dstDc, vr.Left, vr.Top, copyW, copyH);
            }
            finally { surf.ReleaseDC(IntPtr.Zero); }
            hasValidBgra = true;
            return true;
        }
        catch { return false; }
    }

    void CopyBgraToTargetTex(DxMf.ID3D11Texture2D dstTex)
    {
        if (d3dCtx == null || bgraTex == null) return;
        IntPtr dstPtr = DxMf.GetTexPtr(dstTex);
        IntPtr srcPtr = DxMf.GetTexPtr(bgraTex);
        try
        {
            if (isCrop)
            {
                var box = new DxMf.D3D11_BOX
                {
                    left = (uint)cropX,
                    top = (uint)cropY,
                    front = 0,
                    right = (uint)(cropX + srcW),
                    bottom = (uint)(cropY + srcH),
                    back = 1,
                };
                d3dCtx.CopySubresourceRegion(dstPtr, 0, 0, 0, 0, srcPtr, 0, ref box);
            }
            else
            {
                d3dCtx.CopyResource(dstPtr, srcPtr);
            }
        }
        finally
        {
            Marshal.Release(srcPtr);
            Marshal.Release(dstPtr);
        }
    }

    int EncodeCurrentBgra(bool forceIdr, Action<EncodedFrame> onFrame)
    {
        if (encMft == null) return 0;

        DxMf.IMFSample? nv12Sample = null;
        IntPtr nv12SampleRaw = IntPtr.Zero;
        try
        {
            if (encUsesGpuInput && xvpMft != null)
            {
                if (!ConvertBgraToNv12Gpu(out nv12Sample, out nv12SampleRaw) || nv12Sample == null)
                {
                    // Bila XVP GPU bermasalah saat runtime, langsung jatuh ke jalur CPU NV12 tanpa memutus stream!
                    ReleaseXvpOnly();
                    encUsesGpuInput = false;
                    if (!EnsureStagingTexture()) return 0;
                    nv12Sample = ConvertBgraToNv12Cpu();
                }
            }
            else
            {
                nv12Sample = ConvertBgraToNv12Cpu();
            }

            if (nv12Sample == null) return 0;

            long ts = sampleTime100Ns;
            const long dur = 166_667; // 60 FPS (16.67 ms dalam unit 100 ns)
            sampleTime100Ns += dur;
            nv12Sample.SetSampleTime(ts);
            nv12Sample.SetSampleDuration(dur);

            if (encIsAsync)
                return EncodeSampleAsync(nv12Sample, forceIdr, onFrame);
            else
                return EncodeSampleSync(nv12Sample, forceIdr, onFrame);
        }
        finally
        {
            DxMf.SafeRelease(ref nv12Sample);
            if (nv12SampleRaw != IntPtr.Zero) Marshal.Release(nv12SampleRaw);
        }
    }

    bool ConvertBgraToNv12Gpu(out DxMf.IMFSample? outSample, out IntPtr outSampleRaw)
    {
        outSample = null;
        outSampleRaw = IntPtr.Zero;
        if (xvpMft == null || d3dCtx == null || bgraTex == null || xvpInTex == null) return false;

        // GPU-to-GPU blit (< 0.04 ms) ke xvpInTex (penuh atau sub-region Crop zero-copy!)
        CopyBgraToTargetTex(xvpInTex);

        DxMf.IMFSample? tempInSample = null;
        DxMf.IMFMediaBuffer? tempInBuf = null;
        DxMf.IMFSample? preOutSample = null;
        DxMf.IMFMediaBuffer? preOutBuf = null;
        IntPtr bgraPtr = IntPtr.Zero;
        IntPtr nv12Ptr = IntPtr.Zero;
        IntPtr preOutRaw = IntPtr.Zero;

        try
        {
            var iidTex = DxMf.IID_ID3D11Texture2D;
            DxMf.IMFSample? inSample = xvpInSample;
            if (inSample == null)
            {
                bgraPtr = DxMf.GetTexPtr(xvpInTex);
                if (DxMf.MFCreateDXGISurfaceBuffer(ref iidTex, bgraPtr, 0, false, out tempInBuf) < 0 || tempInBuf == null)
                    return false;
                var b2d = (DxMf.IMF2DBuffer)tempInBuf;
                if (b2d.GetContiguousLength(out uint inLen) >= 0) tempInBuf.SetCurrentLength(inLen);

                if (DxMf.MFCreateSample(out tempInSample) < 0 || tempInSample == null) return false;
                tempInSample.AddBuffer(tempInBuf);
                inSample = tempInSample;
            }
            inSample.SetSampleTime(sampleTime100Ns);
            inSample.SetSampleDuration(166_667);

            if (xvpMft.ProcessInput(0, inSample, 0) < 0) return false;

            var odb = new DxMf.MFT_OUTPUT_DATA_BUFFER { dwStreamID = 0, pSample = IntPtr.Zero, dwStatus = 0, pEvents = IntPtr.Zero };
            if (!xvpProvidesSamples)
            {
                if (xvpNv12Tex == null) return false;
                nv12Ptr = DxMf.GetTexPtr(xvpNv12Tex);
                if (DxMf.MFCreateDXGISurfaceBuffer(ref iidTex, nv12Ptr, 0, false, out preOutBuf) < 0 || preOutBuf == null)
                    return false;
                var ob2d = (DxMf.IMF2DBuffer)preOutBuf;
                if (ob2d.GetContiguousLength(out uint oLen) >= 0) preOutBuf.SetCurrentLength(oLen);
                if (DxMf.MFCreateSample(out preOutSample) < 0 || preOutSample == null) return false;
                preOutSample.AddBuffer(preOutBuf);
                preOutRaw = Marshal.GetIUnknownForObject(preOutSample);
                odb.pSample = preOutRaw;
            }

            int hr = xvpMft.ProcessOutput(0, 1, ref odb, out _);
            if (odb.pEvents != IntPtr.Zero) Marshal.Release(odb.pEvents);

            if (hr == DxMf.MF_E_TRANSFORM_STREAM_CHANGE)
            {
                if (xvpProvidesSamples && odb.pSample != IntPtr.Zero) Marshal.Release(odb.pSample);
                DxMf.IMFMediaType? xvpNewOut = null;
                try
                {
                    if (xvpMft.GetOutputAvailableType(0, 0, out xvpNewOut) >= 0 && xvpNewOut != null)
                        xvpMft.SetOutputType(0, xvpNewOut, 0);
                }
                finally { DxMf.SafeRelease(ref xvpNewOut); }
                odb.pSample = xvpProvidesSamples ? IntPtr.Zero : preOutRaw;
                odb.pEvents = IntPtr.Zero;
                hr = xvpMft.ProcessOutput(0, 1, ref odb, out _);
                if (odb.pEvents != IntPtr.Zero) Marshal.Release(odb.pEvents);
            }

            if (hr < 0)
            {
                if (xvpProvidesSamples && odb.pSample != IntPtr.Zero) Marshal.Release(odb.pSample);
                return false;
            }

            if (xvpProvidesSamples)
            {
                if (odb.pSample == IntPtr.Zero) return false;
                outSampleRaw = odb.pSample;
                outSample = Marshal.GetObjectForIUnknown(odb.pSample) as DxMf.IMFSample;
                return outSample != null;
            }
            else
            {
                outSample = preOutSample;
                preOutSample = null; // kepemilikan dipindah ke pemanggil
                return outSample != null;
            }
        }
        finally
        {
            if (preOutRaw != IntPtr.Zero) Marshal.Release(preOutRaw);
            if (nv12Ptr != IntPtr.Zero) Marshal.Release(nv12Ptr);
            if (bgraPtr != IntPtr.Zero) Marshal.Release(bgraPtr);
            DxMf.SafeRelease(ref preOutBuf);
            DxMf.SafeRelease(ref preOutSample);
            DxMf.SafeRelease(ref tempInBuf);
            DxMf.SafeRelease(ref tempInSample);
        }
    }

    unsafe DxMf.IMFSample? ConvertBgraToNv12Cpu()
    {
        if (d3dCtx == null || bgraTex == null || stagingTex == null) return null;

        CopyBgraToTargetTex(stagingTex);

        IntPtr mapPtr = DxMf.GetTexPtr(stagingTex);
        try
        {
            if (d3dCtx.Map(mapPtr, 0, DxMf.D3D11_MAP_READ, 0, out var mapped) < 0 || mapped.pData == IntPtr.Zero)
                return null;
            try
            {
                int nv12Size = outW * outH * 3 / 2;
                if (nv12CpuBuf == null || nv12CpuBuf.Length < nv12Size)
                    nv12CpuBuf = new byte[nv12Size];

                byte* pSrcBase = (byte*)mapped.pData;
                int srcStride = (int)mapped.RowPitch;
                int sW = srcW, sH = srcH, dW = outW, dH = outH;
                bool sameSize = sW == dW && sH == dH;

                fixed (byte* pDst = nv12CpuBuf)
                {
                    byte* yPlane = pDst;
                    byte* uvPlane = pDst + dW * dH;

                    for (int y = 0; y < dH; y++)
                    {
                        int sy = sameSize ? y : (y * sH) / dH;
                        byte* row = pSrcBase + sy * srcStride;
                        byte* yRow = yPlane + y * dW;
                        bool writeUv = (y & 1) == 0;
                        byte* uvRow = writeUv ? (uvPlane + (y >> 1) * dW) : null;

                        for (int x = 0; x < dW; x++)
                        {
                            int sx = sameSize ? x : (x * sW) / dW;
                            byte* px = row + (sx << 2);
                            int b = px[0], g = px[1], r = px[2];
                            // BT.601 studio range cepat (integer shift)
                            int yv = ((66 * r + 129 * g + 25 * b + 128) >> 8) + 16;
                            yRow[x] = (byte)Math.Clamp(yv, 16, 235);

                            if (writeUv && (x & 1) == 0)
                            {
                                int uv = ((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128;
                                int vv = ((112 * r - 94 * g - 18 * b + 128) >> 8) + 128;
                                uvRow[x] = (byte)Math.Clamp(uv, 16, 240);
                                uvRow[x + 1] = (byte)Math.Clamp(vv, 16, 240);
                            }
                        }
                    }
                }

                if (DxMf.MFCreateMemoryBuffer((uint)nv12Size, out var buf) < 0 || buf == null) return null;
                try
                {
                    if (buf.Lock(out IntPtr dstMem, out _, out _) < 0) return null;
                    try { Marshal.Copy(nv12CpuBuf, 0, dstMem, nv12Size); }
                    finally { buf.Unlock(); }
                    buf.SetCurrentLength((uint)nv12Size);

                    if (DxMf.MFCreateSample(out var samp) < 0 || samp == null) return null;
                    samp.AddBuffer(buf);
                    return samp;
                }
                finally { DxMf.SafeRelease(ref buf); }
            }
            finally { d3dCtx.Unmap(mapPtr, 0); }
        }
        finally { Marshal.Release(mapPtr); }
    }

    void WaitShortUs(long duration100ns)
    {
        if (highResWait && hWaitTimer != IntPtr.Zero)
        {
            long due = -duration100ns;
            Native.SetWaitableTimer(hWaitTimer, ref due, 0, IntPtr.Zero, IntPtr.Zero, false);
            Native.WaitForSingleObject(hWaitTimer, 10);
        }
        else
        {
            Thread.SpinWait(2000);
        }
    }

    int EncodeSampleAsync(DxMf.IMFSample nv12Sample, bool forceIdr, Action<EncodedFrame> onFrame)
    {
        if (encMft == null || encEvents == null) return 0;

        int emitted = 0;
        var sw = Stopwatch.StartNew();

        // 1. Kuras event yang sudah tersedia tanpa menunggu (kirim semua frame berurutan, 0 dropped P-frames!)
        DrainAsyncEventsNoWait(forceIdr, onFrame, ref emitted);

        // 2. Tunggu token METransformNeedInput dengan backoff High-Res Timer adaptif (1.5 ms -> 2.5 ms: -65% wakeup CPU!)
        int inPoll = 0;
        while (needInputCount <= 0 && sw.ElapsedMilliseconds < 150)
        {
            int hrEv = encEvents.GetEvent(DxMf.MF_EVENT_FLAG_NO_WAIT, out var ev);
            if (hrEv >= 0 && ev != null)
            {
                HandleAsyncEvent(ev, forceIdr, onFrame, ref emitted);
                DxMf.SafeRelease(ref ev);
            }
            else if (hrEv == DxMf.MF_E_NO_EVENTS_AVAILABLE)
            {
                WaitShortUs(inPoll++ < 2 ? 15_000 : 25_000);
            }
            else break;
        }
        if (needInputCount <= 0) return emitted;

        // 3. Kirim 1 frame NV12 ke Hardware H.264 MFT
        int hrIn = encMft.ProcessInput(encInId, nv12Sample, 0);
        needInputCount = Math.Max(0, needInputCount - 1);
        if (hrIn < 0) return emitted;

        // 4. Ambil hasil H.264 segera (Frame 0 cold-start QuickSync ~35 ms; frame rutin 2-15 ms)
        int before = emitted;
        long waitStart = sw.ElapsedMilliseconds;
        long waitBudget = frameSeq == 0 ? 75 : 32;
        int outPoll = 0;
        while (sw.ElapsedMilliseconds - waitStart < waitBudget)
        {
            int hrEv = encEvents.GetEvent(DxMf.MF_EVENT_FLAG_NO_WAIT, out var ev);
            if (hrEv >= 0 && ev != null)
            {
                bool gotOut = HandleAsyncEvent(ev, forceIdr, onFrame, ref emitted);
                DxMf.SafeRelease(ref ev);
                if (gotOut)
                {
                    DrainAsyncEventsNoWait(forceIdr, onFrame, ref emitted);
                    break;
                }
                if (frameSeq > 0 && needInputCount > 0 && emitted == before && sw.ElapsedMilliseconds - waitStart >= 4)
                    break;
            }
            else if (hrEv == DxMf.MF_E_NO_EVENTS_AVAILABLE)
            {
                if (emitted > before) break;
                WaitShortUs(outPoll++ < 2 ? 15_000 : 25_000);
            }
            else break;
        }
        return emitted;
    }

    void DrainAsyncEventsNoWait(bool forceIdr, Action<EncodedFrame> onFrame, ref int emitted)
    {
        if (encEvents == null) return;
        for (int i = 0; i < 16; i++)
        {
            int hr = encEvents.GetEvent(DxMf.MF_EVENT_FLAG_NO_WAIT, out var ev);
            if (hr < 0 || ev == null) break;
            try { HandleAsyncEvent(ev, forceIdr, onFrame, ref emitted); }
            finally { DxMf.SafeRelease(ref ev); }
        }
    }

    bool HandleAsyncEvent(DxMf.IMFMediaEvent ev, bool forceIdr, Action<EncodedFrame> onFrame, ref int emitted)
    {
        if (ev.GetType(out uint met) < 0) return false;
        if (met == DxMf.METransformNeedInput)
        {
            needInputCount++;
            return false;
        }
        if (met == DxMf.METransformHaveOutput)
        {
            var f = PullEncodedOutput();
            if (f != null)
            {
                emitted++;
                onFrame(f.Value);
                return true;
            }
            // Mengembalikan false saat MF_E_TRANSFORM_STREAM_CHANGE agar loop menunggu event METransformHaveOutput berikutnya!
            return false;
        }
        return false;
    }

    int EncodeSampleSync(DxMf.IMFSample nv12Sample, bool forceIdr, Action<EncodedFrame> onFrame)
    {
        if (encMft == null) return 0;
        int emitted = 0;
        int hr = encMft.ProcessInput(encInId, nv12Sample, 0);
        if (hr == DxMf.MF_E_NOTACCEPTING)
        {
            var drained = PullEncodedOutput();
            if (drained != null)
            {
                emitted++;
                onFrame(drained.Value);
            }
            hr = encMft.ProcessInput(encInId, nv12Sample, 0);
        }
        if (hr < 0) return emitted;

        for (int i = 0; i < 4; i++)
        {
            var f = PullEncodedOutput();
            if (f == null) break;
            emitted++;
            onFrame(f.Value);
        }
        return emitted;
    }

    bool EnsureEncPreSample()
    {
        if (encPreSample != null && encPreBuf != null && encPreRaw != IntPtr.Zero && encPreCap >= encOutBufSize)
        {
            encPreBuf.SetCurrentLength(0);
            return true;
        }
        ReleaseEncPreSample();
        if (DxMf.MFCreateMemoryBuffer(encOutBufSize, out encPreBuf) < 0 || encPreBuf == null)
        {
            ReleaseEncPreSample();
            return false;
        }
        if (DxMf.MFCreateSample(out encPreSample) < 0 || encPreSample == null)
        {
            ReleaseEncPreSample();
            return false;
        }
        encPreSample.AddBuffer(encPreBuf);
        encPreRaw = Marshal.GetIUnknownForObject(encPreSample);
        encPreCap = encOutBufSize;
        return encPreRaw != IntPtr.Zero;
    }

    void ReleaseEncPreSample()
    {
        if (encPreRaw != IntPtr.Zero)
        {
            try { Marshal.Release(encPreRaw); } catch { }
            encPreRaw = IntPtr.Zero;
        }
        DxMf.SafeRelease(ref encPreBuf);
        DxMf.SafeRelease(ref encPreSample);
        encPreCap = 0;
    }

    EncodedFrame? PullEncodedOutput()
    {
        if (encMft == null) return null;

        for (int attempt = 0; attempt < 2; attempt++)
        {
            var odb = new DxMf.MFT_OUTPUT_DATA_BUFFER
            {
                dwStreamID = encOutId,
                pSample = IntPtr.Zero,
                dwStatus = 0,
                pEvents = IntPtr.Zero,
            };

            if (!encProvidesSamples)
            {
                if (!EnsureEncPreSample()) return null;
                odb.pSample = encPreRaw;
            }

            int hr = encMft.ProcessOutput(0, 1, ref odb, out _);
            if (odb.pEvents != IntPtr.Zero) Marshal.Release(odb.pEvents);

            if (hr == DxMf.MF_E_TRANSFORM_STREAM_CHANGE)
            {
                if (encProvidesSamples && odb.pSample != IntPtr.Zero) Marshal.Release(odb.pSample);
                HandleEncoderStreamChange();
                // Aturan resmi Async MFT (Intel QuickSync): 1 ProcessOutput per 1 METransformHaveOutput;
                // tunggu event HaveOutput berikutnya (tidak boleh panggil ProcessOutput 2x langsung -> E_UNEXPECTED!)
                if (encIsAsync) return null;
                continue;
            }
            if (hr == DxMf.MF_E_TRANSFORM_NEED_MORE_INPUT || hr < 0)
            {
                if (encProvidesSamples && odb.pSample != IntPtr.Zero) Marshal.Release(odb.pSample);
                return null;
            }

            DxMf.IMFSample? outSamp = null;
            bool releaseRaw = false;
            try
            {
                if (encProvidesSamples)
                {
                    if (odb.pSample == IntPtr.Zero) return null;
                    releaseRaw = true;
                    outSamp = Marshal.GetObjectForIUnknown(odb.pSample) as DxMf.IMFSample;
                }
                else
                {
                    outSamp = encPreSample;
                }
                if (outSamp == null) return null;
                return BuildPsh1Packet(outSamp);
            }
            finally
            {
                if (encProvidesSamples)
                {
                    DxMf.SafeRelease(ref outSamp);
                    if (releaseRaw && odb.pSample != IntPtr.Zero) Marshal.Release(odb.pSample);
                }
            }
        }
        return null;
    }

    void HandleEncoderStreamChange()
    {
        if (encMft == null) return;
        DxMf.IMFMediaType? newMt = null;
        try
        {
            if (encMft.GetOutputAvailableType(encOutId, 0, out newMt) >= 0 && newMt != null)
            {
                encMft.SetOutputType(encOutId, newMt, 0);
            }
        }
        finally { DxMf.SafeRelease(ref newMt); }
        if (encCodecApi != null)
        {
            SetCodecUInt(DxMf.CODECAPI_AVEncCommonMeanBitRate, (uint)curBitrate);
        }
        RefreshEncoderOutputInfo();
        ExtractSequenceHeaderFromMft();
    }

    EncodedFrame? BuildPsh1Packet(DxMf.IMFSample sample)
    {
        bool cleanPoint = false;
        var kClean = DxMf.MFSampleExtension_CleanPoint;
        if (sample.GetUINT32(ref kClean, out uint cp) >= 0 && cp != 0) cleanPoint = true;

        DxMf.IMFMediaBuffer? buf = null;
        try
        {
            if (sample.ConvertToContiguousBuffer(out buf) < 0 || buf == null) return null;
            if (buf.Lock(out IntPtr ptr, out _, out uint curLen) < 0 || curLen == 0) return null;
            int len = (int)curLen;

            // Jalur cepat 1x salin (tanpa encScratch & tanpa scan 150 KB penuh) untuk P-frame rutin!
            bool fastP = !cleanPoint && cachedSps != null && cachedPps != null && frameSeq >= 4;
            if (fastP)
            {
                int hdrBytes = Math.Min(len, 512);
                if (encScratch == null || encScratch.Length < hdrBytes)
                    encScratch = new byte[4096];
                bool hasSps, hasPps, hasIdrNal;
                byte[] pkt;
                int totalLen;
                bool isIdr;
                try
                {
                    Marshal.Copy(ptr, encScratch, 0, hdrBytes);
                    ScanAndCacheSpsPps(encScratch, hdrBytes, out hasSps, out hasPps, out hasIdrNal);
                    isIdr = hasIdrNal;
                    bool needPrepend = isIdr && (!hasSps || !hasPps) && cachedSps != null && cachedPps != null;
                    int extra = needPrepend ? (cachedSps!.Length + cachedPps!.Length) : 0;
                    totalLen = 16 + extra + len;
                    pkt = ArrayPool<byte>.Shared.Rent(totalLen);
                    int off = 16;
                    if (needPrepend)
                    {
                        Buffer.BlockCopy(cachedSps!, 0, pkt, off, cachedSps!.Length);
                        off += cachedSps!.Length;
                        Buffer.BlockCopy(cachedPps!, 0, pkt, off, cachedPps!.Length);
                        off += cachedPps!.Length;
                    }
                    Marshal.Copy(ptr, pkt, off, len);
                }
                finally { buf.Unlock(); }

                uint seqFast = ++frameSeq;
                byte flagsFast = (byte)((isIdr ? 1 : 0) | ((hasSps && hasPps) || isIdr ? 2 : 0));
                pkt[0] = (byte)'P'; pkt[1] = (byte)'S'; pkt[2] = (byte)'H'; pkt[3] = (byte)'1';
                BinaryPrimitives.WriteUInt16LittleEndian(pkt.AsSpan(4, 2), (ushort)outW);
                BinaryPrimitives.WriteUInt16LittleEndian(pkt.AsSpan(6, 2), (ushort)outH);
                BinaryPrimitives.WriteUInt32LittleEndian(pkt.AsSpan(8, 4), seqFast);
                pkt[12] = flagsFast; pkt[13] = 0; pkt[14] = 0; pkt[15] = 0;
                return new EncodedFrame(new FrameBuf(pkt, totalLen), outW, outH, isIdr, seqFast);
            }

            try
            {
                if (encScratch == null || encScratch.Length < len)
                    encScratch = new byte[Math.Max(len, 262144)];
                Marshal.Copy(ptr, encScratch, 0, len);
            }
            finally { buf.Unlock(); }

            // SPS/PPS/IDR selalu berada di awal Access Unit (scan maks 4096 byte pertama saja -> hemat CPU di 60 FPS!)
            ScanAndCacheSpsPps(encScratch, Math.Min(len, 4096), out bool hasSps2, out bool hasPps2, out bool hasIdrNal2);
            bool isIdr2 = hasIdrNal2 || cleanPoint;
            bool needPrepend2 = isIdr2 && (!hasSps2 || !hasPps2) && cachedSps != null && cachedPps != null;

            int extra2 = needPrepend2 ? (cachedSps!.Length + cachedPps!.Length) : 0;
            int totalLen2 = 16 + extra2 + len;
            byte[] pkt2 = ArrayPool<byte>.Shared.Rent(totalLen2);
            uint seq = ++frameSeq;
            byte flags = (byte)((isIdr2 ? 1 : 0) | ((hasSps2 && hasPps2) || needPrepend2 ? 2 : 0));

            pkt2[0] = (byte)'P';
            pkt2[1] = (byte)'S';
            pkt2[2] = (byte)'H';
            pkt2[3] = (byte)'1';
            BinaryPrimitives.WriteUInt16LittleEndian(pkt2.AsSpan(4, 2), (ushort)outW);
            BinaryPrimitives.WriteUInt16LittleEndian(pkt2.AsSpan(6, 2), (ushort)outH);
            BinaryPrimitives.WriteUInt32LittleEndian(pkt2.AsSpan(8, 4), seq);
            pkt2[12] = flags;
            pkt2[13] = 0; pkt2[14] = 0; pkt2[15] = 0;

            int off2 = 16;
            if (needPrepend2)
            {
                Buffer.BlockCopy(cachedSps!, 0, pkt2, off2, cachedSps!.Length);
                off2 += cachedSps!.Length;
                Buffer.BlockCopy(cachedPps!, 0, pkt2, off2, cachedPps!.Length);
                off2 += cachedPps!.Length;
            }
            Buffer.BlockCopy(encScratch, 0, pkt2, off2, len);
            return new EncodedFrame(new FrameBuf(pkt2, totalLen2), outW, outH, isIdr2, seq);
        }
        finally { DxMf.SafeRelease(ref buf); }
    }

    /// <summary>Memindai NAL Annex-B (00 00 01 / 00 00 00 01) untuk mendeteksi IDR, SPS (7), dan PPS (8).</summary>
    void ScanAndCacheSpsPps(byte[] data, int len, out bool hasSps, out bool hasPps, out bool hasIdr)
    {
        hasSps = false;
        hasPps = false;
        hasIdr = false;

        int i = 0;
        while (i + 3 < len)
        {
            int scLen = 0;
            if (data[i] == 0 && data[i + 1] == 0)
            {
                if (data[i + 2] == 1) scLen = 3;
                else if (i + 3 < len && data[i + 2] == 0 && data[i + 3] == 1) scLen = 4;
            }
            if (scLen == 0) { i++; continue; }

            int nalStart = i + scLen;
            if (nalStart >= len) break;
            int nalType = data[nalStart] & 0x1F;

            // Cari start code berikutnya untuk mengetahui panjang NAL ini
            int next = nalStart + 1;
            while (next + 2 < len)
            {
                if (data[next] == 0 && data[next + 1] == 0 &&
                    (data[next + 2] == 1 || (next + 3 < len && data[next + 2] == 0 && data[next + 3] == 1)))
                    break;
                next++;
            }
            if (next + 2 >= len) next = len;
            int nalLen = next - nalStart;

            if (nalType == 7 && nalLen > 0)
            {
                hasSps = true;
                cachedSps = MakeAnnexBNal(data, nalStart, nalLen);
            }
            else if (nalType == 8 && nalLen > 0)
            {
                hasPps = true;
                cachedPps = MakeAnnexBNal(data, nalStart, nalLen);
            }
            else if (nalType == 5)
            {
                hasIdr = true;
            }

            i = next;
        }
    }

    static byte[] MakeAnnexBNal(byte[] src, int start, int len)
    {
        var dst = new byte[4 + len];
        dst[0] = 0; dst[1] = 0; dst[2] = 0; dst[3] = 1;
        Buffer.BlockCopy(src, start, dst, 4, len);
        return dst;
    }

    void ReleaseEncoderOnly()
    {
        if (encEvents != null)
        {
            for (int i = 0; i < 16; i++)
            {
                try
                {
                    if (encEvents.GetEvent(DxMf.MF_EVENT_FLAG_NO_WAIT, out var ev) < 0 || ev == null) break;
                    DxMf.SafeRelease(ref ev);
                }
                catch { break; }
            }
        }
        if (encMft != null)
        {
            try { encMft.ProcessMessage(DxMf.MFT_MESSAGE_COMMAND_FLUSH, UIntPtr.Zero); } catch { }
            try { encMft.ProcessMessage(DxMf.MFT_MESSAGE_NOTIFY_END_OF_STREAM, UIntPtr.Zero); } catch { }
            try { encMft.ProcessMessage(DxMf.MFT_MESSAGE_NOTIFY_END_STREAMING, UIntPtr.Zero); } catch { }
            try { encMft.ProcessMessage(DxMf.MFT_MESSAGE_SET_D3D_MANAGER, UIntPtr.Zero); } catch { }
            // Panggil IMFShutdown.Shutdown() bila didukung (NVIDIA NVENC / AMD AMF)
            try { if (encMft is DxMf.IMFShutdown sd) sd.Shutdown(); } catch { }
        }
        // Panggil IMFActivate.ShutdownObject() untuk mematikan total session Intel QuickSync MFX (0 leak thread/RAM!)
        if (encActivate != null)
        {
            try { encActivate.ShutdownObject(); } catch { }
            DxMf.SafeFinalRelease(ref encActivate);
        }
        ReleaseEncPreSample();
        encEvents = null;   // RCW sama dengan encMft — jangan release terpisah!
        encCodecApi = null; // RCW sama dengan encMft — jangan release terpisah!
        DxMf.SafeFinalRelease(ref encMft);
        encIsHardware = false;
        encIsAsync = false;
        encUsesGpuInput = false;
        needInputCount = 0;
    }

    void ReleaseXvpOnly()
    {
        if (xvpMft != null)
        {
            try { xvpMft.ProcessMessage(DxMf.MFT_MESSAGE_COMMAND_FLUSH, UIntPtr.Zero); } catch { }
            try { xvpMft.ProcessMessage(DxMf.MFT_MESSAGE_NOTIFY_END_STREAMING, UIntPtr.Zero); } catch { }
            try { xvpMft.ProcessMessage(DxMf.MFT_MESSAGE_SET_D3D_MANAGER, UIntPtr.Zero); } catch { }
            try { if (xvpMft is DxMf.IMFShutdown xsd) xsd.Shutdown(); } catch { }
        }
        DxMf.SafeFinalRelease(ref xvpMft);
        DxMf.SafeRelease(ref xvpInBuf);
        DxMf.SafeRelease(ref xvpInSample);
        DxMf.SafeFinalRelease(ref xvpNv12Tex);
        xvpProvidesSamples = false;
    }

    public void Dispose()
    {
        if (disposed) return;
        disposed = true;
        ReleaseEncoderOnly();
        ReleaseXvpOnly();
        DxMf.SafeFinalRelease(ref dup);
        DxMf.SafeFinalRelease(ref stagingTex);
        DxMf.SafeFinalRelease(ref xvpInTex);
        DxMf.SafeFinalRelease(ref bgraTex);
        DxMf.SafeFinalRelease(ref cleanTex);
        winDib.Dispose();
        gdiDib.Dispose();
        DxMf.SafeFinalRelease(ref dxgiMgr);
        DxMf.ClearAndFlushContext(d3dCtx);
        DxMf.SafeFinalRelease(ref d3dCtx);
        DxMf.SafeFinalRelease(ref d3dDev);
        nv12CpuBuf = null;
        encScratch = null;
        cachedSps = null;
        cachedPps = null;
        if (highResWait && hWaitTimer != IntPtr.Zero)
        {
            Native.CloseHandle(hWaitTimer);
            hWaitTimer = IntPtr.Zero;
            highResWait = false;
        }
        if (mfStarted)
        {
            mfStarted = false;
            try { DxMf.MFShutdown(); } catch { }
        }
    }
}
