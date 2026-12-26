use std::collections::{HashSet, VecDeque};
use std::process::Command;
use std::sync::atomic::{AtomicBool, AtomicI32, Ordering};
use std::sync::OnceLock;
use std::time::Instant;

use parking_lot::{Condvar, Mutex};
use windows::Win32::Foundation::POINT;
use windows::Win32::System::Threading::{AttachThreadInput, GetCurrentThreadId};
use windows::Win32::UI::Input::KeyboardAndMouse::{
    GetKeyState, GetKeyboardLayout, MapVirtualKeyExW, MapVirtualKeyW, SendInput, VkKeyScanExW,
    VkKeyScanW, HKL, INPUT, INPUT_0, INPUT_KEYBOARD, INPUT_MOUSE, KEYBDINPUT, KEYBD_EVENT_FLAGS,
    KEYEVENTF_EXTENDEDKEY, KEYEVENTF_KEYUP, KEYEVENTF_UNICODE, MAP_VIRTUAL_KEY_TYPE, MOUSEINPUT,
    MOUSEEVENTF_ABSOLUTE, MOUSEEVENTF_HWHEEL, MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP,
    MOUSEEVENTF_MIDDLEDOWN, MOUSEEVENTF_MIDDLEUP, MOUSEEVENTF_MOVE, MOUSEEVENTF_RIGHTDOWN,
    MOUSEEVENTF_RIGHTUP, MOUSEEVENTF_VIRTUALDESK, MOUSEEVENTF_WHEEL, MOUSE_EVENT_FLAGS, VIRTUAL_KEY,
};
use windows::Win32::UI::WindowsAndMessaging::{
    GetCursorPos, GetForegroundWindow, GetSystemMetrics, GetWindowThreadProcessId, SetCursorPos,
    SM_CXVIRTUALSCREEN, SM_CYVIRTUALSCREEN, SM_XVIRTUALSCREEN, SM_YVIRTUALSCREEN,
};

use crate::native::{tick_ms, HighResTimer, RectI};

fn mod_vk(name: &str) -> Option<u16> {
    match name.to_ascii_lowercase().as_str() {
        "ctrl" => Some(0xA2),
        "alt" => Some(0xA4),
        "shift" => Some(0xA0),
        "win" => Some(0x5B),
        _ => None,
    }
}

fn named_vk(name: &str) -> Option<u16> {
    match name.to_ascii_lowercase().as_str() {
        "enter" => Some(0x0D),
        "esc" | "escape" => Some(0x1B),
        "tab" => Some(0x09),
        "space" => Some(0x20),
        "backspace" => Some(0x08),
        "delete" => Some(0x2E),
        "insert" => Some(0x2D),
        "home" => Some(0x24),
        "end" => Some(0x23),
        "pageup" => Some(0x21),
        "pagedown" => Some(0x22),
        "left" => Some(0x25),
        "up" => Some(0x26),
        "right" => Some(0x27),
        "down" => Some(0x28),
        "printscreen" => Some(0x2C),
        "volumemute" => Some(0xAD),
        "volumedown" => Some(0xAE),
        "volumeup" => Some(0xAF),
        "medianext" => Some(0xB0),
        "mediaprev" => Some(0xB1),
        "mediastop" => Some(0xB2),
        "mediaplaypause" => Some(0xB3),
        _ => None,
    }
}

fn is_extended_vk(vk: u16) -> bool {
    matches!(
        vk,
        0x21 | 0x22 | 0x23 | 0x24 | 0x25 | 0x26 | 0x27 | 0x28 | 0x2C | 0x2D | 0x2E | 0x5B | 0x5C | 0xA3 | 0xA5
    )
}

fn resolve_key(key: &str) -> Option<(u16, u8)> {
    if key.is_empty() {
        return None;
    }
    if let Some(vk) = named_vk(key) {
        return Some((vk, 0));
    }
    let bytes = key.as_bytes();
    if bytes.len() >= 2 && (bytes[0] == b'F' || bytes[0] == b'f') {
        if let Ok(f) = key[1..].parse::<u16>() {
            if (1..=24).contains(&f) {
                return Some((0x6F + f, 0));
            }
        }
    }
    let mut chars = key.chars();
    let ch = chars.next()?;
    if chars.next().is_none() {
        if ch.is_ascii_lowercase() {
            return Some(((ch as u16) - 32, 0));
        }
        if ch.is_ascii_uppercase() || ch.is_ascii_digit() {
            return Some((ch as u16, 0));
        }
        if (ch as u32) <= 0xFFFF {
            let r = unsafe { VkKeyScanW(ch as u16) };
            if r != -1 {
                return Some(((r & 0xFF) as u16, ((r >> 8) & 0xFF) as u8));
            }
        }
    }
    None
}

#[allow(dead_code)]
pub fn resolve_vk(key: &str) -> u16 {
    resolve_key(key).map(|(vk, _)| vk).unwrap_or(0)
}

fn make_key(vk: u16, hkl: Option<HKL>, up: bool) -> INPUT {
    let mut flags = KEYBD_EVENT_FLAGS(0);
    if up {
        flags |= KEYEVENTF_KEYUP;
    }
    if is_extended_vk(vk) {
        flags |= KEYEVENTF_EXTENDEDKEY;
    }
    let scan = unsafe {
        match hkl {
            Some(layout) if !layout.is_invalid() => {
                MapVirtualKeyExW(vk as u32, MAP_VIRTUAL_KEY_TYPE(0), layout) as u16
            }
            _ => MapVirtualKeyW(vk as u32, MAP_VIRTUAL_KEY_TYPE(0)) as u16,
        }
    };
    INPUT {
        r#type: INPUT_KEYBOARD,
        Anonymous: INPUT_0 {
            ki: KEYBDINPUT {
                wVk: VIRTUAL_KEY(vk),
                wScan: scan,
                dwFlags: flags,
                time: 0,
                dwExtraInfo: 0,
            },
        },
    }
}

fn make_unicode(unit: u16, up: bool) -> INPUT {
    let mut flags = KEYEVENTF_UNICODE;
    if up {
        flags |= KEYEVENTF_KEYUP;
    }
    INPUT {
        r#type: INPUT_KEYBOARD,
        Anonymous: INPUT_0 {
            ki: KEYBDINPUT {
                wVk: VIRTUAL_KEY(0),
                wScan: unit,
                dwFlags: flags,
                time: 0,
                dwExtraInfo: 0,
            },
        },
    }
}

fn make_mouse(flags: MOUSE_EVENT_FLAGS, dx: i32, dy: i32, data: i32) -> INPUT {
    INPUT {
        r#type: INPUT_MOUSE,
        Anonymous: INPUT_0 {
            mi: MOUSEINPUT {
                dx,
                dy,
                mouseData: data as u32,
                dwFlags: flags,
                time: 0,
                dwExtraInfo: 0,
            },
        },
    }
}

fn send_inputs(list: &[INPUT]) -> u32 {
    if list.is_empty() {
        return 0;
    }
    unsafe { SendInput(list, std::mem::size_of::<INPUT>() as i32) }
}

// ---- Callbacks set by Actions/DisplayManager (breaks circular deps cleanly) ----
type SwitchWindowFn = fn(bool);
type LockWorkstationFn = fn();
type MonitorRectFn = fn(i32) -> RectI;

static SWITCH_WINDOW_CB: OnceLock<SwitchWindowFn> = OnceLock::new();
static LOCK_CB: OnceLock<LockWorkstationFn> = OnceLock::new();
static MONITOR_RECT_CB: OnceLock<MonitorRectFn> = OnceLock::new();

pub fn register_hooks(
    switch_window: SwitchWindowFn,
    lock_pc: LockWorkstationFn,
    monitor_rect: MonitorRectFn,
) {
    let _ = SWITCH_WINDOW_CB.set(switch_window);
    let _ = LOCK_CB.set(lock_pc);
    let _ = MONITOR_RECT_CB.set(monitor_rect);
}

// ---- Keyboard FIFO Worker & Held-Key Tracking ----
struct KeyQueueState {
    jobs: VecDeque<Box<dyn FnOnce() + Send>>,
}

static KEY_GATE: Mutex<()> = Mutex::new(());
static HELD_KEYS: OnceLock<Mutex<HashSet<u16>>> = OnceLock::new();
static KEY_QUEUE: OnceLock<(Mutex<KeyQueueState>, Condvar)> = OnceLock::new();
static KEY_THREAD_STARTED: AtomicBool = AtomicBool::new(false);

fn held_keys() -> &'static Mutex<HashSet<u16>> {
    HELD_KEYS.get_or_init(|| Mutex::new(HashSet::new()))
}

fn key_queue() -> &'static (Mutex<KeyQueueState>, Condvar) {
    KEY_QUEUE.get_or_init(|| {
        (
            Mutex::new(KeyQueueState {
                jobs: VecDeque::new(),
            }),
            Condvar::new(),
        )
    })
}

fn ensure_key_thread() {
    if KEY_THREAD_STARTED.swap(true, Ordering::AcqRel) {
        return;
    }
    let _ = std::thread::Builder::new()
        .name("AllDeck.Keyboard".into())
        .spawn(|| {
            let (mtx, cv) = key_queue();
            loop {
                let job = {
                    let mut q = mtx.lock();
                    while q.jobs.is_empty() {
                        cv.wait(&mut q);
                    }
                    q.jobs.pop_front()
                };
                if let Some(f) = job {
                    f();
                }
            }
        });
}

pub fn enqueue_type(del: i32, ins: String) {
    ensure_key_thread();
    let (mtx, cv) = key_queue();
    mtx.lock()
        .jobs
        .push_back(Box::new(move || type_text(del, &ins)));
    cv.notify_one();
}

pub fn enqueue_combo(mods: Vec<String>, key: String, after: Option<Box<dyn FnOnce() + Send>>) {
    ensure_key_thread();
    let (mtx, cv) = key_queue();
    mtx.lock().jobs.push_back(Box::new(move || {
        combo(&mods, &key);
        if let Some(cb) = after {
            cb();
        }
    }));
    cv.notify_one();
}

pub fn combo(mods: &[String], key: &str) -> bool {
    let _g = KEY_GATE.lock();
    let mut down = Vec::<u16>::with_capacity(4);
    for m in mods {
        if let Some(mv) = mod_vk(m) {
            if !down.contains(&mv) {
                down.push(mv);
            }
        }
    }

    // Windows 10/11 blocks Alt+Tab, Win+L, and Ctrl+Shift+Esc via SendInput without UIAccess
    if key.eq_ignore_ascii_case("tab") {
        if down.len() == 1 && down[0] == 0xA4 {
            if let Some(cb) = SWITCH_WINDOW_CB.get() {
                cb(false);
            }
            return true;
        }
        if down.len() == 2 && down.contains(&0xA4) && down.contains(&0xA0) {
            if let Some(cb) = SWITCH_WINDOW_CB.get() {
                cb(true);
            }
            return true;
        }
    }
    if key.eq_ignore_ascii_case("l") && down.len() == 1 && down[0] == 0x5B {
        if let Some(cb) = LOCK_CB.get() {
            cb();
        }
        return true;
    }
    if (key.eq_ignore_ascii_case("esc") || key.eq_ignore_ascii_case("escape"))
        && down.len() == 2
        && down.contains(&0xA2)
        && down.contains(&0xA0)
    {
        let _ = Command::new("taskmgr.exe").spawn();
        return true;
    }

    let Some((vk, extra)) = resolve_key(key) else {
        if down.is_empty() && key.chars().count() == 1 {
            let mut u16buf = [0u16; 2];
            let units = key.chars().next().unwrap().encode_utf16(&mut u16buf);
            let mut list = Vec::with_capacity(units.len() * 2);
            for u in units.iter().copied() {
                list.push(make_unicode(u, false));
                list.push(make_unicode(u, true));
            }
            send_inputs(&list);
            return true;
        }
        return false;
    };

    if (extra & 1) != 0 && !down.contains(&0xA0) {
        down.push(0xA0);
    }
    if (extra & 2) != 0 && !down.contains(&0xA2) {
        down.push(0xA2);
    }
    if (extra & 4) != 0 && !down.contains(&0xA4) {
        down.push(0xA4);
    }

    let mut l = Vec::with_capacity(down.len() * 2 + 2);
    for &m in &down {
        l.push(make_key(m, None, false));
    }
    l.push(make_key(vk, None, false));
    l.push(make_key(vk, None, true));
    for &m in down.iter().rev() {
        l.push(make_key(m, None, true));
    }
    send_inputs(&l);
    true
}

pub fn key_down(mods: &[String], key: &str) -> Vec<u16> {
    let _g = KEY_GATE.lock();
    let mut pressed = Vec::with_capacity(4);
    for m in mods {
        if let Some(mv) = mod_vk(m) {
            if !pressed.contains(&mv) {
                pressed.push(mv);
            }
        }
    }
    if let Some((vk, extra)) = resolve_key(key) {
        if (extra & 1) != 0 && !pressed.contains(&0xA0) {
            pressed.push(0xA0);
        }
        if (extra & 2) != 0 && !pressed.contains(&0xA2) {
            pressed.push(0xA2);
        }
        if (extra & 4) != 0 && !pressed.contains(&0xA4) {
            pressed.push(0xA4);
        }
        if !pressed.contains(&vk) {
            pressed.push(vk);
        }
    }
    if pressed.is_empty() {
        return pressed;
    }
    let mut held = held_keys().lock();
    let mut l = Vec::with_capacity(pressed.len());
    for &code in &pressed {
        held.insert(code);
        l.push(make_key(code, None, false));
    }
    drop(held);
    send_inputs(&l);
    pressed
}

pub fn key_up(pressed: &[u16]) {
    if pressed.is_empty() {
        return;
    }
    let _g = KEY_GATE.lock();
    let mut held = held_keys().lock();
    let mut l = Vec::with_capacity(pressed.len());
    for &code in pressed.iter().rev() {
        held.remove(&code);
        l.push(make_key(code, None, true));
    }
    drop(held);
    send_inputs(&l);
}

pub fn release_all_held_keys() {
    let _g = KEY_GATE.lock();
    let codes: Vec<u16> = {
        let mut held = held_keys().lock();
        if held.is_empty() {
            return;
        }
        held.drain().collect()
    };
    let l: Vec<INPUT> = codes.into_iter().map(|c| make_key(c, None, true)).collect();
    send_inputs(&l);
}

/// Deletes `del` chars then types `ins` using native Virtual-Key + ScanCode per active window keyboard layout
/// (100% immune to the Windows 11 TSF/Chromium VK_PACKET character-repeat bug during voice dictation).
pub fn type_text(del: i32, ins: &str) {
    let _g = KEY_GATE.lock();
    let del = del.clamp(0, 200) as usize;
    let chars: Vec<char> = ins.chars().take(2000).collect();
    if del == 0 && chars.is_empty() {
        return;
    }

    let (hkl, caps_on) = unsafe {
        let cur_tid = GetCurrentThreadId();
        let fg_tid = GetWindowThreadProcessId(GetForegroundWindow(), None);
        let hkl = GetKeyboardLayout(fg_tid);
        let attached = fg_tid != 0 && fg_tid != cur_tid && AttachThreadInput(cur_tid, fg_tid, true).as_bool();
        let caps = (GetKeyState(0x14) & 1) != 0;
        if attached {
            let _ = AttachThreadInput(cur_tid, fg_tid, false);
        }
        (Some(hkl), caps)
    };

    let multi = del > 1 || chars.len() > 1 || (del > 0 && !chars.is_empty());
    let timer = if multi { Some(HighResTimer::new()) } else { None };

    if del > 0 {
        let pair = [make_key(0x08, None, false), make_key(0x08, None, true)];
        for i in 0..del {
            send_inputs(&pair);
            if i + 1 < del {
                if let Some(t) = &timer {
                    t.wait_ms(3);
                }
            }
        }
        if !chars.is_empty() {
            if let Some(t) = &timer {
                t.wait_ms(5);
            }
        }
    }

    let mut prev_code: i32 = -1;
    for (i, &c) in chars.iter().enumerate() {
        if c == '\r' {
            continue;
        }
        let mut used_unicode = false;
        let code = c as i32;
        if c == '\n' {
            send_inputs(&[make_key(0x0D, hkl, false), make_key(0x0D, hkl, true)]);
        } else if c == '\t' {
            send_inputs(&[make_key(0x09, hkl, false), make_key(0x09, hkl, true)]);
        } else if c == ' ' || c == '\u{00A0}' {
            send_inputs(&[make_key(0x20, hkl, false), make_key(0x20, hkl, true)]);
        } else if (c as u32) > 0xFFFF {
            let mut u16buf = [0u16; 2];
            let units = c.encode_utf16(&mut u16buf);
            if units.len() == 2 {
                send_inputs(&[
                    make_unicode(units[0], false),
                    make_unicode(units[1], false),
                    make_unicode(units[0], true),
                    make_unicode(units[1], true),
                ]);
            }
            used_unicode = true;
        } else {
            let cu = c as u16;
            let vk_res = unsafe {
                match hkl {
                    Some(l) if !l.is_invalid() => VkKeyScanExW(cu, l),
                    _ => VkKeyScanW(cu),
                }
            };
            let vk = if vk_res != -1 { (vk_res & 0xFF) as u16 } else { 0 };
            let mod_bits = if vk_res != -1 { ((vk_res >> 8) & 0xFF) as u8 } else { 0xFF };

            if vk_res != -1 && vk != 0 && (mod_bits == 0 || mod_bits == 1) {
                let mut need_shift = (mod_bits & 1) != 0;
                if caps_on && c.is_ascii_alphabetic() {
                    need_shift = !need_shift;
                }
                if need_shift {
                    send_inputs(&[
                        make_key(0xA0, hkl, false),
                        make_key(vk, hkl, false),
                        make_key(vk, hkl, true),
                        make_key(0xA0, hkl, true),
                    ]);
                } else {
                    send_inputs(&[make_key(vk, hkl, false), make_key(vk, hkl, true)]);
                }
            } else {
                send_inputs(&[make_unicode(cu, false)]);
                if let Some(t) = &timer {
                    t.wait_ms(8);
                }
                send_inputs(&[make_unicode(cu, true)]);
                used_unicode = true;
            }
        }

        if multi && i + 1 < chars.len() {
            let pause_ms = if used_unicode {
                18
            } else if code == prev_code {
                6
            } else {
                3
            };
            if let Some(t) = &timer {
                t.wait_ms(pause_ms);
            }
        }
        prev_code = code;
    }
}

// ---- Mouse (167 Hz High-Res Waitable Timer smoother, 0% CPU when idle) ----
#[derive(Default)]
struct MoveState {
    rem_x: f64,
    rem_y: f64,
    frac_x: f64,
    frac_y: f64,
    lin_frac_x: f64,
    lin_frac_y: f64,
    rel_frac_x: f64,
    rel_frac_y: f64,
    lin_prev_x: i32,
    lin_prev_y: i32,
    lin_target_x: i32,
    lin_target_y: i32,
    lin_last_at: i64,
    active: bool,
}

static MOVE_SYNC: OnceLock<(Mutex<MoveState>, Condvar)> = OnceLock::new();
static MOVE_THREAD_STARTED: AtomicBool = AtomicBool::new(false);
static HELD_BUTTONS: AtomicI32 = AtomicI32::new(0); // bit0=left, bit1=right, bit2=middle

fn move_sync() -> &'static (Mutex<MoveState>, Condvar) {
    MOVE_SYNC.get_or_init(|| (Mutex::new(MoveState::default()), Condvar::new()))
}

fn ensure_move_thread() {
    if MOVE_THREAD_STARTED.swap(true, Ordering::AcqRel) {
        return;
    }
    let _ = std::thread::Builder::new()
        .name("AllDeck.MouseSmooth".into())
        .spawn(smooth_move_loop);
}

fn raw_move(dx: i32, dy: i32) {
    if dx == 0 && dy == 0 {
        return;
    }
    let inp = [make_mouse(MOUSEEVENTF_MOVE, dx, dy, 0)];
    if send_inputs(&inp) == 0 {
        let mut p = POINT::default();
        unsafe {
            if GetCursorPos(&mut p).is_ok() {
                let _ = SetCursorPos(p.x + dx, p.y + dy);
            }
        }
    }
}

fn flush_move() {
    let (mtx, _) = move_sync();
    let (ix, iy) = {
        let mut s = mtx.lock();
        let ix = (s.rem_x + s.frac_x).round() as i32;
        let iy = (s.rem_y + s.frac_y).round() as i32;
        s.rem_x = 0.0;
        s.rem_y = 0.0;
        s.frac_x = 0.0;
        s.frac_y = 0.0;
        s.lin_frac_x = 0.0;
        s.lin_frac_y = 0.0;
        s.rel_frac_x = 0.0;
        s.rel_frac_y = 0.0;
        s.lin_last_at = 0;
        (ix, iy)
    };
    raw_move(ix, iy);
}

pub fn move_relative_raw(dx: f64, dy: f64) {
    if dx == 0.0 && dy == 0.0 {
        return;
    }
    let (mtx, _) = move_sync();
    let (ix, iy) = {
        let mut s = mtx.lock();
        s.rel_frac_x += dx;
        s.rel_frac_y += dy;
        let ix = s.rel_frac_x.trunc() as i32;
        let iy = s.rel_frac_y.trunc() as i32;
        s.rel_frac_x -= ix as f64;
        s.rel_frac_y -= iy as f64;
        (ix, iy)
    };
    if ix != 0 || iy != 0 {
        raw_move(ix, iy);
    }
}

/// 1:1 linear pixel cursor movement for Gyro Pointer (bypasses Windows pointer acceleration, handles UDP bursts cleanly).
pub fn move_linear(dx: f64, dy: f64) {
    if dx == 0.0 && dy == 0.0 {
        return;
    }
    let (vx, vy, vw, vh) = unsafe {
        (
            GetSystemMetrics(SM_XVIRTUALSCREEN),
            GetSystemMetrics(SM_YVIRTUALSCREEN),
            GetSystemMetrics(SM_CXVIRTUALSCREEN).max(1),
            GetSystemMetrics(SM_CYVIRTUALSCREEN).max(1),
        )
    };
    let mut p = POINT::default();
    let has_pos = unsafe { GetCursorPos(&mut p).is_ok() };

    let (mtx, _) = move_sync();
    let (ix, iy, nx, ny) = {
        let mut s = mtx.lock();
        s.rem_x = 0.0;
        s.rem_y = 0.0;
        s.frac_x = 0.0;
        s.frac_y = 0.0;
        s.lin_frac_x += dx;
        s.lin_frac_y += dy;
        let ix = s.lin_frac_x.trunc() as i32;
        let iy = s.lin_frac_y.trunc() as i32;
        s.lin_frac_x -= ix as f64;
        s.lin_frac_y -= iy as f64;
        if ix == 0 && iy == 0 {
            return;
        }
        let mut nx = 0;
        let mut ny = 0;
        if has_pos {
            let now = tick_ms();
            let rit_pending = (now - s.lin_last_at) <= 40 && p.x == s.lin_prev_x && p.y == s.lin_prev_y;
            let base_x = if rit_pending { s.lin_target_x } else { p.x };
            let base_y = if rit_pending { s.lin_target_y } else { p.y };
            nx = (base_x + ix).clamp(vx, vx + vw - 1);
            ny = (base_y + iy).clamp(vy, vy + vh - 1);
            s.lin_prev_x = p.x;
            s.lin_prev_y = p.y;
            s.lin_target_x = nx;
            s.lin_target_y = ny;
            s.lin_last_at = now;
        }
        (ix, iy, nx, ny)
    };

    if !has_pos {
        raw_move(ix, iy);
        return;
    }

    let ax = ((((nx - vx) as f64 + 0.5) * 65536.0 / vw as f64).floor() as i32).clamp(0, 65535);
    let ay = ((((ny - vy) as f64 + 0.5) * 65536.0 / vh as f64).floor() as i32).clamp(0, 65535);
    let inp = [make_mouse(
        MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK,
        ax,
        ay,
        0,
    )];
    if send_inputs(&inp) == 0 {
        unsafe {
            let _ = SetCursorPos(nx, ny);
        }
    }
}

pub fn move_smooth(dx: f64, dy: f64) {
    if dx == 0.0 && dy == 0.0 {
        return;
    }
    ensure_move_thread();
    let (mtx, cv) = move_sync();
    let mut s = mtx.lock();
    s.rem_x += dx;
    s.rem_y += dy;
    s.active = true;
    cv.notify_one();
}

fn smooth_move_loop() {
    let timer = HighResTimer::new();
    let (mtx, cv) = move_sync();
    loop {
        {
            let mut s = mtx.lock();
            while !s.active {
                cv.wait(&mut s);
            }
        }
        let mut last = Instant::now();
        let mut first = true;
        loop {
            let now = Instant::now();
            let dt_ms = if first {
                first = false;
                6.0
            } else {
                (now.duration_since(last).as_secs_f64() * 1000.0).clamp(1.0, 20.0)
            };
            last = now;

            let (sx, sy, done) = {
                let mut s = mtx.lock();
                let ax = s.rem_x.abs();
                let ay = s.rem_y.abs();
                if ax < 0.04 && ay < 0.04 {
                    let fx = s.rem_x + s.frac_x;
                    let fy = s.rem_y + s.frac_y;
                    let sx = fx.round() as i32;
                    let sy = fy.round() as i32;
                    s.rem_x = 0.0;
                    s.rem_y = 0.0;
                    s.frac_x = fx - sx as f64;
                    s.frac_y = fy - sy as f64;
                    s.active = false;
                    (sx, sy, true)
                } else {
                    let alpha = 1.0 - (-dt_ms / 5.0).exp();
                    let mx = if ax < 0.5 { s.rem_x } else { s.rem_x * alpha };
                    let my = if ay < 0.5 { s.rem_y } else { s.rem_y * alpha };
                    s.rem_x -= mx;
                    s.rem_y -= my;
                    s.frac_x += mx;
                    s.frac_y += my;
                    let sx = s.frac_x.trunc() as i32;
                    let sy = s.frac_y.trunc() as i32;
                    s.frac_x -= sx as f64;
                    s.frac_y -= sy as f64;
                    (sx, sy, false)
                }
            };

            if sx != 0 || sy != 0 {
                raw_move(sx, sy);
            }
            if done {
                break;
            }
            timer.wait_us(6_000); // 6.0 ms (~167 Hz)
        }
    }
}

pub fn has_held_buttons() -> bool {
    HELD_BUTTONS.load(Ordering::Acquire) != 0
}

pub fn release_all_held() {
    release_all_held_keys();
    let mask = HELD_BUTTONS.swap(0, Ordering::AcqRel);
    if mask == 0 {
        return;
    }
    flush_move();
    let mut l = Vec::with_capacity(3);
    if (mask & 1) != 0 {
        l.push(make_mouse(MOUSEEVENTF_LEFTUP, 0, 0, 0));
    }
    if (mask & 2) != 0 {
        l.push(make_mouse(MOUSEEVENTF_RIGHTUP, 0, 0, 0));
    }
    if (mask & 4) != 0 {
        l.push(make_mouse(MOUSEEVENTF_MIDDLEUP, 0, 0, 0));
    }
    send_inputs(&l);
}

pub fn button(btn: &str, state: &str) {
    flush_move();
    let (down, up, bit) = match btn {
        "right" => (MOUSEEVENTF_RIGHTDOWN, MOUSEEVENTF_RIGHTUP, 2),
        "middle" => (MOUSEEVENTF_MIDDLEDOWN, MOUSEEVENTF_MIDDLEUP, 4),
        _ => (MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP, 1),
    };
    match state {
        "down" => {
            HELD_BUTTONS.fetch_or(bit, Ordering::AcqRel);
            send_inputs(&[make_mouse(down, 0, 0, 0)]);
        }
        "up" => {
            HELD_BUTTONS.fetch_and(!bit, Ordering::AcqRel);
            send_inputs(&[make_mouse(up, 0, 0, 0)]);
        }
        _ => {
            HELD_BUTTONS.fetch_and(!bit, Ordering::AcqRel);
            send_inputs(&[make_mouse(down, 0, 0, 0), make_mouse(up, 0, 0, 0)]);
        }
    }
}

pub fn scroll(dx: i32, dy: i32) {
    let mut l = Vec::with_capacity(2);
    if dy != 0 {
        l.push(make_mouse(MOUSEEVENTF_WHEEL, 0, 0, dy));
    }
    if dx != 0 {
        l.push(make_mouse(MOUSEEVENTF_HWHEEL, 0, 0, dx));
    }
    send_inputs(&l);
}

pub fn get_cursor_permille() -> (i32, i32) {
    let b = MONITOR_RECT_CB
        .get()
        .map(|f| f(0))
        .unwrap_or(RectI { left: 0, top: 0, width: 1920, height: 1080 });
    let mut p = POINT::default();
    if unsafe { GetCursorPos(&mut p).is_err() } {
        return (500, 500);
    }
    let x = (((p.x - b.left) as f64 * 1000.0 / (b.width - 1).max(1) as f64).round() as i32)
        .clamp(0, 1000);
    let y = (((p.y - b.top) as f64 * 1000.0 / (b.height - 1).max(1) as f64).round() as i32)
        .clamp(0, 1000);
    (x, y)
}

pub fn move_abs(nx: f64, ny: f64, action: &str, monitor_index: i32) {
    let b = MONITOR_RECT_CB
        .get()
        .map(|f| f(monitor_index))
        .unwrap_or(RectI { left: 0, top: 0, width: 1920, height: 1080 });
    move_abs_in_rect(b, nx, ny, action);
}

pub fn move_abs_in_rect(mut b: RectI, nx: f64, ny: f64, action: &str) {
    flush_move();
    let nx = nx.clamp(0.0, 1.0);
    let ny = ny.clamp(0.0, 1.0);
    if b.width < 1 || b.height < 1 {
        b = RectI { left: 0, top: 0, width: 1920, height: 1080 };
    }
    let px = b.left + (nx * (b.width - 1).max(1) as f64).round() as i32;
    let py = b.top + (ny * (b.height - 1).max(1) as f64).round() as i32;

    let (vx, vy, vw, vh) = unsafe {
        (
            GetSystemMetrics(SM_XVIRTUALSCREEN),
            GetSystemMetrics(SM_YVIRTUALSCREEN),
            GetSystemMetrics(SM_CXVIRTUALSCREEN).max(1),
            GetSystemMetrics(SM_CYVIRTUALSCREEN).max(1),
        )
    };
    let ax = (((px - vx) as f64 * 65535.0 / (vw - 1).max(1) as f64).round() as i32).clamp(0, 65535);
    let ay = (((py - vy) as f64 * 65535.0 / (vh - 1).max(1) as f64).round() as i32).clamp(0, 65535);
    let inp = [make_mouse(
        MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK,
        ax,
        ay,
        0,
    )];
    if send_inputs(&inp) == 0 {
        unsafe {
            let _ = SetCursorPos(px, py);
        }
    }

    if action.is_empty() || action == "move" {
        return;
    }

    let mut l = Vec::with_capacity(4);
    match action {
        "click" => {
            HELD_BUTTONS.fetch_and(!1, Ordering::AcqRel);
            l.push(make_mouse(MOUSEEVENTF_LEFTDOWN, 0, 0, 0));
            l.push(make_mouse(MOUSEEVENTF_LEFTUP, 0, 0, 0));
        }
        "dclick" => {
            HELD_BUTTONS.fetch_and(!1, Ordering::AcqRel);
            l.push(make_mouse(MOUSEEVENTF_LEFTDOWN, 0, 0, 0));
            l.push(make_mouse(MOUSEEVENTF_LEFTUP, 0, 0, 0));
            l.push(make_mouse(MOUSEEVENTF_LEFTDOWN, 0, 0, 0));
            l.push(make_mouse(MOUSEEVENTF_LEFTUP, 0, 0, 0));
        }
        "rclick" => {
            HELD_BUTTONS.fetch_and(!2, Ordering::AcqRel);
            l.push(make_mouse(MOUSEEVENTF_RIGHTDOWN, 0, 0, 0));
            l.push(make_mouse(MOUSEEVENTF_RIGHTUP, 0, 0, 0));
        }
        "mclick" => {
            HELD_BUTTONS.fetch_and(!4, Ordering::AcqRel);
            l.push(make_mouse(MOUSEEVENTF_MIDDLEDOWN, 0, 0, 0));
            l.push(make_mouse(MOUSEEVENTF_MIDDLEUP, 0, 0, 0));
        }
        "down" => {
            HELD_BUTTONS.fetch_or(1, Ordering::AcqRel);
            l.push(make_mouse(MOUSEEVENTF_LEFTDOWN, 0, 0, 0));
        }
        "up" => {
            HELD_BUTTONS.fetch_and(!1, Ordering::AcqRel);
            l.push(make_mouse(MOUSEEVENTF_LEFTUP, 0, 0, 0));
        }
        _ => {}
    }
    send_inputs(&l);
}
