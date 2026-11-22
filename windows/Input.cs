using System.Runtime.InteropServices;
using static PCRemote.Native;

namespace PCRemote;

/// <summary>Semua input keyboard & mouse ke Windows lewat SendInput.</summary>
static class Input
{
    static readonly int Size = Marshal.SizeOf<INPUT>();

    static readonly Dictionary<string, ushort> Mods = new(StringComparer.OrdinalIgnoreCase)
    { ["ctrl"] = 0xA2, ["alt"] = 0xA4, ["shift"] = 0xA0, ["win"] = 0x5B };

    static readonly Dictionary<string, ushort> Named = new(StringComparer.OrdinalIgnoreCase)
    {
        ["Enter"] = 0x0D, ["Esc"] = 0x1B, ["Escape"] = 0x1B, ["Tab"] = 0x09, ["Space"] = 0x20,
        ["Backspace"] = 0x08, ["Delete"] = 0x2E, ["Insert"] = 0x2D,
        ["Home"] = 0x24, ["End"] = 0x23, ["PageUp"] = 0x21, ["PageDown"] = 0x22,
        ["Left"] = 0x25, ["Up"] = 0x26, ["Right"] = 0x27, ["Down"] = 0x28,
        ["PrintScreen"] = 0x2C,
        ["VolumeMute"] = 0xAD, ["VolumeDown"] = 0xAE, ["VolumeUp"] = 0xAF,
        ["MediaNext"] = 0xB0, ["MediaPrev"] = 0xB1, ["MediaStop"] = 0xB2, ["MediaPlayPause"] = 0xB3,
    };

    // Tombol "extended" harus diberi flag agar Shift+Panah, Win, dll. bekerja benar.
    static readonly HashSet<ushort> Extended = new()
    { 0x21, 0x22, 0x23, 0x24, 0x25, 0x26, 0x27, 0x28, 0x2C, 0x2D, 0x2E, 0x5B, 0x5C, 0xA3, 0xA5 };

    static bool ResolveKey(string? key, out ushort vk, out byte extraMods)
    {
        vk = 0; extraMods = 0;
        if (string.IsNullOrEmpty(key)) return false;
        if (Named.TryGetValue(key, out var n)) { vk = n; return true; }
        if (key.Length >= 2 && (key[0] == 'F' || key[0] == 'f')
            && int.TryParse(key.AsSpan(1), out int f) && f is >= 1 and <= 24)
        {
            vk = (ushort)(0x6F + f);
            return true;
        }
        if (key.Length == 1)
        {
            char c = key[0];
            if (c is >= 'a' and <= 'z') { vk = (ushort)(c - 32); return true; }
            if (c is (>= 'A' and <= 'Z') or (>= '0' and <= '9')) { vk = c; return true; }
            short r = VkKeyScanW(c);
            if (r != -1)
            {
                vk = (ushort)(r & 0xFF);
                extraMods = (byte)((r >> 8) & 0xFF);
                return true;
            }
        }
        return false;
    }

    public static ushort Resolve(string? key) => ResolveKey(key, out var vk, out _) ? vk : (ushort)0;

    static INPUT K(ushort vk, bool up)
    {
        uint flags = (up ? KEYEVENTF_KEYUP : 0u) | (Extended.Contains(vk) ? KEYEVENTF_EXTENDEDKEY : 0u);
        return new INPUT
        {
            type = INPUT_KEYBOARD,
            u = new InputUnion { ki = new KEYBDINPUT { wVk = vk, wScan = (ushort)MapVirtualKeyW(vk, 0), dwFlags = flags } }
        };
    }

    static INPUT U(char ch, bool up) => new()
    {
        type = INPUT_KEYBOARD,
        u = new InputUnion { ki = new KEYBDINPUT { wVk = 0, wScan = ch, dwFlags = KEYEVENTF_UNICODE | (up ? KEYEVENTF_KEYUP : 0u) } }
    };

    static INPUT M(uint flags, int dx = 0, int dy = 0, int data = 0) => new()
    {
        type = INPUT_MOUSE,
        u = new InputUnion { mi = new MOUSEINPUT { dx = dx, dy = dy, mouseData = unchecked((uint)data), dwFlags = flags } }
    };

    static void Send(List<INPUT> l)
    {
        if (l.Count > 0) SendInput((uint)l.Count, l.ToArray(), Size);
    }

    /// <summary>Tekan kombinasi (mis. Ctrl+Shift+S, Ctrl+/, Alt+Tab) dalam satu batch SendInput.</summary>
    public static bool Combo(IEnumerable<string>? mods, string? key)
    {
        var down = new List<ushort>();
        if (mods != null)
            foreach (var m in mods)
                if (Mods.TryGetValue(m, out var mv) && !down.Contains(mv)) down.Add(mv);

        // Windows 10/11 memblokir Alt+Tab via SendInput tanpa UIAccess -> tangani langsung lewat Win32.
        if (string.Equals(key, "Tab", StringComparison.OrdinalIgnoreCase))
        {
            if (down.Count == 1 && down[0] == 0xA4) { WindowControl.Switch(false); return true; }
            if (down.Count == 2 && down.Contains(0xA4) && down.Contains(0xA0)) { WindowControl.Switch(true); return true; }
        }

        if (!ResolveKey(key, out ushort vk, out byte extra))
        {
            if (down.Count == 0 && key is { Length: 1 })
            {
                Send(new List<INPUT> { U(key[0], false), U(key[0], true) });
                return true;
            }
            return false;
        }

        if ((extra & 1) != 0 && !down.Contains(0xA0)) down.Add(0xA0);
        if ((extra & 2) != 0 && !down.Contains(0xA2)) down.Add(0xA2);
        if ((extra & 4) != 0 && !down.Contains(0xA4)) down.Add(0xA4);

        var l = new List<INPUT>();
        foreach (var m in down) l.Add(K(m, false));
        l.Add(K(vk, false));
        l.Add(K(vk, true));
        for (int i = down.Count - 1; i >= 0; i--) l.Add(K(down[i], true));
        Send(l);
        return true;
    }

    /// <summary>Hapus <paramref name="del"/> karakter lalu ketik teks (Unicode, aman untuk semua layout).</summary>
    public static void Type(int del, string? ins)
    {
        var l = new List<INPUT>();
        del = Math.Clamp(del, 0, 200);
        for (int i = 0; i < del; i++) { l.Add(K(0x08, false)); l.Add(K(0x08, true)); }
        if (!string.IsNullOrEmpty(ins))
        {
            if (ins.Length > 2000) ins = ins[..2000];
            foreach (char c in ins)
            {
                if (c == '\n') { l.Add(K(0x0D, false)); l.Add(K(0x0D, true)); }
                else if (c == '\r') continue;
                else if (c == '\t') { l.Add(K(0x09, false)); l.Add(K(0x09, true)); }
                else { l.Add(U(c, false)); l.Add(U(c, true)); }
            }
        }
        Send(l);
    }

    // ---- Mouse ----
    static readonly object MoveGate = new();
    static double remX, remY;
    static bool moveRunning;

    static void RawMove(int dx, int dy)
    {
        if (dx == 0 && dy == 0) return;
        var inp = new[] { M(MOUSEEVENTF_MOVE, dx, dy) };
        if (SendInput(1, inp, Size) == 0 && GetCursorPos(out var p))
            SetCursorPos(p.X + dx, p.Y + dy);
    }

    static void FlushMove()
    {
        int ix, iy;
        lock (MoveGate)
        {
            ix = (int)Math.Round(remX);
            iy = (int)Math.Round(remY);
            remX = 0;
            remY = 0;
        }
        RawMove(ix, iy);
    }

    public static void Move(int dx, int dy)
    {
        if (dx == 0 && dy == 0) return;
        int stepX, stepY;
        bool startWorker = false;
        lock (MoveGate)
        {
            remX += dx;
            remY += dy;
            // Langkah pertama langsung dieksekusi saat paket tiba (0 ms latensi tambahan),
            // sisanya dihaluskan oleh worker 250 Hz di sela paket Wi-Fi.
            if (Math.Abs(remX) <= 2.0 && Math.Abs(remY) <= 2.0)
            {
                stepX = (int)Math.Round(remX);
                stepY = (int)Math.Round(remY);
            }
            else
            {
                stepX = (int)Math.Round(remX * 0.5);
                stepY = (int)Math.Round(remY * 0.5);
            }
            remX -= stepX;
            remY -= stepY;

            if ((Math.Abs(remX) >= 0.5 || Math.Abs(remY) >= 0.5) && !moveRunning)
            {
                moveRunning = true;
                startWorker = true;
            }
        }
        RawMove(stepX, stepY);
        if (startWorker) _ = Task.Run(SmoothMoveLoop);
    }

    static async Task SmoothMoveLoop()
    {
        while (true)
        {
            await Task.Delay(3);
            int sx, sy;
            lock (MoveGate)
            {
                if (Math.Abs(remX) < 0.5 && Math.Abs(remY) < 0.5)
                {
                    remX = 0;
                    remY = 0;
                    moveRunning = false;
                    return;
                }
                if (Math.Abs(remX) <= 2.0 && Math.Abs(remY) <= 2.0)
                {
                    sx = (int)Math.Round(remX);
                    sy = (int)Math.Round(remY);
                }
                else
                {
                    sx = (int)Math.Round(remX * 0.55);
                    sy = (int)Math.Round(remY * 0.55);
                }
                remX -= sx;
                remY -= sy;
            }
            RawMove(sx, sy);
        }
    }

    public static void Button(string? b, string? s)
    {
        FlushMove();
        uint down, up;
        switch (b)
        {
            case "right": down = MOUSEEVENTF_RIGHTDOWN; up = MOUSEEVENTF_RIGHTUP; break;
            case "middle": down = MOUSEEVENTF_MIDDLEDOWN; up = MOUSEEVENTF_MIDDLEUP; break;
            default: down = MOUSEEVENTF_LEFTDOWN; up = MOUSEEVENTF_LEFTUP; break;
        }
        var l = new List<INPUT>();
        if (s == "down") l.Add(M(down));
        else if (s == "up") l.Add(M(up));
        else { l.Add(M(down)); l.Add(M(up)); }
        Send(l);
    }

    public static void Scroll(int dx, int dy)
    {
        var l = new List<INPUT>();
        if (dy != 0) l.Add(M(MOUSEEVENTF_WHEEL, data: dy));
        if (dx != 0) l.Add(M(MOUSEEVENTF_HWHEEL, data: dx));
        Send(l);
    }
}
