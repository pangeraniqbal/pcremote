//! Host Pro Webcam 1080p backed by Windows 11 Native Virtual Camera (`AllDeckVCam.dll` C++ FFI):
//! - Zero idle camera (`MFVirtualCameraLifetime_Session` + `Remove()` on Stop/disconnect/exit).
//! - Zero UAC at runtime + 0 MB idle RAM (shared memory removed on stop).
//! - Receives PCWC binary packets (H.264 Annex-B primary + JPEG fallback) from `webcam.sub`.

#![allow(dead_code)]

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::Duration;

use parking_lot::{Condvar, Mutex};
use serde::Serialize;
use windows::core::{PCSTR, PCWSTR};
use windows::Win32::Foundation::HMODULE;
use windows::Win32::System::LibraryLoader::{GetProcAddress, LoadLibraryW};

use crate::drivers;
use crate::native::{schedule_memory_trim, tick_ms, to_wide};

const DLL_NAME: &str = "AllDeckVCam.dll";

#[derive(Debug, Clone, Serialize)]
pub struct WebcamState {
    pub active: bool,
    pub available: bool,
    pub codec: String,
    pub width: i32,
    pub height: i32,
    pub fps: i32,
    pub error: String,
}

type FnIsAvailable = unsafe extern "system" fn() -> i32;
type FnStart = unsafe extern "system" fn(*const u16) -> i32;
type FnPushH264 = unsafe extern "system" fn(*const u8, i32, i32, i32, i32, i32, i64) -> i32;
type FnPushJpeg = unsafe extern "system" fn(*const u8, i32, i32, i32) -> i32;
type FnHeartbeat = unsafe extern "system" fn();
type FnStop = unsafe extern "system" fn();
type FnGetLastError = unsafe extern "system" fn(*mut u16, i32);

struct VCamFns {
    _hmod: isize,
    is_available: FnIsAvailable,
    start: FnStart,
    push_h264: FnPushH264,
    push_jpeg: FnPushJpeg,
    heartbeat: FnHeartbeat,
    stop: FnStop,
    get_last_error: FnGetLastError,
}

struct WebcamInner {
    dll_checked: bool,
    fns: Option<VCamFns>,
    active: bool,
    owner_client_id: Option<u64>,
    active_codec: String,
    active_w: i32,
    active_h: i32,
    active_fps: i32,
    fps_frames: i32,
    fps_window_start: i64,
    hb_stop: Option<Arc<(AtomicBool, Mutex<bool>, Condvar)>>,
    on_state_changed: Option<Arc<dyn Fn(WebcamState) + Send + Sync>>,
}

static STATE: Mutex<WebcamInner> = Mutex::new(WebcamInner {
    dll_checked: false,
    fns: None,
    active: false,
    owner_client_id: None,
    active_codec: String::new(),
    active_w: 0,
    active_h: 0,
    active_fps: 0,
    fps_frames: 0,
    fps_window_start: 0,
    hb_stop: None,
    on_state_changed: None,
});

pub fn set_state_callback(cb: Arc<dyn Fn(WebcamState) + Send + Sync>) {
    STATE.lock().on_state_changed = Some(cb);
}

unsafe fn load_sym<T>(hmod: HMODULE, name: &[u8]) -> Option<T> {
    let p = GetProcAddress(hmod, PCSTR(name.as_ptr()))?;
    Some(std::mem::transmute_copy(&p))
}

fn ensure_dll_locked(g: &mut WebcamInner) -> bool {
    if g.dll_checked {
        return g.fns.is_some();
    }
    g.dll_checked = true;

    let mut candidates = Vec::new();
    if let Ok(exe) = std::env::current_exe() {
        if let Some(dir) = exe.parent() {
            let full = dir.join(DLL_NAME);
            if full.is_file() {
                candidates.push(full.to_string_lossy().to_string());
            }
        }
    }
    candidates.push(DLL_NAME.to_string());

    for cand in candidates {
        let w = to_wide(&cand);
        let hmod = match unsafe { LoadLibraryW(PCWSTR(w.as_ptr())) } {
            Ok(h) if !h.is_invalid() => h,
            _ => continue,
        };
        let loaded = unsafe {
            (|| -> Option<VCamFns> {
                Some(VCamFns {
                    _hmod: hmod.0 as isize,
                    is_available: load_sym(hmod, b"AllDeckVCam_IsAvailable\0")?,
                    start: load_sym(hmod, b"AllDeckVCam_Start\0")?,
                    push_h264: load_sym(hmod, b"AllDeckVCam_PushH264\0")?,
                    push_jpeg: load_sym(hmod, b"AllDeckVCam_PushJpeg\0")?,
                    heartbeat: load_sym(hmod, b"AllDeckVCam_Heartbeat\0")?,
                    stop: load_sym(hmod, b"AllDeckVCam_Stop\0")?,
                    get_last_error: load_sym(hmod, b"AllDeckVCam_GetLastError\0")?,
                })
            })()
        };
        if let Some(fns) = loaded {
            g.fns = Some(fns);
            return true;
        }
    }
    false
}

fn read_native_error_locked(g: &mut WebcamInner) -> String {
    if !ensure_dll_locked(g) {
        return "AllDeckVCam.dll not found in AllDeck folder.".to_string();
    }
    let Some(fns) = &g.fns else {
        return String::new();
    };
    let mut buf = [0u16; 256];
    unsafe { (fns.get_last_error)(buf.as_mut_ptr(), buf.len() as i32) };
    let nul = buf.iter().position(|&c| c == 0).unwrap_or(buf.len());
    String::from_utf16_lossy(&buf[..nul]).trim().to_string()
}

pub fn is_active() -> bool {
    STATE.lock().active
}

pub fn active_mode_label() -> String {
    let g = STATE.lock();
    if !g.active {
        return String::new();
    }
    let res = if g.active_h >= 1000 {
        "1080p"
    } else if g.active_h >= 600 {
        "720p"
    } else {
        ""
    };
    if res.is_empty() {
        "Webcam".to_string()
    } else {
        format!("Webcam {}", res)
    }
}

pub fn is_available() -> bool {
    if !drivers::is_win11() {
        return false;
    }
    let mut g = STATE.lock();
    if !ensure_dll_locked(&mut g) {
        return false;
    }
    let Some(fns) = &g.fns else {
        return false;
    };
    unsafe { (fns.is_available)() != 0 }
}

fn build_state_locked(g: &mut WebcamInner, err: &str) -> WebcamState {
    let avail = if drivers::is_win11() && ensure_dll_locked(g) {
        g.fns
            .as_ref()
            .map(|f| unsafe { (f.is_available)() != 0 })
            .unwrap_or(false)
    } else {
        false
    };
    WebcamState {
        active: g.active,
        available: avail,
        codec: if g.active {
            g.active_codec.clone()
        } else {
            String::new()
        },
        width: if g.active { g.active_w } else { 0 },
        height: if g.active { g.active_h } else { 0 },
        fps: if g.active { g.active_fps } else { 0 },
        error: err.to_string(),
    }
}

pub fn get_state(err: &str) -> WebcamState {
    let mut g = STATE.lock();
    build_state_locked(&mut g, err)
}

fn notify(st: WebcamState) {
    let cb = STATE.lock().on_state_changed.clone();
    if let Some(cb) = cb {
        cb(st);
    }
}

pub fn start(client_id: u64, width: i32, height: i32) -> WebcamState {
    if !drivers::is_win11() {
        let st = WebcamState {
            active: false,
            available: false,
            codec: String::new(),
            width: 0,
            height: 0,
            fps: 0,
            error: "Pro Webcam requires Windows 11 (Build 22000+).".to_string(),
        };
        notify(st.clone());
        return st;
    }

    let state = {
        let mut g = STATE.lock();
        if !ensure_dll_locked(&mut g) {
            let st = WebcamState {
                active: false,
                available: false,
                codec: String::new(),
                width: 0,
                height: 0,
                fps: 0,
                error: "AllDeckVCam.dll is missing. Reinstall AllDeck Windows.".to_string(),
            };
            drop(g);
            notify(st.clone());
            return st;
        }

        let name_w = to_wide("AllDeck Pro Webcam");
        let start_fn = g.fns.as_ref().unwrap().start;
        let ok = unsafe { start_fn(name_w.as_ptr()) };
        if ok == 0 {
            let mut msg = read_native_error_locked(&mut g);
            if msg.is_empty() {
                msg = "Failed to start Pro Webcam. Click Extra Drivers in AllDeck on Windows."
                    .to_string();
            }
            let st = build_state_locked(&mut g, &msg);
            drop(g);
            notify(st.clone());
            return st;
        }

        stop_hb_locked(&mut g);
        g.owner_client_id = Some(client_id);
        g.active = true;
        g.active_codec.clear();
        g.active_w = if width > 0 { width } else { 1920 };
        g.active_h = if height > 0 { height } else { 1080 };
        g.active_fps = 0;
        g.fps_frames = 0;
        g.fps_window_start = tick_ms();

        let hb_ctrl = Arc::new((AtomicBool::new(false), Mutex::new(false), Condvar::new()));
        g.hb_stop = Some(Arc::clone(&hb_ctrl));
        let hb_fn = g.fns.as_ref().unwrap().heartbeat;
        std::thread::Builder::new()
            .name("AllDeck.VCamHB".into())
            .spawn(move || loop {
                let (flag, mtx, cv) = &*hb_ctrl;
                let mut stopped = mtx.lock();
                if *stopped || flag.load(Ordering::Acquire) {
                    break;
                }
                cv.wait_for(&mut stopped, Duration::from_millis(800));
                if *stopped || flag.load(Ordering::Acquire) {
                    break;
                }
                drop(stopped);
                let g = STATE.lock();
                if !g.active {
                    break;
                }
                unsafe { hb_fn() };
            })
            .ok();

        build_state_locked(&mut g, "")
    };

    notify(state.clone());
    state
}

fn stop_hb_locked(g: &mut WebcamInner) {
    if let Some(hb) = g.hb_stop.take() {
        hb.0.store(true, Ordering::Release);
        *hb.1.lock() = true;
        hb.2.notify_all();
    }
}

/// Processes a single PCWC binary frame:
/// `[0..4]="PCWC"`, `[4]=codec(1=H264,2=JPEG)`, `[5]=flags(rotQuarter|mirror<<2)`,
/// `[6..8]=w LE`, `[8..10]=h LE`, `[10..12]=0`, `[12..]=payload`.
pub fn push_packet(client_id: u64, buf: &[u8]) {
    if buf.len() <= 12 || &buf[0..4] != b"PCWC" {
        return;
    }
    let codec = buf[4];
    let flags = buf[5];
    let rot_deg = ((flags & 0x03) as i32) * 90;
    let mirror = if (flags & 0x04) != 0 { 1 } else { 0 };
    let w = u16::from_le_bytes([buf[6], buf[7]]) as i32;
    let h = u16::from_le_bytes([buf[8], buf[9]]) as i32;
    let payload = &buf[12..];
    if payload.is_empty() {
        return;
    }

    let notify_state = {
        let mut g = STATE.lock();
        if !g.active {
            return;
        }
        if let Some(owner) = g.owner_client_id {
            if owner != client_id {
                return;
            }
        }
        let Some(fns) = &g.fns else {
            return;
        };

        let pushed = unsafe {
            if codec == 1 {
                let pts_us = tick_ms() * 1000;
                (fns.push_h264)(
                    payload.as_ptr(),
                    payload.len() as i32,
                    w,
                    h,
                    rot_deg,
                    mirror,
                    pts_us,
                )
            } else if codec == 2 {
                (fns.push_jpeg)(payload.as_ptr(), payload.len() as i32, rot_deg, mirror)
            } else {
                0
            }
        };

        if pushed > 0 {
            let mut changed = false;
            let c_label = if codec == 1 { "h264" } else { "jpeg" };
            if g.active_codec != c_label {
                g.active_codec = c_label.to_string();
                changed = true;
            }
            if w >= 64 && h >= 64 && (g.active_w != w || g.active_h != h) {
                g.active_w = w;
                g.active_h = h;
                changed = true;
            }
            g.fps_frames += 1;
            let now = tick_ms();
            let dt = now - g.fps_window_start;
            if dt >= 1000 {
                g.active_fps = ((g.fps_frames as f64) * 1000.0 / (dt as f64)).round() as i32;
                g.fps_frames = 0;
                g.fps_window_start = now;
                changed = true;
            }
            if changed {
                Some(build_state_locked(&mut g, ""))
            } else {
                None
            }
        } else {
            None
        }
    };

    if let Some(st) = notify_state {
        notify(st);
    }
}

pub fn stop(client_id: Option<u64>) {
    let maybe_st = {
        let mut g = STATE.lock();
        if let (Some(cid), Some(owner)) = (client_id, g.owner_client_id) {
            if cid != owner {
                return;
            }
        }
        let was_active = g.active;
        g.active = false;
        g.owner_client_id = None;
        g.active_codec.clear();
        g.active_fps = 0;
        stop_hb_locked(&mut g);

        if was_active {
            if let Some(fns) = &g.fns {
                let stop_fn = fns.stop;
                // Run COM Remove()/Release() on a fresh MTA worker thread so it never crosses apartments
                let _ = std::thread::spawn(move || unsafe {
                    stop_fn();
                })
                .join();
            }
            Some(build_state_locked(&mut g, ""))
        } else {
            None
        }
    };

    if let Some(st) = maybe_st {
        notify(st);
        schedule_memory_trim(1200);
    }
}

pub fn shutdown() {
    stop(None);
}
