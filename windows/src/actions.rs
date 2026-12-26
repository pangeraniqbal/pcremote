use std::collections::HashSet;
use std::os::windows::process::CommandExt;
use std::path::Path;
use std::process::Command;
use std::sync::atomic::{AtomicBool, AtomicI32, AtomicI64, AtomicU64, Ordering};
use std::sync::{Arc, OnceLock};
use std::time::{Duration, Instant};

use base64::engine::general_purpose::STANDARD as B64;
use base64::Engine;
use chrono::{Datelike, Local, Utc};
use dashmap::DashMap;
use parking_lot::Mutex;
use serde::Serialize;
use serde_json::Value;

use windows::core::{Interface, PCWSTR};
use windows::Devices::Radios::{Radio, RadioAccessStatus, RadioKind, RadioState};
use windows::Win32::Devices::Display::{
    DestroyPhysicalMonitors, GetMonitorBrightness, GetNumberOfPhysicalMonitorsFromHMONITOR,
    GetPhysicalMonitorsFromHMONITOR, GetVCPFeatureAndVCPFeatureReply, SetMonitorBrightness,
    SetVCPFeature, PHYSICAL_MONITOR,
};
use windows::Win32::Foundation::{CloseHandle, BOOL, HGLOBAL, HWND, LPARAM, RECT};
use windows::Win32::Graphics::Dwm::{
    DwmGetWindowAttribute, DWMWA_CLOAKED, DWMWA_EXTENDED_FRAME_BOUNDS,
};
use windows::Win32::Graphics::Gdi::{
    CreateCompatibleDC, DeleteDC, DeleteObject, EnumDisplayMonitors, GetDC, GetDIBits,
    GetObjectW, ReleaseDC, BITMAP, BITMAPINFO, BITMAPINFOHEADER,
    BI_RGB, DIB_RGB_COLORS, HBITMAP, HDC, HMONITOR,
};
use windows::Win32::System::Com::{CoInitializeEx, CoUninitialize, COINIT_APARTMENTTHREADED};
use windows::Win32::System::DataExchange::{
    CloseClipboard, EmptyClipboard, GetClipboardData, OpenClipboard, SetClipboardData,
};
use windows::Win32::System::Memory::{GlobalAlloc, GlobalLock, GlobalUnlock, GMEM_MOVEABLE};
use windows::Win32::System::Power::SetSuspendState;
use windows::Win32::System::Shutdown::LockWorkStation;
use windows::Win32::System::Threading::{
    AttachThreadInput, GetCurrentThreadId, OpenProcess, QueryFullProcessImageNameW,
    TerminateProcess, PROCESS_NAME_WIN32, PROCESS_QUERY_LIMITED_INFORMATION, PROCESS_TERMINATE,
};
use windows::Win32::UI::ColorSystem::SetDeviceGammaRamp;
use windows::Win32::UI::Input::KeyboardAndMouse::IsWindowEnabled;
use windows::Win32::UI::Shell::{
    BHID_EnumItems, FOLDERID_AppsFolder, IEnumShellItems, IShellItem, IShellItemImageFactory,
    SHCreateItemFromParsingName, SHGetKnownFolderItem, ShellExecuteW, KF_FLAG_DEFAULT,
    SIGDN_DESKTOPABSOLUTEPARSING, SIGDN_NORMALDISPLAY, SIIGBF_ICONONLY,
};
use windows::Win32::UI::WindowsAndMessaging::{
    EnumChildWindows, EnumWindows, GetAncestor, GetClassLongPtrW, GetForegroundWindow,
    GetIconInfo, GetShellWindow, GetWindow, GetWindowLongW, GetWindowRect, GetWindowTextLengthW,
    GetWindowTextW, GetWindowThreadProcessId, IsIconic, IsWindow,
    IsWindowVisible, PostMessageW, SendMessageTimeoutW, SetForegroundWindow,
    ShowWindow, SwitchToThisWindow, GA_ROOT, GCLP_HICON, GCLP_HICONSM, GWL_EXSTYLE, GW_OWNER,
    HICON, ICON_BIG, ICON_SMALL, ICON_SMALL2, SMTO_ABORTIFHUNG, SMTO_BLOCK, SW_MAXIMIZE,
    SW_MINIMIZE, SW_RESTORE, SW_SHOWNORMAL, WM_CLOSE, WM_GETICON, WS_EX_APPWINDOW,
    WS_EX_NOACTIVATE, WS_EX_TOOLWINDOW,
};

use crate::drivers;
use crate::input;
use crate::native::{lcd_get_brightness, lcd_set_brightness, tick_ms, to_wide, RectI};

const CREATE_NO_WINDOW: u32 = 0x0800_0000;
const CF_UNICODETEXT: u32 = 13;

// ---- Decoupled audio/soundboard hooks wired by Stage 3 ----
pub struct ActionAudioHooks {
    pub toggle_mute: fn(),
    pub toggle_mic: fn() -> bool,
    pub set_volume: fn(i32),
    pub step_volume: fn(i32),
    pub set_default_output: fn(&str) -> (bool, Option<String>),
    pub set_app_audio: fn(i32, Option<&str>, Option<&str>, Option<i32>, Option<bool>),
    pub play_sound: fn(&str, i32, Option<&str>) -> (bool, Option<String>, Option<tokio::sync::oneshot::Receiver<()>>),
    pub wait_sound_done: fn() -> Option<tokio::sync::oneshot::Receiver<()>>,
    pub stop_all_sounds: fn(),
}

static AUDIO_HOOKS: OnceLock<ActionAudioHooks> = OnceLock::new();

pub fn register_audio_hooks(h: ActionAudioHooks) {
    let _ = AUDIO_HOOKS.set(h);
}

// ---- JSON helpers ----
pub fn j_str<'a>(v: &'a Value, k: &str) -> Option<&'a str> {
    v.get(k).and_then(|x| x.as_str())
}
pub fn j_i32(v: &Value, k: &str, def: i32) -> i32 {
    v.get(k)
        .and_then(|x| x.as_i64().map(|i| i as i32).or_else(|| x.as_f64().map(|f| f.round() as i32)))
        .unwrap_or(def)
}
pub fn j_i64(v: &Value, k: &str, def: i64) -> i64 {
    v.get(k).and_then(|x| x.as_i64()).unwrap_or(def)
}
pub fn j_f64(v: &Value, k: &str, def: f64) -> f64 {
    v.get(k).and_then(|x| x.as_f64()).unwrap_or(def)
}
pub fn j_bool(v: &Value, k: &str) -> bool {
    v.get(k).and_then(|x| x.as_bool()).unwrap_or(false)
}
pub fn j_str_list(v: &Value, k: &str) -> Vec<String> {
    v.get(k)
        .and_then(|x| x.as_array())
        .map(|arr| {
            arr.iter()
                .filter_map(|e| e.as_str().map(|s| s.to_string()))
                .collect()
        })
        .unwrap_or_default()
}

// ============================================================================
// Power & Wall-Clock Power Timer
// ============================================================================
struct TimerSlot {
    gen: u64,
    action: String,
    end_utc: Option<chrono::DateTime<Utc>>,
}

static POWER_TIMER: Mutex<TimerSlot> = Mutex::new(TimerSlot {
    gen: 0,
    action: String::new(),
    end_utc: None,
});

pub fn power_do(action: &str) {
    match action {
        "lock" => unsafe {
            let _ = LockWorkStation();
        },
        "sleep" => unsafe {
            let _ = SetSuspendState(false, true, false);
        },
        "shutdown" => {
            let _ = Command::new("shutdown.exe")
                .args(["/s", "/t", "3"])
                .creation_flags(CREATE_NO_WINDOW)
                .spawn();
        }
        "restart" => {
            let _ = Command::new("shutdown.exe")
                .args(["/r", "/t", "3"])
                .creation_flags(CREATE_NO_WINDOW)
                .spawn();
        }
        _ => {}
    }
}

pub fn power_lock() {
    power_do("lock");
}

pub fn power_timer_status() -> (String, i32) {
    let g = POWER_TIMER.lock();
    let Some(end) = g.end_utc else {
        return (String::new(), 0);
    };
    if g.action.is_empty() {
        return (String::new(), 0);
    }
    let rem = (end - Utc::now()).num_milliseconds() as f64 / 1000.0;
    if rem <= 0.0 {
        (String::new(), 0)
    } else {
        (g.action.clone(), rem.ceil() as i32)
    }
}

pub fn power_timer_schedule(
    action: &str,
    minutes: i32,
    on_changed: Option<Arc<dyn Fn() + Send + Sync>>,
) {
    let valid = matches!(action, "sleep" | "shutdown" | "restart" | "lock");
    let (my_gen, target_opt, act_owned) = {
        let mut g = POWER_TIMER.lock();
        g.gen += 1;
        if minutes <= 0 || !valid {
            g.action.clear();
            g.end_utc = None;
            (g.gen, None, String::new())
        } else {
            let mins = minutes.clamp(1, 720) as i64;
            let target = Utc::now() + chrono::Duration::minutes(mins);
            g.action = action.to_string();
            g.end_utc = Some(target);
            (g.gen, Some(target), g.action.clone())
        }
    };
    if let Some(cb) = &on_changed {
        cb();
    }
    let Some(target) = target_opt else {
        return;
    };
    std::thread::spawn(move || {
        loop {
            if POWER_TIMER.lock().gen != my_gen {
                return;
            }
            let rem_ms = (target - Utc::now()).num_milliseconds();
            if rem_ms <= 0 {
                break;
            }
            let slice = rem_ms.clamp(50, 1000) as u64;
            std::thread::sleep(Duration::from_millis(slice));
        }
        let fire = {
            let mut g = POWER_TIMER.lock();
            if g.gen == my_gen {
                g.action.clear();
                g.end_utc = None;
                true
            } else {
                false
            }
        };
        if fire {
            if let Some(cb) = &on_changed {
                cb();
            }
            power_do(&act_owned);
        }
    });
}

// ============================================================================
// Clipboard & Dynamic Macro Variables
// ============================================================================
pub fn clipboard_get_text() -> String {
    for _ in 0..3 {
        unsafe {
            if OpenClipboard(HWND::default()).is_ok() {
                let mut res = String::new();
                if let Ok(h) = GetClipboardData(CF_UNICODETEXT) {
                    let ptr = GlobalLock(HGLOBAL(h.0 as *mut _)) as *const u16;
                    if !ptr.is_null() {
                        let mut len = 0usize;
                        while *ptr.add(len) != 0 && len < 262_144 {
                            len += 1;
                        }
                        res = String::from_utf16_lossy(std::slice::from_raw_parts(ptr, len));
                        let _ = GlobalUnlock(HGLOBAL(h.0 as *mut _));
                    }
                }
                let _ = CloseClipboard();
                return res;
            }
        }
        std::thread::sleep(Duration::from_millis(40));
    }
    String::new()
}

pub fn clipboard_set_text(text: &str) -> bool {
    if text.is_empty() {
        return false;
    }
    let wide = to_wide(text);
    let bytes = wide.len() * 2;
    for _ in 0..3 {
        unsafe {
            if OpenClipboard(HWND::default()).is_ok() {
                let _ = EmptyClipboard();
                let ok = if let Ok(hmem) = GlobalAlloc(GMEM_MOVEABLE, bytes) {
                    let dst = GlobalLock(hmem) as *mut u16;
                    if !dst.is_null() {
                        std::ptr::copy_nonoverlapping(wide.as_ptr(), dst, wide.len());
                        let _ = GlobalUnlock(hmem);
                        SetClipboardData(CF_UNICODETEXT, windows::Win32::Foundation::HANDLE(hmem.0)).is_ok()
                    } else {
                        false
                    }
                } else {
                    false
                };
                let _ = CloseClipboard();
                if ok {
                    return true;
                }
            }
        }
        std::thread::sleep(Duration::from_millis(40));
    }
    false
}

fn replace_ci(input: &str, needle: &str, repl: &str) -> String {
    let low = input.to_ascii_lowercase();
    let nlow = needle.to_ascii_lowercase();
    if !low.contains(&nlow) {
        return input.to_string();
    }
    let mut out = String::with_capacity(input.len());
    let mut idx = 0;
    while let Some(pos) = low[idx..].find(&nlow) {
        out.push_str(&input[idx..idx + pos]);
        out.push_str(repl);
        idx += pos + needle.len();
    }
    out.push_str(&input[idx..]);
    out
}

pub fn expand_variables(raw: &str) -> String {
    if raw.is_empty() || !raw.contains('{') {
        return raw.to_string();
    }
    let now = Local::now();
    let days = ["Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday"];
    let day = days[now.weekday().num_days_from_sunday() as usize];
    let mut s = raw.to_string();
    s = replace_ci(&s, "{date}", &now.format("%Y-%m-%d").to_string());
    s = replace_ci(&s, "{time}", &now.format("%H:%M").to_string());
    s = replace_ci(&s, "{datetime}", &now.format("%Y-%m-%d %H:%M").to_string());
    s = replace_ci(&s, "{day}", day);
    if s.to_ascii_lowercase().contains("{clipboard}") {
        let clip = clipboard_get_text();
        s = replace_ci(&s, "{clipboard}", &clip);
    }
    s = replace_ci(&s, "{enter}", "\n");
    s = replace_ci(&s, "{tab}", "\t");
    s
}

// ============================================================================
// HBITMAP / HICON -> PNG Base64 (Pure Rust `png`, zero GDI+ overhead)
// ============================================================================
pub fn hbitmap_to_png_base64(hbmp: HBITMAP) -> String {
    if hbmp.is_invalid() {
        return String::new();
    }
    unsafe {
        let mut bm = BITMAP::default();
        if GetObjectW(hbmp, std::mem::size_of::<BITMAP>() as i32, Some(&mut bm as *mut _ as *mut _)) == 0 {
            return String::new();
        }
        let w = bm.bmWidth;
        let h = bm.bmHeight.abs();
        if w <= 0 || h <= 0 || w > 256 || h > 256 {
            return String::new();
        }
        let hdc = CreateCompatibleDC(HDC::default());
        if hdc.is_invalid() {
            return String::new();
        }
        let mut bi = BITMAPINFO {
            bmiHeader: BITMAPINFOHEADER {
                biSize: std::mem::size_of::<BITMAPINFOHEADER>() as u32,
                biWidth: w,
                biHeight: -h, // top-down
                biPlanes: 1,
                biBitCount: 32,
                biCompression: BI_RGB.0,
                ..Default::default()
            },
            ..Default::default()
        };
        let mut bgra = vec![0u8; (w * h * 4) as usize];
        let lines = GetDIBits(
            hdc,
            hbmp,
            0,
            h as u32,
            Some(bgra.as_mut_ptr() as *mut _),
            &mut bi,
            DIB_RGB_COLORS,
        );
        let _ = DeleteDC(hdc);
        if lines == 0 {
            return String::new();
        }

        // Convert BGRA -> RGBA and fix zero-alpha opaque legacy icons
        let any_alpha = bgra.chunks_exact(4).any(|p| p[3] != 0);
        for px in bgra.chunks_exact_mut(4) {
            px.swap(0, 2);
            if !any_alpha {
                px[3] = 255;
            }
        }

        let mut png_bytes = Vec::with_capacity(4096);
        {
            let mut enc = png::Encoder::new(&mut png_bytes, w as u32, h as u32);
            enc.set_color(png::ColorType::Rgba);
            enc.set_depth(png::BitDepth::Eight);
            let Ok(mut writer) = enc.write_header() else {
                return String::new();
            };
            if writer.write_image_data(&bgra).is_err() {
                return String::new();
            }
        }
        B64.encode(png_bytes)
    }
}

fn hicon_to_png_base64(hicon: HICON) -> String {
    if hicon.is_invalid() {
        return String::new();
    }
    unsafe {
        let mut ii = Default::default();
        if GetIconInfo(hicon, &mut ii).is_err() {
            return String::new();
        }
        let out = if !ii.hbmColor.is_invalid() {
            hbitmap_to_png_base64(ii.hbmColor)
        } else {
            String::new()
        };
        if !ii.hbmColor.is_invalid() {
            let _ = DeleteObject(ii.hbmColor);
        }
        if !ii.hbmMask.is_invalid() {
            let _ = DeleteObject(ii.hbmMask);
        }
        out
    }
}

// ============================================================================
// App Launcher (Native `FOLDERID_AppsFolder` + `IShellItemImageFactory`)
// ============================================================================
#[derive(Clone, Debug, Serialize)]
pub struct AppEntry {
    pub id: String,
    pub name: String,
    pub icon: String,
}

struct LauncherCache {
    entries: Option<Vec<AppEntry>>,
    cached_at: Option<Instant>,
}

static LAUNCHER_CACHE: Mutex<LauncherCache> = Mutex::new(LauncherCache {
    entries: None,
    cached_at: None,
});
static ICON_CACHE: OnceLock<DashMap<String, String>> = OnceLock::new();

fn icon_cache() -> &'static DashMap<String, String> {
    ICON_CACHE.get_or_init(DashMap::new)
}

pub fn extract_path_icon_base64(path: &str) -> String {
    if path.trim().is_empty() {
        return String::new();
    }
    let w = to_wide(path);
    unsafe {
        let _ = CoInitializeEx(None, COINIT_APARTMENTTHREADED);
        let res: windows::core::Result<IShellItemImageFactory> =
            SHCreateItemFromParsingName(PCWSTR(w.as_ptr()), None);
        let out = match res {
            Ok(factory) => {
                let sz = windows::Win32::Foundation::SIZE { cx: 44, cy: 44 };
                match factory.GetImage(sz, SIIGBF_ICONONLY) {
                    Ok(hbmp) => {
                        let b64 = hbitmap_to_png_base64(hbmp);
                        let _ = DeleteObject(hbmp);
                        b64
                    }
                    Err(_) => String::new(),
                }
            }
            Err(_) => String::new(),
        };
        CoUninitialize();
        out
    }
}

fn extract_app_icon_cached(id: &str) -> String {
    if let Some(v) = icon_cache().get(id) {
        return v.clone();
    }
    let parse_path = if Path::new(id).exists() {
        id.to_string()
    } else {
        format!(r"shell:AppsFolder\{id}")
    };
    let b64 = extract_path_icon_base64(&parse_path);
    if icon_cache().len() < 400 {
        icon_cache().insert(id.to_string(), b64.clone());
    }
    b64
}

pub fn launcher_trim_cache() {
    let mut g = LAUNCHER_CACHE.lock();
    g.entries = None;
    g.cached_at = None;
    drop(g);
    icon_cache().clear();
    live_icon_cache().clear();
}

pub fn launcher_scan(force: bool) -> Vec<AppEntry> {
    let mut g = LAUNCHER_CACHE.lock();
    if force {
        icon_cache().clear();
    }
    if !force {
        if let (Some(list), Some(at)) = (&g.entries, g.cached_at) {
            if at.elapsed() < Duration::from_secs(120) {
                return list.clone();
            }
        }
    }

    let mut list = Vec::<AppEntry>::new();
    let mut seen = HashSet::<String>::new();
    unsafe {
        let _ = CoInitializeEx(None, COINIT_APARTMENTTHREADED);
        if let Ok(folder) = SHGetKnownFolderItem::<_, IShellItem>(&FOLDERID_AppsFolder, KF_FLAG_DEFAULT, None) {
            if let Ok(enum_items) = folder.BindToHandler::<_, IEnumShellItems>(None, &BHID_EnumItems) {
                let mut batch: [Option<IShellItem>; 1] = [None];
                let mut fetched = 0u32;
                while enum_items.Next(&mut batch, Some(&mut fetched)).is_ok() && fetched > 0 {
                    if let Some(item) = batch[0].take() {
                        let name = item
                            .GetDisplayName(SIGDN_NORMALDISPLAY)
                            .ok()
                            .and_then(|p| {
                                let s = p.to_string().ok();
                                windows::Win32::System::Com::CoTaskMemFree(Some(p.0 as *const _));
                                s
                            })
                            .unwrap_or_default();
                        let path = item
                            .GetDisplayName(SIGDN_DESKTOPABSOLUTEPARSING)
                            .ok()
                            .and_then(|p| {
                                let s = p.to_string().ok();
                                windows::Win32::System::Com::CoTaskMemFree(Some(p.0 as *const _));
                                s
                            })
                            .unwrap_or_default();
                        // Strip shell:AppsFolder prefix if returned verbatim
                        let clean_id = path
                            .strip_prefix(r"::{4234d49b-0245-4df3-b780-3893943456e1}\")
                            .unwrap_or(&path)
                            .to_string();
                        if !name.trim().is_empty() && !clean_id.trim().is_empty() && seen.insert(clean_id.clone()) {
                            let icon = item
                                .cast::<IShellItemImageFactory>()
                                .ok()
                                .and_then(|fac| {
                                    let sz = windows::Win32::Foundation::SIZE { cx: 44, cy: 44 };
                                    fac.GetImage(sz, SIIGBF_ICONONLY).ok().map(|hb| {
                                        let b = hbitmap_to_png_base64(hb);
                                        let _ = DeleteObject(hb);
                                        b
                                    })
                                })
                                .unwrap_or_else(|| extract_app_icon_cached(&clean_id));
                            if icon_cache().len() < 400 {
                                icon_cache().insert(clean_id.clone(), icon.clone());
                            }
                            list.push(AppEntry {
                                id: clean_id,
                                name,
                                icon,
                            });
                        }
                    }
                    fetched = 0;
                }
            }
        }
        CoUninitialize();
    }

    list.sort_by(|a, b| a.name.to_ascii_lowercase().cmp(&b.name.to_ascii_lowercase()));
    g.entries = Some(list.clone());
    g.cached_at = Some(Instant::now());
    list
}

fn shell_open(target: &str) -> bool {
    let w = to_wide(target);
    let open = to_wide("open");
    let h = unsafe {
        ShellExecuteW(
            HWND::default(),
            PCWSTR(open.as_ptr()),
            PCWSTR(w.as_ptr()),
            PCWSTR::null(),
            PCWSTR::null(),
            SW_SHOWNORMAL,
        )
    };
    h.0 as isize > 32
}

pub fn launcher_launch(id: &str) {
    let id = id.trim();
    if id.is_empty() || id.len() > 1024 || id.contains('"') || id.contains('\n') {
        return;
    }
    if Path::new(id).exists() {
        shell_open(id);
    } else {
        let _ = Command::new("explorer.exe")
            .arg(format!(r"shell:AppsFolder\{id}"))
            .creation_flags(CREATE_NO_WINDOW)
            .spawn();
    }
}

pub fn launcher_url(url: &str) {
    let u = url.trim();
    let low = u.to_ascii_lowercase();
    if low.starts_with("http://") || low.starts_with("https://") {
        shell_open(u);
    }
}

pub fn launcher_cmd(cmd: &str) {
    let c = cmd.trim();
    if c.is_empty() || c.len() > 2048 {
        return;
    }
    let _ = Command::new("cmd.exe")
        .raw_arg(format!("/c {c}"))
        .creation_flags(CREATE_NO_WINDOW)
        .spawn();
}

pub fn launcher_open_file_or_script(opt: &str, target: &str) -> (bool, Option<String>) {
    let v = target.trim();
    if v.is_empty() || v.len() > 2048 {
        return (false, Some("Path / command is empty".into()));
    }
    match opt {
        "folder" => {
            if !Path::new(v).is_dir() {
                return (false, Some(format!("Folder not found: {v}")));
            }
            let _ = Command::new("explorer.exe").arg(v).spawn();
            (true, None)
        }
        "ps_hidden" => {
            let _ = Command::new("powershell.exe")
                .args(["-NoProfile", "-ExecutionPolicy", "Bypass", "-Command", v])
                .creation_flags(CREATE_NO_WINDOW)
                .spawn();
            (true, None)
        }
        "ps_visible" => {
            let _ = Command::new("powershell.exe")
                .args(["-NoExit", "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command", v])
                .spawn();
            (true, None)
        }
        _ => {
            if !Path::new(v).exists() {
                return (false, Some(format!("File / folder not found: {v}")));
            }
            if shell_open(v) {
                (true, None)
            } else {
                (false, Some("Failed to open file/folder".into()))
            }
        }
    }
}

// ============================================================================
// Window Control (Alt+Tab, UWP Active App, Live Windows, Window Peek, Manage)
// ============================================================================
#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct ActiveApp {
    pub proc: String,
    pub title: String,
}

#[derive(Clone, Debug, Serialize)]
pub struct PeekWindowInfo {
    pub hwnd: i64,
    pub proc: String,
    pub title: String,
    pub w: i32,
    pub h: i32,
    pub min: bool,
    pub active: bool,
}

#[derive(Clone, Debug)]
pub struct LiveWindowInfo {
    pub hwnd: i64,
    pub proc: String,
    pub title: String,
    pub icon_key: String,
    pub icon: String,
    pub minimized: bool,
    pub active: bool,
}

struct WinCycleState {
    cycle: Vec<isize>,
    cycle_idx: usize,
    last_switch: i64,
    last_hwnd: isize,
    last_pid: u32,
    last_proc: String,
}

static WIN_STATE: Mutex<WinCycleState> = Mutex::new(WinCycleState {
    cycle: Vec::new(),
    cycle_idx: 0,
    last_switch: 0,
    last_hwnd: 0,
    last_pid: 0,
    last_proc: String::new(),
});
static LIVE_ICON_CACHE: OnceLock<DashMap<String, String>> = OnceLock::new();

fn live_icon_cache() -> &'static DashMap<String, String> {
    LIVE_ICON_CACHE.get_or_init(DashMap::new)
}

fn is_protected_proc(name: &str) -> bool {
    matches!(
        name.to_ascii_lowercase().as_str(),
        "system"
            | "idle"
            | "smss"
            | "csrss"
            | "wininit"
            | "winlogon"
            | "services"
            | "lsass"
            | "svchost"
            | "dwm"
            | "explorer"
            | "taskmgr"
            | "pcremote"
            | "alldeck"
            | "audiodg"
            | "fontdrvhost"
            | "sihost"
            | "ctfmon"
            | "runtimebroker"
            | "searchhost"
            | "shellexperiencehost"
    )
}

pub fn try_get_process_exe_path(pid: u32) -> String {
    if pid == 0 {
        return String::new();
    }
    unsafe {
        let Ok(hproc) = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, false, pid) else {
            return String::new();
        };
        let mut buf = [0u16; 512];
        let mut sz = buf.len() as u32;
        let ok = QueryFullProcessImageNameW(
            hproc,
            PROCESS_NAME_WIN32,
            windows::core::PWSTR(buf.as_mut_ptr()),
            &mut sz,
        )
        .is_ok();
        let _ = CloseHandle(hproc);
        if ok && sz > 0 {
            String::from_utf16_lossy(&buf[..sz as usize])
        } else {
            String::new()
        }
    }
}

fn proc_name_from_pid(pid: u32) -> String {
    let exe = try_get_process_exe_path(pid);
    if exe.is_empty() {
        return String::new();
    }
    Path::new(&exe)
        .file_stem()
        .and_then(|s| s.to_str())
        .map(|s| s.to_ascii_lowercase())
        .unwrap_or_default()
}

struct ChildSearch {
    parent_pid: u32,
    found_pid: u32,
}

unsafe extern "system" fn enum_child_proc(child: HWND, data: LPARAM) -> BOOL {
    let st = &mut *(data.0 as *mut ChildSearch);
    let mut cpid = 0u32;
    GetWindowThreadProcessId(child, Some(&mut cpid));
    if cpid != 0 && cpid != st.parent_pid {
        st.found_pid = cpid;
        return BOOL(0);
    }
    BOOL(1)
}

pub fn resolve_real_process(hwnd: HWND, pid: u32) -> (String, u32) {
    let proc = proc_name_from_pid(pid);
    if proc == "applicationframehost" {
        let mut cs = ChildSearch {
            parent_pid: pid,
            found_pid: 0,
        };
        unsafe {
            let _ = EnumChildWindows(hwnd, Some(enum_child_proc), LPARAM(&mut cs as *mut _ as isize));
        }
        if cs.found_pid != 0 {
            let cp = proc_name_from_pid(cs.found_pid);
            if !cp.is_empty() {
                return (cp, cs.found_pid);
            }
        }
    }
    (proc, pid)
}

fn get_window_title(hwnd: HWND) -> String {
    unsafe {
        let len = GetWindowTextLengthW(hwnd);
        if len <= 0 {
            return String::new();
        }
        let mut buf = vec![0u16; (len as usize).min(512) + 1];
        let got = GetWindowTextW(hwnd, &mut buf);
        if got > 0 {
            String::from_utf16_lossy(&buf[..got as usize])
        } else {
            String::new()
        }
    }
}

fn is_alt_tab_window(h: HWND, shell: HWND) -> bool {
    if h.0.is_null() || h == shell {
        return false;
    }
    unsafe {
        if !IsWindowVisible(h).as_bool() || !IsWindowEnabled(h).as_bool() {
            return false;
        }
        if GetWindowTextLengthW(h) <= 0 {
            return false;
        }
        let ex = GetWindowLongW(h, GWL_EXSTYLE) as u32;
        if (ex & WS_EX_TOOLWINDOW.0) != 0 || (ex & WS_EX_NOACTIVATE.0) != 0 {
            return false;
        }
        if (ex & WS_EX_APPWINDOW.0) == 0 && GetWindow(h, GW_OWNER).map(|w| !w.0.is_null()).unwrap_or(false) {
            return false;
        }
        let mut cloaked = 0i32;
        if DwmGetWindowAttribute(
            h,
            DWMWA_CLOAKED,
            &mut cloaked as *mut _ as *mut _,
            std::mem::size_of::<i32>() as u32,
        )
        .is_ok()
            && cloaked != 0
        {
            return false;
        }
        true
    }
}

struct EnumWinCtx {
    shell: HWND,
    out: Vec<HWND>,
}

unsafe extern "system" fn enum_win_proc(h: HWND, data: LPARAM) -> BOOL {
    let ctx = &mut *(data.0 as *mut EnumWinCtx);
    if is_alt_tab_window(h, ctx.shell) {
        ctx.out.push(h);
    }
    BOOL(1)
}

fn list_windows() -> Vec<HWND> {
    let mut ctx = EnumWinCtx {
        shell: unsafe { GetShellWindow() },
        out: Vec::with_capacity(32),
    };
    unsafe {
        let _ = EnumWindows(Some(enum_win_proc), LPARAM(&mut ctx as *mut _ as isize));
    }
    ctx.out
}

fn active_root() -> HWND {
    unsafe {
        let fg = GetForegroundWindow();
        if fg.0.is_null() {
            return HWND::default();
        }
        let root = GetAncestor(fg, GA_ROOT);
        if root.0.is_null() { fg } else { root }
    }
}

pub fn bring_to_front(target: HWND) {
    if target.0.is_null() {
        return;
    }
    unsafe {
        if IsIconic(target).as_bool() {
            let _ = ShowWindow(target, SW_RESTORE);
        }
        let fg = GetForegroundWindow();
        if fg == target {
            return;
        }
        let cur_tid = GetCurrentThreadId();
        let fg_tid = if !fg.0.is_null() {
            GetWindowThreadProcessId(fg, None)
        } else {
            0
        };
        let tgt_tid = GetWindowThreadProcessId(target, None);
        let att_fg = fg_tid != 0 && fg_tid != cur_tid && AttachThreadInput(cur_tid, fg_tid, true).as_bool();
        let att_tgt = tgt_tid != 0 && tgt_tid != cur_tid && tgt_tid != fg_tid && AttachThreadInput(cur_tid, tgt_tid, true).as_bool();
        let _ = SetForegroundWindow(target);
        SwitchToThisWindow(target, true);
        if att_tgt {
            let _ = AttachThreadInput(cur_tid, tgt_tid, false);
        }
        if att_fg {
            let _ = AttachThreadInput(cur_tid, fg_tid, false);
        }
    }
}

pub fn switch_window(reverse: bool) {
    let target = {
        let mut g = WIN_STATE.lock();
        let now = tick_ms();
        let fg = active_root().0 as isize;

        if now - g.last_switch > 2500 || g.cycle.len() < 2 {
            g.cycle = list_windows().into_iter().map(|h| h.0 as isize).collect();
            g.cycle_idx = g.cycle.iter().position(|&h| h == fg).unwrap_or(0);
        } else {
            g.cycle.retain(|&h| unsafe { IsWindow(HWND(h as *mut _)).as_bool() });
            if g.cycle.len() < 2 {
                g.cycle = list_windows().into_iter().map(|h| h.0 as isize).collect();
                g.cycle_idx = g.cycle.iter().position(|&h| h == fg).unwrap_or(0);
            }
        }
        if g.cycle.is_empty() {
            return;
        }
        let chosen = if g.cycle.len() == 1 {
            g.cycle[0]
        } else {
            let n = g.cycle.len() as isize;
            let step: isize = if reverse { -1 } else { 1 };
            g.cycle_idx = ((g.cycle_idx as isize + step + n) % n) as usize;
            if g.cycle[g.cycle_idx] == fg {
                g.cycle_idx = ((g.cycle_idx as isize + step + n) % n) as usize;
            }
            g.cycle[g.cycle_idx]
        };
        g.last_switch = now;
        HWND(chosen as *mut _)
    };
    bring_to_front(target);
}

pub fn get_active_app() -> ActiveApp {
    let hwnd = active_root();
    let shell = unsafe { GetShellWindow() };
    if hwnd.0.is_null() || hwnd == shell {
        return ActiveApp {
            proc: String::new(),
            title: String::new(),
        };
    }
    let title = get_window_title(hwnd);
    let mut pid = 0u32;
    unsafe {
        GetWindowThreadProcessId(hwnd, Some(&mut pid));
    }
    if pid == 0 {
        return ActiveApp {
            proc: String::new(),
            title,
        };
    }
    let proc = {
        let mut g = WIN_STATE.lock();
        let h_raw = hwnd.0 as isize;
        if h_raw == g.last_hwnd && pid == g.last_pid && !g.last_proc.is_empty() && g.last_proc != "applicationframehost" {
            g.last_proc.clone()
        } else {
            let (p, _) = resolve_real_process(hwnd, pid);
            g.last_hwnd = h_raw;
            g.last_pid = pid;
            g.last_proc = p.clone();
            p
        }
    };
    if proc == "progman" || proc == "workerw" || (proc == "explorer" && (title.is_empty() || title == "Program Manager")) {
        return ActiveApp {
            proc: String::new(),
            title: String::new(),
        };
    }
    ActiveApp { proc, title }
}

pub fn list_open_windows() -> Vec<ActiveApp> {
    let mut res = Vec::new();
    let mut seen = HashSet::<String>::new();
    for h in list_windows() {
        let title = get_window_title(h).trim().to_string();
        let mut pid = 0u32;
        unsafe {
            GetWindowThreadProcessId(h, Some(&mut pid));
        }
        if pid == 0 {
            continue;
        }
        let (proc, _) = resolve_real_process(h, pid);
        if proc.is_empty() || proc == "pcremote" || proc == "alldeck" {
            continue;
        }
        if seen.insert(proc.clone()) {
            res.push(ActiveApp { proc, title });
        }
    }
    res.sort_by(|a, b| a.proc.cmp(&b.proc));
    res
}

fn extract_live_icon_base64(hwnd: HWND, exe_path: &str, cache_key: &str) -> String {
    if let Some(v) = live_icon_cache().get(cache_key) {
        return v.clone();
    }
    let mut b64 = if !exe_path.is_empty() && Path::new(exe_path).exists() {
        extract_path_icon_base64(exe_path)
    } else {
        String::new()
    };

    if b64.is_empty() && !hwnd.0.is_null() {
        let mut hicon = HICON::default();
        for kind in [ICON_BIG, ICON_SMALL2, ICON_SMALL] {
            let mut res = 0usize;
            let sent = unsafe {
                SendMessageTimeoutW(
                    hwnd,
                    WM_GETICON,
                    windows::Win32::Foundation::WPARAM(kind as usize),
                    LPARAM(0),
                    SMTO_ABORTIFHUNG | SMTO_BLOCK,
                    70,
                    Some(&mut res),
                )
            };
            if sent.0 != 0 && res != 0 {
                hicon = HICON(res as *mut _);
                break;
            }
        }
        if hicon.is_invalid() {
            let mut ptr = unsafe { GetClassLongPtrW(hwnd, GCLP_HICON) };
            if ptr == 0 {
                ptr = unsafe { GetClassLongPtrW(hwnd, GCLP_HICONSM) };
            }
            if ptr != 0 {
                hicon = HICON(ptr as *mut _);
            }
        }
        if !hicon.is_invalid() {
            b64 = hicon_to_png_base64(hicon);
        }
    }

    if live_icon_cache().len() >= 160 {
        live_icon_cache().clear();
    }
    live_icon_cache().insert(cache_key.to_string(), b64.clone());
    b64
}

pub fn list_live_windows() -> Vec<LiveWindowInfo> {
    let mut res = Vec::new();
    let my_pid = std::process::id();
    let fg = active_root();
    for h in list_windows() {
        let mut pid = 0u32;
        unsafe {
            GetWindowThreadProcessId(h, Some(&mut pid));
        }
        if pid == 0 || pid == my_pid {
            continue;
        }
        let (proc, real_pid) = resolve_real_process(h, pid);
        if proc.is_empty() || matches!(proc.as_str(), "pcremote" | "alldeck" | "progman" | "workerw") {
            continue;
        }
        let title = get_window_title(h).trim().to_string();
        if title.is_empty() || (proc == "explorer" && title.eq_ignore_ascii_case("Program Manager")) {
            continue;
        }
        let exe_path = try_get_process_exe_path(real_pid);
        let icon_key = if !exe_path.is_empty() {
            exe_path.to_ascii_lowercase()
        } else if proc == "applicationframehost" {
            format!("{proc}:{}", title.to_ascii_lowercase())
        } else {
            proc.clone()
        };
        let icon = extract_live_icon_base64(h, &exe_path, &icon_key);
        let minimized = unsafe { IsIconic(h).as_bool() };
        res.push(LiveWindowInfo {
            hwnd: h.0 as isize as i64,
            proc,
            title,
            icon_key,
            icon,
            minimized,
            active: h == fg,
        });
        if res.len() >= 48 {
            break;
        }
    }
    res
}

pub fn try_get_window_capture_rects(hwnd: HWND) -> Option<(RectI, RectI, bool)> {
    if hwnd.0.is_null() || !unsafe { IsWindow(hwnd).as_bool() } {
        return None;
    }
    if unsafe { IsIconic(hwnd).as_bool() } {
        return Some((RectI::default(), RectI::default(), true));
    }
    let mut wr = RECT::default();
    if unsafe { GetWindowRect(hwnd, &mut wr).is_err() } {
        return None;
    }
    let raw_w = wr.right - wr.left;
    let raw_h = wr.bottom - wr.top;
    if raw_w < 16 || raw_h < 16 {
        return None;
    }
    let win_rect = RectI::from_ltrb(wr.left, wr.top, wr.right, wr.bottom);
    let mut er = RECT::default();
    if unsafe {
        DwmGetWindowAttribute(
            hwnd,
            DWMWA_EXTENDED_FRAME_BOUNDS,
            &mut er as *mut _ as *mut _,
            std::mem::size_of::<RECT>() as u32,
        )
        .is_ok()
    } && er.right > er.left
        && er.bottom > er.top
    {
        let l = er.left.clamp(wr.left, wr.right - 1);
        let t = er.top.clamp(wr.top, wr.bottom - 1);
        let r = er.right.clamp(l + 1, wr.right);
        let b = er.bottom.clamp(t + 1, wr.bottom);
        if r - l >= 16 && b - t >= 16 {
            return Some((win_rect, RectI::from_ltrb(l, t, r, b), false));
        }
    }
    Some((win_rect, win_rect, false))
}

pub fn list_peek_windows() -> Vec<PeekWindowInfo> {
    let mut res = Vec::new();
    let my_pid = std::process::id();
    let fg = active_root();
    for h in list_windows() {
        let mut pid = 0u32;
        unsafe {
            GetWindowThreadProcessId(h, Some(&mut pid));
        }
        if pid == 0 || pid == my_pid {
            continue;
        }
        let (proc, _) = resolve_real_process(h, pid);
        if proc.is_empty() || matches!(proc.as_str(), "pcremote" | "alldeck" | "progman" | "workerw") {
            continue;
        }
        let title = get_window_title(h).trim().to_string();
        if title.is_empty() || (proc == "explorer" && title.eq_ignore_ascii_case("Program Manager")) {
            continue;
        }
        let min = unsafe { IsIconic(h).as_bool() };
        let (mut w, mut ht) = (0, 0);
        if !min {
            if let Some((_, vr, _)) = try_get_window_capture_rects(h) {
                w = vr.width;
                ht = vr.height;
                if w < 64 || ht < 64 {
                    continue;
                }
            }
        }
        res.push(PeekWindowInfo {
            hwnd: h.0 as isize as i64,
            proc,
            title,
            w,
            h: ht,
            min,
            active: h == fg,
        });
    }
    res
}

pub fn try_get_window_info(hwnd: HWND) -> Option<(String, String)> {
    if hwnd.0.is_null() || !unsafe { IsWindow(hwnd).as_bool() } {
        return None;
    }
    let mut pid = 0u32;
    unsafe {
        GetWindowThreadProcessId(hwnd, Some(&mut pid));
    }
    let proc = if pid != 0 {
        resolve_real_process(hwnd, pid).0
    } else {
        String::new()
    };
    let mut title = get_window_title(hwnd).trim().to_string();
    if title.is_empty() {
        title = if !proc.is_empty() { proc.clone() } else { "Window".into() };
    }
    Some((proc, title))
}

pub fn restore_window(hwnd: HWND) -> bool {
    if hwnd.0.is_null() || !unsafe { IsWindow(hwnd).as_bool() } {
        return false;
    }
    unsafe {
        if IsIconic(hwnd).as_bool() {
            let _ = ShowWindow(hwnd, SW_RESTORE);
        }
    }
    bring_to_front(hwnd);
    true
}

pub fn minimize_window(hwnd: HWND) -> bool {
    if hwnd.0.is_null() || !unsafe { IsWindow(hwnd).as_bool() } {
        return false;
    }
    unsafe { ShowWindow(hwnd, SW_MINIMIZE).as_bool() }
}

pub fn close_window(hwnd: HWND) -> bool {
    if hwnd.0.is_null() || !unsafe { IsWindow(hwnd).as_bool() } {
        return false;
    }
    unsafe { PostMessageW(hwnd, WM_CLOSE, windows::Win32::Foundation::WPARAM(0), LPARAM(0)).is_ok() }
}

fn find_window_by_target(target: &str) -> HWND {
    let mut q = target.trim().to_ascii_lowercase();
    if let Some(stem) = q.strip_suffix(".exe") {
        q = stem.to_string();
    }
    if q.is_empty() {
        return HWND::default();
    }
    let mut title_match = HWND::default();
    for h in list_windows() {
        let mut pid = 0u32;
        unsafe {
            GetWindowThreadProcessId(h, Some(&mut pid));
        }
        if pid != 0 {
            let (proc, _) = resolve_real_process(h, pid);
            if proc == q || (q.len() >= 3 && proc.contains(&q)) {
                return h;
            }
        }
        if title_match.0.is_null() {
            let t = get_window_title(h).to_ascii_lowercase();
            if t.contains(&q) {
                title_match = h;
            }
        }
    }
    title_match
}

pub fn is_window_open(target: &str) -> bool {
    let mut q = target.trim().to_ascii_lowercase();
    if let Some(stem) = q.strip_suffix(".exe") {
        q = stem.to_string();
    }
    if q.is_empty() {
        return false;
    }
    if !find_window_by_target(&q).0.is_null() {
        return true;
    }
    // Check running process list via EnumProcesses
    let mut pids = [0u32; 1024];
    let mut needed = 0u32;
    if unsafe {
        windows::Win32::System::ProcessStatus::EnumProcesses(
            pids.as_mut_ptr(),
            (pids.len() * 4) as u32,
            &mut needed,
        )
        .is_ok()
    } {
        let count = (needed as usize / 4).min(pids.len());
        for &pid in &pids[..count] {
            if pid != 0 && proc_name_from_pid(pid) == q {
                return true;
            }
        }
    }
    false
}

pub fn manage_window(action: &str, target: Option<&str>) -> (bool, Option<String>) {
    let act = action.trim().to_ascii_lowercase();
    let act = if act.is_empty() { "focus" } else { act.as_str() };
    let mut q = target.unwrap_or("").trim().to_string();
    if q.to_ascii_lowercase().ends_with(".exe") {
        q.truncate(q.len() - 4);
    }

    if act == "kill" {
        if q.is_empty() {
            return (false, Some("App name to close is empty".into()));
        }
        if is_protected_proc(&q) {
            return (false, Some(format!("System process \"{q}\" is protected and cannot be force-closed")));
        }
        let mut killed = 0;
        let mut pids = [0u32; 1024];
        let mut needed = 0u32;
        if unsafe {
            windows::Win32::System::ProcessStatus::EnumProcesses(
                pids.as_mut_ptr(),
                (pids.len() * 4) as u32,
                &mut needed,
            )
            .is_ok()
        } {
            let count = (needed as usize / 4).min(pids.len());
            for &pid in &pids[..count] {
                if pid == 0 {
                    continue;
                }
                let p = proc_name_from_pid(pid);
                if p.eq_ignore_ascii_case(&q) && !is_protected_proc(&p) {
                    if let Ok(hp) = unsafe { OpenProcess(PROCESS_TERMINATE, false, pid) } {
                        if unsafe { TerminateProcess(hp, 1).is_ok() } {
                            killed += 1;
                        }
                        unsafe {
                            let _ = CloseHandle(hp);
                        }
                    }
                }
            }
        }
        return if killed > 0 {
            (true, None)
        } else {
            (false, Some(format!("App \"{q}\" is not currently running")))
        };
    }

    let hwnd = if !q.is_empty() {
        find_window_by_target(&q)
    } else {
        active_root()
    };
    if hwnd.0.is_null() {
        return (
            false,
            Some(if !q.is_empty() {
                format!("Window \"{q}\" not found")
            } else {
                "No active window".into()
            }),
        );
    }

    match act {
        "maximize" => {
            bring_to_front(hwnd);
            unsafe {
                let _ = ShowWindow(hwnd, SW_MAXIMIZE);
            }
        }
        "minimize" => {
            unsafe {
                let _ = ShowWindow(hwnd, SW_MINIMIZE);
            }
        }
        "snap_left" => {
            bring_to_front(hwnd);
            std::thread::sleep(Duration::from_millis(60));
            input::combo(&["win".into()], "Left");
        }
        "snap_right" => {
            bring_to_front(hwnd);
            std::thread::sleep(Duration::from_millis(60));
            input::combo(&["win".into()], "Right");
        }
        "close" => {
            close_window(hwnd);
        }
        _ => bring_to_front(hwnd),
    }
    (true, None)
}

// ============================================================================
// SystemControl (Brightness LCD IOCTL + DDC/CI + Gamma, WinRT Wi-Fi / Bluetooth)
// ============================================================================
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SysSnap {
    pub wifi: String,
    pub bt: String,
    pub brightness: i32,
    pub timer_action: String,
    pub timer_sec: i32,
}

struct BrightQueue {
    pending: i32,
    running: bool,
}

static BRIGHT_QUEUE: Mutex<BrightQueue> = Mutex::new(BrightQueue {
    pending: -1,
    running: false,
});
static BRIGHT_APPLIED_CB: OnceLock<Arc<dyn Fn() + Send + Sync>> = OnceLock::new();
static LCD_STATE: AtomicI32 = AtomicI32::new(0);
static LCD_CHECKED_AT: AtomicI64 = AtomicI64::new(0);
static SOFT_BRIGHT: AtomicI32 = AtomicI32::new(100);
static RADIO_ACCESS: AtomicI32 = AtomicI32::new(0);
static LAST_RADIO_CHECK: AtomicI64 = AtomicI64::new(0);
static RADIO_CACHE: Mutex<(String, String)> = Mutex::new((String::new(), String::new()));

pub fn set_brightness_applied_cb(cb: Arc<dyn Fn() + Send + Sync>) {
    let _ = BRIGHT_APPLIED_CB.set(cb);
}

pub fn invalidate_radio_cache() {
    LAST_RADIO_CHECK.store(0, Ordering::Release);
}

pub fn set_power_plan(plan: &str) {
    let guid = match plan {
        "saver" => "a1841308-3541-4fab-bc81-f71556f20b4a",
        "high" => "8c5e7fda-e8bf-4a96-9a85-a6e23a8c635c",
        _ => "381b4222-f694-41f0-9685-ff5bb260df2e",
    };
    let _ = Command::new("powercfg.exe")
        .args(["/setactive", guid])
        .creation_flags(CREATE_NO_WINDOW)
        .spawn();
}

pub fn sys_snapshot(force_radio: bool) -> SysSnap {
    let now = tick_ms();
    let (mut wifi, mut bt) = {
        let g = RADIO_CACHE.lock();
        (
            if g.0.is_empty() { "none".to_string() } else { g.0.clone() },
            if g.1.is_empty() { "none".to_string() } else { g.1.clone() },
        )
    };
    if force_radio || now - LAST_RADIO_CHECK.load(Ordering::Acquire) >= 10_000 {
        if let Some((w, b)) = read_radios_sync() {
            wifi = w.clone();
            bt = b.clone();
            *RADIO_CACHE.lock() = (w, b);
            LAST_RADIO_CHECK.store(now, Ordering::Release);
        }
    }
    let brightness = get_brightness();
    let (timer_action, timer_sec) = power_timer_status();
    SysSnap {
        wifi,
        bt,
        brightness,
        timer_action,
        timer_sec,
    }
}

fn read_radios_sync() -> Option<(String, String)> {
    let mut acc = RADIO_ACCESS.load(Ordering::Acquire);
    if acc == 0 {
        let st = Radio::RequestAccessAsync().ok()?.get().ok()?;
        acc = if st == RadioAccessStatus::Allowed { 1 } else { -1 };
        RADIO_ACCESS.store(acc, Ordering::Release);
    }
    if acc != 1 {
        return None;
    }
    let list = Radio::GetRadiosAsync().ok()?.get().ok()?;
    let (mut has_w, mut w_on, mut has_b, mut b_on) = (false, false, false, false);
    for r in list {
        if let Ok(kind) = r.Kind() {
            let on = r.State().ok() == Some(RadioState::On);
            if kind == RadioKind::WiFi {
                has_w = true;
                if on { w_on = true; }
            } else if kind == RadioKind::Bluetooth {
                has_b = true;
                if on { b_on = true; }
            }
        }
    }
    let w = if has_w { if w_on { "on" } else { "off" } } else { "none" }.to_string();
    let b = if has_b { if b_on { "on" } else { "off" } } else { "none" }.to_string();
    Some((w, b))
}

pub fn toggle_wifi() -> (bool, Option<String>) {
    toggle_radio(RadioKind::WiFi, "Wi-Fi")
}

pub fn toggle_bluetooth() -> (bool, Option<String>) {
    toggle_radio(RadioKind::Bluetooth, "Bluetooth")
}

fn toggle_radio(kind: RadioKind, label: &str) -> (bool, Option<String>) {
    let Ok(op) = Radio::RequestAccessAsync() else {
        return (false, Some(format!("Failed to access {label}")));
    };
    let Ok(access) = op.get() else {
        return (false, Some(format!("Failed to access {label}")));
    };
    RADIO_ACCESS.store(if access == RadioAccessStatus::Allowed { 1 } else { -1 }, Ordering::Release);
    if access != RadioAccessStatus::Allowed {
        return (false, Some(format!("Windows denied permission to toggle {label}")));
    }
    let Ok(list_op) = Radio::GetRadiosAsync() else {
        return (false, Some(format!("Failed to list {label}")));
    };
    let Ok(radios) = list_op.get() else {
        return (false, Some(format!("Failed to list {label}")));
    };
    let matching: Vec<Radio> = radios
        .into_iter()
        .filter(|r| r.Kind().ok() == Some(kind))
        .collect();
    if matching.is_empty() {
        return (false, Some(format!("{label} is not available on this PC")));
    }
    let any_on = matching.iter().any(|r| r.State().ok() == Some(RadioState::On));
    let target = if any_on { RadioState::Off } else { RadioState::On };
    let mut ok = false;
    for r in matching {
        if let Ok(sop) = r.SetStateAsync(target) {
            if sop.get().ok() == Some(RadioAccessStatus::Allowed) {
                ok = true;
            }
        }
    }
    if !ok {
        return (false, Some(format!("Failed to toggle {label}")));
    }
    invalidate_radio_cache();
    std::thread::sleep(Duration::from_millis(250));
    (true, None)
}

pub fn queue_brightness(pct: i32) {
    let pct = pct.clamp(0, 100);
    let start = {
        let mut g = BRIGHT_QUEUE.lock();
        g.pending = pct;
        if g.running {
            false
        } else {
            g.running = true;
            true
        }
    };
    if !start {
        return;
    }
    std::thread::spawn(|| {
        loop {
            let target = {
                let mut g = BRIGHT_QUEUE.lock();
                if g.pending < 0 {
                    g.running = false;
                    break;
                }
                let t = g.pending;
                g.pending = -1;
                t
            };
            apply_brightness(target);
        }
        if let Some(cb) = BRIGHT_APPLIED_CB.get() {
            cb();
        }
    });
}

fn lcd_allowed() -> bool {
    LCD_STATE.load(Ordering::Acquire) != -1 || tick_ms() - LCD_CHECKED_AT.load(Ordering::Acquire) > 60_000
}

fn get_brightness() -> i32 {
    if lcd_allowed() {
        if let Some(v) = lcd_get_brightness() {
            SOFT_BRIGHT.store(v, Ordering::Release);
            LCD_STATE.store(1, Ordering::Release);
            LCD_CHECKED_AT.store(tick_ms(), Ordering::Release);
            return v;
        }
        LCD_STATE.store(-1, Ordering::Release);
        LCD_CHECKED_AT.store(tick_ms(), Ordering::Release);
    }
    if let Some(d) = try_get_ddc_brightness() {
        return d;
    }
    SOFT_BRIGHT.load(Ordering::Acquire)
}

fn apply_brightness(pct: i32) {
    SOFT_BRIGHT.store(pct, Ordering::Release);
    if lcd_allowed() {
        if lcd_set_brightness(pct) {
            LCD_STATE.store(1, Ordering::Release);
            LCD_CHECKED_AT.store(tick_ms(), Ordering::Release);
            return;
        }
        LCD_STATE.store(-1, Ordering::Release);
        LCD_CHECKED_AT.store(tick_ms(), Ordering::Release);
    }
    if try_set_ddc_brightness(pct) {
        return;
    }
    try_set_gamma_brightness(pct);
}

unsafe extern "system" fn ddc_get_proc(hmon: HMONITOR, _: HDC, _: *mut RECT, data: LPARAM) -> BOOL {
    let found = &mut *(data.0 as *mut i32);
    let mut n = 0u32;
    if GetNumberOfPhysicalMonitorsFromHMONITOR(hmon, &mut n).is_err() || n == 0 {
        return BOOL(1);
    }
    let mut arr = vec![PHYSICAL_MONITOR::default(); n as usize];
    if GetPhysicalMonitorsFromHMONITOR(hmon, &mut arr).is_err() {
        return BOOL(1);
    }
    for pm in &arr {
        let (mut cur, mut max) = (0u32, 0u32);
        if GetVCPFeatureAndVCPFeatureReply(pm.hPhysicalMonitor, 0x10, None, &mut cur, Some(&mut max)) != 0 && max > 0 {
            *found = ((cur as f64 * 100.0 / max as f64).round() as i32).clamp(0, 100);
            let _ = DestroyPhysicalMonitors(&arr);
            return BOOL(0);
        }
        let (mut min_b, mut cur_b, mut max_b) = (0u32, 0u32, 0u32);
        if GetMonitorBrightness(pm.hPhysicalMonitor, &mut min_b, &mut cur_b, &mut max_b) != 0 && max_b > min_b {
            *found = (((cur_b - min_b) as f64 * 100.0 / (max_b - min_b) as f64).round() as i32).clamp(0, 100);
            let _ = DestroyPhysicalMonitors(&arr);
            return BOOL(0);
        }
    }
    let _ = DestroyPhysicalMonitors(&arr);
    BOOL(1)
}

fn try_get_ddc_brightness() -> Option<i32> {
    let mut found = -1i32;
    unsafe {
        let _ = EnumDisplayMonitors(HDC::default(), None, Some(ddc_get_proc), LPARAM(&mut found as *mut _ as isize));
    }
    if found >= 0 { Some(found) } else { None }
}

struct DdcSetCtx {
    pct: i32,
    any: bool,
}

unsafe extern "system" fn ddc_set_proc(hmon: HMONITOR, _: HDC, _: *mut RECT, data: LPARAM) -> BOOL {
    let ctx = &mut *(data.0 as *mut DdcSetCtx);
    let mut n = 0u32;
    if GetNumberOfPhysicalMonitorsFromHMONITOR(hmon, &mut n).is_err() || n == 0 {
        return BOOL(1);
    }
    let mut arr = vec![PHYSICAL_MONITOR::default(); n as usize];
    if GetPhysicalMonitorsFromHMONITOR(hmon, &mut arr).is_err() {
        return BOOL(1);
    }
    for pm in &arr {
        let (mut _cur, mut max) = (0u32, 0u32);
        if GetVCPFeatureAndVCPFeatureReply(pm.hPhysicalMonitor, 0x10, None, &mut _cur, Some(&mut max)) != 0 && max > 0 {
            let v = (max as f64 * (ctx.pct as f64 / 100.0)).round() as u32;
            if SetVCPFeature(pm.hPhysicalMonitor, 0x10, v) != 0 {
                ctx.any = true;
                continue;
            }
        }
        let (mut min_b, mut _cur_b, mut max_b) = (0u32, 0u32, 0u32);
        if GetMonitorBrightness(pm.hPhysicalMonitor, &mut min_b, &mut _cur_b, &mut max_b) != 0 && max_b > min_b {
            let v = min_b + ((max_b - min_b) as f64 * (ctx.pct as f64 / 100.0)).round() as u32;
            if SetMonitorBrightness(pm.hPhysicalMonitor, v) != 0 {
                ctx.any = true;
            }
        }
    }
    let _ = DestroyPhysicalMonitors(&arr);
    BOOL(1)
}

fn try_set_ddc_brightness(pct: i32) -> bool {
    let mut ctx = DdcSetCtx { pct, any: false };
    unsafe {
        let _ = EnumDisplayMonitors(HDC::default(), None, Some(ddc_set_proc), LPARAM(&mut ctx as *mut _ as isize));
    }
    ctx.any
}

fn try_set_gamma_brightness(pct: i32) {
    unsafe {
        let hdc = GetDC(HWND::default());
        if hdc.is_invalid() {
            return;
        }
        let factor = 0.50 + 0.50 * (pct.clamp(0, 100) as f64 / 100.0);
        let mut ramp = [[0u16; 256]; 3];
        for i in 0..256 {
            let v = ((i as f64 * 257.0 * factor).round() as i32).clamp(0, 65535) as u16;
            ramp[0][i] = v;
            ramp[1][i] = v;
            ramp[2][i] = v;
        }
        let _ = SetDeviceGammaRamp(hdc, ramp.as_ptr() as *const _);
        let _ = ReleaseDC(HWND::default(), hdc);
    }
}

// ============================================================================
// MacroRunner (All 18 Step Types + Infinite Loop + Cancel + State Sync)
// ============================================================================
#[derive(Clone, Debug, Serialize)]
pub struct MacroState {
    pub running: bool,
    pub id: String,
    pub name: String,
    pub step: i32,
    pub total_steps: i32,
    pub r#loop: i32,
    pub total_loops: i32,
    pub label: String,
}

pub struct MacroRunner {
    cancel_gen: AtomicU64,
    active_cancel: Mutex<Option<Arc<AtomicBool>>>,
    on_state_changed: Mutex<Option<Arc<dyn Fn(&str) + Send + Sync>>>,
}

impl MacroRunner {
    pub fn new() -> Arc<Self> {
        Arc::new(Self {
            cancel_gen: AtomicU64::new(0),
            active_cancel: Mutex::new(None),
            on_state_changed: Mutex::new(None),
        })
    }

    pub fn set_on_state_changed(&self, cb: Arc<dyn Fn(&str) + Send + Sync>) {
        *self.on_state_changed.lock() = Some(cb);
    }

    fn notify_state(&self, kind: &str) {
        if let Some(cb) = self.on_state_changed.lock().clone() {
            cb(kind);
        }
    }

    pub fn cancel_gen(&self) -> u64 {
        self.cancel_gen.load(Ordering::Acquire)
    }

    pub fn cancel(&self) {
        self.cancel_gen.fetch_add(1, Ordering::AcqRel);
        if let Some(flag) = self.active_cancel.lock().take() {
            flag.store(true, Ordering::Release);
        }
        input::release_all_held_keys();
        if let Some(h) = AUDIO_HOOKS.get() {
            (h.stop_all_sounds)();
        }
    }

    fn step_desc(s: &Value) -> String {
        let k = j_str(s, "k").unwrap_or("");
        let opt = j_str(s, "opt").unwrap_or("");
        match k {
            "launch" => format!(
                "Opening {}",
                j_str(s, "name").filter(|n| !n.is_empty()).unwrap_or("app")
            ),
            "url" => "Opening URL".into(),
            "cmd" => "Running command".into(),
            "key" => "Pressing hotkey".into(),
            "text" => "Typing text".into(),
            "sys" => "System control".into(),
            "sound" => format!(
                "Playing {}",
                j_str(s, "name").filter(|n| !n.is_empty()).unwrap_or("sound")
            ),
            "delay" => format!("Delay {} ms", j_i32(s, "ms", 0).clamp(0, 60_000)),
            "mouse" => match opt {
                "move" => "Moving cursor",
                "drag" => "Dragging cursor",
                "dclick" => "Double click",
                "rclick" => "Right click",
                "mclick" => "Middle click",
                "down" => "Holding left click",
                "up" => "Releasing left click",
                "scroll" => "Scrolling mouse",
                _ => "Left click",
            }
            .into(),
            "window" => match opt {
                "focus" => "Focusing window",
                "maximize" => "Maximizing window",
                "minimize" => "Minimizing window",
                "snap_left" => "Snapping window left",
                "snap_right" => "Snapping window right",
                "kill" => "Force closing app",
                _ => "Closing window",
            }
            .into(),
            "wait" => match opt {
                "win_close" => "Waiting for window close",
                "sound_done" => "Waiting for sound",
                _ => "Waiting for app",
            }
            .into(),
            "audio" => match opt {
                "output" => "Switching audio output",
                "app_vol" => "Setting app volume",
                "app_mute" => "Muting app",
                "app_unmute" => "Unmuting app",
                "vol_up" => "Volume up",
                "vol_down" => "Volume down",
                _ => "Audio control",
            }
            .into(),
            "clipboard" => if opt == "copy" { "Copying to clipboard" } else { "Pasting text" }.into(),
            "template" => "Dynamic text".into(),
            "key_hold" => format!("Holding key ({} ms)", j_i32(s, "ms", 500).clamp(50, 15_000)),
            "file" => if opt.starts_with("ps") { "Running PowerShell" } else { "Opening file / folder" }.into(),
            "http" => format!(
                "HTTP {}",
                if opt.trim().is_empty() { "GET".to_string() } else { opt.to_ascii_uppercase() }
            ),
            _ => "Running step".into(),
        }
    }

    pub fn run(
        self: &Arc<Self>,
        id: String,
        name: String,
        steps: Vec<Value>,
        repeat: i32,
        step_delay_ms: i32,
        on_progress: Arc<dyn Fn(MacroState) + Send + Sync>,
        on_error: Arc<dyn Fn(String) + Send + Sync>,
    ) {
        if steps.is_empty() {
            return;
        }
        let steps: Vec<Value> = steps.into_iter().take(200).collect();
        let infinite = repeat == 0;
        let total_loops = if infinite { 0 } else { repeat.clamp(1, 99) };
        let inter_delay = step_delay_ms.clamp(0, 20_000) as u64;

        let cancel_flag = Arc::new(AtomicBool::new(false));
        if let Some(prev) = self.active_cancel.lock().replace(cancel_flag.clone()) {
            prev.store(true, Ordering::Release);
        }
        let me = Arc::clone(self);

        tokio::spawn(async move {
            let mut r = 0;
            'outer: while infinite || r < total_loops {
                let loop_start = Instant::now();
                for (i, s) in steps.iter().enumerate() {
                    if cancel_flag.load(Ordering::Acquire) {
                        break 'outer;
                    }
                    on_progress(MacroState {
                        running: true,
                        id: id.clone(),
                        name: name.clone(),
                        step: (i + 1) as i32,
                        total_steps: steps.len() as i32,
                        r#loop: r + 1,
                        total_loops,
                        label: Self::step_desc(s),
                    });

                    let k = j_str(s, "k").unwrap_or("");
                    let opt = j_str(s, "opt").unwrap_or("");
                    match k {
                        "launch" => launcher_launch(j_str(s, "v").unwrap_or("")),
                        "url" => launcher_url(j_str(s, "v").unwrap_or("")),
                        "cmd" => launcher_cmd(&expand_variables(j_str(s, "v").unwrap_or(""))),
                        "key" => {
                            input::combo(&j_str_list(s, "mods"), j_str(s, "key").unwrap_or(""));
                        }
                        "text" => {
                            let txt = expand_variables(j_str(s, "v").unwrap_or(""));
                            tokio::task::spawn_blocking(move || input::type_text(0, &txt)).await.ok();
                            if j_str(s, "key") == Some("enter") {
                                if !sleep_cancelable(60, &cancel_flag).await {
                                    break 'outer;
                                }
                                input::combo(&[], "Enter");
                            }
                        }
                        "sys" => {
                            me.exec_sys_step(j_str(s, "v").unwrap_or(""), j_i32(s, "ms", 50)).await;
                        }
                        "sound" => {
                            let v = j_str(s, "v").unwrap_or("").to_string();
                            let vol = j_i32(s, "ms", 100);
                            let sname = j_str(s, "name").map(|x| x.to_string());
                            let wait = opt == "wait" || j_str(s, "key") == Some("wait");
                            if let Some(h) = AUDIO_HOOKS.get() {
                                let (ok, err, rx_opt) = (h.play_sound)(&v, vol, sname.as_deref());
                                if !ok {
                                    if let Some(e) = err {
                                        on_error(e);
                                    }
                                } else if wait {
                                    if let Some(rx) = rx_opt {
                                        wait_rx_cancelable(rx, 300_000, &cancel_flag).await;
                                    }
                                }
                            }
                        }
                        "delay" => {
                            let ms = j_i32(s, "ms", 0).clamp(0, 60_000) as u64;
                            if !sleep_cancelable(ms, &cancel_flag).await {
                                break 'outer;
                            }
                        }
                        "mouse" => {
                            if !exec_mouse_step(
                                opt,
                                j_i32(s, "x", 500),
                                j_i32(s, "y", 500),
                                j_i32(s, "x2", 700),
                                j_i32(s, "y2", 500),
                                j_i32(s, "ms", 0),
                                &cancel_flag,
                            )
                            .await
                            {
                                break 'outer;
                            }
                        }
                        "window" => {
                            let (ok, err) = manage_window(opt, j_str(s, "v"));
                            if !ok {
                                if let Some(e) = err {
                                    on_error(e);
                                }
                            }
                        }
                        "wait" => {
                            exec_wait_step(opt, j_str(s, "v").unwrap_or(""), j_i32(s, "ms", 15_000), &cancel_flag).await;
                        }
                        "audio" => {
                            let (ok, err) = me.exec_audio_step(opt, j_str(s, "v").unwrap_or(""), j_i32(s, "ms", 50));
                            if !ok {
                                if let Some(e) = err {
                                    on_error(e);
                                }
                            }
                        }
                        "clipboard" => {
                            if !exec_clipboard_step(opt, j_str(s, "v").unwrap_or(""), &cancel_flag).await {
                                break 'outer;
                            }
                        }
                        "template" => {
                            if !exec_template_step(opt, j_str(s, "v").unwrap_or(""), j_str(s, "key") == Some("enter"), &cancel_flag).await {
                                break 'outer;
                            }
                        }
                        "key_hold" => {
                            let mods = j_str_list(s, "mods");
                            let key = j_str(s, "key").unwrap_or("");
                            let hold_ms = j_i32(s, "ms", 500).clamp(50, 15_000) as u64;
                            let held = input::key_down(&mods, key);
                            if !held.is_empty() {
                                let ok = sleep_cancelable(hold_ms, &cancel_flag).await;
                                input::key_up(&held);
                                if !ok {
                                    break 'outer;
                                }
                            }
                        }
                        "file" => {
                            let target = expand_variables(j_str(s, "v").unwrap_or(""));
                            let (ok, err) = launcher_open_file_or_script(opt, &target);
                            if !ok {
                                if let Some(e) = err {
                                    on_error(e);
                                }
                            }
                        }
                        "http" => {
                            let method = match opt.to_ascii_uppercase().as_str() {
                                "POST" => "POST",
                                "PUT" => "PUT",
                                _ => "GET",
                            };
                            let url = j_str(s, "v").unwrap_or("").trim().to_string();
                            let body_raw = j_str(s, "key").unwrap_or("").to_string();
                            let hdr = j_str(s, "name").unwrap_or("").to_string();
                            let res = tokio::task::spawn_blocking(move || exec_http_step(method, &url, &body_raw, &hdr))
                                .await
                                .unwrap_or((false, Some("HTTP task failed".into())));
                            if !res.0 {
                                if let Some(e) = res.1 {
                                    on_error(e);
                                }
                            }
                        }
                        _ => {}
                    }

                    if k != "delay" && k != "wait" && inter_delay > 0 {
                        if !sleep_cancelable(inter_delay, &cancel_flag).await {
                            break 'outer;
                        }
                    }
                }
                r += 1;
                if infinite && loop_start.elapsed() < Duration::from_millis(50) {
                    if !sleep_cancelable(50, &cancel_flag).await {
                        break;
                    }
                }
            }

            input::release_all_held_keys();
            let mut g = me.active_cancel.lock();
            if g.as_ref().map(|a| Arc::ptr_eq(a, &cancel_flag)).unwrap_or(false) {
                *g = None;
                drop(g);
                on_progress(MacroState {
                    running: false,
                    id: String::new(),
                    name: String::new(),
                    step: 0,
                    total_steps: 0,
                    r#loop: 0,
                    total_loops: 0,
                    label: String::new(),
                });
            }
        });
    }

    fn exec_audio_step(&self, opt: &str, target: &str, val: i32) -> (bool, Option<String>) {
        let Some(h) = AUDIO_HOOKS.get() else {
            return (true, None);
        };
        match opt {
            "output" => {
                let r = (h.set_default_output)(target);
                if r.0 {
                    self.notify_state("output");
                }
                r
            }
            "app_vol" => {
                if target.trim().is_empty() {
                    return (false, Some("Audio app name is empty".into()));
                }
                (h.set_app_audio)(0, Some(target), None, Some(val.clamp(0, 100)), None);
                self.notify_state("mixer");
                (true, None)
            }
            "app_mute" => {
                if target.trim().is_empty() {
                    return (false, Some("Audio app name is empty".into()));
                }
                (h.set_app_audio)(0, Some(target), None, None, Some(true));
                self.notify_state("mixer");
                (true, None)
            }
            "app_unmute" => {
                if target.trim().is_empty() {
                    return (false, Some("Audio app name is empty".into()));
                }
                (h.set_app_audio)(0, Some(target), None, None, Some(false));
                self.notify_state("mixer");
                (true, None)
            }
            "vol_up" => {
                let d = if val <= 0 { 10 } else { val.clamp(1, 50) };
                (h.step_volume)(d);
                self.notify_state("audio");
                (true, None)
            }
            "vol_down" => {
                let d = if val <= 0 { 10 } else { val.clamp(1, 50) };
                (h.step_volume)(-d);
                self.notify_state("audio");
                (true, None)
            }
            _ => (true, None),
        }
    }

    async fn exec_sys_step(&self, act: &str, val: i32) {
        match act {
            "playpause" => { input::combo(&[], "MediaPlayPause"); }
            "next" => { input::combo(&[], "MediaNext"); }
            "prev" => { input::combo(&[], "MediaPrev"); }
            "media_stop" => { input::combo(&[], "MediaStop"); }
            "mute" => {
                if let Some(h) = AUDIO_HOOKS.get() { (h.toggle_mute)(); }
                self.notify_state("audio");
            }
            "mic_toggle" => {
                if let Some(h) = AUDIO_HOOKS.get() { (h.toggle_mic)(); }
                self.notify_state("audio");
            }
            "vol_set" => {
                if let Some(h) = AUDIO_HOOKS.get() { (h.set_volume)(val); }
                self.notify_state("audio");
            }
            "bright_set" => queue_brightness(val),
            "win_switch" => switch_window(false),
            "close_win" => { input::combo(&["alt".into()], "F4"); }
            "desktop" => { input::combo(&["win".into()], "D"); }
            "screenshot" => { input::combo(&["win".into()], "PrintScreen"); }
            "snip" => { input::combo(&["win".into(), "shift".into()], "S"); }
            "wifi_toggle" => {
                let _ = tokio::task::spawn_blocking(toggle_wifi).await;
                self.notify_state("sys");
            }
            "bt_toggle" => {
                let _ = tokio::task::spawn_blocking(toggle_bluetooth).await;
                self.notify_state("sys");
            }
            "power_saver" => set_power_plan("saver"),
            "power_balanced" => set_power_plan("balanced"),
            "power_high" => set_power_plan("high"),
            "lock" => power_do("lock"),
            "sleep" => power_do("sleep"),
            "restart" => power_do("restart"),
            "shutdown" => power_do("shutdown"),
            _ => {}
        }
    }
}

async fn sleep_cancelable(ms: u64, cancel: &AtomicBool) -> bool {
    let mut rem = ms;
    while rem > 0 {
        if cancel.load(Ordering::Acquire) {
            return false;
        }
        let step = rem.min(40);
        tokio::time::sleep(Duration::from_millis(step)).await;
        rem -= step;
    }
    !cancel.load(Ordering::Acquire)
}

async fn wait_rx_cancelable(
    mut rx: tokio::sync::oneshot::Receiver<()>,
    timeout_ms: u64,
    cancel: &AtomicBool,
) {
    let deadline = Instant::now() + Duration::from_millis(timeout_ms);
    while Instant::now() < deadline && !cancel.load(Ordering::Acquire) {
        if rx.try_recv().is_ok() {
            return;
        }
        tokio::time::sleep(Duration::from_millis(40)).await;
    }
}

async fn exec_mouse_step(
    opt: &str,
    x_pm: i32,
    y_pm: i32,
    x2_pm: i32,
    y2_pm: i32,
    ms: i32,
    cancel: &AtomicBool,
) -> bool {
    if opt == "drag" {
        let sx = x_pm.clamp(0, 1000) as f64 / 1000.0;
        let sy = y_pm.clamp(0, 1000) as f64 / 1000.0;
        let ex = x2_pm.clamp(0, 1000) as f64 / 1000.0;
        let ey = y2_pm.clamp(0, 1000) as f64 / 1000.0;
        let dur_ms = (if ms <= 0 { 400 } else { ms }).clamp(50, 10_000) as u64;

        input::move_abs(sx, sy, "move", 0);
        if !sleep_cancelable(25, cancel).await {
            return false;
        }
        input::button("left", "down");
        let ok = async {
            if !sleep_cancelable(30, cancel).await {
                return false;
            }
            let steps = (dur_ms / 10).clamp(6, 400);
            let start = Instant::now();
            for k in 1..=steps {
                if cancel.load(Ordering::Acquire) {
                    return false;
                }
                let t = k as f64 / steps as f64;
                let smooth = t * t * (3.0 - 2.0 * t);
                let u = 0.35 * smooth + 0.65 * t;
                input::move_abs(sx + (ex - sx) * u, sy + (ey - sy) * u, "move", 0);
                let target_ms = (dur_ms as f64 * t).round() as u64;
                let elapsed = start.elapsed().as_millis() as u64;
                if target_ms > elapsed {
                    if !sleep_cancelable(target_ms - elapsed, cancel).await {
                        return false;
                    }
                }
            }
            input::move_abs(ex, ey, "move", 0);
            sleep_cancelable(30, cancel).await
        }
        .await;
        input::button("left", "up");
        return ok;
    }
    if opt == "scroll" {
        if x_pm >= 0 && y_pm >= 0 {
            input::move_abs(x_pm as f64 / 1000.0, y_pm as f64 / 1000.0, "move", 0);
        }
        let notches = ms.clamp(-25, 25);
        if notches != 0 {
            input::scroll(0, notches * 120);
        }
        return true;
    }
    let act = if opt.trim().is_empty() { "click" } else { opt };
    if x_pm < 0 || y_pm < 0 {
        match act {
            "click" => input::button("left", "click"),
            "dclick" => {
                input::button("left", "click");
                if !sleep_cancelable(40, cancel).await {
                    return false;
                }
                input::button("left", "click");
            }
            "rclick" => input::button("right", "click"),
            "mclick" => input::button("middle", "click"),
            "down" => input::button("left", "down"),
            "up" => input::button("left", "up"),
            _ => {}
        }
        return true;
    }
    input::move_abs(
        x_pm.clamp(0, 1000) as f64 / 1000.0,
        y_pm.clamp(0, 1000) as f64 / 1000.0,
        act,
        0,
    );
    true
}

async fn exec_wait_step(opt: &str, target: &str, timeout_ms: i32, cancel: &AtomicBool) {
    let limit = timeout_ms.clamp(500, 120_000) as u64;
    if opt == "sound_done" {
        if let Some(h) = AUDIO_HOOKS.get() {
            if let Some(rx) = (h.wait_sound_done)() {
                wait_rx_cancelable(rx, limit, cancel).await;
            }
        }
        return;
    }
    if target.trim().is_empty() {
        return;
    }
    let wait_close = opt == "win_close";
    let deadline = Instant::now() + Duration::from_millis(limit);
    while Instant::now() < deadline && !cancel.load(Ordering::Acquire) {
        let open = is_window_open(target);
        if (!wait_close && open) || (wait_close && !open) {
            return;
        }
        tokio::time::sleep(Duration::from_millis(250)).await;
    }
}

async fn exec_clipboard_step(opt: &str, raw_text: &str, cancel: &AtomicBool) -> bool {
    let text = expand_variables(raw_text);
    if text.is_empty() {
        return true;
    }
    let prev = if opt == "paste_keep" {
        Some(clipboard_get_text())
    } else {
        None
    };
    if !clipboard_set_text(&text) {
        return true;
    }
    if opt == "paste" || opt == "paste_keep" {
        if !sleep_cancelable(45, cancel).await {
            return false;
        }
        input::combo(&["ctrl".into()], "V");
        if let Some(p) = prev {
            if !sleep_cancelable(160, cancel).await {
                return false;
            }
            if !p.is_empty() {
                clipboard_set_text(&p);
            }
        }
    }
    true
}

async fn exec_template_step(opt: &str, raw_text: &str, press_enter: bool, cancel: &AtomicBool) -> bool {
    let text = expand_variables(raw_text);
    if text.is_empty() {
        return true;
    }
    if opt == "paste" {
        if !exec_clipboard_step("paste_keep", &text, cancel).await {
            return false;
        }
    } else {
        let owned = text.clone();
        tokio::task::spawn_blocking(move || input::type_text(0, &owned)).await.ok();
    }
    if press_enter {
        if !sleep_cancelable(60, cancel).await {
            return false;
        }
        input::combo(&[], "Enter");
    }
    true
}

fn exec_http_step(method: &str, url: &str, body_raw: &str, header_line: &str) -> (bool, Option<String>) {
    let low = url.to_ascii_lowercase();
    if !low.starts_with("http://") && !low.starts_with("https://") {
        return (false, Some("HTTP URL must start with http:// or https://".into()));
    }
    let mut hdrs = String::new();
    let expanded = if (method == "POST" || method == "PUT") && !body_raw.is_empty() {
        let ex = expand_variables(body_raw);
        let tr = ex.trim_start();
        let ct = if tr.starts_with('{') || tr.starts_with('[') {
            "application/json; charset=utf-8"
        } else {
            "text/plain; charset=utf-8"
        };
        hdrs.push_str(&format!("Content-Type: {ct}\r\n"));
        Some(ex)
    } else {
        None
    };
    if let Some((k, v)) = header_line.split_once(':') {
        let kn = k.trim();
        let kv = v.trim();
        if !kn.is_empty() && !kn.eq_ignore_ascii_case("content-type") {
            hdrs.push_str(&format!("{kn}: {kv}\r\n"));
        }
    }
    let body_bytes = expanded.as_ref().map(|s| s.as_bytes());
    let extra = if hdrs.is_empty() { None } else { Some(hdrs.as_str()) };
    match drivers::winhttp_request(method, url, extra, body_bytes, 256 * 1024) {
        Ok((status, _)) if (200..300).contains(&status) => (true, None),
        Ok((status, _)) => (false, Some(format!("HTTP {status}"))),
        Err(e) => (false, Some(format!("HTTP failed: {e}"))),
    }
}
