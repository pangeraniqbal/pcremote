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

    public static ushort Resolve(string? key)
    {
        if (string.IsNullOrEmpty(key)) return 0;
        if (Named.TryGetValue(key, out var n)) return n;
        if (key.Length >= 2 && (key[0] == 'F' || key[0] == 'f')
            && int.TryParse(key.AsSpan(1), out int f) && f is >= 1 and <= 24)
            return (ushort)(0x6F + f);
        if (key.Length == 1)
        {
            char c = key[0];
            if (c is >= 'a' and <= 'z') return (ushort)(c - 32);
            if (c is (>= 'A' and <= 'Z') or (>= '0' and <= '9')) return c;
            short r = VkKeyScanW(c);
            if (r != -1) return (ushort)(r & 0xFF);
        }
        return 0;
    }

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

    /// <summary>Tekan kombinasi (mis. Ctrl+Shift+S) dalam satu batch SendInput.</summary>
    public static bool Combo(IEnumerable<string>? mods, string? key)
    {
        ushort vk = Resolve(key);
        if (vk == 0) return false;
        var down = new List<ushort>();
        if (mods != null)
            foreach (var m in mods)
                if (Mods.TryGetValue(m, out var mv) && !down.Contains(mv)) down.Add(mv);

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
    public static void Move(int dx, int dy)
    {
        if (dx == 0 && dy == 0) return;
        if (GetCursorPos(out var p)) SetCursorPos(p.X + dx, p.Y + dy);
    }

    public static void Button(string? b, string? s)
    {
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
