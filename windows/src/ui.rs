//! Pure Native Win32 + GDI Double-Buffered OLED Dark UI + System Tray + QR Pairing Dialog.
//! Zero .NET / Zero WebView2 / Zero Tauri — ~4-10 MB idle RAM, crisp PerMonitorV2 DPI scaling,
//! 1:1 visual parity with AllDeck Windows UI V2 (#000000 OLED Black + #0A6CDB System Blue).

#![allow(dead_code)]

use std::collections::HashSet;
use std::net::Ipv4Addr;
use std::os::windows::process::CommandExt;
use std::process::Command;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::Duration;

use chrono::Local;
use parking_lot::Mutex;
use qrcode::{Color as QrColor, EcLevel, QrCode};
use serde_json::json;
use windows::core::{PCWSTR, PWSTR};
use windows::Win32::Foundation::{COLORREF, HINSTANCE, HWND, LPARAM, LRESULT, POINT, RECT, WPARAM};
use windows::Win32::Graphics::Dwm::DwmSetWindowAttribute;
use windows::Win32::Graphics::Gdi::{
    BeginPaint, BitBlt, CreateCompatibleBitmap, CreateCompatibleDC, CreateDIBSection,
    CreateFontW, CreatePen, CreateSolidBrush, DeleteDC, DeleteObject, DrawTextW, Ellipse,
    EndPaint, FillRect, InvalidateRect, LineTo, MoveToEx, RoundRect, SelectObject, SetBkMode,
    SetTextColor, StretchDIBits, BITMAPINFO, BITMAPINFOHEADER, BI_RGB, CLEARTYPE_QUALITY,
    CLIP_DEFAULT_PRECIS, DEFAULT_CHARSET, DEFAULT_PITCH, DIB_RGB_COLORS, DT_CENTER,
    DT_END_ELLIPSIS, DT_LEFT, DT_RIGHT, DT_SINGLELINE, DT_VCENTER, FF_DONTCARE, HFONT,
    OUT_DEFAULT_PRECIS, PAINTSTRUCT, PS_SOLID, SRCCOPY, TRANSPARENT,
};
use windows::Win32::NetworkManagement::IpHelper::{
    GetAdaptersAddresses, NotifyAddrChange, GAA_FLAG_SKIP_ANYCAST, GAA_FLAG_SKIP_DNS_SERVER,
    GAA_FLAG_SKIP_FRIENDLY_NAME, GAA_FLAG_SKIP_MULTICAST, IP_ADAPTER_ADDRESSES_LH,
};
use windows::Win32::Networking::WinSock::{AF_INET, SOCKADDR_IN};
use windows::Win32::System::LibraryLoader::GetModuleHandleW;
use windows::Win32::System::Registry::{
    RegCloseKey, RegDeleteValueW, RegOpenKeyExW, RegQueryValueExW, RegSetValueExW, HKEY,
    HKEY_CURRENT_USER, KEY_READ, KEY_SET_VALUE, REG_SZ,
};
use windows::Win32::UI::HiDpi::{
    GetDpiForWindow, SetProcessDpiAwarenessContext, DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2,
};
use windows::Win32::UI::Shell::{
    ShellExecuteW, Shell_NotifyIconW, NIF_ICON, NIF_MESSAGE, NIF_TIP, NIM_ADD, NIM_DELETE,
    NIM_MODIFY, NOTIFYICONDATAW,
};
use windows::Win32::UI::WindowsAndMessaging::{
    AdjustWindowRectEx, AppendMenuW, CreateIconIndirect, CreatePopupMenu, CreateWindowExW,
    DefWindowProcW, DestroyIcon, DestroyMenu, DestroyWindow, DispatchMessageW, GetClientRect,
    GetCursorPos, GetMessageW, GetSystemMetrics, KillTimer, LoadCursorW, LoadImageW, MessageBoxW,
    PostMessageW, PostQuitMessage, RegisterClassExW, SetCursor, SetForegroundWindow, SetTimer,
    SetWindowPos, ShowWindow, TrackPopupMenuEx, TranslateMessage, HICON,
    ICONINFO, IDC_ARROW, IDC_HAND, IDYES, IMAGE_ICON, LR_DEFAULTSIZE, MB_ICONINFORMATION,
    MB_ICONQUESTION, MB_OK, MB_YESNO, MF_DISABLED, MF_GRAYED, MF_SEPARATOR, MF_STRING, MSG,
    SM_CXSCREEN, SM_CYSCREEN, SWP_NOACTIVATE, SWP_NOZORDER, SW_HIDE, SW_RESTORE,
    SW_SHOW, SW_SHOWNORMAL, TPM_BOTTOMALIGN, TPM_LEFTALIGN, TPM_RIGHTBUTTON, WM_APP, WM_CLOSE,
    WM_COMMAND, WM_DESTROY, WM_DPICHANGED, WM_ERASEBKGND, WM_LBUTTONDBLCLK, WM_LBUTTONDOWN,
    WM_LBUTTONUP, WM_MOUSEMOVE, WM_PAINT, WM_POWERBROADCAST, WM_RBUTTONUP, WM_SETCURSOR,
    WM_TIMER, WNDCLASSEXW, WS_CAPTION, WS_EX_DLGMODALFRAME, WS_MINIMIZEBOX, WS_OVERLAPPED,
    WS_POPUP, WS_SYSMENU,
};

use crate::actions::clipboard_set_text;
use crate::config::{Config, Device, PinGuard};
use crate::drivers::{self, DriverStatus};
use crate::native::{schedule_memory_trim, to_wide};
use crate::server::{RemoteServer, APP_VERSION, PORT};
use crate::usb_adb;

const CREATE_NO_WINDOW: u32 = 0x0800_0000;
const RUN_KEY: &str = "Software\\Microsoft\\Windows\\CurrentVersion\\Run";
const RUN_VAL_NAME: &str = "AllDeck";
const LEGACY_RUN_VAL_NAME: &str = "PCRemote";
const ADMIN_TASK_NAME: &str = "AllDeckAutoStart";
const LEGACY_ADMIN_TASK_NAME: &str = "PCRemoteAutoStart";

// Custom window messages
const WM_APP_TRAY: u32 = WM_APP + 1;
const WM_APP_REFRESH: u32 = WM_APP + 2;
const WM_APP_NET_CHANGED: u32 = WM_APP + 3;
const WM_APP_ADMIN_TASK_READY: u32 = WM_APP + 4;
const WM_APP_DRIVER_STATUS: u32 = WM_APP + 5;
const WM_APP_DRIVER_DONE: u32 = WM_APP + 6;
const WM_APP_CLEAR_COPY_FB: u32 = WM_APP + 7;
const WM_APP_CLEAR_NET_FB: u32 = WM_APP + 8;

const TIMER_PIN_ID: usize = 1;

// Tray menu command IDs
const CMD_OPEN: usize = 1001;
const CMD_SEND_PHONE: usize = 1002;
const CMD_SHOW_QR: usize = 1003;
const CMD_NEW_PIN: usize = 1004;
const CMD_REFRESH_NET: usize = 1005;
const CMD_ADMIN_MODE: usize = 1006;
const CMD_EXIT: usize = 1007;

// Power broadcast events
const PBT_APMRESUMESUSPEND: usize = 0x0007;
const PBT_APMRESUMEAUTOMATIC: usize = 0x0012;

// Color palette (Win32 COLORREF is 0x00BBGGRR)
const fn rgb(r: u8, g: u8, b: u8) -> COLORREF {
    COLORREF(((b as u32) << 16) | ((g as u32) << 8) | (r as u32))
}

const COL_BG: COLORREF = rgb(0, 0, 0);
const COL_PANEL: COLORREF = rgb(28, 28, 30);
const COL_SURF2: COLORREF = rgb(44, 44, 46);
const COL_SURF2_HOV: COLORREF = rgb(62, 62, 66);
const COL_LINE: COLORREF = rgb(58, 58, 60);
const COL_ACCENT: COLORREF = rgb(10, 108, 219);
const COL_ACCENT_HOV: COLORREF = rgb(26, 126, 238);
const COL_ACCENT_TINT: COLORREF = rgb(77, 163, 255);
const COL_INK: COLORREF = rgb(245, 245, 247);
const COL_MUTED: COLORREF = rgb(152, 152, 159);
const COL_GOOD: COLORREF = rgb(48, 209, 88);
const COL_DANGER: COLORREF = rgb(255, 105, 97);
const COL_DISABLED: COLORREF = rgb(95, 95, 102);
const COL_WHITE: COLORREF = rgb(255, 255, 255);

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum HitId {
    None,
    CopyIp,
    ShowQr,
    NewPin,
    DeviceRow(usize),
    RemoveDevice,
    ToggleAuto,
    ToggleAutoAdmin,
    AdminMode,
    Firewall,
    Drivers,
    RefreshNet,
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum QrHitId {
    None,
    NewPin,
    Done,
}

struct HitRect {
    id: HitId,
    rect: RECT,
}

struct QrHitRect {
    id: QrHitId,
    rect: RECT,
}

struct DeviceRowItem {
    dev: Device,
    online: bool,
}

struct UiApp {
    hwnd: HWND,
    qr_hwnd: Option<HWND>,
    hicon: HICON,
    server: Arc<RemoteServer>,
    cfg: Arc<Config>,
    pin: Arc<PinGuard>,
    rt_handle: tokio::runtime::Handle,
    release_mutex_fn: Arc<dyn Fn() + Send + Sync>,

    dpi: u32,
    quitting: bool,
    elevated: bool,
    primary_ip: String,
    local_ips: Vec<String>,
    copy_feedback: bool,
    net_feedback: bool,

    devices: Vec<DeviceRowItem>,
    selected_dev_id: Option<String>,
    last_device_count: usize,
    last_online_count: usize,

    auto_checked: bool,
    auto_admin_checked: bool,
    auto_admin_enabled: bool,
    user_touched_auto: bool,

    driver_busy: bool,
    driver_status: DriverStatus,
    driver_right_text: String,
    driver_right_color: COLORREF,

    hover: HitId,
    pressed: HitId,
    hits: Vec<HitRect>,

    // QR Dialog state
    qr_dpi: u32,
    qr_hover: QrHitId,
    qr_pressed: QrHitId,
    qr_hits: Vec<QrHitRect>,
    qr_payload: String,
    qr_modules: Vec<bool>,
    qr_size: usize,
}

// Win32 handles stored in UiApp are strictly used on the UI thread; mutex guards state access.
unsafe impl Send for UiApp {}

static APP_STATE: Mutex<Option<UiApp>> = Mutex::new(None);
static NET_WATCH_STOP: AtomicBool = AtomicBool::new(false);

fn s(px: i32, dpi: u32) -> i32 {
    ((px as f32) * (dpi as f32) / 96.0).round() as i32
}

fn pt_in_rect(r: &RECT, x: i32, y: i32) -> bool {
    x >= r.left && x < r.right && y >= r.top && y < r.bottom
}

fn make_font(face: &str, pt: f32, weight: i32, dpi: u32) -> HFONT {
    let height = -((pt * (dpi as f32) / 72.0).round() as i32);
    let mut wide = [0u16; 32];
    for (i, c) in face.encode_utf16().take(31).enumerate() {
        wide[i] = c;
    }
    unsafe {
        CreateFontW(
            height,
            0,
            0,
            0,
            weight,
            0,
            0,
            0,
            DEFAULT_CHARSET.0 as u32,
            OUT_DEFAULT_PRECIS.0 as u32,
            CLIP_DEFAULT_PRECIS.0 as u32,
            CLEARTYPE_QUALITY.0 as u32,
            (DEFAULT_PITCH.0 | FF_DONTCARE.0) as u32,
            PCWSTR(wide.as_ptr()),
        )
    }
}

fn draw_round_box(
    hdc: windows::Win32::Graphics::Gdi::HDC,
    r: RECT,
    radius: i32,
    fill: COLORREF,
    border: Option<COLORREF>,
) {
    unsafe {
        let brush = CreateSolidBrush(fill);
        let pen = CreatePen(PS_SOLID, 1, border.unwrap_or(fill));
        let old_b = SelectObject(hdc, brush);
        let old_p = SelectObject(hdc, pen);
        let _ = RoundRect(hdc, r.left, r.top, r.right, r.bottom, radius * 2, radius * 2);
        SelectObject(hdc, old_b);
        SelectObject(hdc, old_p);
        let _ = DeleteObject(brush);
        let _ = DeleteObject(pen);
    }
}

fn draw_text(
    hdc: windows::Win32::Graphics::Gdi::HDC,
    text: &str,
    mut r: RECT,
    font: HFONT,
    color: COLORREF,
    flags: u32,
) {
    let mut wide: Vec<u16> = text.encode_utf16().collect();
    unsafe {
        let old_f = SelectObject(hdc, font);
        SetTextColor(hdc, color);
        let _ = DrawTextW(
            hdc,
            &mut wide,
            &mut r,
            windows::Win32::Graphics::Gdi::DRAW_TEXT_FORMAT(flags),
        );
        SelectObject(hdc, old_f);
    }
}

fn draw_line(hdc: windows::Win32::Graphics::Gdi::HDC, x1: i32, y1: i32, x2: i32, y2: i32, col: COLORREF) {
    unsafe {
        let pen = CreatePen(PS_SOLID, 1, col);
        let old = SelectObject(hdc, pen);
        let _ = MoveToEx(hdc, x1, y1, None);
        let _ = LineTo(hdc, x2, y2);
        SelectObject(hdc, old);
        let _ = DeleteObject(pen);
    }
}

fn draw_circle(hdc: windows::Win32::Graphics::Gdi::HDC, x: i32, y: i32, d: i32, col: COLORREF) {
    unsafe {
        let brush = CreateSolidBrush(col);
        let pen = CreatePen(PS_SOLID, 1, col);
        let old_b = SelectObject(hdc, brush);
        let old_p = SelectObject(hdc, pen);
        let _ = Ellipse(hdc, x, y, x + d, y + d);
        SelectObject(hdc, old_b);
        SelectObject(hdc, old_p);
        let _ = DeleteObject(brush);
        let _ = DeleteObject(pen);
    }
}

fn draw_toggle(hdc: windows::Win32::Graphics::Gdi::HDC, r: RECT, checked: bool, enabled: bool) {
    let h = r.bottom - r.top;
    let w = r.right - r.left;
    let track_col = if !enabled {
        COL_SURF2
    } else if checked {
        COL_GOOD
    } else {
        COL_LINE
    };
    draw_round_box(hdc, r, h / 2, track_col, None);
    let pad = (h / 10).max(2);
    let knob = (h - pad * 2).max(6);
    let kx = if checked { r.right - knob - pad } else { r.left + pad };
    let ky = r.top + (h - knob) / 2;
    let _ = w;
    draw_circle(hdc, kx, ky, knob, if enabled { COL_WHITE } else { COL_MUTED });
}

fn apply_dark_titlebar(hwnd: HWND) {
    unsafe {
        let dark: i32 = 1;
        let _ = DwmSetWindowAttribute(
            hwnd,
            windows::Win32::Graphics::Dwm::DWMWINDOWATTRIBUTE(20), // DWMWA_USE_IMMERSIVE_DARK_MODE
            &dark as *const i32 as *const _,
            std::mem::size_of::<i32>() as u32,
        );
        let caption: u32 = 0x0000_0000;
        let _ = DwmSetWindowAttribute(
            hwnd,
            windows::Win32::Graphics::Dwm::DWMWINDOWATTRIBUTE(35), // DWMWA_CAPTION_COLOR
            &caption as *const u32 as *const _,
            std::mem::size_of::<u32>() as u32,
        );
    }
}

fn load_or_create_app_icon(hinst: HINSTANCE) -> HICON {
    // 1. Try loading embedded resource ID 1 (embedded by winresource on CI build)
    unsafe {
        if let Ok(h) = LoadImageW(
            hinst,
            PCWSTR(1usize as *const u16),
            IMAGE_ICON,
            32,
            32,
            LR_DEFAULTSIZE,
        ) {
            if !h.is_invalid() {
                return HICON(h.0);
            }
        }
    }
    // 2. Fallback: procedurally draw the 3-module Bento Control Deck AllDeck icon (32x32 BGRA)
    create_procedural_bento_icon(32)
}

fn create_procedural_bento_icon(sz: i32) -> HICON {
    unsafe {
        let mut bi = BITMAPINFO::default();
        bi.bmiHeader.biSize = std::mem::size_of::<BITMAPINFOHEADER>() as u32;
        bi.bmiHeader.biWidth = sz;
        bi.bmiHeader.biHeight = -sz;
        bi.bmiHeader.biPlanes = 1;
        bi.bmiHeader.biBitCount = 32;
        bi.bmiHeader.biCompression = BI_RGB.0;

        let hdc = CreateCompatibleDC(None);
        let mut bits: *mut std::ffi::c_void = std::ptr::null_mut();
        let Ok(color_bmp) = CreateDIBSection(hdc, &bi, DIB_RGB_COLORS, &mut bits, None, 0) else {
            let _ = DeleteDC(hdc);
            return HICON::default();
        };
        if !bits.is_null() {
            let pixels = std::slice::from_raw_parts_mut(bits as *mut u32, (sz * sz) as usize);
            let s = sz as f32 / 64.0;
            for y in 0..sz {
                for x in 0..sz {
                    let fx = x as f32 / s;
                    let fy = y as f32 / s;
                    let in_bg = in_round_rect(fx, fy, 2.5, 2.5, 59.0, 59.0, 14.0);
                    if !in_bg {
                        pixels[(y * sz + x) as usize] = 0;
                        continue;
                    }
                    let in_tl = in_round_rect(fx, fy, 13.5, 13.5, 16.5, 16.5, 4.6);
                    let in_tr = in_round_rect(fx, fy, 34.0, 13.5, 16.5, 16.5, 4.6);
                    let in_bot = in_round_rect(fx, fy, 13.5, 34.0, 37.0, 16.5, 4.6);
                    let argb = if in_tr {
                        0xFF0A_6CDBu32
                    } else if in_tl || in_bot {
                        0xFFF5_F5F7u32
                    } else {
                        let t = ((fy - 2.5) / 59.0).clamp(0.0, 1.0);
                        let r = (30.0 * (1.0 - t) + 12.0 * t) as u32;
                        let g = (35.0 * (1.0 - t) + 14.0 * t) as u32;
                        let b = (46.0 * (1.0 - t) + 20.0 * t) as u32;
                        0xFF00_0000 | (r << 16) | (g << 8) | b
                    };
                    pixels[(y * sz + x) as usize] = argb;
                }
            }
        }
        let mask_bmp = CreateCompatibleBitmap(hdc, sz, sz);
        let ii = ICONINFO {
            fIcon: true.into(),
            xHotspot: 0,
            yHotspot: 0,
            hbmMask: mask_bmp,
            hbmColor: color_bmp,
        };
        let icon = CreateIconIndirect(&ii).unwrap_or_default();
        let _ = DeleteObject(color_bmp);
        let _ = DeleteObject(mask_bmp);
        let _ = DeleteDC(hdc);
        icon
    }
}

fn in_round_rect(px: f32, py: f32, x: f32, y: f32, w: f32, h: f32, r: f32) -> bool {
    if px < x || px > x + w || py < y || py > y + h {
        return false;
    }
    let rx = if px < x + r {
        x + r - px
    } else if px > x + w - r {
        px - (x + w - r)
    } else {
        0.0
    };
    let ry = if py < y + r {
        y + r - py
    } else if py > y + h - r {
        py - (y + h - r)
    } else {
        0.0
    };
    rx * rx + ry * ry <= r * r
}

fn add_or_update_tray(hwnd: HWND, hicon: HICON, tip: &str, add: bool) {
    let mut nid = NOTIFYICONDATAW {
        cbSize: std::mem::size_of::<NOTIFYICONDATAW>() as u32,
        hWnd: hwnd,
        uID: 1,
        uFlags: NIF_ICON | NIF_MESSAGE | NIF_TIP,
        uCallbackMessage: WM_APP_TRAY,
        hIcon: hicon,
        ..Default::default()
    };
    for (i, c) in tip.encode_utf16().take(127).enumerate() {
        nid.szTip[i] = c;
    }
    unsafe {
        let _ = Shell_NotifyIconW(if add { NIM_ADD } else { NIM_MODIFY }, &nid);
    }
}

fn remove_tray(hwnd: HWND) {
    let nid = NOTIFYICONDATAW {
        cbSize: std::mem::size_of::<NOTIFYICONDATAW>() as u32,
        hWnd: hwnd,
        uID: 1,
        ..Default::default()
    };
    unsafe {
        let _ = Shell_NotifyIconW(NIM_DELETE, &nid);
    }
}

// ---------------------------------------------------------------------------
// Public entry point
// ---------------------------------------------------------------------------

pub fn run_app(
    start_hidden: bool,
    cfg: Arc<Config>,
    pin: Arc<PinGuard>,
    server: Arc<RemoteServer>,
    rt_handle: tokio::runtime::Handle,
    release_mutex_fn: Arc<dyn Fn() + Send + Sync>,
) {
    unsafe {
        let _ = SetProcessDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);
    }

    let hinst: HINSTANCE = unsafe { GetModuleHandleW(None).unwrap_or_default().into() };
    let hicon = load_or_create_app_icon(hinst);
    let cls_main = to_wide("AllDeckMainWindowV2");
    let cls_qr = to_wide("AllDeckQrWindowV2");

    let wc_main = WNDCLASSEXW {
        cbSize: std::mem::size_of::<WNDCLASSEXW>() as u32,
        lpfnWndProc: Some(main_wnd_proc),
        hInstance: hinst,
        hIcon: hicon,
        hIconSm: hicon,
        hCursor: unsafe { LoadCursorW(None, IDC_ARROW).unwrap_or_default() },
        lpszClassName: PCWSTR(cls_main.as_ptr()),
        ..Default::default()
    };
    let wc_qr = WNDCLASSEXW {
        cbSize: std::mem::size_of::<WNDCLASSEXW>() as u32,
        lpfnWndProc: Some(qr_wnd_proc),
        hInstance: hinst,
        hIcon: hicon,
        hIconSm: hicon,
        hCursor: unsafe { LoadCursorW(None, IDC_ARROW).unwrap_or_default() },
        lpszClassName: PCWSTR(cls_qr.as_ptr()),
        ..Default::default()
    };
    unsafe {
        RegisterClassExW(&wc_main);
        RegisterClassExW(&wc_qr);
    }

    let title_w = to_wide("AllDeck");
    let style = WS_OVERLAPPED | WS_CAPTION | WS_SYSMENU | WS_MINIMIZEBOX;
    let mut wr = RECT {
        left: 0,
        top: 0,
        right: 412,
        bottom: 754,
    };
    unsafe {
        let _ = AdjustWindowRectEx(&mut wr, style, false, Default::default());
    }
    let w_px = wr.right - wr.left;
    let h_px = wr.bottom - wr.top;
    let sx = unsafe { GetSystemMetrics(SM_CXSCREEN) };
    let sy = unsafe { GetSystemMetrics(SM_CYSCREEN) };
    let x = ((sx - w_px) / 2).max(0);
    let y = ((sy - h_px) / 2).max(0);

    let hwnd = unsafe {
        CreateWindowExW(
            Default::default(),
            PCWSTR(cls_main.as_ptr()),
            PCWSTR(title_w.as_ptr()),
            style,
            x,
            y,
            w_px,
            h_px,
            None,
            None,
            hinst,
            None,
        )
        .unwrap_or_default()
    };
    if hwnd.is_invalid() {
        return;
    }

    let dpi = unsafe { GetDpiForWindow(hwnd).max(96) };
    if dpi != 96 {
        let mut r2 = RECT {
            left: 0,
            top: 0,
            right: s(412, dpi),
            bottom: s(754, dpi),
        };
        unsafe {
            let _ = AdjustWindowRectEx(&mut r2, style, false, Default::default());
            let nw = r2.right - r2.left;
            let nh = r2.bottom - r2.top;
            let _ = SetWindowPos(
                hwnd,
                None,
                ((sx - nw) / 2).max(0),
                ((sy - nh) / 2).max(0),
                nw,
                nh,
                SWP_NOZORDER | SWP_NOACTIVATE,
            );
        }
    }

    apply_dark_titlebar(hwnd);

    let elevated = drivers::is_elevated();
    let reg_auto = is_auto_start();
    let ips = get_local_ips();
    let init_devs = cfg.snapshot();

    {
        let mut guard = APP_STATE.lock();
        *guard = Some(UiApp {
            hwnd,
            qr_hwnd: None,
            hicon,
            server: Arc::clone(&server),
            cfg: Arc::clone(&cfg),
            pin: Arc::clone(&pin),
            rt_handle: rt_handle.clone(),
            release_mutex_fn,
            dpi,
            quitting: false,
            elevated,
            primary_ip: ips.first().cloned().unwrap_or_default(),
            local_ips: ips,
            copy_feedback: false,
            net_feedback: false,
            devices: init_devs
                .iter()
                .map(|d| DeviceRowItem {
                    dev: d.clone(),
                    online: false,
                })
                .collect(),
            selected_dev_id: if init_devs.len() == 1 {
                Some(init_devs[0].id.clone())
            } else {
                None
            },
            last_device_count: init_devs.len(),
            last_online_count: 0,
            auto_checked: reg_auto,
            auto_admin_checked: false,
            auto_admin_enabled: false,
            user_touched_auto: false,
            driver_busy: false,
            driver_status: DriverStatus::default(),
            driver_right_text: "Checking…".to_string(),
            driver_right_color: COL_MUTED,
            hover: HitId::None,
            pressed: HitId::None,
            hits: Vec::new(),
            qr_dpi: dpi,
            qr_hover: QrHitId::None,
            qr_pressed: QrHitId::None,
            qr_hits: Vec::new(),
            qr_payload: String::new(),
            qr_modules: Vec::new(),
            qr_size: 0,
        });
    }

    add_or_update_tray(hwnd, hicon, &format!("AllDeck v{}", APP_VERSION), true);

    // Wire pin/server change callbacks -> PostMessageW(WM_APP_REFRESH)
    let raw_hwnd = hwnd.0 as usize;
    pin.set_on_changed(Arc::new(move || unsafe {
        let _ = PostMessageW(HWND(raw_hwnd as *mut _), WM_APP_REFRESH, WPARAM(0), LPARAM(0));
    }));
    server.set_on_changed(Arc::new(move || unsafe {
        let _ = PostMessageW(HWND(raw_hwnd as *mut _), WM_APP_REFRESH, WPARAM(0), LPARAM(0));
    }));

    // Start background network address change watcher (NotifyAddrChange)
    NET_WATCH_STOP.store(false, Ordering::Release);
    std::thread::Builder::new()
        .name("AllDeck.NetWatch".into())
        .spawn(move || {
            while !NET_WATCH_STOP.load(Ordering::Acquire) {
                let mut h = windows::Win32::Foundation::HANDLE::default();
                let rc = unsafe { NotifyAddrChange(&mut h, std::ptr::null()) };
                if NET_WATCH_STOP.load(Ordering::Acquire) {
                    break;
                }
                if rc == 0 {
                    unsafe {
                        let _ = PostMessageW(
                            HWND(raw_hwnd as *mut _),
                            WM_APP_NET_CHANGED,
                            WPARAM(0),
                            LPARAM(0),
                        );
                    }
                    std::thread::sleep(Duration::from_millis(500));
                } else {
                    std::thread::sleep(Duration::from_secs(5));
                }
            }
        })
        .ok();

    // Async Task Scheduler Admin Auto-Start check (never blocks window startup!)
    rt_handle.spawn_blocking(move || {
        let admin_on = is_admin_auto_start();
        if admin_on && drivers::is_elevated() {
            let _ = try_set_admin_auto_start(true, true);
            set_auto_start(false);
        } else if reg_auto && !admin_on {
            set_auto_start(true);
        }
        unsafe {
            let _ = PostMessageW(
                HWND(raw_hwnd as *mut _),
                WM_APP_ADMIN_TASK_READY,
                WPARAM(if admin_on { 1 } else { 0 }),
                LPARAM(0),
            );
        }
    });

    // Async driver status check
    trigger_driver_status_refresh(raw_hwnd, &rt_handle);

    // 60-second timer for PIN auto-rotation (10 min) & IP check
    unsafe {
        let _ = SetTimer(hwnd, TIMER_PIN_ID, 60_000, None);
    }

    if start_hidden {
        schedule_memory_trim(3500);
    } else {
        unsafe {
            let _ = ShowWindow(hwnd, SW_SHOW);
        }
    }

    // Standard Win32 Message Loop
    let mut msg = MSG::default();
    unsafe {
        while GetMessageW(&mut msg, None, 0, 0).as_bool() {
            let _ = TranslateMessage(&msg);
            DispatchMessageW(&msg);
        }
    }

    NET_WATCH_STOP.store(true, Ordering::Release);
    remove_tray(hwnd);
    if !hicon.is_invalid() {
        unsafe {
            let _ = DestroyIcon(hicon);
        }
    }
    server.shutdown();
    *APP_STATE.lock() = None;
}

fn trigger_driver_status_refresh(raw_hwnd: usize, rt: &tokio::runtime::Handle) {
    rt.spawn_blocking(move || {
        let st = drivers::get_status();
        let boxed = Box::into_raw(Box::new(st)) as isize;
        unsafe {
            let _ = PostMessageW(
                HWND(raw_hwnd as *mut _),
                WM_APP_DRIVER_STATUS,
                WPARAM(0),
                LPARAM(boxed),
            );
        }
    });
}

// ---------------------------------------------------------------------------
// Main Window Procedure
// ---------------------------------------------------------------------------

unsafe extern "system" fn main_wnd_proc(
    hwnd: HWND,
    msg: u32,
    wparam: WPARAM,
    lparam: LPARAM,
) -> LRESULT {
    match msg {
        WM_ERASEBKGND => return LRESULT(1),

        WM_PAINT => {
            paint_main(hwnd);
            return LRESULT(0);
        }

        WM_DPICHANGED => {
            let new_dpi = (wparam.0 & 0xFFFF) as u32;
            let suggested = *(lparam.0 as *const RECT);
            if let Some(app) = APP_STATE.lock().as_mut() {
                app.dpi = new_dpi.max(96);
            }
            let _ = SetWindowPos(
                hwnd,
                None,
                suggested.left,
                suggested.top,
                suggested.right - suggested.left,
                suggested.bottom - suggested.top,
                SWP_NOZORDER | SWP_NOACTIVATE,
            );
            let _ = InvalidateRect(hwnd, None, false);
            return LRESULT(0);
        }

        WM_MOUSEMOVE => {
            let x = (lparam.0 & 0xFFFF) as i16 as i32;
            let y = ((lparam.0 >> 16) & 0xFFFF) as i16 as i32;
            let changed = {
                let mut g = APP_STATE.lock();
                if let Some(app) = g.as_mut() {
                    let h = hit_test_main(app, x, y);
                    if h != app.hover {
                        app.hover = h;
                        true
                    } else {
                        false
                    }
                } else {
                    false
                }
            };
            if changed {
                let _ = InvalidateRect(hwnd, None, false);
            }
            return LRESULT(0);
        }

        WM_SETCURSOR => {
            if (lparam.0 & 0xFFFF) == 1 {
                let hand = APP_STATE
                    .lock()
                    .as_ref()
                    .map(|a| is_clickable_hit(a, a.hover))
                    .unwrap_or(false);
                if let Ok(cur) = LoadCursorW(None, if hand { IDC_HAND } else { IDC_ARROW }) {
                    SetCursor(cur);
                    return LRESULT(1);
                }
            }
        }

        WM_LBUTTONDOWN => {
            let x = (lparam.0 & 0xFFFF) as i16 as i32;
            let y = ((lparam.0 >> 16) & 0xFFFF) as i16 as i32;
            if let Some(app) = APP_STATE.lock().as_mut() {
                let h = hit_test_main(app, x, y);
                app.pressed = h;
                if let HitId::DeviceRow(idx) = h {
                    if let Some(d) = app.devices.get(idx) {
                        app.selected_dev_id = Some(d.dev.id.clone());
                    }
                }
            }
            let _ = InvalidateRect(hwnd, None, false);
            return LRESULT(0);
        }

        WM_LBUTTONUP => {
            let x = (lparam.0 & 0xFFFF) as i16 as i32;
            let y = ((lparam.0 >> 16) & 0xFFFF) as i16 as i32;
            let clicked = {
                let mut g = APP_STATE.lock();
                if let Some(app) = g.as_mut() {
                    let h = hit_test_main(app, x, y);
                    let act = if h == app.pressed { h } else { HitId::None };
                    app.pressed = HitId::None;
                    act
                } else {
                    HitId::None
                }
            };
            let _ = InvalidateRect(hwnd, None, false);
            handle_main_click(hwnd, clicked);
            return LRESULT(0);
        }

        WM_APP_REFRESH => {
            refresh_ui_state(hwnd);
            return LRESULT(0);
        }

        WM_APP_NET_CHANGED => {
            let srv = APP_STATE.lock().as_ref().map(|a| Arc::clone(&a.server));
            if let Some(s) = srv {
                s.on_network_address_changed();
            }
            refresh_ui_state(hwnd);
            return LRESULT(0);
        }

        WM_APP_ADMIN_TASK_READY => {
            let admin_on = wparam.0 != 0;
            if let Some(app) = APP_STATE.lock().as_mut() {
                if !app.user_touched_auto {
                    app.auto_checked = admin_on || app.auto_checked;
                }
                app.auto_admin_checked = admin_on;
                app.auto_admin_enabled = true;
            }
            let _ = InvalidateRect(hwnd, None, false);
            return LRESULT(0);
        }

        WM_APP_DRIVER_STATUS => {
            if lparam.0 != 0 {
                let st = *Box::from_raw(lparam.0 as *mut DriverStatus);
                if let Some(app) = APP_STATE.lock().as_mut() {
                    apply_driver_status_ui(app, st);
                }
                let _ = InvalidateRect(hwnd, None, false);
            }
            return LRESULT(0);
        }

        WM_APP_DRIVER_DONE => {
            let installing = wparam.0 == 1;
            let ok = lparam.0 != 0;
            let srv = {
                let mut g = APP_STATE.lock();
                if let Some(app) = g.as_mut() {
                    app.driver_busy = false;
                    let st = drivers::get_status();
                    apply_driver_status_ui(app, st.clone());
                    Some((Arc::clone(&app.server), st))
                } else {
                    None
                }
            };
            let _ = InvalidateRect(hwnd, None, false);
            if let Some((s, after)) = srv {
                s.notify_drivers_changed();
                if installing {
                    if after.adb_installed {
                        usb_adb::trigger_sync(true);
                    }
                    if after.all_installed() {
                        show_info(
                            hwnd,
                            "Gamepad, External Display, Wireless Mic, Pro Webcam & USB Plug & Play components are installed and ready!",
                        );
                    } else if !ok {
                        show_info(
                            hwnd,
                            "Installation cancelled or failed. Check internet connection and approve the Administrator prompt.",
                        );
                    }
                } else {
                    show_info(hwnd, "All extra drivers and components removed cleanly.");
                }
            }
            return LRESULT(0);
        }

        WM_APP_CLEAR_COPY_FB => {
            if let Some(app) = APP_STATE.lock().as_mut() {
                app.copy_feedback = false;
            }
            let _ = InvalidateRect(hwnd, None, false);
            return LRESULT(0);
        }

        WM_APP_CLEAR_NET_FB => {
            if let Some(app) = APP_STATE.lock().as_mut() {
                app.net_feedback = false;
            }
            let _ = InvalidateRect(hwnd, None, false);
            return LRESULT(0);
        }

        WM_TIMER => {
            if wparam.0 == TIMER_PIN_ID {
                let pin = APP_STATE.lock().as_ref().map(|a| Arc::clone(&a.pin));
                if let Some(p) = pin {
                    p.regenerate_if_old(Duration::from_secs(600));
                }
                refresh_ui_state(hwnd);
            }
            return LRESULT(0);
        }

        WM_POWERBROADCAST => {
            if wparam.0 == PBT_APMRESUMEAUTOMATIC || wparam.0 == PBT_APMRESUMESUSPEND {
                let srv = APP_STATE.lock().as_ref().map(|a| Arc::clone(&a.server));
                if let Some(s) = srv {
                    s.on_power_resume();
                }
                usb_adb::trigger_sync(true);
            }
            return LRESULT(1);
        }

        0x0219 /* WM_DEVICECHANGE */ => {
            // DBT_DEVNODES_CHANGED (0x0007), DBT_DEVICEARRIVAL (0x8000), DBT_DEVICEREMOVECOMPLETE (0x8004)
            if wparam.0 == 0x0007 || wparam.0 == 0x8000 || wparam.0 == 0x8004 {
                usb_adb::trigger_sync(false);
            }
            return LRESULT(1);
        }

        WM_APP_TRAY => {
            let ev = (lparam.0 & 0xFFFF) as u32;
            if ev == WM_LBUTTONDBLCLK {
                show_main_window(hwnd);
            } else if ev == WM_RBUTTONUP {
                show_tray_menu(hwnd);
            }
            return LRESULT(0);
        }

        WM_COMMAND => {
            let cmd = wparam.0 & 0xFFFF;
            match cmd {
                CMD_OPEN => show_main_window(hwnd),
                CMD_SEND_PHONE => {
                    if let Some(srv) = APP_STATE.lock().as_ref().map(|a| Arc::clone(&a.server)) {
                        srv.push_handoff_to_phones();
                    }
                }
                CMD_SHOW_QR => {
                    show_main_window(hwnd);
                    open_or_focus_qr_window(hwnd);
                }
                CMD_NEW_PIN => {
                    if let Some(p) = APP_STATE.lock().as_ref().map(|a| Arc::clone(&a.pin)) {
                        p.regenerate();
                    }
                }
                CMD_REFRESH_NET => do_refresh_network(hwnd),
                CMD_ADMIN_MODE => do_restart_as_admin(hwnd),
                CMD_EXIT => {
                    if let Some(app) = APP_STATE.lock().as_mut() {
                        app.quitting = true;
                        if let Some(qh) = app.qr_hwnd.take() {
                            let _ = DestroyWindow(qh);
                        }
                    }
                    let _ = DestroyWindow(hwnd);
                }
                _ => {}
            }
            return LRESULT(0);
        }

        WM_CLOSE => {
            let quitting = APP_STATE.lock().as_ref().map(|a| a.quitting).unwrap_or(true);
            if !quitting {
                let _ = ShowWindow(hwnd, SW_HIDE);
                schedule_memory_trim(900);
                return LRESULT(0);
            }
        }

        WM_DESTROY => {
            let _ = KillTimer(hwnd, TIMER_PIN_ID);
            PostQuitMessage(0);
            return LRESULT(0);
        }

        _ => {}
    }
    DefWindowProcW(hwnd, msg, wparam, lparam)
}

fn show_main_window(hwnd: HWND) {
    unsafe {
        let _ = ShowWindow(hwnd, SW_RESTORE);
        let _ = ShowWindow(hwnd, SW_SHOW);
        let _ = SetForegroundWindow(hwnd);
        let _ = InvalidateRect(hwnd, None, false);
    }
}

fn show_tray_menu(hwnd: HWND) {
    let (status_txt, elevated) = {
        let g = APP_STATE.lock();
        if let Some(app) = g.as_ref() {
            let names = app.server.connected_names();
            let st = if names.is_empty() {
                "●  Ready".to_string()
            } else {
                format!("●  Connected · {}", names.join(", "))
            };
            (st, app.elevated)
        } else {
            ("●  Ready".to_string(), false)
        }
    };

    unsafe {
        let Ok(menu) = CreatePopupMenu() else {
            return;
        };
        let add_str = |id: usize, txt: &str, disabled: bool| {
            let w = to_wide(txt);
            let flags = if disabled {
                MF_STRING | MF_DISABLED | MF_GRAYED
            } else {
                MF_STRING
            };
            let _ = AppendMenuW(menu, flags, id, PCWSTR(w.as_ptr()));
        };

        add_str(0, &status_txt, true);
        let _ = AppendMenuW(menu, MF_SEPARATOR, 0, PCWSTR::null());
        add_str(CMD_OPEN, "Open AllDeck", false);
        add_str(CMD_SEND_PHONE, "Send to Phone", false);
        add_str(CMD_SHOW_QR, "Show QR", false);
        add_str(CMD_NEW_PIN, "New PIN", false);
        add_str(CMD_REFRESH_NET, "Refresh Network", false);
        if !elevated {
            add_str(CMD_ADMIN_MODE, "Admin Mode", false);
        }
        let _ = AppendMenuW(menu, MF_SEPARATOR, 0, PCWSTR::null());
        add_str(CMD_EXIT, "Exit", false);

        let mut pt = POINT::default();
        let _ = GetCursorPos(&mut pt);
        let _ = SetForegroundWindow(hwnd);
        let _ = TrackPopupMenuEx(
            menu,
            (TPM_LEFTALIGN | TPM_BOTTOMALIGN | TPM_RIGHTBUTTON).0,
            pt.x,
            pt.y,
            hwnd,
            None,
        );
        let _ = DestroyMenu(menu);
    }
}

fn hit_test_main(app: &UiApp, x: i32, y: i32) -> HitId {
    for h in &app.hits {
        if pt_in_rect(&h.rect, x, y) {
            return h.id;
        }
    }
    HitId::None
}

fn is_clickable_hit(app: &UiApp, h: HitId) -> bool {
    match h {
        HitId::None => false,
        HitId::CopyIp => !app.primary_ip.is_empty(),
        HitId::RemoveDevice => app.selected_dev_id.is_some() && !app.devices.is_empty(),
        HitId::ToggleAutoAdmin => app.auto_admin_enabled,
        HitId::AdminMode => !app.elevated,
        HitId::Drivers => !app.driver_busy,
        _ => true,
    }
}

fn refresh_ui_state(hwnd: HWND) {
    let close_qr_hwnd: Option<HWND>;
    let qr_to_repaint: Option<HWND>;
    let tray_info: Option<(HICON, String)>;

    {
        let mut g = APP_STATE.lock();
        let Some(app) = g.as_mut() else {
            return;
        };

        let ips = get_local_ips();
        app.primary_ip = ips.first().cloned().unwrap_or_default();
        app.local_ips = ips;

        let online_ids: HashSet<String> = app.server.connected_ids().into_iter().collect();
        let devs = app.cfg.snapshot();
        let should_close_qr = (devs.len() > app.last_device_count
            || online_ids.len() > app.last_online_count)
            && app.qr_hwnd.is_some();
        app.last_device_count = devs.len();
        app.last_online_count = online_ids.len();

        let prev_sel = app.selected_dev_id.clone();
        app.devices = devs
            .into_iter()
            .map(|d| {
                let on = online_ids.contains(&d.id);
                DeviceRowItem { dev: d, online: on }
            })
            .collect();

        if let Some(ps) = &prev_sel {
            if !app.devices.iter().any(|x| &x.dev.id == ps) {
                app.selected_dev_id = None;
            }
        }
        if app.selected_dev_id.is_none() && app.devices.len() == 1 {
            app.selected_dev_id = Some(app.devices[0].dev.id.clone());
        }

        let has_conn = !app.server.connected_names().is_empty();
        let tip = if has_conn {
            "AllDeck — Connected".to_string()
        } else {
            format!("AllDeck v{}", APP_VERSION)
        };
        tray_info = Some((app.hicon, tip));

        if should_close_qr {
            close_qr_hwnd = app.qr_hwnd.take();
            qr_to_repaint = None;
        } else {
            close_qr_hwnd = None;
            update_qr_matrix_locked(app);
            qr_to_repaint = app.qr_hwnd;
        }
    }

    if let Some((hicon, tip)) = tray_info {
        add_or_update_tray(hwnd, hicon, &tip, false);
    }
    if let Some(qh) = close_qr_hwnd {
        unsafe {
            let _ = DestroyWindow(qh);
        }
    }
    if let Some(qh) = qr_to_repaint {
        unsafe {
            let _ = InvalidateRect(qh, None, false);
        }
    }
    unsafe {
        let _ = InvalidateRect(hwnd, None, false);
    }
}

fn apply_driver_status_ui(app: &mut UiApp, st: DriverStatus) {
    app.driver_status = st.clone();
    if app.driver_busy {
        return;
    }
    if st.all_installed() {
        app.driver_right_text = "Ready ✓".to_string();
        app.driver_right_color = COL_GOOD;
    } else if st.vigem_installed || st.vdd_installed || st.vbcable_installed || st.vcam_installed || st.adb_installed {
        let mut missing = Vec::with_capacity(5);
        if !st.vigem_installed {
            missing.push("Gamepad");
        }
        if !st.vdd_installed {
            missing.push("Display");
        }
        if !st.vbcable_installed {
            missing.push("Mic");
        }
        if drivers::is_win11() && !st.vcam_installed {
            missing.push("Webcam");
        }
        if !st.adb_installed {
            missing.push("USB");
        }
        app.driver_right_text = format!("Install {} ›", missing.join("/"));
        app.driver_right_color = COL_ACCENT_TINT;
    } else {
        app.driver_right_text = "Install ›".to_string();
        app.driver_right_color = COL_ACCENT_TINT;
    }
}

// ---------------------------------------------------------------------------
// Double-Buffered Painting (Main Window)
// ---------------------------------------------------------------------------

fn paint_main(hwnd: HWND) {
    let mut ps = PAINTSTRUCT::default();
    let hdc = unsafe { BeginPaint(hwnd, &mut ps) };
    let mut cr = RECT::default();
    unsafe {
        let _ = GetClientRect(hwnd, &mut cr);
    }
    let w = (cr.right - cr.left).max(1);
    let h = (cr.bottom - cr.top).max(1);

    unsafe {
        let mem_dc = CreateCompatibleDC(hdc);
        let mem_bmp = CreateCompatibleBitmap(hdc, w, h);
        let old_bmp = SelectObject(mem_dc, mem_bmp);
        SetBkMode(mem_dc, TRANSPARENT);

        let bg_brush = CreateSolidBrush(COL_BG);
        FillRect(mem_dc, &cr, bg_brush);
        let _ = DeleteObject(bg_brush);

        if let Some(app) = APP_STATE.lock().as_mut() {
            let dpi = app.dpi;
            app.hits.clear();

            let f_title = make_font("Segoe UI", 17.0, 700, dpi);
            let f_semi_sm = make_font("Segoe UI Semibold", 8.8, 600, dpi);
            let f_semi = make_font("Segoe UI Semibold", 9.5, 600, dpi);
            let f_reg = make_font("Segoe UI", 9.5, 400, dpi);
            let f_reg_sm = make_font("Segoe UI", 8.6, 400, dpi);
            let f_pin = make_font("Consolas", 22.0, 700, dpi);
            let f_chev = make_font("Segoe UI", 13.5, 400, dpi);

            let pad = s(18, dpi);
            let cw = w - pad * 2;
            let mut y = s(16, dpi);

            // ---- Header ----
            draw_text(
                mem_dc,
                "AllDeck",
                RECT {
                    left: pad,
                    top: y,
                    right: pad + cw - s(70, dpi),
                    bottom: y + s(32, dpi),
                },
                f_title,
                COL_INK,
                (DT_LEFT | DT_VCENTER | DT_SINGLELINE).0,
            );
            draw_text(
                mem_dc,
                &format!("v{}", APP_VERSION),
                RECT {
                    left: pad + cw - s(70, dpi),
                    top: y + s(4, dpi),
                    right: pad + cw,
                    bottom: y + s(30, dpi),
                },
                f_semi_sm,
                COL_MUTED,
                (DT_RIGHT | DT_VCENTER | DT_SINGLELINE).0,
            );

            let names = app.server.connected_names();
            let stream_info = app.server.stream_summary();
            let has_conn = !names.is_empty();
            let status_text = if has_conn {
                if stream_info.is_empty() {
                    format!("●  Connected · {}", names.join(", "))
                } else {
                    format!("●  Connected · {} · {}", names.join(", "), stream_info)
                }
            } else {
                "●  Ready, waiting for phone".to_string()
            };
            draw_text(
                mem_dc,
                &status_text,
                RECT {
                    left: pad + s(1, dpi),
                    top: y + s(35, dpi),
                    right: pad + cw,
                    bottom: y + s(58, dpi),
                },
                f_semi_sm,
                if has_conn { COL_GOOD } else { COL_MUTED },
                (DT_LEFT | DT_VCENTER | DT_SINGLELINE | DT_END_ELLIPSIS).0,
            );
            y += s(68, dpi);

            // ---- Card 1: PIN + IP + Show QR / New PIN ----
            let pin_card = RECT {
                left: pad,
                top: y,
                right: pad + cw,
                bottom: y + s(156, dpi),
            };
            draw_round_box(mem_dc, pin_card, s(16, dpi), COL_PANEL, None);

            draw_text(
                mem_dc,
                "PIN for Phone",
                RECT {
                    left: pin_card.left + s(16, dpi),
                    top: pin_card.top + s(12, dpi),
                    right: pin_card.right - s(16, dpi),
                    bottom: pin_card.top + s(30, dpi),
                },
                f_semi_sm,
                COL_MUTED,
                (DT_LEFT | DT_VCENTER | DT_SINGLELINE).0,
            );

            let raw_pin = app.pin.pin();
            let fmt_pin = if raw_pin.len() == 6 {
                format!("{} {}", &raw_pin[..3], &raw_pin[3..])
            } else {
                raw_pin
            };
            draw_text(
                mem_dc,
                &fmt_pin,
                RECT {
                    left: pin_card.left + s(14, dpi),
                    top: pin_card.top + s(30, dpi),
                    right: pin_card.right - s(16, dpi),
                    bottom: pin_card.top + s(70, dpi),
                },
                f_pin,
                COL_INK,
                (DT_LEFT | DT_VCENTER | DT_SINGLELINE).0,
            );

            let ip_rect = RECT {
                left: pin_card.left + s(16, dpi),
                top: pin_card.top + s(72, dpi),
                right: pin_card.right - s(16, dpi),
                bottom: pin_card.top + s(96, dpi),
            };
            let (ip_str, ip_col) = if app.copy_feedback && !app.primary_ip.is_empty() {
                (
                    format!("{} : {}  ·  Copied ✓", app.primary_ip, PORT),
                    COL_GOOD,
                )
            } else if app.primary_ip.is_empty() {
                ("No local network".to_string(), COL_MUTED)
            } else {
                (
                    format!("{} : {}  ·  Copy", app.primary_ip, PORT),
                    COL_ACCENT_TINT,
                )
            };
            draw_text(
                mem_dc,
                &ip_str,
                ip_rect,
                f_semi_sm,
                ip_col,
                (DT_LEFT | DT_VCENTER | DT_SINGLELINE | DT_END_ELLIPSIS).0,
            );
            app.hits.push(HitRect {
                id: HitId::CopyIp,
                rect: ip_rect,
            });

            let bpad = s(16, dpi);
            let bgap = s(10, dpi);
            let bw = (cw - bpad * 2 - bgap) / 2;
            let by = pin_card.top + s(104, dpi);
            let bh = s(38, dpi);

            let qr_rect = RECT {
                left: pin_card.left + bpad,
                top: by,
                right: pin_card.left + bpad + bw,
                bottom: by + bh,
            };
            let qr_col = if app.pressed == HitId::ShowQr {
                rgb(8, 92, 190)
            } else if app.hover == HitId::ShowQr {
                COL_ACCENT_HOV
            } else {
                COL_ACCENT
            };
            draw_round_box(mem_dc, qr_rect, s(12, dpi), qr_col, None);
            draw_text(
                mem_dc,
                "Show QR",
                qr_rect,
                f_semi,
                COL_INK,
                (DT_CENTER | DT_VCENTER | DT_SINGLELINE).0,
            );
            app.hits.push(HitRect {
                id: HitId::ShowQr,
                rect: qr_rect,
            });

            let np_rect = RECT {
                left: qr_rect.right + bgap,
                top: by,
                right: pin_card.right - bpad,
                bottom: by + bh,
            };
            let np_col = if app.pressed == HitId::NewPin {
                rgb(36, 36, 38)
            } else if app.hover == HitId::NewPin {
                COL_SURF2_HOV
            } else {
                COL_SURF2
            };
            draw_round_box(mem_dc, np_rect, s(12, dpi), np_col, None);
            draw_text(
                mem_dc,
                "New PIN",
                np_rect,
                f_semi,
                COL_INK,
                (DT_CENTER | DT_VCENTER | DT_SINGLELINE).0,
            );
            app.hits.push(HitRect {
                id: HitId::NewPin,
                rect: np_rect,
            });

            y = pin_card.bottom + s(12, dpi);

            // ---- Card 2: Devices ----
            draw_text(
                mem_dc,
                "Devices",
                RECT {
                    left: pad + s(4, dpi),
                    top: y,
                    right: pad + cw - s(64, dpi),
                    bottom: y + s(20, dpi),
                },
                f_semi_sm,
                COL_MUTED,
                (DT_LEFT | DT_VCENTER | DT_SINGLELINE).0,
            );
            if !app.devices.is_empty() {
                draw_text(
                    mem_dc,
                    &app.devices.len().to_string(),
                    RECT {
                        left: pad + cw - s(64, dpi),
                        top: y,
                        right: pad + cw - s(4, dpi),
                        bottom: y + s(20, dpi),
                    },
                    f_semi_sm,
                    COL_MUTED,
                    (DT_RIGHT | DT_VCENTER | DT_SINGLELINE).0,
                );
            }
            y += s(26, dpi);

            let dev_card = RECT {
                left: pad,
                top: y,
                right: pad + cw,
                bottom: y + s(152, dpi),
            };
            draw_round_box(mem_dc, dev_card, s(16, dpi), COL_PANEL, None);

            if app.devices.is_empty() {
                draw_text(
                    mem_dc,
                    "No phone connected yet",
                    RECT {
                        left: dev_card.left + s(16, dpi),
                        top: dev_card.top + s(48, dpi),
                        right: dev_card.right - s(16, dpi),
                        bottom: dev_card.top + s(72, dpi),
                    },
                    f_semi,
                    COL_INK,
                    (DT_CENTER | DT_VCENTER | DT_SINGLELINE).0,
                );
                draw_text(
                    mem_dc,
                    "Scan QR or enter PIN on your phone",
                    RECT {
                        left: dev_card.left + s(16, dpi),
                        top: dev_card.top + s(74, dpi),
                        right: dev_card.right - s(16, dpi),
                        bottom: dev_card.top + s(96, dpi),
                    },
                    f_reg_sm,
                    COL_MUTED,
                    (DT_CENTER | DT_VCENTER | DT_SINGLELINE).0,
                );
            } else {
                let row_h = s(32, dpi);
                let mut ry = dev_card.top + s(6, dpi);
                for (idx, item) in app.devices.iter().take(3).enumerate() {
                    let row_r = RECT {
                        left: dev_card.left + s(8, dpi),
                        top: ry,
                        right: dev_card.right - s(8, dpi),
                        bottom: ry + row_h,
                    };
                    let sel = app.selected_dev_id.as_deref() == Some(item.dev.id.as_str());
                    if sel {
                        draw_round_box(
                            mem_dc,
                            RECT {
                                left: row_r.left + s(2, dpi),
                                top: row_r.top + s(1, dpi),
                                right: row_r.right - s(2, dpi),
                                bottom: row_r.bottom - s(1, dpi),
                            },
                            s(10, dpi),
                            COL_SURF2,
                            None,
                        );
                    } else if idx > 0 {
                        draw_line(
                            mem_dc,
                            row_r.left + s(12, dpi),
                            row_r.top,
                            row_r.right - s(8, dpi),
                            row_r.top,
                            COL_SURF2,
                        );
                    }

                    let dot_d = s(8, dpi);
                    let dot_y = row_r.top + (row_h - dot_d) / 2;
                    draw_circle(
                        mem_dc,
                        row_r.left + s(12, dpi),
                        dot_y,
                        dot_d,
                        if item.online { COL_GOOD } else { COL_LINE },
                    );
                    draw_text(
                        mem_dc,
                        &item.dev.name,
                        RECT {
                            left: row_r.left + s(28, dpi),
                            top: row_r.top,
                            right: row_r.right - s(108, dpi),
                            bottom: row_r.bottom,
                        },
                        f_semi,
                        COL_INK,
                        (DT_LEFT | DT_VCENTER | DT_SINGLELINE | DT_END_ELLIPSIS).0,
                    );
                    let right_lbl = if item.online {
                        "Online".to_string()
                    } else {
                        item.dev
                            .last_seen
                            .with_timezone(&Local)
                            .format("%d %b %H:%M")
                            .to_string()
                    };
                    draw_text(
                        mem_dc,
                        &right_lbl,
                        RECT {
                            left: row_r.right - s(106, dpi),
                            top: row_r.top,
                            right: row_r.right - s(10, dpi),
                            bottom: row_r.bottom,
                        },
                        f_reg_sm,
                        if item.online { COL_GOOD } else { COL_MUTED },
                        (DT_RIGHT | DT_VCENTER | DT_SINGLELINE).0,
                    );
                    app.hits.push(HitRect {
                        id: HitId::DeviceRow(idx),
                        rect: row_r,
                    });
                    ry += row_h;
                }

                // Remove device row at bottom of card
                let rem_r = RECT {
                    left: dev_card.left + s(8, dpi),
                    top: dev_card.bottom - s(44, dpi),
                    right: dev_card.right - s(8, dpi),
                    bottom: dev_card.bottom - s(4, dpi),
                };
                draw_line(
                    mem_dc,
                    rem_r.left + s(10, dpi),
                    rem_r.top,
                    rem_r.right - s(10, dpi),
                    rem_r.top,
                    COL_SURF2,
                );
                let rem_en = app.selected_dev_id.is_some();
                if rem_en && (app.hover == HitId::RemoveDevice || app.pressed == HitId::RemoveDevice)
                {
                    draw_round_box(
                        mem_dc,
                        RECT {
                            left: rem_r.left + s(4, dpi),
                            top: rem_r.top + s(4, dpi),
                            right: rem_r.right - s(4, dpi),
                            bottom: rem_r.bottom - s(4, dpi),
                        },
                        s(10, dpi),
                        COL_SURF2,
                        None,
                    );
                }
                draw_text(
                    mem_dc,
                    "Remove device",
                    rem_r,
                    f_semi,
                    if rem_en { COL_DANGER } else { COL_DISABLED },
                    (DT_CENTER | DT_VCENTER | DT_SINGLELINE).0,
                );
                app.hits.push(HitRect {
                    id: HitId::RemoveDevice,
                    rect: rem_r,
                });
            }

            y = dev_card.bottom + s(12, dpi);

            // ---- Card 3: Settings ----
            draw_text(
                mem_dc,
                "Settings",
                RECT {
                    left: pad + s(4, dpi),
                    top: y,
                    right: pad + cw,
                    bottom: y + s(20, dpi),
                },
                f_semi_sm,
                COL_MUTED,
                (DT_LEFT | DT_VCENTER | DT_SINGLELINE).0,
            );
            y += s(26, dpi);

            let row_h = s(40, dpi);
            let set_card = RECT {
                left: pad,
                top: y,
                right: pad + cw,
                bottom: y + s(12, dpi) + row_h * 6,
            };
            draw_round_box(mem_dc, set_card, s(16, dpi), COL_PANEL, None);

            let rx0 = set_card.left + s(6, dpi);
            let rx1 = set_card.right - s(6, dpi);
            let mut sy = set_card.top + s(6, dpi);

            // Row 1: Start automatically
            let r_auto = RECT { left: rx0, top: sy, right: rx1, bottom: sy + row_h };
            draw_text(
                mem_dc,
                "Start automatically",
                RECT { left: r_auto.left + s(12, dpi), top: r_auto.top, right: r_auto.right - s(64, dpi), bottom: r_auto.bottom },
                f_reg,
                COL_INK,
                (DT_LEFT | DT_VCENTER | DT_SINGLELINE).0,
            );
            draw_toggle(
                mem_dc,
                RECT {
                    left: r_auto.right - s(56, dpi),
                    top: r_auto.top + s(7, dpi),
                    right: r_auto.right - s(10, dpi),
                    bottom: r_auto.top + s(33, dpi),
                },
                app.auto_checked,
                true,
            );
            app.hits.push(HitRect { id: HitId::ToggleAuto, rect: r_auto });
            sy += row_h;

            // Row 2: Start automatically (Admin)
            let r_adm_auto = RECT { left: rx0, top: sy, right: rx1, bottom: sy + row_h };
            draw_line(mem_dc, r_adm_auto.left + s(14, dpi), r_adm_auto.top, r_adm_auto.right - s(10, dpi), r_adm_auto.top, COL_SURF2);
            draw_text(
                mem_dc,
                "Start automatically (Admin)",
                RECT { left: r_adm_auto.left + s(12, dpi), top: r_adm_auto.top, right: r_adm_auto.right - s(64, dpi), bottom: r_adm_auto.bottom },
                f_reg,
                COL_INK,
                (DT_LEFT | DT_VCENTER | DT_SINGLELINE).0,
            );
            draw_toggle(
                mem_dc,
                RECT {
                    left: r_adm_auto.right - s(56, dpi),
                    top: r_adm_auto.top + s(7, dpi),
                    right: r_adm_auto.right - s(10, dpi),
                    bottom: r_adm_auto.top + s(33, dpi),
                },
                app.auto_admin_checked,
                app.auto_admin_enabled,
            );
            app.hits.push(HitRect { id: HitId::ToggleAutoAdmin, rect: r_adm_auto });
            sy += row_h;

            // Helper for grouped action rows
            let rows: [(HitId, &str, &str, COLORREF, bool); 4] = [
                (
                    HitId::AdminMode,
                    "Admin Mode",
                    if app.elevated { "Active ✓" } else { "›" },
                    if app.elevated { COL_GOOD } else { COL_MUTED },
                    !app.elevated,
                ),
                (HitId::Firewall, "Allow in Firewall", "›", COL_MUTED, true),
                (
                    HitId::Drivers,
                    "Extra Drivers",
                    if app.driver_busy {
                        app.driver_right_text.as_str()
                    } else {
                        app.driver_right_text.as_str()
                    },
                    app.driver_right_color,
                    !app.driver_busy,
                ),
                (
                    HitId::RefreshNet,
                    "Refresh IP",
                    if app.net_feedback { "Updated ✓" } else { "›" },
                    if app.net_feedback { COL_GOOD } else { COL_MUTED },
                    true,
                ),
            ];

            for (hid, left_lbl, right_lbl, right_col, clickable) in rows {
                let rr = RECT { left: rx0, top: sy, right: rx1, bottom: sy + row_h };
                draw_line(mem_dc, rr.left + s(14, dpi), rr.top, rr.right - s(10, dpi), rr.top, COL_SURF2);
                if clickable && (app.hover == hid || app.pressed == hid) {
                    draw_round_box(
                        mem_dc,
                        RECT {
                            left: rr.left + s(4, dpi),
                            top: rr.top + s(4, dpi),
                            right: rr.right - s(4, dpi),
                            bottom: rr.bottom - s(4, dpi),
                        },
                        s(10, dpi),
                        COL_SURF2,
                        None,
                    );
                }
                draw_text(
                    mem_dc,
                    left_lbl,
                    RECT { left: rr.left + s(12, dpi), top: rr.top, right: rr.right - s(135, dpi), bottom: rr.bottom },
                    f_reg,
                    COL_INK,
                    (DT_LEFT | DT_VCENTER | DT_SINGLELINE | DT_END_ELLIPSIS).0,
                );
                let rf = if right_lbl == "›" { f_chev } else { f_semi_sm };
                draw_text(
                    mem_dc,
                    right_lbl,
                    RECT { left: rr.right - s(145, dpi), top: rr.top, right: rr.right - s(12, dpi), bottom: rr.bottom },
                    rf,
                    right_col,
                    (DT_RIGHT | DT_VCENTER | DT_SINGLELINE | DT_END_ELLIPSIS).0,
                );
                app.hits.push(HitRect { id: hid, rect: rr });
                sy += row_h;
            }

            let _ = DeleteObject(f_title);
            let _ = DeleteObject(f_semi_sm);
            let _ = DeleteObject(f_semi);
            let _ = DeleteObject(f_reg);
            let _ = DeleteObject(f_reg_sm);
            let _ = DeleteObject(f_pin);
            let _ = DeleteObject(f_chev);
        }

        let _ = BitBlt(hdc, 0, 0, w, h, mem_dc, 0, 0, SRCCOPY);
        SelectObject(mem_dc, old_bmp);
        let _ = DeleteObject(mem_bmp);
        let _ = DeleteDC(mem_dc);
        let _ = EndPaint(hwnd, &ps);
    }
}

// ---------------------------------------------------------------------------
// Click Handlers
// ---------------------------------------------------------------------------

fn handle_main_click(hwnd: HWND, hit: HitId) {
    match hit {
        HitId::CopyIp => {
            let ip = {
                let mut g = APP_STATE.lock();
                let Some(app) = g.as_mut() else { return };
                if app.primary_ip.is_empty() {
                    return;
                }
                app.copy_feedback = true;
                (app.primary_ip.clone(), app.rt_handle.clone())
            };
            let _ = clipboard_set_text(&ip.0);
            unsafe {
                let _ = InvalidateRect(hwnd, None, false);
            }
            let raw = hwnd.0 as usize;
            ip.1.spawn(async move {
                tokio::time::sleep(Duration::from_millis(1400)).await;
                unsafe {
                    let _ = PostMessageW(HWND(raw as *mut _), WM_APP_CLEAR_COPY_FB, WPARAM(0), LPARAM(0));
                }
            });
        }

        HitId::ShowQr => open_or_focus_qr_window(hwnd),

        HitId::NewPin => {
            if let Some(p) = APP_STATE.lock().as_ref().map(|a| Arc::clone(&a.pin)) {
                p.regenerate();
            }
        }

        HitId::RemoveDevice => {
            let sel = {
                let g = APP_STATE.lock();
                g.as_ref().and_then(|app| {
                    let id = app.selected_dev_id.as_ref()?;
                    let item = app.devices.iter().find(|x| &x.dev.id == id)?;
                    Some((
                        item.dev.id.clone(),
                        item.dev.name.clone(),
                        Arc::clone(&app.cfg),
                        Arc::clone(&app.server),
                    ))
                })
            };
            if let Some((id, name, cfg, srv)) = sel {
                if ask_yes_no(hwnd, &format!("Remove \"{}\"?", name), "AllDeck") {
                    cfg.remove(&id);
                    srv.revoke(&id);
                    refresh_ui_state(hwnd);
                }
            }
        }

        HitId::ToggleAuto => {
            let (want, admin_on) = {
                let mut g = APP_STATE.lock();
                let Some(app) = g.as_mut() else { return };
                app.user_touched_auto = true;
                app.auto_checked = !app.auto_checked;
                (app.auto_checked, app.auto_admin_checked)
            };
            if want {
                if !admin_on {
                    set_auto_start(true);
                }
            } else {
                set_auto_start(false);
                if admin_on {
                    if try_set_admin_auto_start(false, false) {
                        if let Some(app) = APP_STATE.lock().as_mut() {
                            app.auto_admin_checked = false;
                        }
                    } else if let Some(app) = APP_STATE.lock().as_mut() {
                        // UAC cancelled -> revert toggle
                        app.auto_checked = true;
                    }
                }
            }
            unsafe {
                let _ = InvalidateRect(hwnd, None, false);
            }
        }

        HitId::ToggleAutoAdmin => {
            let (want, auto_on) = {
                let mut g = APP_STATE.lock();
                let Some(app) = g.as_mut() else { return };
                if !app.auto_admin_enabled {
                    return;
                }
                (!app.auto_admin_checked, app.auto_checked)
            };
            if try_set_admin_auto_start(want, false) {
                if want {
                    set_auto_start(false);
                } else if auto_on {
                    set_auto_start(true);
                }
                if let Some(app) = APP_STATE.lock().as_mut() {
                    app.auto_admin_checked = want;
                    if want {
                        app.auto_checked = true;
                    }
                }
            }
            unsafe {
                let _ = InvalidateRect(hwnd, None, false);
            }
        }

        HitId::AdminMode => do_restart_as_admin(hwnd),
        HitId::Firewall => do_allow_firewall(hwnd),
        HitId::Drivers => do_manage_drivers(hwnd),
        HitId::RefreshNet => do_refresh_network(hwnd),
        HitId::DeviceRow(_) | HitId::None => {}
    }
}

fn do_refresh_network(hwnd: HWND) {
    let info = {
        let mut g = APP_STATE.lock();
        let Some(app) = g.as_mut() else { return };
        app.net_feedback = true;
        (Arc::clone(&app.server), app.rt_handle.clone())
    };
    info.0.reset_network(false, true);
    refresh_ui_state(hwnd);
    let raw = hwnd.0 as usize;
    info.1.spawn(async move {
        tokio::time::sleep(Duration::from_millis(1400)).await;
        unsafe {
            let _ = PostMessageW(HWND(raw as *mut _), WM_APP_CLEAR_NET_FB, WPARAM(0), LPARAM(0));
        }
    });
}

fn do_restart_as_admin(hwnd: HWND) {
    if drivers::is_elevated() {
        return;
    }
    let Ok(exe) = std::env::current_exe() else {
        return;
    };
    let verb = to_wide("runas");
    let file = to_wide(&exe.to_string_lossy());
    let params = to_wide("--wait-mutex");
    let r = unsafe {
        ShellExecuteW(
            hwnd,
            PCWSTR(verb.as_ptr()),
            PCWSTR(file.as_ptr()),
            PCWSTR(params.as_ptr()),
            PCWSTR::null(),
            SW_SHOWNORMAL,
        )
    };
    if (r.0 as isize) > 32 {
        let (srv, rel) = {
            let mut g = APP_STATE.lock();
            if let Some(app) = g.as_mut() {
                app.quitting = true;
                (Some(Arc::clone(&app.server)), Some(Arc::clone(&app.release_mutex_fn)))
            } else {
                (None, None)
            }
        };
        if let Some(s) = srv {
            s.shutdown();
        }
        if let Some(f) = rel {
            f();
        }
        unsafe {
            let _ = DestroyWindow(hwnd);
        }
    }
}

fn do_allow_firewall(hwnd: HWND) {
    let p = PORT;
    let n = "netsh advfirewall firewall";
    let cmd = format!(
        "/c {n} delete rule name=\"PCRemote TCP\" & {n} delete rule name=\"PCRemote UDP\" & \
         {n} delete rule name=\"AllDeck TCP\" & {n} delete rule name=\"AllDeck UDP\" & \
         {n} add rule name=\"AllDeck TCP\" dir=in action=allow protocol=TCP localport={p} profile=any & \
         {n} add rule name=\"AllDeck UDP\" dir=in action=allow protocol=UDP localport={p} profile=any"
    );
    let verb = to_wide(if drivers::is_elevated() { "open" } else { "runas" });
    let file = to_wide("cmd.exe");
    let args = to_wide(&cmd);
    let r = unsafe {
        ShellExecuteW(
            hwnd,
            PCWSTR(verb.as_ptr()),
            PCWSTR(file.as_ptr()),
            PCWSTR(args.as_ptr()),
            PCWSTR::null(),
            SW_HIDE,
        )
    };
    if (r.0 as isize) > 32 {
        show_info(hwnd, &format!("Firewall allowed (port {}).", p));
    }
}

fn do_manage_drivers(hwnd: HWND) {
    let (busy, all_inst, srv, rt) = {
        let g = APP_STATE.lock();
        let Some(app) = g.as_ref() else { return };
        (
            app.driver_busy,
            app.driver_status.all_installed(),
            Arc::clone(&app.server),
            app.rt_handle.clone(),
        )
    };
    if busy {
        return;
    }

    let raw = hwnd.0 as usize;
    if !all_inst {
        if !ask_yes_no(
            hwnd,
            "Automatically install missing AllDeck extra components?\n\n\
             • Gamepad Mode (ViGEmBus Xbox 360)\n\
             • External Display Mode (Virtual Display Driver)\n\
             • Wireless Pro Mic & Soundboard Injector (VB-CABLE)\n\
             • Pro Webcam 1080p (Windows 11 Native Virtual Camera)\n\
             • USB Plug & Play Auto-Bridge (Official Google ADB)\n\n\
             • Mic & Webcam stay completely hidden and never steal defaults while idle.\n\
             • Automatically removed completely when AllDeck is uninstalled.",
            "AllDeck — Install Extra Drivers",
        ) {
            return;
        }
        if let Some(app) = APP_STATE.lock().as_mut() {
            app.driver_busy = true;
            app.driver_right_text = "Installing…".to_string();
            app.driver_right_color = COL_MUTED;
        }
        unsafe {
            let _ = InvalidateRect(hwnd, None, false);
        }
        rt.spawn_blocking(move || {
            let ok = drivers::run_elevated_action("--install-drivers");
            unsafe {
                let _ = PostMessageW(
                    HWND(raw as *mut _),
                    WM_APP_DRIVER_DONE,
                    WPARAM(1),
                    LPARAM(if ok { 1 } else { 0 }),
                );
            }
        });
    } else {
        if !ask_yes_no(
            hwnd,
            "Gamepad (ViGEmBus), External Display, Wireless Mic (VB-CABLE), Pro Webcam & USB Plug & Play (ADB) components are installed.\n\n\
             Do you want to remove all extra components completely?",
            "AllDeck — Drivers Installed",
        ) {
            return;
        }
        if let Some(app) = APP_STATE.lock().as_mut() {
            app.driver_busy = true;
            app.driver_right_text = "Removing…".to_string();
            app.driver_right_color = COL_MUTED;
        }
        unsafe {
            let _ = InvalidateRect(hwnd, None, false);
        }
        rt.spawn_blocking(move || {
            srv.shutdown_virtual_devices_before_driver_change();
            let ok = drivers::run_elevated_action("--uninstall-drivers-all");
            unsafe {
                let _ = PostMessageW(
                    HWND(raw as *mut _),
                    WM_APP_DRIVER_DONE,
                    WPARAM(0),
                    LPARAM(if ok { 1 } else { 0 }),
                );
            }
        });
    }
}

// ---------------------------------------------------------------------------
// QR Pairing Dialog Window (OLED Black #000000 + White 18px Rounded QR Card)
// ---------------------------------------------------------------------------

fn update_qr_matrix_locked(app: &mut UiApp) {
    let payload = if app.local_ips.is_empty() {
        String::new()
    } else {
        let ips4: Vec<&str> = app.local_ips.iter().take(4).map(|s| s.as_str()).collect();
        json!({
            "v": 1,
            "h": app.primary_ip,
            "ips": ips4,
            "p": PORT,
            "pin": app.pin.pin(),
            "fp": app.server.cert_fingerprint,
        })
        .to_string()
    };
    if payload == app.qr_payload {
        return;
    }
    app.qr_payload = payload.clone();
    if payload.is_empty() {
        app.qr_modules.clear();
        app.qr_size = 0;
        return;
    }
    if let Ok(code) = QrCode::with_error_correction_level(payload.as_bytes(), EcLevel::M) {
        let w = code.width();
        let mut mods = Vec::with_capacity(w * w);
        for y in 0..w {
            for x in 0..w {
                mods.push(code[(x, y)] == QrColor::Dark);
            }
        }
        app.qr_modules = mods;
        app.qr_size = w;
    }
}

fn open_or_focus_qr_window(owner: HWND) {
    let existing = {
        let mut g = APP_STATE.lock();
        if let Some(app) = g.as_mut() {
            update_qr_matrix_locked(app);
            app.qr_hwnd
        } else {
            None
        }
    };
    if let Some(qh) = existing {
        unsafe {
            let _ = ShowWindow(qh, SW_SHOW);
            let _ = SetForegroundWindow(qh);
            let _ = InvalidateRect(qh, None, false);
        }
        return;
    }

    let hinst: HINSTANCE = unsafe { GetModuleHandleW(None).unwrap_or_default().into() };
    let cls_qr = to_wide("AllDeckQrWindowV2");
    let title_qr = to_wide("Scan QR");
    let dpi = unsafe { GetDpiForWindow(owner).max(96) };
    let style = WS_POPUP | WS_CAPTION | WS_SYSMENU;
    let mut r = RECT {
        left: 0,
        top: 0,
        right: s(308, dpi),
        bottom: s(424, dpi),
    };
    unsafe {
        let _ = AdjustWindowRectEx(&mut r, style, false, WS_EX_DLGMODALFRAME);
    }
    let w_px = r.right - r.left;
    let h_px = r.bottom - r.top;

    let mut pr = RECT::default();
    let _ = unsafe { windows::Win32::UI::WindowsAndMessaging::GetWindowRect(owner, &mut pr) };
    let x = pr.left + ((pr.right - pr.left) - w_px) / 2;
    let y = pr.top + ((pr.bottom - pr.top) - h_px) / 2;

    let qh = unsafe {
        CreateWindowExW(
            WS_EX_DLGMODALFRAME,
            PCWSTR(cls_qr.as_ptr()),
            PCWSTR(title_qr.as_ptr()),
            style,
            x.max(0),
            y.max(0),
            w_px,
            h_px,
            owner,
            None,
            hinst,
            None,
        )
        .unwrap_or_default()
    };
    if qh.is_invalid() {
        return;
    }
    apply_dark_titlebar(qh);
    if let Some(app) = APP_STATE.lock().as_mut() {
        app.qr_hwnd = Some(qh);
        app.qr_dpi = dpi;
    }
    unsafe {
        let _ = ShowWindow(qh, SW_SHOW);
        let _ = SetForegroundWindow(qh);
    }
}

unsafe extern "system" fn qr_wnd_proc(
    hwnd: HWND,
    msg: u32,
    wparam: WPARAM,
    lparam: LPARAM,
) -> LRESULT {
    match msg {
        WM_ERASEBKGND => return LRESULT(1),
        WM_PAINT => {
            paint_qr(hwnd);
            return LRESULT(0);
        }
        WM_MOUSEMOVE => {
            let x = (lparam.0 & 0xFFFF) as i16 as i32;
            let y = ((lparam.0 >> 16) & 0xFFFF) as i16 as i32;
            let changed = {
                let mut g = APP_STATE.lock();
                if let Some(app) = g.as_mut() {
                    let h = app
                        .qr_hits
                        .iter()
                        .find(|hr| pt_in_rect(&hr.rect, x, y))
                        .map(|hr| hr.id)
                        .unwrap_or(QrHitId::None);
                    if h != app.qr_hover {
                        app.qr_hover = h;
                        true
                    } else {
                        false
                    }
                } else {
                    false
                }
            };
            if changed {
                let _ = InvalidateRect(hwnd, None, false);
            }
            return LRESULT(0);
        }
        WM_SETCURSOR => {
            if (lparam.0 & 0xFFFF) == 1 {
                let hand = APP_STATE
                    .lock()
                    .as_ref()
                    .map(|a| a.qr_hover != QrHitId::None)
                    .unwrap_or(false);
                if let Ok(cur) = LoadCursorW(None, if hand { IDC_HAND } else { IDC_ARROW }) {
                    SetCursor(cur);
                    return LRESULT(1);
                }
            }
        }
        WM_LBUTTONDOWN => {
            let x = (lparam.0 & 0xFFFF) as i16 as i32;
            let y = ((lparam.0 >> 16) & 0xFFFF) as i16 as i32;
            if let Some(app) = APP_STATE.lock().as_mut() {
                app.qr_pressed = app
                    .qr_hits
                    .iter()
                    .find(|hr| pt_in_rect(&hr.rect, x, y))
                    .map(|hr| hr.id)
                    .unwrap_or(QrHitId::None);
            }
            let _ = InvalidateRect(hwnd, None, false);
            return LRESULT(0);
        }
        WM_LBUTTONUP => {
            let x = (lparam.0 & 0xFFFF) as i16 as i32;
            let y = ((lparam.0 >> 16) & 0xFFFF) as i16 as i32;
            let act = {
                let mut g = APP_STATE.lock();
                if let Some(app) = g.as_mut() {
                    let h = app
                        .qr_hits
                        .iter()
                        .find(|hr| pt_in_rect(&hr.rect, x, y))
                        .map(|hr| hr.id)
                        .unwrap_or(QrHitId::None);
                    let res = if h == app.qr_pressed { h } else { QrHitId::None };
                    app.qr_pressed = QrHitId::None;
                    res
                } else {
                    QrHitId::None
                }
            };
            let _ = InvalidateRect(hwnd, None, false);
            match act {
                QrHitId::NewPin => {
                    if let Some(p) = APP_STATE.lock().as_ref().map(|a| Arc::clone(&a.pin)) {
                        p.regenerate();
                    }
                }
                QrHitId::Done => {
                    let _ = DestroyWindow(hwnd);
                }
                QrHitId::None => {}
            }
            return LRESULT(0);
        }
        WM_DESTROY => {
            if let Some(app) = APP_STATE.lock().as_mut() {
                if app.qr_hwnd == Some(hwnd) {
                    app.qr_hwnd = None;
                }
            }
            return LRESULT(0);
        }
        _ => {}
    }
    DefWindowProcW(hwnd, msg, wparam, lparam)
}

fn paint_qr(hwnd: HWND) {
    let mut ps = PAINTSTRUCT::default();
    let hdc = unsafe { BeginPaint(hwnd, &mut ps) };
    let mut cr = RECT::default();
    unsafe {
        let _ = GetClientRect(hwnd, &mut cr);
    }
    let w = (cr.right - cr.left).max(1);
    let h = (cr.bottom - cr.top).max(1);

    unsafe {
        let mem_dc = CreateCompatibleDC(hdc);
        let mem_bmp = CreateCompatibleBitmap(hdc, w, h);
        let old_bmp = SelectObject(mem_dc, mem_bmp);
        SetBkMode(mem_dc, TRANSPARENT);

        let bg = CreateSolidBrush(COL_BG);
        FillRect(mem_dc, &cr, bg);
        let _ = DeleteObject(bg);

        if let Some(app) = APP_STATE.lock().as_mut() {
            let dpi = app.qr_dpi;
            app.qr_hits.clear();

            let f_pin = make_font("Consolas", 21.0, 700, dpi);
            let f_info = make_font("Segoe UI", 8.8, 400, dpi);
            let f_btn = make_font("Segoe UI Semibold", 9.5, 600, dpi);

            let card_sz = s(244, dpi);
            let card_x = (w - card_sz) / 2;
            let card_y = s(20, dpi);
            let card_r = RECT {
                left: card_x,
                top: card_y,
                right: card_x + card_sz,
                bottom: card_y + card_sz,
            };
            draw_round_box(mem_dc, card_r, s(18, dpi), COL_WHITE, None);

            // Render crisp pixel-exact QR code inside white card
            if app.qr_size > 0 && app.qr_modules.len() == app.qr_size * app.qr_size {
                let n = app.qr_size as i32;
                let inner = s(212, dpi);
                let cell = (inner / n).max(2);
                let draw_sz = cell * n;
                let ox = card_x + (card_sz - draw_sz) / 2;
                let oy = card_y + (card_sz - draw_sz) / 2;

                let mut dib_pixels = vec![0xFFFF_FFFFu32; (n * n) as usize];
                for y in 0..n {
                    for x in 0..n {
                        if app.qr_modules[(y * n + x) as usize] {
                            dib_pixels[(y * n + x) as usize] = 0xFF00_0000;
                        }
                    }
                }
                let mut bi = BITMAPINFO::default();
                bi.bmiHeader.biSize = std::mem::size_of::<BITMAPINFOHEADER>() as u32;
                bi.bmiHeader.biWidth = n;
                bi.bmiHeader.biHeight = -n;
                bi.bmiHeader.biPlanes = 1;
                bi.bmiHeader.biBitCount = 32;
                bi.bmiHeader.biCompression = BI_RGB.0;
                let _ = StretchDIBits(
                    mem_dc,
                    ox,
                    oy,
                    draw_sz,
                    draw_sz,
                    0,
                    0,
                    n,
                    n,
                    Some(dib_pixels.as_ptr() as *const _),
                    &bi,
                    DIB_RGB_COLORS,
                    SRCCOPY,
                );
            }

            let raw_pin = app.pin.pin();
            let fmt_pin = if raw_pin.len() == 6 {
                format!("{} {}", &raw_pin[..3], &raw_pin[3..])
            } else {
                raw_pin
            };
            draw_text(
                mem_dc,
                &fmt_pin,
                RECT {
                    left: s(18, dpi),
                    top: s(276, dpi),
                    right: w - s(18, dpi),
                    bottom: s(314, dpi),
                },
                f_pin,
                COL_INK,
                (DT_CENTER | DT_VCENTER | DT_SINGLELINE).0,
            );

            let info = if app.primary_ip.is_empty() {
                "No local network".to_string()
            } else {
                format!("Scan from AllDeck on phone · {}", app.primary_ip)
            };
            draw_text(
                mem_dc,
                &info,
                RECT {
                    left: s(18, dpi),
                    top: s(318, dpi),
                    right: w - s(18, dpi),
                    bottom: s(342, dpi),
                },
                f_info,
                COL_MUTED,
                (DT_CENTER | DT_VCENTER | DT_SINGLELINE | DT_END_ELLIPSIS).0,
            );

            let bw = s(117, dpi);
            let bh = s(42, dpi);
            let gap = s(10, dpi);
            let bx = (w - (bw * 2 + gap)) / 2;
            let by = s(356, dpi);

            let r_np = RECT { left: bx, top: by, right: bx + bw, bottom: by + bh };
            let np_col = if app.qr_pressed == QrHitId::NewPin {
                rgb(36, 36, 38)
            } else if app.qr_hover == QrHitId::NewPin {
                COL_SURF2_HOV
            } else {
                COL_SURF2
            };
            draw_round_box(mem_dc, r_np, s(12, dpi), np_col, None);
            draw_text(mem_dc, "New PIN", r_np, f_btn, COL_INK, (DT_CENTER | DT_VCENTER | DT_SINGLELINE).0);
            app.qr_hits.push(QrHitRect { id: QrHitId::NewPin, rect: r_np });

            let r_dn = RECT { left: bx + bw + gap, top: by, right: bx + bw * 2 + gap, bottom: by + bh };
            let dn_col = if app.qr_pressed == QrHitId::Done {
                rgb(8, 92, 190)
            } else if app.qr_hover == QrHitId::Done {
                COL_ACCENT_HOV
            } else {
                COL_ACCENT
            };
            draw_round_box(mem_dc, r_dn, s(12, dpi), dn_col, None);
            draw_text(mem_dc, "Done", r_dn, f_btn, COL_INK, (DT_CENTER | DT_VCENTER | DT_SINGLELINE).0);
            app.qr_hits.push(QrHitRect { id: QrHitId::Done, rect: r_dn });

            let _ = DeleteObject(f_pin);
            let _ = DeleteObject(f_info);
            let _ = DeleteObject(f_btn);
        }

        let _ = BitBlt(hdc, 0, 0, w, h, mem_dc, 0, 0, SRCCOPY);
        SelectObject(mem_dc, old_bmp);
        let _ = DeleteObject(mem_bmp);
        let _ = DeleteDC(mem_dc);
        let _ = EndPaint(hwnd, &ps);
    }
}

// ---------------------------------------------------------------------------
// Dialogs, Local IPs, Registry Auto-Start & Task Scheduler Admin Auto-Start
// ---------------------------------------------------------------------------

pub fn show_info(hwnd: HWND, text: &str) {
    let t = to_wide(text);
    let cap = to_wide("AllDeck");
    unsafe {
        let _ = MessageBoxW(
            hwnd,
            PCWSTR(t.as_ptr()),
            PCWSTR(cap.as_ptr()),
            MB_OK | MB_ICONINFORMATION,
        );
    }
}

fn ask_yes_no(hwnd: HWND, text: &str, caption: &str) -> bool {
    let t = to_wide(text);
    let c = to_wide(caption);
    unsafe {
        MessageBoxW(
            hwnd,
            PCWSTR(t.as_ptr()),
            PCWSTR(c.as_ptr()),
            MB_YESNO | MB_ICONQUESTION,
        ) == IDYES
    }
}

pub fn get_local_ips() -> Vec<String> {
    let mut items: Vec<(i32, String)> = Vec::new();
    let flags = GAA_FLAG_SKIP_ANYCAST
        | GAA_FLAG_SKIP_MULTICAST
        | GAA_FLAG_SKIP_DNS_SERVER
        | GAA_FLAG_SKIP_FRIENDLY_NAME;

    let mut size = 16 * 1024u32;
    let mut buf = vec![0u8; size as usize];
    let rc = unsafe {
        GetAdaptersAddresses(
            AF_INET.0 as u32,
            flags,
            None,
            Some(buf.as_mut_ptr() as *mut IP_ADAPTER_ADDRESSES_LH),
            &mut size,
        )
    };
    if rc == 111 {
        // ERROR_BUFFER_OVERFLOW
        buf.resize(size as usize, 0);
        let rc2 = unsafe {
            GetAdaptersAddresses(
                AF_INET.0 as u32,
                flags,
                None,
                Some(buf.as_mut_ptr() as *mut IP_ADAPTER_ADDRESSES_LH),
                &mut size,
            )
        };
        if rc2 != 0 {
            return Vec::new();
        }
    } else if rc != 0 {
        return Vec::new();
    }

    unsafe {
        let mut ptr = buf.as_ptr() as *const IP_ADAPTER_ADDRESSES_LH;
        while !ptr.is_null() {
            let a = &*ptr;
            // IfOperStatusUp == 1, skip Loopback (24) & Tunnel (131)
            if a.OperStatus.0 == 1 && a.IfType != 24 && a.IfType != 131 {
                let desc = pwstr_to_string(a.Description).to_ascii_lowercase();
                let virt = desc.contains("virtual")
                    || desc.contains("wsl")
                    || desc.contains("hyper-v")
                    || desc.contains("vethernet")
                    || desc.contains("vmware")
                    || desc.contains("vbox")
                    || desc.contains("docker")
                    || desc.contains("tailscale")
                    || desc.contains("zerotier")
                    || desc.contains("radmin")
                    || desc.contains("wireguard");
                let wifi = a.IfType == 71; // IF_TYPE_IEEE80211
                let usb_lan = !virt
                    && (desc.contains("rndis") || desc.contains("usb") || desc.contains("android"));

                let mut u_ptr = a.FirstUnicastAddress;
                while !u_ptr.is_null() {
                    let ua = &*u_ptr;
                    if !ua.Address.lpSockaddr.is_null() {
                        let sa = &*(ua.Address.lpSockaddr as *const SOCKADDR_IN);
                        if sa.sin_family == AF_INET {
                            let oct = sa.sin_addr.S_un.S_un_b;
                            let ip = Ipv4Addr::new(oct.s_b1, oct.s_b2, oct.s_b3, oct.s_b4);
                            let ip_s = ip.to_string();
                            if !ip_s.starts_with("169.254.") && !ip.is_loopback() {
                                let pri = if virt {
                                    3
                                } else if wifi || usb_lan {
                                    0
                                } else if ip_s.starts_with("192.168.") || ip_s.starts_with("10.") {
                                    1
                                } else {
                                    2
                                };
                                items.push((pri, ip_s));
                            }
                        }
                    }
                    u_ptr = ua.Next;
                }
            }
            ptr = a.Next;
        }
    }

    items.sort_by_key(|x| x.0);
    let mut seen = HashSet::new();
    items
        .into_iter()
        .filter_map(|(_, ip)| if seen.insert(ip.clone()) { Some(ip) } else { None })
        .collect()
}

unsafe fn pwstr_to_string(p: PWSTR) -> String {
    if p.0.is_null() {
        return String::new();
    }
    p.to_string().unwrap_or_default()
}

fn is_auto_start() -> bool {
    let key_w = to_wide(RUN_KEY);
    let mut hkey = HKEY::default();
    if unsafe { RegOpenKeyExW(HKEY_CURRENT_USER, PCWSTR(key_w.as_ptr()), 0, KEY_READ, &mut hkey) }
        .is_err()
    {
        return false;
    }
    let has_new = reg_value_exists(hkey, RUN_VAL_NAME);
    let has_old = reg_value_exists(hkey, LEGACY_RUN_VAL_NAME);
    unsafe {
        let _ = RegCloseKey(hkey);
    }
    has_new || has_old
}

fn reg_value_exists(hkey: HKEY, name: &str) -> bool {
    let w = to_wide(name);
    let mut sz = 0u32;
    unsafe { RegQueryValueExW(hkey, PCWSTR(w.as_ptr()), None, None, None, Some(&mut sz)).is_ok() }
}

fn set_auto_start(on: bool) {
    let key_w = to_wide(RUN_KEY);
    let mut hkey = HKEY::default();
    if unsafe {
        RegOpenKeyExW(
            HKEY_CURRENT_USER,
            PCWSTR(key_w.as_ptr()),
            0,
            KEY_SET_VALUE,
            &mut hkey,
        )
    }
    .is_err()
    {
        return;
    }
    let old_w = to_wide(LEGACY_RUN_VAL_NAME);
    let new_w = to_wide(RUN_VAL_NAME);
    unsafe {
        let _ = RegDeleteValueW(hkey, PCWSTR(old_w.as_ptr()));
        if on {
            if let Ok(exe) = std::env::current_exe() {
                let val = format!("\"{}\" --tray", exe.to_string_lossy());
                let val_w = to_wide(&val);
                let bytes = std::slice::from_raw_parts(val_w.as_ptr() as *const u8, val_w.len() * 2);
                let _ = RegSetValueExW(hkey, PCWSTR(new_w.as_ptr()), 0, REG_SZ, Some(bytes));
            }
        } else {
            let _ = RegDeleteValueW(hkey, PCWSTR(new_w.as_ptr()));
        }
        let _ = RegCloseKey(hkey);
    }
}

fn query_task_exists(task_name: &str) -> bool {
    Command::new("schtasks.exe")
        .args(["/Query", "/TN", task_name])
        .creation_flags(CREATE_NO_WINDOW)
        .output()
        .map(|o| o.status.success())
        .unwrap_or(false)
}

fn is_admin_auto_start() -> bool {
    query_task_exists(ADMIN_TASK_NAME) || query_task_exists(LEGACY_ADMIN_TASK_NAME)
}

fn delete_task_quiet(task_name: &str) {
    let _ = Command::new("schtasks.exe")
        .args(["/Delete", "/TN", task_name, "/F"])
        .creation_flags(CREATE_NO_WINDOW)
        .output();
}

fn xml_escape(s: &str) -> String {
    s.replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;")
        .replace('"', "&quot;")
        .replace('\'', "&apos;")
}

fn current_user_id() -> String {
    let dom = std::env::var("USERDOMAIN").unwrap_or_default();
    let usr = std::env::var("USERNAME").unwrap_or_default();
    if dom.is_empty() {
        usr
    } else {
        format!("{}\\{}", dom, usr)
    }
}

fn try_set_admin_auto_start(on: bool, silent: bool) -> bool {
    let mut tmp_xml: Option<std::path::PathBuf> = None;
    let args = if on {
        let Ok(exe) = std::env::current_exe() else {
            return false;
        };
        let uid = xml_escape(&current_user_id());
        let esc_exe = xml_escape(&exe.to_string_lossy());
        let xml = format!(
            "<?xml version=\"1.0\" encoding=\"UTF-16\"?>\r\n\
             <Task version=\"1.2\" xmlns=\"http://schemas.microsoft.com/windows/2004/02/mit/task\">\r\n\
               <RegistrationInfo><Description>AllDeck Auto-Start (Administrator)</Description></RegistrationInfo>\r\n\
               <Triggers><LogonTrigger><Enabled>true</Enabled><UserId>{uid}</UserId></LogonTrigger></Triggers>\r\n\
               <Principals><Principal id=\"Author\"><UserId>{uid}</UserId><LogonType>InteractiveToken</LogonType><RunLevel>HighestAvailable</RunLevel></Principal></Principals>\r\n\
               <Settings>\r\n\
                 <MultipleInstancesPolicy>IgnoreNew</MultipleInstancesPolicy>\r\n\
                 <DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries>\r\n\
                 <StopIfGoingOnBatteries>false</StopIfGoingOnBatteries>\r\n\
                 <AllowHardTerminate>false</AllowHardTerminate>\r\n\
                 <StartWhenAvailable>true</StartWhenAvailable>\r\n\
                 <ExecutionTimeLimit>PT0S</ExecutionTimeLimit>\r\n\
                 <Priority>5</Priority>\r\n\
               </Settings>\r\n\
               <Actions Context=\"Author\"><Exec><Command>{esc_exe}</Command><Arguments>--tray</Arguments></Exec></Actions>\r\n\
             </Task>"
        );
        let p = std::env::temp_dir().join(format!("alldeck_task_{}.xml", std::process::id()));
        // Write UTF-16LE with BOM
        let mut bytes = Vec::with_capacity(2 + xml.len() * 2);
        bytes.extend_from_slice(&[0xFF, 0xFE]);
        for u in xml.encode_utf16() {
            bytes.extend_from_slice(&u.to_le_bytes());
        }
        if std::fs::write(&p, &bytes).is_err() {
            return false;
        }
        let a = format!("/Create /TN \"{}\" /XML \"{}\" /F", ADMIN_TASK_NAME, p.to_string_lossy());
        tmp_xml = Some(p);
        a
    } else {
        format!("/Delete /TN \"{}\" /F", ADMIN_TASK_NAME)
    };

    let ok = if drivers::is_elevated() {
        let rc = Command::new("cmd.exe")
            .args(["/c", &format!("schtasks.exe {}", args)])
            .creation_flags(CREATE_NO_WINDOW)
            .status()
            .map(|s| s.success())
            .unwrap_or(false);
        if rc && query_task_exists(LEGACY_ADMIN_TASK_NAME) {
            delete_task_quiet(LEGACY_ADMIN_TASK_NAME);
        }
        rc
    } else if silent {
        false
    } else {
        run_schtasks_elevated(&args)
    };

    if let Some(p) = tmp_xml {
        let _ = std::fs::remove_file(p);
    }

    if !ok && !on && query_task_exists(LEGACY_ADMIN_TASK_NAME) {
        let old_args = format!("/Delete /TN \"{}\" /F", LEGACY_ADMIN_TASK_NAME);
        return if drivers::is_elevated() {
            delete_task_quiet(LEGACY_ADMIN_TASK_NAME);
            !query_task_exists(LEGACY_ADMIN_TASK_NAME)
        } else {
            run_schtasks_elevated(&old_args)
        };
    }
    ok
}

fn run_schtasks_elevated(args: &str) -> bool {
    let verb = to_wide("runas");
    let file = to_wide("schtasks.exe");
    let par = to_wide(args);
    let r = unsafe {
        ShellExecuteW(
            HWND::default(),
            PCWSTR(verb.as_ptr()),
            PCWSTR(file.as_ptr()),
            PCWSTR(par.as_ptr()),
            PCWSTR::null(),
            SW_HIDE,
        )
    };
    if (r.0 as isize) <= 32 {
        return false;
    }
    std::thread::sleep(Duration::from_millis(650));
    true
}

pub fn migrate_legacy_autostart_silent() {
    if query_task_exists(LEGACY_ADMIN_TASK_NAME) {
        if try_set_admin_auto_start(true, true) {
            delete_task_quiet(LEGACY_ADMIN_TASK_NAME);
        }
    } else if query_task_exists(ADMIN_TASK_NAME) {
        let _ = try_set_admin_auto_start(true, true);
    }
    let key_w = to_wide(RUN_KEY);
    let mut hkey = HKEY::default();
    if unsafe {
        RegOpenKeyExW(
            HKEY_CURRENT_USER,
            PCWSTR(key_w.as_ptr()),
            0,
            KEY_READ | KEY_SET_VALUE,
            &mut hkey,
        )
    }
    .is_ok()
    {
        if reg_value_exists(hkey, LEGACY_RUN_VAL_NAME) {
            let old_w = to_wide(LEGACY_RUN_VAL_NAME);
            unsafe {
                let _ = RegDeleteValueW(hkey, PCWSTR(old_w.as_ptr()));
            }
            if !query_task_exists(ADMIN_TASK_NAME) {
                if let Ok(exe) = std::env::current_exe() {
                    let val = format!("\"{}\" --tray", exe.to_string_lossy());
                    let val_w = to_wide(&val);
                    let new_w = to_wide(RUN_VAL_NAME);
                    unsafe {
                        let bytes = std::slice::from_raw_parts(
                            val_w.as_ptr() as *const u8,
                            val_w.len() * 2,
                        );
                        let _ = RegSetValueExW(hkey, PCWSTR(new_w.as_ptr()), 0, REG_SZ, Some(bytes));
                    }
                }
            }
        }
        unsafe {
            let _ = RegCloseKey(hkey);
        }
    }
}
