use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use base64::Engine;
use chrono::{DateTime, Local, NaiveDateTime, TimeZone};
use parking_lot::Mutex;
use rand::RngCore;
use serde::{Deserialize, Deserializer, Serialize};
use sha2::{Digest, Sha256};
use subtle::ConstantTimeEq;

use windows::core::{PCWSTR, PWSTR};
use windows::Win32::Foundation::SYSTEMTIME;
use windows::Win32::Security::Cryptography::{
    CertAddCertificateContextToStore, CertCloseStore, CertCreateSelfSignCertificate,
    CertEnumCertificatesInStore, CertFreeCertificateContext, CertOpenStore, CertStrToNameW,
    CryptAcquireContextW, CryptDestroyKey, CryptGenKey, CryptReleaseContext, PFXExportCertStoreEx,
    PFXImportCertStore, ALG_ID, AT_KEYEXCHANGE, CERT_CREATE_SELFSIGN_FLAGS, CERT_OPEN_STORE_FLAGS,
    CERT_QUERY_ENCODING_TYPE, CERT_STORE_ADD_REPLACE_EXISTING, CERT_STORE_PROV_MEMORY,
    CERT_X500_NAME_STR, CRYPT_ALGORITHM_IDENTIFIER, CRYPT_DELETEKEYSET, CRYPT_EXPORTABLE,
    CRYPT_INTEGER_BLOB, CRYPT_KEY_FLAGS, CRYPT_KEY_PROV_INFO, CRYPT_NEWKEYSET, EXPORT_PRIVATE_KEYS,
    HCRYPTPROV_OR_NCRYPT_KEY_HANDLE, PKCS12_NO_PERSIST_KEY, PROV_RSA_AES, X509_ASN_ENCODING,
};

fn deserialize_datetime_local<'de, D>(deserializer: D) -> Result<DateTime<Local>, D::Error>
where
    D: Deserializer<'de>,
{
    let opt = Option::<String>::deserialize(deserializer)?;
    let Some(raw) = opt else {
        return Ok(Local::now());
    };
    let s = raw.trim();
    if let Ok(dt) = DateTime::parse_from_rfc3339(s) {
        return Ok(dt.with_timezone(&Local));
    }
    for fmt in [
        "%Y-%m-%dT%H:%M:%S%.f",
        "%Y-%m-%dT%H:%M:%S",
        "%Y-%m-%d %H:%M:%S%.f",
        "%Y-%m-%d %H:%M:%S",
    ] {
        if let Ok(naive) = NaiveDateTime::parse_from_str(s, fmt) {
            if let Some(local) = Local.from_local_datetime(&naive).earliest() {
                return Ok(local);
            }
        }
    }
    Ok(Local::now())
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "PascalCase")]
pub struct Device {
    #[serde(default)]
    pub id: String,
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub hash: String,
    #[serde(default = "Local::now", deserialize_with = "deserialize_datetime_local")]
    pub paired_at: DateTime<Local>,
    #[serde(default = "Local::now", deserialize_with = "deserialize_datetime_local")]
    pub last_seen: DateTime<Local>,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "PascalCase")]
struct ConfigData {
    #[serde(default = "gen_server_id")]
    server_id: String,
    #[serde(default = "default_machine_name")]
    name: String,
    #[serde(default)]
    devices: Vec<Device>,
}

fn gen_server_id() -> String {
    let mut b = [0u8; 16];
    rand::rngs::OsRng.fill_bytes(&mut b);
    hex::encode(b)
}

fn default_machine_name() -> String {
    std::env::var("COMPUTERNAME")
        .ok()
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(|| "Windows-PC".to_string())
}

static MIGRATED: AtomicBool = AtomicBool::new(false);

pub fn app_data_dir() -> PathBuf {
    let base = std::env::var_os("APPDATA")
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from("."));
    let dir = base.join("AllDeck");
    let _ = fs::create_dir_all(&dir);
    if !MIGRATED.swap(true, Ordering::AcqRel) {
        let old = base.join("PCRemote");
        migrate_legacy_dir(&old, &dir);
    }
    dir
}

pub fn program_data_dir() -> PathBuf {
    let base = std::env::var_os("ProgramData")
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from(r"C:\ProgramData"));
    let dir = base.join("AllDeck");
    let _ = fs::create_dir_all(&dir);
    dir
}

fn migrate_legacy_dir(old_dir: &Path, new_dir: &Path) {
    if !old_dir.exists() {
        return;
    }
    for name in ["config.json", "server.pfx", "installed_drivers.json"] {
        let src = old_dir.join(name);
        let dst = new_dir.join(name);
        if src.exists() && !dst.exists() {
            let _ = fs::copy(&src, &dst);
        }
    }
    let old_sounds = old_dir.join("sounds");
    let new_sounds = new_dir.join("sounds");
    if old_sounds.is_dir() {
        let _ = fs::create_dir_all(&new_sounds);
        if let Ok(entries) = fs::read_dir(&old_sounds) {
            for e in entries.flatten() {
                let src = e.path();
                if src.is_file() {
                    if let Some(fname) = src.file_name() {
                        let dst = new_sounds.join(fname);
                        if !dst.exists() {
                            let _ = fs::copy(&src, &dst);
                        }
                    }
                }
            }
        }
    }
}

pub struct Config {
    inner: Mutex<ConfigData>,
    file_path: PathBuf,
}

impl Config {
    pub fn load() -> Arc<Self> {
        let file_path = app_data_dir().join("config.json");
        let data = fs::read_to_string(&file_path)
            .ok()
            .and_then(|txt| serde_json::from_str::<ConfigData>(&txt).ok())
            .unwrap_or_else(|| ConfigData {
                server_id: gen_server_id(),
                name: default_machine_name(),
                devices: Vec::new(),
            });
        let cfg = Arc::new(Self {
            inner: Mutex::new(data),
            file_path,
        });
        if !cfg.file_path.exists() {
            cfg.save();
        }
        cfg
    }

    pub fn server_id(&self) -> String {
        self.inner.lock().server_id.clone()
    }

    pub fn name(&self) -> String {
        self.inner.lock().name.clone()
    }

    pub fn save(&self) {
        let snap = self.inner.lock().clone();
        if let Ok(json) = serde_json::to_string_pretty(&snap) {
            let tmp = self.file_path.with_extension("json.tmp");
            if fs::write(&tmp, json).is_ok() {
                let _ = fs::rename(&tmp, &self.file_path);
            }
        }
    }

    fn hash_token(token: &str) -> String {
        let digest = Sha256::digest(token.as_bytes());
        hex::encode_upper(digest)
    }

    fn clean_name(name: Option<&str>) -> String {
        let s: String = name
            .unwrap_or("")
            .chars()
            .filter(|c| !c.is_control())
            .collect();
        let trimmed = s.trim();
        let out: String = trimmed.chars().take(40).collect();
        if out.is_empty() {
            "Android".to_string()
        } else {
            out
        }
    }

    pub fn find(&self, id: Option<&str>) -> Option<Device> {
        let id = id?.trim();
        if id.is_empty() {
            return None;
        }
        self.inner
            .lock()
            .devices
            .iter()
            .find(|d| d.id == id)
            .cloned()
    }

    pub fn snapshot(&self) -> Vec<Device> {
        self.inner.lock().devices.clone()
    }

    pub fn verify(&self, dev: &Device, token: Option<&str>) -> bool {
        let Some(tok) = token else { return false };
        if tok.is_empty() || tok.len() > 256 {
            return false;
        }
        let a = Self::hash_token(tok);
        let b = dev.hash.as_bytes();
        a.len() == b.len() && bool::from(a.as_bytes().ct_eq(b))
    }

    pub fn add_device(&self, id: &str, name: Option<&str>) -> String {
        let mut raw = [0u8; 32];
        rand::rngs::OsRng.fill_bytes(&mut raw);
        let token = URL_SAFE_NO_PAD.encode(raw);
        let now = Local::now();
        {
            let mut g = self.inner.lock();
            g.devices.retain(|x| x.id != id);
            g.devices.push(Device {
                id: id.to_string(),
                name: Self::clean_name(name),
                hash: Self::hash_token(&token),
                paired_at: now,
                last_seen: now,
            });
        }
        self.save();
        token
    }

    pub fn touch(&self, id: &str) {
        {
            let mut g = self.inner.lock();
            if let Some(d) = g.devices.iter_mut().find(|x| x.id == id) {
                d.last_seen = Local::now();
            }
        }
        self.save();
    }

    pub fn remove(&self, id: &str) {
        {
            let mut g = self.inner.lock();
            g.devices.retain(|x| x.id != id);
        }
        self.save();
    }
}

/// 6-digit single-use pairing PIN with exponential brute-force lockout.
pub struct PinGuard {
    inner: Mutex<PinState>,
    on_changed: Mutex<Option<Arc<dyn Fn() + Send + Sync>>>,
}

struct PinState {
    pin: String,
    fails: u32,
    lockouts: u32,
    locked_until: Option<Instant>,
    created: Instant,
}

impl PinGuard {
    pub fn new() -> Arc<Self> {
        let g = Arc::new(Self {
            inner: Mutex::new(PinState {
                pin: gen_pin(),
                fails: 0,
                lockouts: 0,
                locked_until: None,
                created: Instant::now(),
            }),
            on_changed: Mutex::new(None),
        });
        g
    }

    pub fn set_on_changed(&self, cb: Arc<dyn Fn() + Send + Sync>) {
        *self.on_changed.lock() = Some(cb);
    }

    fn notify(&self) {
        if let Some(cb) = self.on_changed.lock().clone() {
            cb();
        }
    }

    pub fn pin(&self) -> String {
        self.inner.lock().pin.clone()
    }

    pub fn regenerate(&self) {
        {
            let mut g = self.inner.lock();
            g.pin = gen_pin();
            g.fails = 0;
            g.created = Instant::now();
        }
        self.notify();
    }

    pub fn regenerate_if_old(&self, age: Duration) {
        let is_old = self.inner.lock().created.elapsed() > age;
        if is_old {
            self.regenerate();
        }
    }

    pub fn check(&self, input: Option<&str>) -> (bool, i32) {
        let mut regen = false;
        let result = {
            let mut g = self.inner.lock();
            let now = Instant::now();
            if let Some(until) = g.locked_until {
                if now < until {
                    let rem = (until - now).as_secs_f64().ceil() as i32;
                    return (false, rem.max(1));
                }
            }
            let inp = input.unwrap_or("").as_bytes();
            let pin_b = g.pin.as_bytes();
            let ok = inp.len() == pin_b.len() && bool::from(inp.ct_eq(pin_b));
            if ok {
                g.lockouts = 0;
                (true, 0)
            } else {
                g.fails += 1;
                if g.fails >= 5 {
                    g.lockouts += 1;
                    let retry = (30.0 * 2.0_f64.powi((g.lockouts - 1) as i32)).min(900.0) as i32;
                    g.locked_until = Some(now + Duration::from_secs(retry as u64));
                    regen = true;
                    (false, retry)
                } else {
                    (false, 0)
                }
            }
        };
        if regen {
            self.regenerate();
        }
        result
    }
}

fn gen_pin() -> String {
    let mut b = [0u8; 4];
    rand::rngs::OsRng.fill_bytes(&mut b);
    let v = u32::from_le_bytes(b) % 1_000_000;
    format!("{v:06}")
}

/// Native Windows SChannel TLS identity loaded from (or created as) `%AppData%\AllDeck\server.pfx`.
/// Preserves the exact SHA-256 certificate fingerprint across C# -> Rust migration (zero re-pairing!).
pub struct TlsCert {
    pub fingerprint: String,
    pub pfx_bytes: Vec<u8>,
}

impl TlsCert {
    pub fn load_or_create() -> Result<Self, String> {
        let path = app_data_dir().join("server.pfx");
        if let Ok(pfx) = fs::read(&path) {
            if let Ok(cert) = Self::from_pfx_bytes(pfx, true) {
                return Ok(cert);
            }
        }

        let pfx = generate_self_signed_pfx_win32()?;
        let _ = fs::write(&path, &pfx);
        Self::from_pfx_bytes(pfx, false)
    }

    fn from_pfx_bytes(pfx_bytes: Vec<u8>, check_expiry: bool) -> Result<Self, String> {
        let (fingerprint, valid) = inspect_pfx_win32(&pfx_bytes)?;
        if check_expiry && !valid {
            return Err("Existing certificate expired or expiring within 30 days".into());
        }
        // Validate SChannel can import this PFX now
        let _ = native_tls::Identity::from_pkcs12(&pfx_bytes, "")
            .map_err(|e| format!("native_tls Identity::from_pkcs12 failed: {e}"))?;
        Ok(Self {
            fingerprint,
            pfx_bytes,
        })
    }

    pub fn make_acceptor(&self) -> Result<tokio_native_tls::TlsAcceptor, String> {
        let id = native_tls::Identity::from_pkcs12(&self.pfx_bytes, "")
            .map_err(|e| format!("re-create Identity failed: {e}"))?;
        let acc = native_tls::TlsAcceptor::builder(id)
            .min_protocol_version(Some(native_tls::Protocol::Tlsv12))
            .build()
            .map_err(|e| format!("TlsAcceptor::build failed: {e}"))?;
        Ok(tokio_native_tls::TlsAcceptor::from(acc))
    }
}

fn inspect_pfx_win32(pfx: &[u8]) -> Result<(String, bool), String> {
    if pfx.is_empty() {
        return Err("Empty PFX".into());
    }
    unsafe {
        let mut blob = CRYPT_INTEGER_BLOB {
            cbData: pfx.len() as u32,
            pbData: pfx.as_ptr() as *mut u8,
        };
        let empty_w = [0u16];
        let store = PFXImportCertStore(&mut blob, PCWSTR(empty_w.as_ptr()), PKCS12_NO_PERSIST_KEY)
            .or_else(|_| PFXImportCertStore(&mut blob, PCWSTR::null(), PKCS12_NO_PERSIST_KEY))
            .map_err(|e| format!("PFXImportCertStore failed: {e}"))?;

        let ctx = CertEnumCertificatesInStore(store, None);
        if ctx.is_null() {
            let _ = CertCloseStore(store, 0);
            return Err("No certificate in PFX".into());
        }

        let der = std::slice::from_raw_parts((*ctx).pbCertEncoded, (*ctx).cbCertEncoded as usize);
        let fp = hex::encode(Sha256::digest(der));

        let mut valid = true;
        if !(*ctx).pCertInfo.is_null() {
            let not_after = (*(*ctx).pCertInfo).NotAfter;
            let na_ticks = ((not_after.dwHighDateTime as u64) << 32) | (not_after.dwLowDateTime as u64);
            // Current Windows FILETIME (100ns ticks since 1601-01-01)
            let now_unix = std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap_or_default()
                .as_secs();
            let now_ft = (now_unix + 11_644_473_600) * 10_000_000;
            let thirty_days = 30u64 * 86_400 * 10_000_000;
            valid = na_ticks > now_ft.saturating_add(thirty_days);
        }

        let _ = CertFreeCertificateContext(Some(ctx));
        let _ = CertCloseStore(store, 0);
        Ok((fp, valid))
    }
}

fn generate_self_signed_pfx_win32() -> Result<Vec<u8>, String> {
    unsafe {
        // Unique temporary container name in Microsoft Enhanced RSA and AES Cryptographic Provider
        let mut rand_id = [0u8; 8];
        rand::rngs::OsRng.fill_bytes(&mut rand_id);
        let cont_name = format!("AllDeckTls_{}", hex::encode(rand_id));
        let cont_w: Vec<u16> = cont_name.encode_utf16().chain(std::iter::once(0)).collect();
        let prov_w: Vec<u16> = "Microsoft Enhanced RSA and AES Cryptographic Provider"
            .encode_utf16()
            .chain(std::iter::once(0))
            .collect();

        let mut hprov: usize = 0;
        CryptAcquireContextW(
            &mut hprov,
            PCWSTR(cont_w.as_ptr()),
            PCWSTR(prov_w.as_ptr()),
            PROV_RSA_AES,
            CRYPT_NEWKEYSET,
        )
        .map_err(|e| format!("CryptAcquireContextW failed: {e}"))?;

        let mut hkey: usize = 0;
        // RSA 2048-bit exportable exchange key
        let gen_res = CryptGenKey(
            hprov,
            ALG_ID(AT_KEYEXCHANGE.0),
            CRYPT_KEY_FLAGS((2048 << 16) | CRYPT_EXPORTABLE.0),
            &mut hkey,
        );
        if let Err(e) = gen_res {
            let _ = CryptReleaseContext(hprov, 0);
            return Err(format!("CryptGenKey failed: {e}"));
        }

        // Encode subject "CN=AllDeck"
        let subj_w: Vec<u16> = "CN=AllDeck".encode_utf16().chain(std::iter::once(0)).collect();
        let mut name_len = 0u32;
        let _ = CertStrToNameW(
            X509_ASN_ENCODING,
            PCWSTR(subj_w.as_ptr()),
            CERT_X500_NAME_STR,
            None,
            None,
            &mut name_len,
            None,
        );
        let mut name_buf = vec![0u8; name_len.max(1) as usize];
        if let Err(e) = CertStrToNameW(
            X509_ASN_ENCODING,
            PCWSTR(subj_w.as_ptr()),
            CERT_X500_NAME_STR,
            None,
            Some(name_buf.as_mut_ptr()),
            &mut name_len,
            None,
        ) {
            let _ = CryptDestroyKey(hkey);
            let _ = CryptReleaseContext(hprov, 0);
            return Err(format!("CertStrToNameW failed: {e}"));
        }

        let subj_blob = CRYPT_INTEGER_BLOB {
            cbData: name_len,
            pbData: name_buf.as_mut_ptr(),
        };

        let mut kpi = CRYPT_KEY_PROV_INFO {
            pwszContainerName: PWSTR(cont_w.as_ptr() as *mut u16),
            pwszProvName: PWSTR(prov_w.as_ptr() as *mut u16),
            dwProvType: PROV_RSA_AES,
            dwFlags: CRYPT_KEY_FLAGS(0),
            cProvParam: 0,
            rgProvParam: std::ptr::null_mut(),
            dwKeySpec: AT_KEYEXCHANGE.0,
        };

        let sha256_rsa_oid = b"1.2.840.113549.1.1.11\0";
        let sig_alg = CRYPT_ALGORITHM_IDENTIFIER {
            pszObjId: windows::core::PSTR(sha256_rsa_oid.as_ptr() as *mut u8),
            Parameters: CRYPT_INTEGER_BLOB::default(),
        };

        let now = chrono::Utc::now();
        let start_dt = now - chrono::Duration::days(1);
        let end_dt = now + chrono::Duration::days(365 * 30);
        let start_st = chrono_to_systemtime(start_dt);
        let end_st = chrono_to_systemtime(end_dt);

        let cert_ctx = CertCreateSelfSignCertificate(
            HCRYPTPROV_OR_NCRYPT_KEY_HANDLE(hprov),
            &subj_blob,
            CERT_CREATE_SELFSIGN_FLAGS(0),
            Some(&mut kpi as *mut _ as *mut _),
            Some(&sig_alg),
            Some(&start_st),
            Some(&end_st),
            None,
        );

        if cert_ctx.is_null() {
            let _ = CryptDestroyKey(hkey);
            let _ = CryptReleaseContext(hprov, 0);
            return Err("CertCreateSelfSignCertificate failed".into());
        }

        let store = CertOpenStore(
            CERT_STORE_PROV_MEMORY,
            CERT_QUERY_ENCODING_TYPE(0),
            None,
            CERT_OPEN_STORE_FLAGS(0),
            None,
        );
        let Ok(store) = store else {
            let _ = CertFreeCertificateContext(Some(cert_ctx));
            let _ = CryptDestroyKey(hkey);
            let _ = CryptReleaseContext(hprov, 0);
            return Err("CertOpenStore(MEMORY) failed".into());
        };

        let add_res = CertAddCertificateContextToStore(
            store,
            cert_ctx,
            CERT_STORE_ADD_REPLACE_EXISTING,
            None,
        );
        if let Err(e) = add_res {
            let _ = CertCloseStore(store, 0);
            let _ = CertFreeCertificateContext(Some(cert_ctx));
            let _ = CryptDestroyKey(hkey);
            let _ = CryptReleaseContext(hprov, 0);
            return Err(format!("CertAddCertificateContextToStore failed: {e}"));
        }

        let empty_w = [0u16];
        let mut pfx_blob = CRYPT_INTEGER_BLOB::default();
        let _ = PFXExportCertStoreEx(
            store,
            &mut pfx_blob,
            PCWSTR(empty_w.as_ptr()),
            std::ptr::null(),
            EXPORT_PRIVATE_KEYS,
        );
        let mut pfx_data = vec![0u8; pfx_blob.cbData as usize];
        pfx_blob.pbData = pfx_data.as_mut_ptr();
        let export_res = PFXExportCertStoreEx(
            store,
            &mut pfx_blob,
            PCWSTR(empty_w.as_ptr()),
            std::ptr::null(),
            EXPORT_PRIVATE_KEYS,
        );

        let _ = CertCloseStore(store, 0);
        let _ = CertFreeCertificateContext(Some(cert_ctx));
        let _ = CryptDestroyKey(hkey);
        let _ = CryptReleaseContext(hprov, 0);

        // Delete the temporary named key container from user profile so we don't leave junk keys behind
        let mut del_prov: usize = 0;
        let _ = CryptAcquireContextW(
            &mut del_prov,
            PCWSTR(cont_w.as_ptr()),
            PCWSTR(prov_w.as_ptr()),
            PROV_RSA_AES,
            CRYPT_DELETEKEYSET,
        );

        export_res.map_err(|e| format!("PFXExportCertStoreEx failed: {e}"))?;
        pfx_data.truncate(pfx_blob.cbData as usize);
        Ok(pfx_data)
    }
}

fn chrono_to_systemtime(dt: DateTime<chrono::Utc>) -> SYSTEMTIME {
    use chrono::{Datelike, Timelike};
    SYSTEMTIME {
        wYear: dt.year() as u16,
        wMonth: dt.month() as u16,
        wDayOfWeek: dt.weekday().num_days_from_sunday() as u16,
        wDay: dt.day() as u16,
        wHour: dt.hour() as u16,
        wMinute: dt.minute() as u16,
        wSecond: dt.second() as u16,
        wMilliseconds: 0,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn csharp_config_json_migrates_cleanly() {
        // Exact JSON formats emitted by C# System.Text.Json (both with +07:00 offset & naive local DateTime)
        let sample = r#"{
          "ServerId": "a1b2c3d4e5f60718293a4b5c6d7e8f90",
          "Name": "LAPTOP-TEST",
          "Devices": [
            {
              "Id": "dev-1",
              "Name": "Xiaomi 14T",
              "Hash": "2CF24DBA5FB0A30E26E83B2AC5B9E29E1B161E5C1FA7425E73043362938B9824",
              "PairedAt": "2026-12-20T10:15:30.1234567+07:00",
              "LastSeen": "2026-12-26T14:22:05.9876543"
            }
          ]
        }"#;
        let parsed: ConfigData = serde_json::from_str(sample).expect("must parse C# config.json");
        assert_eq!(parsed.server_id, "a1b2c3d4e5f60718293a4b5c6d7e8f90");
        assert_eq!(parsed.name, "LAPTOP-TEST");
        assert_eq!(parsed.devices.len(), 1);
        assert_eq!(parsed.devices[0].name, "Xiaomi 14T");
        // Verify SHA-256("hello") uppercase hex matches C# Convert.ToHexString
        assert_eq!(
            Config::hash_token("hello"),
            "2CF24DBA5FB0A30E26E83B2AC5B9E29E1B161E5C1FA7425E73043362938B9824"
        );
    }

    #[test]
    fn pin_guard_validates_and_locks_out() {
        let guard = PinGuard::new();
        let p = guard.pin();
        assert_eq!(p.len(), 6);
        assert!(p.chars().all(|c| c.is_ascii_digit()));
        assert_eq!(guard.check(Some(&p)), (true, 0));

        // 5 wrong attempts trigger lockout + automatic PIN regeneration
        for i in 0..4 {
            assert_eq!(guard.check(Some("000000_wrong")), (false, 0), "attempt {i}");
        }
        let (ok, retry) = guard.check(Some("000000_wrong"));
        assert!(!ok);
        assert!(retry >= 25 && retry <= 30);
    }

    #[test]
    fn win32_self_signed_pfx_and_schannel_acceptor() {
        let pfx = generate_self_signed_pfx_win32().expect("PFX generation must succeed");
        assert!(pfx.len() > 500);
        let cert = TlsCert::from_pfx_bytes(pfx, true).expect("PFX import & expiry check must pass");
        assert_eq!(cert.fingerprint.len(), 64);
        assert!(cert.fingerprint.chars().all(|c| c.is_ascii_hexdigit()));
        let _acceptor = cert.make_acceptor().expect("SChannel TlsAcceptor must build");
    }
}
