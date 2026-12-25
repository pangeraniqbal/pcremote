using System.Runtime.InteropServices;
using Concentus.Structs;
using NAudio.CoreAudioApi;
using NAudio.Wave;
using NAudio.Wave.SampleProviders;

namespace PCRemote;

sealed record VirtualMicState(
    bool Active,
    string Mode,
    bool VbCableInstalled,
    bool SoundToMic,
    bool AutoDefault,
    string Error);

/// <summary>
/// Pengelola Wireless Pro Mic + Real Soundboard Injector berbasis VB-CABLE (v26.2):
/// - Auto-Hide saat Idle: VB-CABLE dinonaktifkan lewat IPolicyConfig.SetEndpointVisibility(0) ketika
///   Phone Mic &amp; Soundboard-to-Mic mati, sehingga TIDAK PERNAH mengganggu / mencuri default audio Windows!
/// - Default Render Guard: mencegah Windows memindahkan speaker utama ke CABLE Input saat Bluetooth/Earphone dicabut.
/// - Mixer Real-Time 48 kHz: mencampur suara Mic HP (Opus 48 kbps 20 ms + RED lossless recovery + PLC)
///   dengan klip Soundboard secara mulus ke CABLE Input -> langsung masuk Discord / Game / Zoom / OBS!
/// </summary>
static class VirtualMicManager
{
    const int MixRate = 48000;
    const int FrameSamples = 960; // 20.0 ms @ 48 kHz mono

    static readonly object Gate = new();
    static bool phoneMicActive;
    static bool mixSoundWithMic = true;
    static bool standaloneSoundToMic;
    static bool autoDefaultMic = true;
    static int ownerClientId = -1;
    static string activeMode = "";
    static string? savedRealCaptureId;
    static string? lastRealRenderId;

    static MMDevice? cableRenderDev;
    static WasapiOut? wasapiOut;
    static VirtualMicMixer? mixer;
    static long lastPacketTick;

    public static event Action<VirtualMicState>? StateChanged;

    public static bool IsPhoneMicActive { get { lock (Gate) return phoneMicActive; } }
    public static bool IsSoundToMicActive { get { lock (Gate) return (phoneMicActive && mixSoundWithMic) || standaloneSoundToMic; } }
    public static bool ShouldInjectSoundboard { get { lock (Gate) return (phoneMicActive && mixSoundWithMic) || standaloneSoundToMic; } }
    public static string ActiveModeLabel
    {
        get
        {
            lock (Gate)
            {
                if (!phoneMicActive) return standaloneSoundToMic ? "Soundboard Mic" : "";
                return activeMode == "udp" ? "Mic Opus UDP" : activeMode == "ws" ? "Mic Opus WS" : "Mic";
            }
        }
    }

    public static bool IsVbCableName(string? name)
    {
        if (string.IsNullOrWhiteSpace(name)) return false;
        return (name.Contains("VB-Audio", StringComparison.OrdinalIgnoreCase) &&
                name.Contains("Cable", StringComparison.OrdinalIgnoreCase))
            || name.Contains("CABLE Input", StringComparison.OrdinalIgnoreCase)
            || name.Contains("CABLE Output", StringComparison.OrdinalIgnoreCase);
    }

    public static bool HasVbCableEndpoints()
    {
        FindVbCableEndpoints(out var renderId, out var captureId, includeDisabled: true);
        return !string.IsNullOrEmpty(renderId) && !string.IsNullOrEmpty(captureId);
    }

    public static void FindVbCableEndpoints(out string? renderId, out string? captureId, bool includeDisabled = true)
    {
        renderId = null;
        captureId = null;
        var mask = includeDisabled ? (DeviceState.Active | DeviceState.Disabled) : DeviceState.Active;
        try
        {
            using var en = new MMDeviceEnumerator();
            foreach (var d in en.EnumerateAudioEndPoints(DataFlow.Render, mask))
            {
                try
                {
                    if (renderId == null && IsVbCableName(d.FriendlyName))
                        renderId = d.ID;
                }
                catch { }
                finally { d.Dispose(); }
            }
            foreach (var d in en.EnumerateAudioEndPoints(DataFlow.Capture, mask))
            {
                try
                {
                    if (captureId == null && IsVbCableName(d.FriendlyName))
                        captureId = d.ID;
                }
                catch { }
                finally { d.Dispose(); }
            }
        }
        catch { }
    }

    /// <summary>Menangkap default Render &amp; Capture aktif saat ini yang BUKAN VB-CABLE (dipakai sebelum install / enable).</summary>
    public static (string? RenderId, string? CaptureId) CaptureCurrentNonVbDefaults()
    {
        string? render = null, capture = null;
        try
        {
            using var en = new MMDeviceEnumerator();
            try
            {
                using var d = en.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia);
                if (!IsVbCableName(d.FriendlyName)) render = d.ID;
            }
            catch { }
            try
            {
                using var d = en.GetDefaultAudioEndpoint(DataFlow.Capture, Role.Multimedia);
                if (!IsVbCableName(d.FriendlyName)) capture = d.ID;
            }
            catch { }
        }
        catch { }
        if (!string.IsNullOrEmpty(render)) lastRealRenderId = render;
        return (render, capture);
    }

    /// <summary>Mencari perangkat speaker &amp; mikrofon fisik terbaik (bukan VB-CABLE) sebagai cadangan pengaman.</summary>
    public static (string? RenderId, string? CaptureId) FindBestRealAudioDevices()
    {
        var (curR, curC) = CaptureCurrentNonVbDefaults();
        try
        {
            using var en = new MMDeviceEnumerator();
            if (string.IsNullOrEmpty(curR))
            {
                foreach (var d in en.EnumerateAudioEndPoints(DataFlow.Render, DeviceState.Active))
                {
                    try
                    {
                        if (!IsVbCableName(d.FriendlyName))
                        {
                            curR = d.ID;
                            break;
                        }
                    }
                    catch { }
                    finally { d.Dispose(); }
                }
            }
            if (string.IsNullOrEmpty(curC))
            {
                foreach (var d in en.EnumerateAudioEndPoints(DataFlow.Capture, DeviceState.Active))
                {
                    try
                    {
                        if (!IsVbCableName(d.FriendlyName))
                        {
                            curC = d.ID;
                            break;
                        }
                    }
                    catch { }
                    finally { d.Dispose(); }
                }
            }
        }
        catch { }
        return (curR, curC);
    }

    static bool SetDefaultEndpointAllRoles(string? endpointId)
    {
        if (string.IsNullOrWhiteSpace(endpointId)) return false;
        object? raw = null;
        try
        {
            var t = Type.GetTypeFromCLSID(new Guid("870af99c-171d-4f9e-af0d-e63df40c2bc9"));
            if (t == null) return false;
            raw = Activator.CreateInstance(t);
            if (raw is not Native.IPolicyConfig cfg) return false;
            int h0 = cfg.SetDefaultEndpoint(endpointId, 0);
            int h1 = cfg.SetDefaultEndpoint(endpointId, 1);
            int h2 = cfg.SetDefaultEndpoint(endpointId, 2);
            return h0 >= 0 || h1 >= 0 || h2 >= 0;
        }
        catch { return false; }
        finally
        {
            if (raw != null && Marshal.IsComObject(raw))
                try { Marshal.ReleaseComObject(raw); } catch { }
        }
    }

    static bool SetEndpointVisibilityRaw(string? endpointId, bool visible)
    {
        if (string.IsNullOrWhiteSpace(endpointId)) return false;
        object? raw = null;
        try
        {
            var t = Type.GetTypeFromCLSID(new Guid("870af99c-171d-4f9e-af0d-e63df40c2bc9"));
            if (t == null) return false;
            raw = Activator.CreateInstance(t);
            if (raw is not Native.IPolicyConfig cfg) return false;
            return cfg.SetEndpointVisibility(endpointId, visible ? 1 : 0) >= 0;
        }
        catch { return false; }
        finally
        {
            if (raw != null && Marshal.IsComObject(raw))
                try { Marshal.ReleaseComObject(raw); } catch { }
        }
    }

    public static void RestoreRealDefaults(string? renderId, string? captureId)
    {
        bool changed = false;
        if (!string.IsNullOrEmpty(renderId))
            changed |= SetDefaultEndpointAllRoles(renderId);
        if (!string.IsNullOrEmpty(captureId))
            changed |= SetDefaultEndpointAllRoles(captureId);
        if (changed) AudioController.BumpDeviceEpoch();
    }

    /// <summary>Menampilkan atau menyembunyikan kedua endpoint VB-CABLE (CABLE Input &amp; CABLE Output).</summary>
    public static bool SetVbCableEnabled(bool enabled)
    {
        FindVbCableEndpoints(out var renderId, out var captureId, includeDisabled: true);
        if (string.IsNullOrEmpty(renderId) && string.IsNullOrEmpty(captureId)) return false;

        if (!enabled)
        {
            // Sebelum menyembunyikan VB-CABLE, pastikan default Render & Capture sudah mengarah ke perangkat asli!
            EnsureNotDefaultVbCable(renderId, captureId);
        }

        bool ok = false;
        if (!string.IsNullOrEmpty(renderId)) ok |= SetEndpointVisibilityRaw(renderId, enabled);
        if (!string.IsNullOrEmpty(captureId)) ok |= SetEndpointVisibilityRaw(captureId, enabled);
        if (ok) AudioController.BumpDeviceEpoch();
        return ok;
    }

    static void EnsureNotDefaultVbCable(string? vbRenderId, string? vbCaptureId)
    {
        try
        {
            using var en = new MMDeviceEnumerator();
            string curR = "", curC = "";
            try { using var d = en.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia); curR = d.ID ?? ""; } catch { }
            try { using var d = en.GetDefaultAudioEndpoint(DataFlow.Capture, Role.Multimedia); curC = d.ID ?? ""; } catch { }

            bool badR = !string.IsNullOrEmpty(vbRenderId) && string.Equals(curR, vbRenderId, StringComparison.OrdinalIgnoreCase);
            bool badC = !string.IsNullOrEmpty(vbCaptureId) && string.Equals(curC, vbCaptureId, StringComparison.OrdinalIgnoreCase);
            if (!badR && !badC) return;

            var (bestR, bestC) = FindBestRealAudioDevices();
            if (badR) SetDefaultEndpointAllRoles(lastRealRenderId ?? bestR);
            if (badC) SetDefaultEndpointAllRoles(savedRealCaptureId ?? bestC);
            AudioController.BumpDeviceEpoch();
        }
        catch { }
    }

    /// <summary>Dipanggil saat startup AllDeck: bila sedang idle, pastikan VB-CABLE tidak jadi default &amp; tersembunyi rapi.</summary>
    public static void EnsureIdleHidden()
    {
        lock (Gate)
        {
            if (phoneMicActive || standaloneSoundToMic) return;
        }
        if (!HasVbCableEndpoints()) return;
        SetVbCableEnabled(false);
    }

    /// <summary>
    /// Penjaga anti-bisu: bila Windows secara tidak sengaja memindah default speaker ke CABLE Input
    /// (mis. saat headset Bluetooth dimatikan sementara Mic HP aktif), langsung arahkan balik ke speaker asli!
    /// </summary>
    public static void GuardDefaultRender(string newDefaultRenderId)
    {
        if (string.IsNullOrWhiteSpace(newDefaultRenderId)) return;
        _ = Task.Run(() =>
        {
            try
            {
                using var en = new MMDeviceEnumerator();
                using var dev = en.GetDevice(newDefaultRenderId);
                if (dev == null) return;
                if (!IsVbCableName(dev.FriendlyName))
                {
                    lastRealRenderId = newDefaultRenderId;
                    return;
                }
                // Windows memindah speaker default ke CABLE Input -> segera kembalikan ke speaker fisik!
                var (bestR, _) = FindBestRealAudioDevices();
                string? fallback = (!string.IsNullOrEmpty(lastRealRenderId) &&
                                    !string.Equals(lastRealRenderId, newDefaultRenderId, StringComparison.OrdinalIgnoreCase))
                    ? lastRealRenderId
                    : bestR;
                if (!string.IsNullOrEmpty(fallback))
                {
                    SetDefaultEndpointAllRoles(fallback);
                    AudioController.BumpDeviceEpoch();
                }
            }
            catch { }
        });
    }

    public static VirtualMicState GetState(string err = "")
    {
        lock (Gate)
        {
            bool effectiveSound = (phoneMicActive && mixSoundWithMic) || standaloneSoundToMic;
            return new VirtualMicState(
                phoneMicActive,
                phoneMicActive ? activeMode : "",
                DriverManager.IsVbCableInstalled(),
                effectiveSound,
                autoDefaultMic,
                err);
        }
    }

    static void NotifyState(string err = "")
    {
        var st = GetState(err);
        try { StateChanged?.Invoke(st); } catch { }
    }

    /// <summary>Menghidupkan Wireless Pro Mic: aktifkan VB-CABLE, lindungi speaker asli, buka WASAPI render 48 kHz + mixer.</summary>
    public static VirtualMicState StartPhoneMic(int clientId, bool autoDefault, bool soundToMic)
    {
        lock (Gate)
        {
            autoDefaultMic = autoDefault;
            mixSoundWithMic = soundToMic;
            if (!HasVbCableEndpoints())
            {
                phoneMicActive = false;
                activeMode = "";
                var errSt = new VirtualMicState(false, "", false, false, autoDefault,
                    "VB-CABLE driver is not installed. Click 'Extra Drivers' in AllDeck on Windows to install.");
                try { StateChanged?.Invoke(errSt); } catch { }
                return errSt;
            }

            if (!phoneMicActive)
            {
                var (realR, realC) = CaptureCurrentNonVbDefaults();
                if (!string.IsNullOrEmpty(realR)) lastRealRenderId = realR;
                if (!string.IsNullOrEmpty(realC)) savedRealCaptureId = realC;
            }

            ownerClientId = clientId;
            phoneMicActive = true;
            lastPacketTick = Environment.TickCount64;
        }

        var (ok, err) = EnsureCableActiveAndPipelineLocked(wantDefaultCapture: autoDefault);
        if (!ok)
        {
            lock (Gate)
            {
                phoneMicActive = false;
                activeMode = "";
                if (!standaloneSoundToMic) TeardownPipelineLocked(hideCable: true);
            }
            var st = GetState(err);
            try { StateChanged?.Invoke(st); } catch { }
            return st;
        }

        NotifyState();
        return GetState();
    }

    public static void UpdateConfig(int clientId, bool autoDefault, bool soundToMic)
    {
        bool changeDef = false;
        lock (Gate)
        {
            bool prevDef = autoDefaultMic;
            autoDefaultMic = autoDefault;
            mixSoundWithMic = soundToMic;
            if (phoneMicActive && prevDef != autoDefault) changeDef = true;
        }

        if (changeDef)
        {
            FindVbCableEndpoints(out _, out var capId, includeDisabled: true);
            if (autoDefault) SetDefaultEndpointAllRoles(capId);
            else if (!string.IsNullOrEmpty(savedRealCaptureId)) SetDefaultEndpointAllRoles(savedRealCaptureId);
            AudioController.BumpDeviceEpoch();
        }

        NotifyState();
    }

    public static VirtualMicState SetSoundToMic(bool on)
    {
        if (on && !HasVbCableEndpoints())
        {
            lock (Gate) standaloneSoundToMic = false;
            var errSt = GetState("VB-CABLE driver is not installed. Click 'Extra Drivers' in AllDeck on Windows to install.");
            try { StateChanged?.Invoke(errSt); } catch { }
            return errSt;
        }

        bool needStart = false;
        bool needStop = false;
        lock (Gate)
        {
            if (phoneMicActive)
            {
                mixSoundWithMic = on;
                if (!on) standaloneSoundToMic = false;
            }
            else
            {
                standaloneSoundToMic = on;
                if (on)
                {
                    if (wasapiOut == null)
                    {
                        var (realR, realC) = CaptureCurrentNonVbDefaults();
                        if (!string.IsNullOrEmpty(realR)) lastRealRenderId = realR;
                        if (!string.IsNullOrEmpty(realC) && string.IsNullOrEmpty(savedRealCaptureId)) savedRealCaptureId = realC;
                        needStart = true;
                    }
                }
                else
                {
                    needStop = true;
                }
            }
        }

        if (needStart)
        {
            var (ok, err) = EnsureCableActiveAndPipelineLocked(wantDefaultCapture: false);
            if (!ok)
            {
                lock (Gate) standaloneSoundToMic = false;
                var st = GetState(err);
                try { StateChanged?.Invoke(st); } catch { }
                return st;
            }
        }
        else if (needStop)
        {
            lock (Gate) TeardownPipelineLocked(hideCable: true);
        }

        NotifyState();
        return GetState();
    }

    public static void StopPhoneMic(int clientId = -1)
    {
        bool changed = false;
        lock (Gate)
        {
            if (clientId >= 0 && ownerClientId >= 0 && clientId != ownerClientId) return;
            if (phoneMicActive)
            {
                phoneMicActive = false;
                activeMode = "";
                ownerClientId = -1;
                changed = true;
            }
            if (!standaloneSoundToMic)
            {
                TeardownPipelineLocked(hideCable: true);
            }
            else
            {
                // Mic HP berhenti tapi Soundboard-to-Mic standalone masih aktif -> kembalikan mic default asli!
                if (!string.IsNullOrEmpty(savedRealCaptureId))
                {
                    SetDefaultEndpointAllRoles(savedRealCaptureId);
                    AudioController.BumpDeviceEpoch();
                }
                mixer?.ResetVoice();
            }
        }
        if (changed) NotifyState();
    }

    public static void OnClientDisconnected(int clientId, bool anyAuthedLeft)
    {
        bool changed = false;
        lock (Gate)
        {
            if (phoneMicActive && (ownerClientId == clientId || !anyAuthedLeft))
            {
                phoneMicActive = false;
                activeMode = "";
                ownerClientId = -1;
                changed = true;
            }
            if (!anyAuthedLeft && standaloneSoundToMic)
            {
                standaloneSoundToMic = false;
                changed = true;
            }
            if (!phoneMicActive && !standaloneSoundToMic)
                TeardownPipelineLocked(hideCable: true);
        }
        if (changed) NotifyState();
    }

    public static void Shutdown()
    {
        lock (Gate)
        {
            phoneMicActive = false;
            standaloneSoundToMic = false;
            activeMode = "";
            ownerClientId = -1;
            TeardownPipelineLocked(hideCable: true);
        }
    }

    static (bool Ok, string Err) EnsureCableActiveAndPipelineLocked(bool wantDefaultCapture)
    {
        // 1. Hidupkan endpoint VB-CABLE (jika sedang disembunyikan saat idle)
        SetVbCableEnabled(true);

        // 2. Tunggu endpoint CABLE Input menjadi Active (maks ~1.4 dtk)
        string? renderId = null;
        string? captureId = null;
        for (int i = 0; i < 14; i++)
        {
            FindVbCableEndpoints(out renderId, out captureId, includeDisabled: false);
            if (!string.IsNullOrEmpty(renderId)) break;
            Thread.Sleep(100);
        }
        if (string.IsNullOrEmpty(renderId))
            return (false, "VB-CABLE audio device is disabled or unavailable. Try restarting PC after first install.");

        // 3. Pastikan speaker default TIDAK pindah ke CABLE Input!
        var (bestR, _) = FindBestRealAudioDevices();
        string? keepR = lastRealRenderId ?? bestR;
        if (!string.IsNullOrEmpty(keepR)) SetDefaultEndpointAllRoles(keepR);

        // 4. Jika Auto-Default Mic aktif, arahkan mic default ke CABLE Output agar Discord/Game langsung mendengar!
        if (wantDefaultCapture && !string.IsNullOrEmpty(captureId))
            SetDefaultEndpointAllRoles(captureId);
        AudioController.BumpDeviceEpoch();

        lock (Gate)
        {
            if (!phoneMicActive && !standaloneSoundToMic)
            {
                TeardownPipelineLocked(hideCable: true);
                return (false, "");
            }
            if (wasapiOut != null && mixer != null) return (true, "");
            try
            {
                using var en = new MMDeviceEnumerator();
                var dev = en.GetDevice(renderId);
                if (dev == null) return (false, "Cannot open CABLE Input device.");

                int targetRate = MixRate;
                try { targetRate = Math.Clamp(dev.AudioClient.MixFormat.SampleRate, 16000, 192000); } catch { }

                var m = new VirtualMicMixer();
                ISampleProvider chain = targetRate == MixRate
                    ? m
                    : new WdlResamplingSampleProvider(m, targetRate);

                var wo = new WasapiOut(dev, AudioClientShareMode.Shared, useEventSync: true, latency: 35);
                wo.Init(chain);
                wo.Play();

                cableRenderDev = dev;
                mixer = m;
                wasapiOut = wo;
                return (true, "");
            }
            catch (Exception ex)
            {
                TeardownPipelineLocked(hideCable: false);
                return (false, "Failed to start Virtual Mic stream: " + ex.Message);
            }
        }
    }

    static void TeardownPipelineLocked(bool hideCable)
    {
        var wo = wasapiOut; wasapiOut = null;
        var m = mixer; mixer = null;
        var dev = cableRenderDev; cableRenderDev = null;

        try { wo?.Stop(); } catch { }
        try { wo?.Dispose(); } catch { }
        try { m?.Dispose(); } catch { }
        try { dev?.Dispose(); } catch { }

        if (!string.IsNullOrEmpty(savedRealCaptureId))
        {
            SetDefaultEndpointAllRoles(savedRealCaptureId);
            savedRealCaptureId = null;
        }
        if (hideCable)
        {
            SetVbCableEnabled(false);
        }
        AudioController.BumpDeviceEpoch();
    }

    /// <summary>Memasukkan frame Opus suara Mic HP (dari UDP PMM1 atau WS fallback) ke jitter buffer real-time.</summary>
    public static void PushVoiceOpus(
        int clientId,
        uint seq,
        byte[] opusData,
        int opusOff,
        int opusLen,
        bool muted,
        string mode,
        byte[]? redData = null,
        int redOff = 0,
        int redLen = 0)
    {
        VirtualMicMixer? m;
        bool modeChanged = false;
        lock (Gate)
        {
            if (!phoneMicActive || (ownerClientId >= 0 && ownerClientId != clientId)) return;
            m = mixer;
            lastPacketTick = Environment.TickCount64;
            if (activeMode != mode)
            {
                activeMode = mode;
                modeChanged = true;
            }
        }
        if (m != null)
        {
            if (redData != null && redLen > 0 && seq > 0)
                m.EnqueueOpus(seq - 1, redData, redOff, redLen, false);
            m.EnqueueOpus(seq, opusData, opusOff, opusLen, muted);
        }
        if (modeChanged) NotifyState();
    }

    /// <summary>Menyuntikkan klip Soundboard ke CABLE Input (berjalan bersamaan dengan suara Mic HP!).</summary>
    public static void PlaySoundClip(string path, float vol)
    {
        VirtualMicMixer? m;
        lock (Gate)
        {
            if (!((phoneMicActive && mixSoundWithMic) || standaloneSoundToMic)) return;
            m = mixer;
        }
        if (m == null)
        {
            var (ok, _) = EnsureCableActiveAndPipelineLocked(wantDefaultCapture: false);
            if (!ok) return;
            lock (Gate) m = mixer;
        }
        m?.PlaySoundClip(path, vol);
    }

    public static void StopSoundClip()
    {
        VirtualMicMixer? m;
        lock (Gate) m = mixer;
        m?.StopSoundClip();
    }

    // ---- Real-Time 48 kHz Stereo Float Mixer (Voice Jitter Buffer + Opus PLC + Soundboard Channel) ----
    sealed class VirtualMicMixer : ISampleProvider, IDisposable
    {
        const int Slots = 32;
        const int SlotMask = Slots - 1;

        sealed class Slot
        {
            public bool Valid;
            public uint Seq;
            public bool Muted;
            public int Len;
            public byte[] Data = new byte[512];
        }

        readonly object voiceGate = new();
        readonly Slot[] slots = new Slot[Slots];
        readonly OpusDecoder? decoder;
        readonly byte[] decInBuf = new byte[512];
        readonly short[] decPcm = new short[FrameSamples];
        readonly float[] voiceCarry = new float[FrameSamples];
        int carryPos = FrameSamples;
        bool hasSync;
        uint nextPlaySeq;
        uint highestSeq;
        int plcStreak;

        readonly object sbGate = new();
        IDisposable? sbReader;
        ISampleProvider? sbProvider;
        float[] sbTmp = new float[2048];
        bool disposed;

        public WaveFormat WaveFormat { get; } = WaveFormat.CreateIeeeFloatWaveFormat(MixRate, 2);

        public VirtualMicMixer()
        {
            for (int i = 0; i < Slots; i++) slots[i] = new Slot();
            try { decoder = OpusDecoder.Create(MixRate, 1); } catch { decoder = null; }
        }

        public void ResetVoice()
        {
            lock (voiceGate)
            {
                for (int i = 0; i < Slots; i++) slots[i].Valid = false;
                hasSync = false;
                carryPos = FrameSamples;
                plcStreak = 0;
            }
        }

        public void EnqueueOpus(uint seq, byte[] src, int off, int len, bool muted)
        {
            if (disposed || len < 0 || len > 512) return;
            lock (voiceGate)
            {
                if (!hasSync)
                {
                    hasSync = true;
                    nextPlaySeq = seq;
                    highestSeq = seq;
                }
                else
                {
                    int deltaNext = unchecked((int)(seq - nextPlaySeq));
                    if (deltaNext < -2) return; // terlalu terlambat
                    if (deltaNext > 24)
                    {
                        // Loncatan seq besar (mis. reconnect / jeda panjang): reset bersih!
                        for (int i = 0; i < Slots; i++) slots[i].Valid = false;
                        nextPlaySeq = seq;
                        highestSeq = seq;
                    }
                    else if (unchecked((int)(seq - highestSeq)) > 0)
                    {
                        highestSeq = seq;
                    }
                }

                var sl = slots[seq & SlotMask];
                if (sl.Valid && sl.Seq == seq) return; // sudah terisi (mis. dari paket normal atau RED)
                sl.Valid = true;
                sl.Seq = seq;
                sl.Muted = muted;
                sl.Len = len;
                if (len > 0) Buffer.BlockCopy(src, off, sl.Data, 0, len);
            }
        }

        public void PlaySoundClip(string path, float vol)
        {
            if (disposed) return;
            WaveStream? reader = null;
            try
            {
                try { reader = new AudioFileReader(path) { Volume = vol }; }
                catch { reader = new MediaFoundationReader(path); }

                ISampleProvider sp = reader.ToSampleProvider();
                if (reader is not AudioFileReader)
                    sp = new VolumeSampleProvider(sp) { Volume = vol };
                if (sp.WaveFormat.Channels == 1)
                    sp = new MonoToStereoSampleProvider(sp);
                if (sp.WaveFormat.SampleRate != MixRate)
                    sp = new WdlResamplingSampleProvider(sp, MixRate);

                IDisposable? old;
                lock (sbGate)
                {
                    old = sbReader;
                    sbReader = reader;
                    sbProvider = sp;
                }
                if (old != null) _ = Task.Run(() => { try { old.Dispose(); } catch { } });
            }
            catch
            {
                try { reader?.Dispose(); } catch { }
            }
        }

        public void StopSoundClip()
        {
            IDisposable? old;
            lock (sbGate)
            {
                old = sbReader;
                sbReader = null;
                sbProvider = null;
            }
            if (old != null) _ = Task.Run(() => { try { old.Dispose(); } catch { } });
        }

        void DecodeNextVoiceFrame()
        {
            byte[]? pkt = null;
            int pktLen = 0;
            bool muted = false;
            bool runPlc = false;

            lock (voiceGate)
            {
                if (!hasSync)
                {
                    Array.Clear(voiceCarry, 0, FrameSamples);
                    carryPos = 0;
                    return;
                }

                int queued = unchecked((int)(highestSeq - nextPlaySeq)) + 1;
                // Jaga latensi ketat: bila menumpuk > 5 frame (>100 ms), lompat halus ke 2 frame (40 ms)
                if (queued > 5)
                {
                    nextPlaySeq = unchecked(highestSeq - 1);
                }

                var sl = slots[nextPlaySeq & SlotMask];
                if (sl.Valid && sl.Seq == nextPlaySeq)
                {
                    sl.Valid = false;
                    nextPlaySeq++;
                    plcStreak = 0;
                    muted = sl.Muted;
                    pktLen = sl.Len;
                    if (!muted && pktLen > 0)
                    {
                        Buffer.BlockCopy(sl.Data, 0, decInBuf, 0, pktLen);
                        pkt = decInBuf;
                    }
                }
                else if (unchecked((int)(highestSeq - nextPlaySeq)) >= 1)
                {
                    // Paket hilang (paket lebih baru sudah datang): pulihkan lewat Opus PLC!
                    nextPlaySeq++;
                    plcStreak++;
                    runPlc = plcStreak <= 3;
                }
                else
                {
                    // Menunggu paket berikutnya (atau mic sedang diam/PTT dilepas)
                    plcStreak++;
                    runPlc = plcStreak == 1;
                    if (plcStreak > 12) hasSync = false;
                }
            }

            if (muted || decoder == null || (pkt == null && !runPlc))
            {
                Array.Clear(voiceCarry, 0, FrameSamples);
                carryPos = 0;
                return;
            }

            try
            {
                int n = pkt != null
                    ? decoder.Decode(pkt, 0, pktLen, decPcm, 0, FrameSamples, false)
                    : decoder.Decode(null!, 0, 0, decPcm, 0, FrameSamples, false);
                if (n > 0)
                {
                    int lim = Math.Min(n, FrameSamples);
                    for (int i = 0; i < lim; i++) voiceCarry[i] = decPcm[i] / 32768f;
                    if (lim < FrameSamples) Array.Clear(voiceCarry, lim, FrameSamples - lim);
                }
                else
                {
                    Array.Clear(voiceCarry, 0, FrameSamples);
                }
            }
            catch
            {
                Array.Clear(voiceCarry, 0, FrameSamples);
            }
            carryPos = 0;
        }

        public int Read(float[] buffer, int offset, int count)
        {
            // 1. Isi suara Mic HP (mono -> stereo)
            int frames = count / 2;
            int outIdx = offset;
            for (int f = 0; f < frames; f++)
            {
                if (carryPos >= FrameSamples) DecodeNextVoiceFrame();
                float v = voiceCarry[carryPos++];
                buffer[outIdx++] = v;
                buffer[outIdx++] = v;
            }
            if ((count & 1) != 0) buffer[outIdx] = 0f;

            // 2. Campur klip Soundboard jika sedang diputar (terkunci sbGate agar tidak pernah balapan dengan Dispose)
            int sbRead = 0;
            IDisposable? finished = null;
            lock (sbGate)
            {
                var sp = sbProvider;
                if (sp != null)
                {
                    if (sbTmp.Length < count) sbTmp = new float[count];
                    try { sbRead = sp.Read(sbTmp, 0, count); }
                    catch { sbRead = 0; }

                    if (sbRead < count)
                    {
                        finished = sbReader;
                        sbReader = null;
                        sbProvider = null;
                    }
                }
            }
            if (sbRead > 0)
            {
                for (int i = 0; i < sbRead; i++)
                {
                    float mixed = buffer[offset + i] + sbTmp[i];
                    // Soft peak limiter agar suara Mic + Soundboard keras tidak pernah clipping
                    if (mixed > 0.92f || mixed < -0.92f)
                        mixed = MathF.Tanh(mixed);
                    buffer[offset + i] = mixed;
                }
            }
            if (finished != null) _ = Task.Run(() => { try { finished.Dispose(); } catch { } });

            return count;
        }

        public void Dispose()
        {
            disposed = true;
            StopSoundClip();
            ResetVoice();
        }
    }
}
