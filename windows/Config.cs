using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Text.Json;

namespace PCRemote;

sealed class Device
{
    public string Id { get; set; } = "";
    public string Name { get; set; } = "";
    public string Hash { get; set; } = "";      // SHA-256 dari token; token asli hanya ada di HP
    public DateTime PairedAt { get; set; }
    public DateTime LastSeen { get; set; }
}

sealed class Config
{
    public string ServerId { get; set; } = Guid.NewGuid().ToString("N");
    public string Name { get; set; } = Environment.MachineName;
    public List<Device> Devices { get; set; } = new();

    readonly object gate = new();

    static int migrated;

    public static string Dir
    {
        get
        {
            var appData = Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData);
            var d = Path.Combine(appData, "AllDeck");
            Directory.CreateDirectory(d);
            if (Interlocked.Exchange(ref migrated, 1) == 0)
                MigrateLegacyDir(Path.Combine(appData, "PCRemote"), d);
            return d;
        }
    }

    static void MigrateLegacyDir(string oldDir, string newDir)
    {
        try
        {
            if (!Directory.Exists(oldDir)) return;
            foreach (var name in new[] { "config.json", "server.pfx", "installed_drivers.json" })
            {
                var src = Path.Combine(oldDir, name);
                var dst = Path.Combine(newDir, name);
                if (File.Exists(src) && !File.Exists(dst))
                {
                    try { File.Copy(src, dst, overwrite: false); } catch { }
                }
            }
            var oldSounds = Path.Combine(oldDir, "sounds");
            var newSounds = Path.Combine(newDir, "sounds");
            if (Directory.Exists(oldSounds))
            {
                Directory.CreateDirectory(newSounds);
                foreach (var src in Directory.EnumerateFiles(oldSounds))
                {
                    var dst = Path.Combine(newSounds, Path.GetFileName(src));
                    if (!File.Exists(dst))
                    {
                        try { File.Copy(src, dst, overwrite: false); } catch { }
                    }
                }
            }
        }
        catch { }
    }

    static string FilePath => Path.Combine(Dir, "config.json");

    public static Config Load()
    {
        try
        {
            if (File.Exists(FilePath))
            {
                var c = JsonSerializer.Deserialize<Config>(File.ReadAllText(FilePath));
                if (c != null) return c;
            }
        }
        catch { }
        var n = new Config();
        n.Save();
        return n;
    }

    public void Save()
    {
        lock (gate)
        {
            try
            {
                var tmp = FilePath + ".tmp";
                File.WriteAllText(tmp, JsonSerializer.Serialize(this, new JsonSerializerOptions { WriteIndented = true }));
                File.Move(tmp, FilePath, true);
            }
            catch { }
        }
    }

    static string HashToken(string token) => Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(token)));

    static string Clean(string? s)
    {
        s = new string((s ?? "").Where(ch => !char.IsControl(ch)).ToArray()).Trim();
        if (s.Length > 40) s = s[..40];
        return s.Length == 0 ? "Android" : s;
    }

    public Device? Find(string? id)
    {
        lock (gate) return string.IsNullOrEmpty(id) ? null : Devices.FirstOrDefault(d => d.Id == id);
    }

    public List<Device> Snapshot()
    {
        lock (gate) return Devices.ToList();
    }

    public bool Verify(Device d, string? token)
    {
        if (string.IsNullOrEmpty(token) || token.Length > 256) return false;
        var a = Encoding.ASCII.GetBytes(HashToken(token));
        var b = Encoding.ASCII.GetBytes(d.Hash);
        return a.Length == b.Length && CryptographicOperations.FixedTimeEquals(a, b);
    }

    /// <summary>Daftarkan perangkat baru, kembalikan token acak 256-bit (hanya dikirim sekali ke HP).</summary>
    public string AddDevice(string id, string? name)
    {
        var token = Convert.ToBase64String(RandomNumberGenerator.GetBytes(32))
            .Replace('+', '-').Replace('/', '_').TrimEnd('=');
        lock (gate)
        {
            Devices.RemoveAll(x => x.Id == id);
            Devices.Add(new Device { Id = id, Name = Clean(name), Hash = HashToken(token), PairedAt = DateTime.Now, LastSeen = DateTime.Now });
        }
        Save();
        return token;
    }

    public void Touch(Device d)
    {
        d.LastSeen = DateTime.Now;
        Save();
    }

    public void Remove(string id)
    {
        lock (gate) Devices.RemoveAll(x => x.Id == id);
        Save();
    }
}

/// <summary>PIN 6 digit sekali pakai + pembatasan percobaan (lockout bertambah dua kali lipat).</summary>
sealed class PinGuard
{
    readonly object gate = new();
    string pin = "";
    int fails, lockouts;
    DateTime lockedUntil = DateTime.MinValue;
    DateTime created = DateTime.UtcNow;

    public event Action? Changed;

    public PinGuard() => Regenerate();

    public string Pin { get { lock (gate) return pin; } }

    public void Regenerate()
    {
        lock (gate)
        {
            pin = RandomNumberGenerator.GetInt32(0, 1_000_000).ToString("D6");
            fails = 0;
            created = DateTime.UtcNow;
        }
        Changed?.Invoke();
    }

    public void RegenerateIfOld(TimeSpan age)
    {
        bool old;
        lock (gate) old = DateTime.UtcNow - created > age;
        if (old) Regenerate();
    }

    public (bool Ok, int RetrySec) Check(string? input)
    {
        bool ok, regen = false;
        int retry = 0;
        lock (gate)
        {
            var now = DateTime.UtcNow;
            if (now < lockedUntil) return (false, (int)Math.Ceiling((lockedUntil - now).TotalSeconds));
            var a = Encoding.UTF8.GetBytes(pin);
            var b = Encoding.UTF8.GetBytes(input ?? "");
            ok = a.Length == b.Length && CryptographicOperations.FixedTimeEquals(a, b);
            if (ok) lockouts = 0;
            else if (++fails >= 5)
            {
                lockouts++;
                retry = (int)Math.Min(900, 30 * Math.Pow(2, lockouts - 1));
                lockedUntil = now.AddSeconds(retry);
                regen = true;
            }
        }
        if (regen) Regenerate();
        return (ok, retry);
    }
}

/// <summary>Sertifikat TLS self-signed dibuat sekali; HP mengunci (pin) sidik jarinya saat pairing.</summary>
static class Tls
{
    public static X509Certificate2 LoadOrCreate()
    {
        var path = Path.Combine(Config.Dir, "server.pfx");
        try
        {
            if (File.Exists(path))
            {
                var c = new X509Certificate2(path, (string?)null, X509KeyStorageFlags.UserKeySet);
                if (c.HasPrivateKey && c.NotAfter > DateTime.Now.AddDays(30)) return c;
            }
        }
        catch { }

        using var rsa = RSA.Create(2048);
        var req = new CertificateRequest("CN=AllDeck", rsa, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
        req.CertificateExtensions.Add(new X509KeyUsageExtension(
            X509KeyUsageFlags.DigitalSignature | X509KeyUsageFlags.KeyEncipherment, true));
        req.CertificateExtensions.Add(new X509EnhancedKeyUsageExtension(
            new OidCollection { new Oid("1.3.6.1.5.5.7.3.1") }, false));
        using var self = req.CreateSelfSigned(DateTimeOffset.UtcNow.AddDays(-1), DateTimeOffset.UtcNow.AddYears(30));
        var pfx = self.Export(X509ContentType.Pfx);
        try { File.WriteAllBytes(path, pfx); } catch { }
        // Re-import agar kunci privat bisa dipakai SChannel (kunci "ephemeral" gagal di Windows).
        return new X509Certificate2(pfx, (string?)null, X509KeyStorageFlags.UserKeySet);
    }
}
