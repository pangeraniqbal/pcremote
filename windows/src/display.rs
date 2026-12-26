use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Duration;

use parking_lot::Mutex;
use windows::core::PCWSTR;
use windows::Win32::Foundation::{BOOL, LPARAM, RECT};
use windows::Win32::Graphics::Gdi::{
    ChangeDisplaySettingsExW, EnumDisplayDevicesW, EnumDisplayMonitors, EnumDisplaySettingsW,
    GetMonitorInfoW, CDS_NORESET, CDS_UPDATEREGISTRY, DEVMODEW, DEVMODE_FIELD_FLAGS,
    DISPLAY_DEVICEW, DM_DISPLAYFREQUENCY, DM_DISPLAYORIENTATION, DM_PELSHEIGHT, DM_PELSWIDTH,
    DM_POSITION, ENUM_CURRENT_SETTINGS, ENUM_DISPLAY_SETTINGS_MODE, HDC, HMONITOR, MONITORINFOEXW,
};
use windows::Win32::Devices::Display::{
    SetDisplayConfig, SDC_APPLY, SDC_TOPOLOGY_EXTEND, SDC_TOPOLOGY_INTERNAL,
};

use crate::drivers;
use crate::native::{to_wide, RectI};

const MONITORINFOF_PRIMARY: u32 = 0x0000_0001;
const DMDO_DEFAULT: u32 = 0;
const DMDO_90: u32 = 1;

#[derive(Clone, Debug)]
pub struct ExtDisplaySnap {
    pub active: bool,
    pub width: i32,
    pub height: i32,
    pub side: String,
    pub portrait: bool,
    pub extended_by_us: bool,
    pub vdd_installed: bool,
    pub monitor_count: i32,
    pub error: String,
}

#[derive(Clone, Debug)]
struct LiveMonitor {
    device_name: String,
    bounds: RectI,
    is_primary: bool,
}

struct DisplayState {
    active: bool,
    extended_by_us: bool,
    cur_side: String,
    cur_portrait: bool,
    cur_w: i32,
    cur_h: i32,
}

static STATE: Mutex<DisplayState> = Mutex::new(DisplayState {
    active: false,
    extended_by_us: false,
    cur_side: String::new(),
    cur_portrait: false,
    cur_w: 1800,
    cur_h: 810,
});
static ACTIVE_FLAG: AtomicBool = AtomicBool::new(false);

pub fn is_active() -> bool {
    ACTIVE_FLAG.load(Ordering::Acquire)
}

pub fn apply_internal_only() -> bool {
    for attempt in 0..3 {
        let r = unsafe { SetDisplayConfig(None, None, SDC_TOPOLOGY_INTERNAL | SDC_APPLY) };
        if r == 0 {
            return true;
        }
        if attempt < 2 {
            std::thread::sleep(Duration::from_millis(180));
        }
    }
    false
}

fn apply_extend() -> bool {
    unsafe { SetDisplayConfig(None, None, SDC_TOPOLOGY_EXTEND | SDC_APPLY) == 0 }
}

fn wide_to_string(buf: &[u16]) -> String {
    let end = buf.iter().position(|&c| c == 0).unwrap_or(buf.len());
    String::from_utf16_lossy(&buf[..end])
}

/// Checks accurately via `EnumDisplayDevicesW` whether a display (`\\.\DISPLAY5`) is the MttVDD virtual adapter.
pub fn is_mtt_vdd_monitor(device_name: &str) -> bool {
    if device_name.trim().is_empty() {
        return false;
    }
    let mut i = 0u32;
    loop {
        let mut dd = DISPLAY_DEVICEW {
            cb: std::mem::size_of::<DISPLAY_DEVICEW>() as u32,
            ..Default::default()
        };
        if !unsafe { EnumDisplayDevicesW(PCWSTR::null(), i, &mut dd, 0).as_bool() } {
            break;
        }
        let dname = wide_to_string(&dd.DeviceName);
        if dname.eq_ignore_ascii_case(device_name) {
            let did = wide_to_string(&dd.DeviceID).to_ascii_lowercase();
            let dstr = wide_to_string(&dd.DeviceString).to_ascii_lowercase();
            if did.contains("mttvdd") || dstr.contains("virtual display driver") {
                return true;
            }
            let dev_w = to_wide(&dname);
            let mut mon = DISPLAY_DEVICEW {
                cb: std::mem::size_of::<DISPLAY_DEVICEW>() as u32,
                ..Default::default()
            };
            if unsafe { EnumDisplayDevicesW(PCWSTR(dev_w.as_ptr()), 0, &mut mon, 0).as_bool() } {
                let mid = wide_to_string(&mon.DeviceID).to_ascii_lowercase();
                if mid.contains("mtt1337") {
                    return true;
                }
            }
            return false;
        }
        i += 1;
    }
    false
}

pub fn primary_monitor_bounds() -> RectI {
    try_get_monitor(0)
        .map(|(r, _)| r)
        .unwrap_or(RectI {
            left: 0,
            top: 0,
            width: 1920,
            height: 1080,
        })
}

/// True if a real physical secondary monitor (HDMI/DP/USB-C) is currently attached so we NEVER turn it off.
pub fn has_physical_secondary_monitor() -> bool {
    enumerate_monitors_live()
        .iter()
        .any(|m| !m.is_primary && !is_mtt_vdd_monitor(&m.device_name))
}

/// Cleans up idle virtual Monitor #2 (startup, sleep resume, post-install, exit).
pub fn ensure_idle_clean(disable_device: bool) {
    let g = STATE.lock();
    if g.active {
        return;
    }
    drop(g);

    if has_physical_secondary_monitor() {
        return;
    }
    if let Some(sec) = get_secondary_monitor_live() {
        if is_mtt_vdd_monitor(&sec.device_name) {
            apply_internal_only();
            std::thread::sleep(Duration::from_millis(240));
        }
    }
    if disable_device && drivers::is_elevated() && drivers::is_vdd_device_enabled() {
        drivers::set_vdd_device_enabled(false);
    }
}

unsafe extern "system" fn enum_mon_proc(
    hmon: HMONITOR,
    _hdc: HDC,
    _lprc: *mut RECT,
    data: LPARAM,
) -> BOOL {
    let list = &mut *(data.0 as *mut Vec<LiveMonitor>);
    let mut mi = MONITORINFOEXW::default();
    mi.monitorInfo.cbSize = std::mem::size_of::<MONITORINFOEXW>() as u32;
    if GetMonitorInfoW(hmon, &mut mi.monitorInfo as *mut _ as *mut _).as_bool() {
        let r = mi.monitorInfo.rcMonitor;
        let b = RectI::from_ltrb(r.left, r.top, r.right, r.bottom);
        if b.width >= 64 && b.height >= 64 {
            list.push(LiveMonitor {
                device_name: wide_to_string(&mi.szDevice),
                bounds: b,
                is_primary: (mi.monitorInfo.dwFlags & MONITORINFOF_PRIMARY) != 0,
            });
        }
    }
    BOOL(1)
}

fn enumerate_monitors_live() -> Vec<LiveMonitor> {
    let mut list = Vec::<LiveMonitor>::with_capacity(4);
    unsafe {
        let _ = EnumDisplayMonitors(
            HDC::default(),
            None,
            Some(enum_mon_proc),
            LPARAM(&mut list as *mut _ as isize),
        );
    }
    list
}

fn get_primary_monitor_live() -> Option<LiveMonitor> {
    let all = enumerate_monitors_live();
    all.iter()
        .find(|m| m.is_primary)
        .cloned()
        .or_else(|| all.into_iter().next())
}

fn get_secondary_monitor_live() -> Option<LiveMonitor> {
    let all = enumerate_monitors_live();
    if all.len() < 2 {
        return None;
    }
    all.iter()
        .find(|m| !m.is_primary)
        .cloned()
        .or_else(|| all.get(1).cloned())
}

pub fn monitor_count_live() -> i32 {
    enumerate_monitors_live().len().max(1) as i32
}

pub fn try_get_monitor(monitor_index: i32) -> Option<(RectI, String)> {
    if monitor_index <= 0 {
        if let Some(p) = get_primary_monitor_live() {
            return Some((p.bounds, p.device_name));
        }
        return Some((
            RectI {
                left: 0,
                top: 0,
                width: 1920,
                height: 1080,
            },
            r"\\.\DISPLAY1".to_string(),
        ));
    }
    get_secondary_monitor_live().map(|s| (s.bounds, s.device_name))
}

pub fn monitor_rect_or_primary(monitor_index: i32) -> RectI {
    try_get_monitor(monitor_index)
        .or_else(|| try_get_monitor(0))
        .map(|(r, _)| r)
        .unwrap_or(RectI {
            left: 0,
            top: 0,
            width: 1920,
            height: 1080,
        })
}

fn normalize_side(side: &str) -> &'static str {
    match side.to_ascii_lowercase().as_str() {
        "left" => "left",
        "top" => "top",
        "bottom" => "bottom",
        _ => "right",
    }
}

pub fn get_snapshot() -> ExtDisplaySnap {
    let g = STATE.lock();
    let all = enumerate_monitors_live();
    let sec = if all.len() >= 2 {
        all.iter().find(|m| !m.is_primary).or_else(|| all.get(1))
    } else {
        None
    };
    let w = sec.map(|m| m.bounds.width).unwrap_or(g.cur_w);
    let h = sec.map(|m| m.bounds.height).unwrap_or(g.cur_h);
    let side = if g.cur_side.is_empty() {
        "right".to_string()
    } else {
        g.cur_side.clone()
    };
    ExtDisplaySnap {
        active: g.active && sec.is_some(),
        width: w,
        height: h,
        side,
        portrait: h > w,
        extended_by_us: g.extended_by_us,
        vdd_installed: drivers::is_vdd_installed(),
        monitor_count: all.len().max(1) as i32,
        error: String::new(),
    }
}

pub fn activate(width: i32, height: i32, side: &str, portrait: bool) -> ExtDisplaySnap {
    let mut g = STATE.lock();
    let vdd_ok = drivers::is_vdd_installed();
    let mut sec = get_secondary_monitor_live();
    let mut enabled_vdd_now = false;

    if sec.is_none() && vdd_ok && !drivers::is_vdd_device_enabled() {
        let en_ok = if drivers::is_elevated() {
            drivers::set_vdd_device_enabled(true)
        } else {
            drivers::run_elevated_action("--vdd-enable")
        };
        if en_ok {
            enabled_vdd_now = true;
            for i in 0..16 {
                std::thread::sleep(Duration::from_millis(120));
                sec = get_secondary_monitor_live();
                if sec.is_some() {
                    break;
                }
                if i == 5 {
                    apply_extend();
                }
            }
        }
    }

    let mut extended_now = false;
    if sec.is_none() {
        if !apply_extend() {
            if enabled_vdd_now && drivers::is_elevated() {
                drivers::set_vdd_device_enabled(false);
            }
            return ExtDisplaySnap {
                active: false,
                width: 0,
                height: 0,
                side: side.to_string(),
                portrait,
                extended_by_us: false,
                vdd_installed: vdd_ok,
                monitor_count: monitor_count_live(),
                error: if vdd_ok {
                    "Failed to enable external display on Windows.".into()
                } else {
                    "Virtual Display driver is not installed. Click 'Extra Drivers' in AllDeck Windows.".into()
                },
            };
        }
        for _ in 0..24 {
            std::thread::sleep(Duration::from_millis(120));
            sec = get_secondary_monitor_live();
            if sec.is_some() {
                break;
            }
        }
        if sec.is_none() {
            if enabled_vdd_now && drivers::is_elevated() {
                drivers::set_vdd_device_enabled(false);
            }
            return ExtDisplaySnap {
                active: false,
                width: 0,
                height: 0,
                side: side.to_string(),
                portrait,
                extended_by_us: false,
                vdd_installed: vdd_ok,
                monitor_count: monitor_count_live(),
                error: if vdd_ok {
                    "Virtual display is not responding. Try reinstalling Extra Drivers in AllDeck Windows.".into()
                } else {
                    "No second monitor found. Install Extra Drivers in AllDeck Windows.".into()
                },
            };
        }
        extended_now = true;
    }

    let sec_dev = sec.unwrap();
    g.extended_by_us = extended_now || enabled_vdd_now || is_mtt_vdd_monitor(&sec_dev.device_name);
    g.active = true;
    ACTIVE_FLAG.store(true, Ordering::Release);

    apply_settings(&sec_dev.device_name, width, height, side, portrait);
    let updated = get_secondary_monitor_live();
    let aw = updated
        .as_ref()
        .map(|m| m.bounds.width)
        .unwrap_or_else(|| if portrait { width.min(height) } else { width.max(height) }.max(640));
    let ah = updated
        .as_ref()
        .map(|m| m.bounds.height)
        .unwrap_or_else(|| if portrait { width.max(height) } else { width.min(height) }.max(480));
    g.cur_w = aw;
    g.cur_h = ah;
    g.cur_portrait = ah > aw;
    g.cur_side = normalize_side(side).to_string();

    ExtDisplaySnap {
        active: true,
        width: aw,
        height: ah,
        side: g.cur_side.clone(),
        portrait: g.cur_portrait,
        extended_by_us: g.extended_by_us,
        vdd_installed: vdd_ok,
        monitor_count: monitor_count_live(),
        error: String::new(),
    }
}

pub fn configure(width: i32, height: i32, side: &str, portrait: bool) -> ExtDisplaySnap {
    let sec_opt = {
        let _g = STATE.lock();
        get_secondary_monitor_live()
    };
    let Some(sec) = sec_opt else {
        return activate(width, height, side, portrait);
    };

    let mut g = STATE.lock();
    apply_settings(&sec.device_name, width, height, side, portrait);
    let updated = get_secondary_monitor_live();
    let aw = updated
        .as_ref()
        .map(|m| m.bounds.width)
        .unwrap_or_else(|| if portrait { width.min(height) } else { width.max(height) }.max(640));
    let ah = updated
        .as_ref()
        .map(|m| m.bounds.height)
        .unwrap_or_else(|| if portrait { width.max(height) } else { width.min(height) }.max(480));
    g.cur_w = aw;
    g.cur_h = ah;
    g.cur_portrait = ah > aw;
    g.cur_side = normalize_side(side).to_string();

    ExtDisplaySnap {
        active: true,
        width: aw,
        height: ah,
        side: g.cur_side.clone(),
        portrait: g.cur_portrait,
        extended_by_us: g.extended_by_us,
        vdd_installed: drivers::is_vdd_installed(),
        monitor_count: monitor_count_live(),
        error: String::new(),
    }
}

pub fn deactivate(force_if_mtt_vdd: bool) -> ExtDisplaySnap {
    let mut g = STATE.lock();
    let has_phys = has_physical_secondary_monitor();
    let sec = get_secondary_monitor_live();
    let sec_is_vdd = sec
        .as_ref()
        .map(|m| is_mtt_vdd_monitor(&m.device_name))
        .unwrap_or(false);
    let should_collapse = !has_phys && (g.extended_by_us || (force_if_mtt_vdd && sec_is_vdd));
    g.active = false;
    g.extended_by_us = false;
    ACTIVE_FLAG.store(false, Ordering::Release);

    if should_collapse {
        apply_internal_only();
        std::thread::sleep(Duration::from_millis(240));
    }
    if !has_phys && drivers::is_elevated() && drivers::is_vdd_device_enabled() {
        drivers::set_vdd_device_enabled(false);
        std::thread::sleep(Duration::from_millis(120));
    }

    let side = if g.cur_side.is_empty() {
        "right".to_string()
    } else {
        g.cur_side.clone()
    };
    ExtDisplaySnap {
        active: false,
        width: 0,
        height: 0,
        side,
        portrait: false,
        extended_by_us: false,
        vdd_installed: drivers::is_vdd_installed(),
        monitor_count: monitor_count_live(),
        error: String::new(),
    }
}

fn try_apply_mode(
    dev_name: &str,
    pri: RectI,
    long_side: i32,
    short_side: i32,
    hz: i32,
    side: &str,
    portrait: bool,
) -> bool {
    let dev_w = to_wide(dev_name);
    let mut dm = DEVMODEW {
        dmSize: std::mem::size_of::<DEVMODEW>() as u16,
        ..Default::default()
    };
    if !unsafe { EnumDisplaySettingsW(PCWSTR(dev_w.as_ptr()), ENUM_CURRENT_SETTINGS, &mut dm).as_bool() } {
        return false;
    }

    let target_w = if portrait { short_side } else { long_side } as u32;
    let target_h = if portrait { long_side } else { short_side } as u32;
    let orient = if portrait { DMDO_90 } else { DMDO_DEFAULT };

    let (pos_x, pos_y) = match side {
        "left" => (pri.left - target_w as i32, pri.top + (pri.height - target_h as i32) / 2),
        "top" => (pri.left + (pri.width - target_w as i32) / 2, pri.top - target_h as i32),
        "bottom" => (pri.left + (pri.width - target_w as i32) / 2, pri.bottom()),
        _ => (pri.right(), pri.top + (pri.height - target_h as i32) / 2),
    };

    dm.dmPelsWidth = target_w;
    dm.dmPelsHeight = target_h;
    dm.Anonymous1.Anonymous2.dmDisplayOrientation =
        windows::Win32::Graphics::Gdi::DEVMODE_DISPLAY_ORIENTATION(orient);
    dm.Anonymous1.Anonymous2.dmDisplayFixedOutput =
        windows::Win32::Graphics::Gdi::DEVMODE_DISPLAY_FIXED_OUTPUT(0);
    dm.Anonymous1.Anonymous2.dmPosition.x = pos_x;
    dm.Anonymous1.Anonymous2.dmPosition.y = pos_y;
    let base_fields = DM_PELSWIDTH | DM_PELSHEIGHT | DM_DISPLAYORIENTATION | DM_POSITION;
    dm.dmFields = if hz > 0 {
        dm.dmDisplayFrequency = hz as u32;
        base_fields | DM_DISPLAYFREQUENCY
    } else {
        base_fields
    };

    let mut r = unsafe {
        ChangeDisplaySettingsExW(
            PCWSTR(dev_w.as_ptr()),
            Some(&dm),
            None,
            CDS_UPDATEREGISTRY | CDS_NORESET,
            None,
        )
    };
    if r.0 != 0 && hz > 0 {
        dm.dmFields = base_fields;
        r = unsafe {
            ChangeDisplaySettingsExW(
                PCWSTR(dev_w.as_ptr()),
                Some(&dm),
                None,
                CDS_UPDATEREGISTRY | CDS_NORESET,
                None,
            )
        };
    }
    if r.0 == 0 {
        let commit = unsafe {
            ChangeDisplaySettingsExW(
                PCWSTR::null(),
                None,
                None,
                windows::Win32::Graphics::Gdi::CDS_TYPE(0),
                None,
            )
        };
        if commit.0 == 0 {
            std::thread::sleep(Duration::from_millis(260));
            return true;
        }
    }
    false
}

fn find_closest_mode(dev_name: &str, want_w: i32, want_h: i32) -> (i32, i32, i32) {
    let dev_w = to_wide(dev_name);
    let mut best_w = want_w;
    let mut best_h = want_h;
    let mut best_hz = 60;
    let mut best_score = i64::MAX;

    for i in 0..512u32 {
        let mut mode = DEVMODEW {
            dmSize: std::mem::size_of::<DEVMODEW>() as u16,
            ..Default::default()
        };
        if !unsafe {
            EnumDisplaySettingsW(
                PCWSTR(dev_w.as_ptr()),
                ENUM_DISPLAY_SETTINGS_MODE(i),
                &mut mode,
            )
            .as_bool()
        } {
            break;
        }
        let mw = mode.dmPelsWidth as i32;
        let mh = mode.dmPelsHeight as i32;
        if mw < 640 || mh < 480 {
            continue;
        }
        let l = mw.max(mh);
        let s = mw.min(mh);
        let hz = mode.dmDisplayFrequency as i32;
        let diff = ((l - want_w).abs() as i64) * 2
            + ((s - want_h).abs() as i64) * 2
            + if hz == 60 { 0 } else { ((hz - 60).abs() as i64) * 5 };
        if diff < best_score {
            best_score = diff;
            best_w = l;
            best_h = s;
            best_hz = if hz > 0 { hz } else { 60 };
        }
    }
    (best_w, best_h, best_hz)
}

fn apply_settings(dev_name: &str, req_w: i32, req_h: i32, side: &str, portrait: bool) {
    let pri = get_primary_monitor_live()
        .map(|m| m.bounds)
        .unwrap_or(RectI {
            left: 0,
            top: 0,
            width: 1920,
            height: 1080,
        });
    let s = normalize_side(side);
    let want_long = req_w.max(req_h).max(640);
    let want_short = req_w.min(req_h).max(480);
    let (best_w, best_h, best_hz) = find_closest_mode(dev_name, want_long, want_short);

    if try_apply_mode(dev_name, pri, best_w, best_h, best_hz, s, portrait) {
        return;
    }

    if portrait {
        for (fw, fh) in [(1800, 810), (1920, 1080), (1600, 720), (1280, 720)] {
            let (cw, ch, chz) = find_closest_mode(dev_name, fw, fh);
            if cw == best_w && ch == best_h {
                continue;
            }
            if try_apply_mode(dev_name, pri, cw, ch, chz, s, true) {
                return;
            }
        }
    }

    // Last fallback: update position only
    let dev_w = to_wide(dev_name);
    let mut dm2 = DEVMODEW {
        dmSize: std::mem::size_of::<DEVMODEW>() as u16,
        ..Default::default()
    };
    if unsafe { EnumDisplaySettingsW(PCWSTR(dev_w.as_ptr()), ENUM_CURRENT_SETTINGS, &mut dm2).as_bool() } {
        let cw = dm2.dmPelsWidth as i32;
        let ch = dm2.dmPelsHeight as i32;
        let px = match s {
            "left" => pri.left - cw,
            "right" => pri.right(),
            _ => pri.left + (pri.width - cw) / 2,
        };
        let py = match s {
            "top" => pri.top - ch,
            "bottom" => pri.bottom(),
            _ => pri.top + (pri.height - ch) / 2,
        };
        dm2.Anonymous1.Anonymous2.dmPosition.x = px;
        dm2.Anonymous1.Anonymous2.dmPosition.y = py;
        dm2.dmFields = DEVMODE_FIELD_FLAGS(DM_POSITION.0);
        let r = unsafe {
            ChangeDisplaySettingsExW(
                PCWSTR(dev_w.as_ptr()),
                Some(&dm2),
                None,
                CDS_UPDATEREGISTRY | CDS_NORESET,
                None,
            )
        };
        if r.0 == 0 {
            unsafe {
                let _ = ChangeDisplaySettingsExW(
                    PCWSTR::null(),
                    None,
                    None,
                    windows::Win32::Graphics::Gdi::CDS_TYPE(0),
                    None,
                );
            }
            std::thread::sleep(Duration::from_millis(160));
        }
    }
}
