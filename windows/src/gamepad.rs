//! Hybrid Gamepad Engine (Xbox 360 virtual controller via ViGEmBus + live rumble feedback,
//! with automatic Keyboard + Relative Mouse fallback including Roblox RMB camera look).

#![allow(dead_code)]

use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, AtomicI32, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

use parking_lot::Mutex;
use vigem_client::{Client, TargetId, XButtons, XGamepad, Xbox360Wired};
use windows::Win32::UI::Input::XboxController::{XInputGetState, XINPUT_STATE};

use crate::drivers;
use crate::input;
use crate::native::tick_ms;

// Standard XInput button bitmasks (1:1 with Android & Xbox360Button)
pub const BTN_UP: u16 = 0x0001;
pub const BTN_DOWN: u16 = 0x0002;
pub const BTN_LEFT: u16 = 0x0004;
pub const BTN_RIGHT: u16 = 0x0008;
pub const BTN_START: u16 = 0x0010;
pub const BTN_BACK: u16 = 0x0020;
pub const BTN_L3: u16 = 0x0040;
pub const BTN_R3: u16 = 0x0080;
pub const BTN_LB: u16 = 0x0100;
pub const BTN_RB: u16 = 0x0200;
pub const BTN_GUIDE: u16 = 0x0400;
pub const BTN_A: u16 = 0x1000;
pub const BTN_B: u16 = 0x2000;
pub const BTN_X: u16 = 0x4000;
pub const BTN_Y: u16 = 0x8000;

pub type RumbleCallback = Arc<dyn Fn(u64, u8, u8) + Send + Sync>;

fn is_xinput_slot_connected(idx: u32) -> bool {
    let mut state = XINPUT_STATE::default();
    unsafe { XInputGetState(idx, &mut state) == 0 }
}

fn probe_active_xinput_slot(preferred: i32) -> i32 {
    if (0..=3).contains(&preferred) && is_xinput_slot_connected(preferred as u32) {
        return preferred;
    }
    for i in 0..4u32 {
        if is_xinput_slot_connected(i) {
            return i as i32;
        }
    }
    -1
}

struct RumbleState {
    active: bool,
    is_xbox: bool,
    owner_client_id: u64,
    last_sent_tick: i64,
    last_lo: u8,
    last_hi: u8,
    cb: Option<RumbleCallback>,
}

struct KbLookShared {
    rx: AtomicI32,
    ry: AtomicI32,
    rmb_look: AtomicBool,
    stop: AtomicBool,
    rmb_dragging: Mutex<(bool, i64, bool)>, // (dragging, last_move_tick, kb_mouse_right)
}

struct GamepadInner {
    disposed: bool,
    client: Option<Arc<Client>>,
    xbox: Option<Xbox360Wired<Arc<Client>>>,
    active: bool,
    is_xbox: bool,
    xbox_slot: i32,
    owner_client_id: u64,
    last_state_tick: i64,
    is_non_neutral: bool,

    kb_held: HashMap<String, Vec<u16>>,
    kb_mouse_left: bool,
    kb_mouse_right: bool,
    kb_look: Option<Arc<KbLookShared>>,
}

pub struct GamepadManager {
    inner: Mutex<GamepadInner>,
    rumble: Arc<Mutex<RumbleState>>,
}

impl GamepadManager {
    pub fn new() -> Self {
        Self {
            inner: Mutex::new(GamepadInner {
                disposed: false,
                client: None,
                xbox: None,
                active: false,
                is_xbox: false,
                xbox_slot: -1,
                owner_client_id: 0,
                last_state_tick: 0,
                is_non_neutral: false,
                kb_held: HashMap::new(),
                kb_mouse_left: false,
                kb_mouse_right: false,
                kb_look: None,
            }),
            rumble: Arc::new(Mutex::new(RumbleState {
                active: false,
                is_xbox: false,
                owner_client_id: 0,
                last_sent_tick: 0,
                last_lo: 0,
                last_hi: 0,
                cb: None,
            })),
        }
    }

    pub fn is_active(&self) -> bool {
        self.inner.lock().active
    }

    pub fn is_owned_by(&self, client_id: u64) -> bool {
        let g = self.inner.lock();
        g.active && g.owner_client_id == client_id
    }

    pub fn active_mode_code(&self) -> String {
        let g = self.inner.lock();
        if !g.active {
            String::new()
        } else if g.is_xbox {
            "xbox".to_string()
        } else {
            "kb".to_string()
        }
    }

    pub fn active_mode_label(&self) -> String {
        let g = self.inner.lock();
        if !g.active {
            return String::new();
        }
        if g.is_xbox {
            if g.xbox_slot >= 0 {
                format!("Xbox #{}", g.xbox_slot + 1)
            } else {
                "Xbox 360".to_string()
            }
        } else {
            "Gamepad KB".to_string()
        }
    }

    pub fn set_kb_options(&self, client_id: u64, rmb_look: bool) {
        let g = self.inner.lock();
        if g.owner_client_id != 0 && g.owner_client_id != client_id {
            return;
        }
        if let Some(lk) = &g.kb_look {
            lk.rmb_look.store(rmb_look, Ordering::Release);
            if !rmb_look {
                let mut r = lk.rmb_dragging.lock();
                if r.0 {
                    r.0 = false;
                    let mouse_right = r.2;
                    drop(r);
                    if !mouse_right {
                        input::button("right", "up");
                    }
                }
            }
        }
    }

    pub fn open(
        &self,
        client_id: u64,
        prefer_xbox: bool,
        rmb_look: bool,
        rumble_cb: RumbleCallback,
    ) -> (bool, String, i32, String) {
        let mut g = self.inner.lock();
        if g.disposed {
            return (false, String::new(), -1, String::new());
        }

        // Reuse existing virtual controller if already active in the same mode
        if g.active && g.is_xbox == prefer_xbox && (!g.is_xbox || g.xbox.is_some()) {
            g.owner_client_id = client_id;
            g.last_state_tick = tick_ms();
            if let Some(lk) = &g.kb_look {
                lk.rmb_look.store(rmb_look, Ordering::Release);
            }
            {
                let mut r = self.rumble.lock();
                r.active = true;
                r.is_xbox = g.is_xbox;
                r.owner_client_id = client_id;
                r.cb = Some(rumble_cb);
            }
            if g.is_xbox && g.xbox_slot < 0 {
                let pref = g
                    .xbox
                    .as_mut()
                    .and_then(|x| x.get_user_index().ok())
                    .map(|u| u as i32)
                    .unwrap_or(-1);
                g.xbox_slot = probe_active_xinput_slot(pref);
            }
            let mode = if g.is_xbox { "xbox" } else { "kb" };
            let slot = if g.is_xbox { g.xbox_slot } else { -1 };
            return (true, mode.to_string(), slot, String::new());
        }

        Self::release_xbox_target_only_locked(&mut g);
        Self::release_kb_fallback_locked(&mut g);

        g.owner_client_id = client_id;
        g.last_state_tick = tick_ms();
        g.is_non_neutral = false;
        {
            let mut r = self.rumble.lock();
            r.active = false;
            r.is_xbox = false;
            r.owner_client_id = client_id;
            r.last_lo = 0;
            r.last_hi = 0;
            r.last_sent_tick = 0;
            r.cb = Some(rumble_cb);
        }

        if prefer_xbox && drivers::is_vigem_installed() {
            let mut last_err = String::new();
            for attempt in 0..2 {
                let res = (|| -> Result<(Xbox360Wired<Arc<Client>>, i32), String> {
                    if g.client.is_none() {
                        let c = Client::connect().map_err(|e| format!("{:?}", e))?;
                        g.client = Some(Arc::new(c));
                    }
                    let c_arc = Arc::clone(g.client.as_ref().unwrap());
                    let mut pad = Xbox360Wired::new(c_arc, TargetId::XBOX360_WIRED);
                    pad.plugin().map_err(|e| format!("{:?}", e))?;
                    let _ = pad.wait_ready();

                    // Register rumble feedback listener AFTER plugin/wait_ready
                    if let Ok(req_notif) = pad.request_notification() {
                        let rumble_arc = Arc::clone(&self.rumble);
                        req_notif.spawn_thread(move |_, notif| {
                            let lo = notif.large_motor;
                            let hi = notif.small_motor;
                            let now = tick_ms();
                            let call = {
                                let mut r = rumble_arc.lock();
                                if !r.active || !r.is_xbox {
                                    None
                                } else {
                                    let stopping =
                                        lo == 0 && hi == 0 && (r.last_lo != 0 || r.last_hi != 0);
                                    let changed = (lo as i32 - r.last_lo as i32).abs() >= 12
                                        || (hi as i32 - r.last_hi as i32).abs() >= 12;
                                    if !stopping && (!changed || now - r.last_sent_tick < 65) {
                                        None
                                    } else {
                                        r.last_lo = lo;
                                        r.last_hi = hi;
                                        r.last_sent_tick = now;
                                        r.cb.clone().map(|cb| (cb, r.owner_client_id))
                                    }
                                }
                            };
                            if let Some((cb, cid)) = call {
                                cb(cid, lo, hi);
                            }
                        });
                    }

                    // Wait up to 950ms until Windows PnP & XInput recognize the slot
                    let mut slot = -1;
                    let start = Instant::now();
                    while start.elapsed() < Duration::from_millis(950) {
                        let pref = pad.get_user_index().map(|u| u as i32).unwrap_or(-1);
                        slot = probe_active_xinput_slot(pref);
                        if slot >= 0 {
                            break;
                        }
                        std::thread::sleep(Duration::from_millis(35));
                    }

                    // Submit clean neutral report
                    let _ = pad.update(&XGamepad::default());
                    Ok((pad, slot))
                })();

                match res {
                    Ok((pad, slot)) => {
                        g.xbox = Some(pad);
                        g.xbox_slot = slot;
                        g.is_xbox = true;
                        g.active = true;
                        {
                            let mut r = self.rumble.lock();
                            r.active = true;
                            r.is_xbox = true;
                        }
                        let note = if slot < 0 {
                            "Xbox 360 controller connected, waiting for Windows driver setup (wait 2s then press a button).".to_string()
                        } else {
                            String::new()
                        };
                        return (true, "xbox".to_string(), slot, note);
                    }
                    Err(e) => {
                        last_err = e;
                        Self::release_xbox_target_only_locked(&mut g);
                        g.client = None; // Drop stale singleton handle on failure (e.g. post-Sleep)
                        if attempt == 0 {
                            std::thread::sleep(Duration::from_millis(120));
                        }
                    }
                }
            }

            // Fallback smoothly to KB/Mouse mode
            g.is_xbox = false;
            g.xbox_slot = -1;
            g.active = true;
            Self::start_kb_look_loop_locked(&mut g, rmb_look);
            let detail = if last_err.trim().is_empty() {
                String::new()
            } else {
                format!(" ({})", last_err)
            };
            return (
                true,
                "kb".to_string(),
                -1,
                format!(
                    "Xbox 360 failed to activate{} — using KB/Mouse mode.",
                    detail
                ),
            );
        }

        g.is_xbox = false;
        g.xbox_slot = -1;
        g.active = true;
        Self::start_kb_look_loop_locked(&mut g, rmb_look);
        let warn = if prefer_xbox {
            "ViGEmBus driver is not installed — using KB/Mouse mode. Install the driver in AllDeck Windows for native Xbox 360 + rumble.".to_string()
        } else {
            String::new()
        };
        (true, "kb".to_string(), -1, warn)
    }

    pub fn update(
        &self,
        client_id: u64,
        buttons: u16,
        lx: i16,
        ly: i16,
        rx: i16,
        ry: i16,
        lt: u8,
        rt: u8,
    ) {
        let mut g = self.inner.lock();
        if !g.active || (g.owner_client_id != 0 && g.owner_client_id != client_id) {
            return;
        }
        g.last_state_tick = tick_ms();
        g.is_non_neutral =
            buttons != 0 || lx != 0 || ly != 0 || rx != 0 || ry != 0 || lt != 0 || rt != 0;

        if g.is_xbox {
            if let Some(pad) = g.xbox.as_mut() {
                let rep = XGamepad {
                    buttons: XButtons { raw: buttons },
                    left_trigger: lt,
                    right_trigger: rt,
                    thumb_lx: lx,
                    thumb_ly: ly,
                    thumb_rx: rx,
                    thumb_ry: ry,
                };
                let _ = pad.update(&rep);
            }
        } else {
            Self::apply_kb_fallback_locked(&mut g, buttons, lx, ly, rx, ry, lt, rt);
        }
    }

    fn apply_kb_fallback_locked(
        g: &mut GamepadInner,
        b: u16,
        lx: i16,
        ly: i16,
        rx: i16,
        ry: i16,
        lt: u8,
        rt: u8,
    ) {
        const DZ: i32 = 9200;
        Self::set_kb_key(g, "W", (ly as i32) > DZ);
        Self::set_kb_key(g, "S", (ly as i32) < -DZ);
        Self::set_kb_key(g, "D", (lx as i32) > DZ);
        Self::set_kb_key(g, "A", (lx as i32) < -DZ);

        Self::set_kb_key(g, "Up", (b & BTN_UP) != 0);
        Self::set_kb_key(g, "Down", (b & BTN_DOWN) != 0);
        Self::set_kb_key(g, "Left", (b & BTN_LEFT) != 0);
        Self::set_kb_key(g, "Right", (b & BTN_RIGHT) != 0);

        Self::set_kb_key(g, "Space", (b & BTN_A) != 0);
        Self::set_kb_key(g, "C", (b & BTN_B) != 0);
        Self::set_kb_key(g, "R", (b & BTN_X) != 0);
        Self::set_kb_key(g, "E", (b & BTN_Y) != 0);
        Self::set_kb_key(g, "Q", (b & BTN_LB) != 0);
        Self::set_kb_key(g, "F", (b & BTN_RB) != 0);
        Self::set_kb_key(g, "Esc", (b & BTN_START) != 0);
        Self::set_kb_key(g, "Tab", (b & BTN_BACK) != 0);
        Self::set_kb_key(g, "V", (b & BTN_R3) != 0);
        Self::set_kb_mod(g, "shift", (b & BTN_L3) != 0);

        let want_right = lt > 80;
        let want_left = rt > 80;
        if want_left != g.kb_mouse_left {
            g.kb_mouse_left = want_left;
            input::button("left", if want_left { "down" } else { "up" });
        }
        if want_right != g.kb_mouse_right {
            g.kb_mouse_right = want_right;
            let rmb_dragging = if let Some(lk) = &g.kb_look {
                let mut r = lk.rmb_dragging.lock();
                r.2 = want_right;
                r.0
            } else {
                false
            };
            if want_right {
                if !rmb_dragging {
                    input::button("right", "down");
                }
            } else if !rmb_dragging {
                input::button("right", "up");
            }
        }

        if let Some(lk) = &g.kb_look {
            lk.rx.store(if (rx as i32).abs() > 4200 { rx as i32 } else { 0 }, Ordering::Relaxed);
            lk.ry.store(if (ry as i32).abs() > 4200 { ry as i32 } else { 0 }, Ordering::Relaxed);
        }
    }

    fn set_kb_key(g: &mut GamepadInner, key: &str, want_down: bool) {
        let is_down = g.kb_held.contains_key(key);
        if want_down == is_down {
            return;
        }
        if want_down {
            let pressed = input::key_down(&[], key);
            if !pressed.is_empty() {
                g.kb_held.insert(key.to_string(), pressed);
            }
        } else if let Some(pressed) = g.kb_held.remove(key) {
            input::key_up(&pressed);
        }
    }

    fn set_kb_mod(g: &mut GamepadInner, m: &str, want_down: bool) {
        let tag = format!("mod:{}", m);
        let is_down = g.kb_held.contains_key(&tag);
        if want_down == is_down {
            return;
        }
        if want_down {
            let pressed = input::key_down(&[m.to_string()], "");
            if !pressed.is_empty() {
                g.kb_held.insert(tag, pressed);
            }
        } else if let Some(pressed) = g.kb_held.remove(&tag) {
            input::key_up(&pressed);
        }
    }

    fn start_kb_look_loop_locked(g: &mut GamepadInner, rmb_look: bool) {
        Self::stop_kb_look_loop_locked(g);
        let shared = Arc::new(KbLookShared {
            rx: AtomicI32::new(0),
            ry: AtomicI32::new(0),
            rmb_look: AtomicBool::new(rmb_look),
            stop: AtomicBool::new(false),
            rmb_dragging: Mutex::new((false, 0, g.kb_mouse_right)),
        });
        g.kb_look = Some(Arc::clone(&shared));

        std::thread::Builder::new()
            .name("AllDeck.KbLook".into())
            .spawn(move || {
                while !shared.stop.load(Ordering::Acquire) {
                    let rx = shared.rx.load(Ordering::Relaxed);
                    let ry = shared.ry.load(Ordering::Relaxed);
                    let now = tick_ms();
                    let dragging_now;

                    if rx != 0 || ry != 0 {
                        if shared.rmb_look.load(Ordering::Acquire) {
                            let press_rmb = {
                                let mut r = shared.rmb_dragging.lock();
                                r.1 = now;
                                if !r.0 {
                                    r.0 = true;
                                    !r.2
                                } else {
                                    false
                                }
                            };
                            if press_rmb {
                                input::button("right", "down");
                            }
                        }
                        let nx = (rx as f64) / 32767.0;
                        let ny = -(ry as f64) / 32767.0;
                        let dx = nx.signum() * (0.25 * nx.abs() + 0.75 * nx * nx) * 24.0;
                        let dy = ny.signum() * (0.25 * ny.abs() + 0.75 * ny * ny) * 18.0;
                        input::move_relative_raw(dx, dy);
                        dragging_now = true;
                    } else {
                        let (release_rmb, still_drag) = {
                            let mut r = shared.rmb_dragging.lock();
                            if r.0 && now - r.1 >= 160 {
                                r.0 = false;
                                (!r.2, false)
                            } else {
                                (false, r.0)
                            }
                        };
                        if release_rmb {
                            input::button("right", "up");
                        }
                        dragging_now = still_drag;
                    }

                    let wait_ms = if rx != 0 || ry != 0 || dragging_now {
                        12
                    } else {
                        32
                    };
                    std::thread::sleep(Duration::from_millis(wait_ms));
                }
            })
            .ok();
    }

    fn stop_kb_look_loop_locked(g: &mut GamepadInner) {
        if let Some(lk) = g.kb_look.take() {
            lk.stop.store(true, Ordering::Release);
            lk.rx.store(0, Ordering::Relaxed);
            lk.ry.store(0, Ordering::Relaxed);
            let mut r = lk.rmb_dragging.lock();
            if r.0 {
                r.0 = false;
                if !r.2 {
                    input::button("right", "up");
                }
            }
        }
    }

    fn release_kb_fallback_locked(g: &mut GamepadInner) {
        Self::stop_kb_look_loop_locked(g);
        for (_, vks) in g.kb_held.drain() {
            input::key_up(&vks);
        }
        if g.kb_mouse_left {
            g.kb_mouse_left = false;
            input::button("left", "up");
        }
        if g.kb_mouse_right {
            g.kb_mouse_right = false;
            input::button("right", "up");
        }
    }

    pub fn reset_neutral(&self) {
        let mut g = self.inner.lock();
        g.is_non_neutral = false;
        if g.is_xbox {
            if let Some(pad) = g.xbox.as_mut() {
                let _ = pad.update(&XGamepad::default());
            }
        } else {
            for (_, vks) in g.kb_held.drain() {
                input::key_up(&vks);
            }
            if g.kb_mouse_left {
                g.kb_mouse_left = false;
                input::button("left", "up");
            }
            let rmb_drag = g
                .kb_look
                .as_ref()
                .map(|lk| {
                    lk.rx.store(0, Ordering::Relaxed);
                    lk.ry.store(0, Ordering::Relaxed);
                    let mut r = lk.rmb_dragging.lock();
                    let was = r.0;
                    r.0 = false;
                    r.2 = false;
                    was
                })
                .unwrap_or(false);
            if g.kb_mouse_right || rmb_drag {
                g.kb_mouse_right = false;
                input::button("right", "up");
            }
        }
    }

    pub fn check_watchdog(&self) {
        let need_reset = {
            let g = self.inner.lock();
            g.active && g.is_non_neutral && (tick_ms() - g.last_state_tick > 2500)
        };
        if need_reset {
            self.reset_neutral();
        }
    }

    fn release_xbox_target_only_locked(g: &mut GamepadInner) {
        if let Some(mut pad) = g.xbox.take() {
            let _ = pad.update(&XGamepad::default());
            let _ = pad.unplug();
            drop(pad);
        }
        g.xbox_slot = -1;
    }

    pub fn close(&self, only_if_owner: Option<u64>) -> bool {
        let mut g = self.inner.lock();
        if !g.active {
            return false;
        }
        if let Some(owner) = only_if_owner {
            if g.owner_client_id != owner {
                return false;
            }
        }
        g.active = false;
        g.owner_client_id = 0;
        g.is_non_neutral = false;
        {
            let mut r = self.rumble.lock();
            r.active = false;
            r.is_xbox = false;
            r.cb = None;
        }
        Self::release_xbox_target_only_locked(&mut g);
        Self::release_kb_fallback_locked(&mut g);
        g.is_xbox = false;
        true
    }

    pub fn shutdown(&self) {
        let mut g = self.inner.lock();
        if g.disposed {
            return;
        }
        g.disposed = true;
        g.active = false;
        g.owner_client_id = 0;
        g.is_non_neutral = false;
        {
            let mut r = self.rumble.lock();
            r.active = false;
            r.is_xbox = false;
            r.cb = None;
        }
        Self::release_xbox_target_only_locked(&mut g);
        Self::release_kb_fallback_locked(&mut g);
        g.client = None;
        g.is_xbox = false;
    }
}

impl Drop for GamepadManager {
    fn drop(&mut self) {
        self.shutdown();
    }
}
