//! Zero-CPU Event-Driven Auto-ADB USB Bridge (`adb reverse tcp:45820 tcp:45820`).
//!
//! - Wakes ONLY on startup (1-shot), `WM_DEVICECHANGE` (USB plug/unplug), `WM_POWERBROADCAST`
//!   (sleep resume), or post-driver-install — 0% CPU when idle!
//! - Automatically discovers `adb.exe` (prefers existing PATH / Android SDK to avoid daemon
//!   version conflicts, then AllDeck's managed copy in `%ProgramData%\AllDeck\adb\adb.exe`).
//! - Handles first-time "Allow USB Debugging?" RSA authorization cleanly via bounded 2s retries
//!   (up to 30s) ONLY while an `unauthorized` / `offline` USB device is present.
//! - Filters out wireless ADB targets (`ip:port` / `._tcp`) so only real USB cables are bridged.

use std::collections::HashSet;
use std::os::windows::process::CommandExt;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::OnceLock;
use std::time::{Duration, Instant};

use parking_lot::{Condvar, Mutex};

use crate::config::{app_data_dir, program_data_dir};
use crate::server::PORT;

const CREATE_NO_WINDOW: u32 = 0x0800_0000;
const DEBOUNCE_MS: u64 = 650;
const CMD_TIMEOUT_MS: u64 = 7000;
const AUTH_RETRY_WINDOW_SECS: u64 = 30;

struct BridgeState {
    pending: bool,
    force_reapply: bool,
    external_kick: bool,
    due_at: Instant,
    stop: bool,
}

struct UsbAdbBridge {
    state: Mutex<BridgeState>,
    cv: Condvar,
}

static BRIDGE: OnceLock<UsbAdbBridge> = OnceLock::new();
static STARTED: AtomicBool = AtomicBool::new(false);

/// Locate `adb.exe` without spawning any subprocess (< 0.1 ms).
/// Prefers existing system/SDK `adb.exe` first to prevent ADB daemon version clashes
/// with Android Studio / scrcpy, then falls back to AllDeck's managed Google Platform-Tools.
pub fn find_adb_exe() -> Option<PathBuf> {
    // 1. Existing `adb.exe` on PATH
    if let Some(path_var) = std::env::var_os("PATH") {
        for dir in std::env::split_paths(&path_var) {
            let cand = dir.join("adb.exe");
            if cand.is_file() {
                return Some(cand);
            }
        }
    }

    // 2. Standard Android Studio SDK location
    if let Some(local) = std::env::var_os("LOCALAPPDATA") {
        let sdk = PathBuf::from(local)
            .join("Android")
            .join("Sdk")
            .join("platform-tools")
            .join("adb.exe");
        if sdk.is_file() {
            return Some(sdk);
        }
    }

    // 3. AllDeck managed Platform-Tools (`%ProgramData%\AllDeck\adb\adb.exe`)
    let managed = managed_adb_dir().join("adb.exe");
    if managed.is_file() {
        return Some(managed);
    }

    // 4. Per-user fallback (`%AppData%\AllDeck\adb\adb.exe`)
    let user_managed = app_data_dir().join("adb").join("adb.exe");
    if user_managed.is_file() {
        return Some(user_managed);
    }

    None
}

pub fn managed_adb_dir() -> PathBuf {
    program_data_dir().join("adb")
}

pub fn is_adb_available() -> bool {
    find_adb_exe().is_some()
}

/// Start the idle-sleeping Auto-ADB worker thread once and schedule a 1-shot startup sync.
pub fn start() {
    if STARTED.swap(true, Ordering::AcqRel) {
        return;
    }
    let bridge = BRIDGE.get_or_init(|| UsbAdbBridge {
        state: Mutex::new(BridgeState {
            pending: true,
            force_reapply: true,
            external_kick: true,
            due_at: Instant::now() + Duration::from_millis(900),
            stop: false,
        }),
        cv: Condvar::new(),
    });

    let _ = std::thread::Builder::new()
        .name("AllDeck.UsbAdb".into())
        .spawn(move || worker_loop(bridge));
}

/// Trigger a debounced USB ADB sync (safe to call from Win32 WndProc / power resume / driver thread).
pub fn trigger_sync(force_reapply: bool) {
    let Some(bridge) = BRIDGE.get() else {
        return;
    };
    let mut g = bridge.state.lock();
    if g.stop {
        return;
    }
    let now = Instant::now();
    let target = now + Duration::from_millis(DEBOUNCE_MS);
    if !g.pending {
        g.pending = true;
        g.due_at = target;
    } else if target > g.due_at {
        // Extend debounce slightly on bursty WM_DEVICECHANGE storms, capped so we never starve
        let max_due = now + Duration::from_millis(1200);
        g.due_at = target.min(max_due);
    }
    if force_reapply {
        g.force_reapply = true;
    }
    g.external_kick = true;
    bridge.cv.notify_one();
}

/// Stop the background worker cleanly on application exit.
pub fn shutdown() {
    if let Some(bridge) = BRIDGE.get() {
        let mut g = bridge.state.lock();
        g.stop = true;
        bridge.cv.notify_all();
    }
}

/// Stop AllDeck's managed `adb` daemon (if running from `%ProgramData%\AllDeck\adb\`)
/// before deleting files during uninstall.
pub fn stop_managed_adb_server() {
    let exe = managed_adb_dir().join("adb.exe");
    if exe.is_file() {
        let _ = run_cmd_capture_timeout(&exe, &["kill-server"], Duration::from_millis(3000));
    }
}

fn worker_loop(bridge: &UsbAdbBridge) {
    let mut applied_serials: HashSet<String> = HashSet::new();
    let mut auth_window_started: Option<Instant> = None;

    loop {
        let (force, external_kick) = {
            let mut g = bridge.state.lock();
            loop {
                if g.stop {
                    return;
                }
                if g.pending {
                    let now = Instant::now();
                    if now >= g.due_at {
                        g.pending = false;
                        let f = g.force_reapply;
                        let ek = g.external_kick;
                        g.force_reapply = false;
                        g.external_kick = false;
                        break (f, ek);
                    }
                    let due = g.due_at;
                    bridge.cv.wait_until(&mut g, due);
                } else {
                    bridge.cv.wait(&mut g);
                }
            }
        };

        if external_kick {
            auth_window_started = None;
        }

        let Some(adb) = find_adb_exe() else {
            applied_serials.clear();
            auth_window_started = None;
            continue;
        };

        // Start ADB daemon with Stdio::null() first so background `adb fork-server` NEVER
        // inherits any stdout pipe handle from subsequent `adb devices` calls!
        let _ = run_cmd_ok_timeout(&adb, &["start-server"], Duration::from_millis(CMD_TIMEOUT_MS));

        let Some(out) = run_cmd_capture_timeout(&adb, &["devices"], Duration::from_millis(CMD_TIMEOUT_MS)) else {
            continue;
        };
        let (authorized, has_pending_auth) = parse_adb_devices(&out);

        let live_set: HashSet<String> = authorized.iter().cloned().collect();
        applied_serials.retain(|s| live_set.contains(s));

        let port_spec = format!("tcp:{PORT}");
        for serial in &authorized {
            let need_apply = if force || !applied_serials.contains(serial) {
                true
            } else {
                // Verify reverse entry is still registered (handles fast USB mode flips)
                match run_cmd_capture_timeout(
                    &adb,
                    &["-s", serial, "reverse", "--list"],
                    Duration::from_millis(2500),
                ) {
                    Some(list_out) => !list_out.contains(&port_spec),
                    None => true,
                }
            };

            if need_apply {
                if run_cmd_ok_timeout(
                    &adb,
                    &["-s", serial, "reverse", &port_spec, &port_spec],
                    Duration::from_millis(CMD_TIMEOUT_MS),
                ) {
                    applied_serials.insert(serial.clone());
                }
            }
        }

        // If the phone is waiting for the user to tap "Allow USB debugging?" on first plug,
        // re-check every 2s for up to 30s (strictly bounded — 0% CPU afterwards!).
        if has_pending_auth {
            let started = *auth_window_started.get_or_insert_with(Instant::now);
            if started.elapsed() < Duration::from_secs(AUTH_RETRY_WINDOW_SECS) {
                let mut g = bridge.state.lock();
                if !g.stop && !g.pending {
                    g.pending = true;
                    g.due_at = Instant::now() + Duration::from_secs(2);
                }
            }
        } else {
            auth_window_started = None;
        }
    }
}

/// Parse `adb devices` stdout into `(usb_authorized_serials, has_unauthorized_or_offline_usb)`.
/// Filters out wireless ADB endpoints (`ip:port`, `._tcp`) so only physical USB cables are bridged.
pub fn parse_adb_devices(output: &str) -> (Vec<String>, bool) {
    let mut authorized = Vec::new();
    let mut has_pending = false;

    for raw in output.lines() {
        let line = raw.trim();
        if line.is_empty()
            || line.starts_with('*')
            || line.to_ascii_lowercase().starts_with("list of devices")
        {
            continue;
        }
        let mut parts = line.split_whitespace();
        let Some(serial) = parts.next() else {
            continue;
        };
        let Some(state) = parts.next() else {
            continue;
        };
        // Skip wireless ADB targets (TCP/mDNS) — auto-bridge physical USB devices only
        if serial.contains(':') || serial.contains("._tcp") {
            continue;
        }
        match state {
            "device" => {
                if !authorized.iter().any(|s| s == serial) {
                    authorized.push(serial.to_string());
                }
            }
            "unauthorized" | "offline" | "authorizing" => {
                has_pending = true;
            }
            _ => {}
        }
    }

    (authorized, has_pending)
}

fn run_cmd_capture_timeout(exe: &Path, args: &[&str], timeout: Duration) -> Option<String> {
    use std::io::Read;
    let mut child = Command::new(exe)
        .args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .creation_flags(CREATE_NO_WINDOW)
        .spawn()
        .ok()?;

    let mut stdout = child.stdout.take()?;
    let (tx, rx) = std::sync::mpsc::channel::<Vec<u8>>();
    let _ = std::thread::Builder::new()
        .name("AllDeck.AdbRead".into())
        .spawn(move || {
            let mut buf = Vec::with_capacity(512);
            let _ = stdout.read_to_end(&mut buf);
            let _ = tx.send(buf);
        });

    let start = Instant::now();
    loop {
        match child.try_wait() {
            Ok(Some(_status)) => {
                let bytes = rx.recv_timeout(Duration::from_millis(500)).ok()?;
                return Some(String::from_utf8_lossy(&bytes).into_owned());
            }
            Ok(None) => {
                if start.elapsed() >= timeout {
                    let _ = child.kill();
                    let _ = child.wait();
                    return None;
                }
                std::thread::sleep(Duration::from_millis(20));
            }
            Err(_) => {
                let _ = child.kill();
                let _ = child.wait();
                return None;
            }
        }
    }
}

fn run_cmd_ok_timeout(exe: &Path, args: &[&str], timeout: Duration) -> bool {
    let Ok(mut child) = Command::new(exe)
        .args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .creation_flags(CREATE_NO_WINDOW)
        .spawn()
    else {
        return false;
    };

    let start = Instant::now();
    loop {
        match child.try_wait() {
            Ok(Some(status)) => return status.success(),
            Ok(None) => {
                if start.elapsed() >= timeout {
                    let _ = child.kill();
                    let _ = child.wait();
                    return false;
                }
                std::thread::sleep(Duration::from_millis(20));
            }
            Err(_) => {
                let _ = child.kill();
                let _ = child.wait();
                return false;
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parse_adb_devices_filters_wireless_and_detects_auth_states() {
        let sample = "\
* daemon not running; starting now at tcp:5037
* daemon started successfully
List of devices attached
a1b2c3d4\tdevice
192.168.1.44:5555\tdevice
adb-xyz._adb-tls-connect._tcp\tdevice
e5f60708\tunauthorized
";
        let (auth, pending) = parse_adb_devices(sample);
        assert_eq!(auth, vec!["a1b2c3d4".to_string()]);
        assert!(pending);

        let clean = "List of devices attached\n\nR5CR123456\tdevice\n";
        let (auth2, pending2) = parse_adb_devices(clean);
        assert_eq!(auth2, vec!["R5CR123456".to_string()]);
        assert!(!pending2);
    }
}
