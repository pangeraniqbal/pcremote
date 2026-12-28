//! Screen Streaming Pipeline (Primary Monitor + Extended Display #2):
//! - Primary: DXGI + GPU QuickSync H.264 MFT (1080p 60 FPS, PSH1)
//! - Fallback: Pure-Rust `jpeg-encoder` 2x2 anti-aliased JPEG (PSC1)
//! - Supports Fullscreen, Window Peek, and Live Area Crop with 1:1 Direct Touch coordinate mapping.

#![allow(dead_code)]

use std::collections::VecDeque;
use std::sync::atomic::{AtomicBool, AtomicI32, AtomicI64, AtomicU32, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

use dashmap::DashMap;
use parking_lot::{Condvar, Mutex};
use serde::Serialize;
use tokio::sync::Notify;
use windows::Win32::Foundation::HWND;
use windows::Win32::Graphics::Gdi::{
    BitBlt, CreateCompatibleDC, CreateDIBSection, DeleteDC, DeleteObject, GetDC, ReleaseDC,
    SelectObject, BITMAPINFO, BITMAPINFOHEADER, BI_RGB, BLACKNESS, DIB_RGB_COLORS, HBITMAP, HDC,
    HGDIOBJ, SRCCOPY,
};
use windows::Win32::System::Com::{CoInitializeEx, CoUninitialize, COINIT_MULTITHREADED};
use windows::Win32::UI::WindowsAndMessaging::{
    DrawIconEx, GetCursorInfo, GetIconInfo, IsIconic, CURSORINFO, CURSOR_SHOWING, DI_NORMAL,
    ICONINFO,
};

use crate::actions::{restore_window, try_get_window_capture_rects, try_get_window_info};
use crate::display;
use crate::native::{tick_ms, HighResTimer, MmcssGuard, RectI};
use crate::screen_h264::H264ScreenEngine;
use crate::simd;

pub type FrameBuf = tokio_tungstenite::tungstenite::Bytes;

#[link(name = "user32")]
extern "system" {
    fn PrintWindow(hwnd: HWND, hdc_blt: HDC, n_flags: u32) -> i32;
}
const PW_RENDERFULLCONTENT: u32 = 0x0000_0002;

#[derive(Debug, Clone, Serialize)]
pub struct ScreenTarget {
    pub kind: String,
    pub hwnd: i64,
    pub title: String,
    pub proc: String,
    #[serde(rename = "cropX")]
    pub crop_x: f64,
    #[serde(rename = "cropY")]
    pub crop_y: f64,
    #[serde(rename = "cropW")]
    pub crop_w: f64,
    #[serde(rename = "cropH")]
    pub crop_h: f64,
    pub minimized: bool,
}

impl ScreenTarget {
    pub fn full() -> Self {
        Self {
            kind: "full".to_string(),
            hwnd: 0,
            title: String::new(),
            proc: String::new(),
            crop_x: 0.0,
            crop_y: 0.0,
            crop_w: 1.0,
            crop_h: 1.0,
            minimized: false,
        }
    }

    pub fn is_window(&self) -> bool {
        self.kind == "window" && self.hwnd != 0
    }

    pub fn is_crop(&self) -> bool {
        self.kind == "crop" && self.crop_w >= 0.05 && self.crop_h >= 0.05
    }
}

/// RAII 32-bit top-down GDI DIB section surface (zero leaks on Drop).
pub struct ScreenDibSurface {
    pub mem_dc: HDC,
    pub hbitmap: HBITMAP,
    pub old_obj: HGDIOBJ,
    pub bits_ptr: *mut u32,
    pub w: i32,
    pub h: i32,
}

unsafe impl Send for ScreenDibSurface {}

impl ScreenDibSurface {
    pub fn new() -> Self {
        Self {
            mem_dc: HDC::default(),
            hbitmap: HBITMAP::default(),
            old_obj: HGDIOBJ::default(),
            bits_ptr: std::ptr::null_mut(),
            w: 0,
            h: 0,
        }
    }

    pub fn ensure(&mut self, ref_dc: HDC, w: i32, h: i32) -> bool {
        if w < 1 || h < 1 {
            return false;
        }
        if !self.mem_dc.is_invalid()
            && !self.hbitmap.is_invalid()
            && self.w == w
            && self.h == h
        {
            return true;
        }
        self.release();
        unsafe {
            let mem_dc = CreateCompatibleDC(ref_dc);
            if mem_dc.is_invalid() {
                return false;
            }
            let bi = BITMAPINFO {
                bmiHeader: BITMAPINFOHEADER {
                    biSize: std::mem::size_of::<BITMAPINFOHEADER>() as u32,
                    biWidth: w,
                    biHeight: -h, // top-down DIB
                    biPlanes: 1,
                    biBitCount: 32,
                    biCompression: BI_RGB.0,
                    ..Default::default()
                },
                ..Default::default()
            };
            let mut bits: *mut std::ffi::c_void = std::ptr::null_mut();
            let Ok(hbmp) = CreateDIBSection(mem_dc, &bi, DIB_RGB_COLORS, &mut bits, None, 0) else {
                let _ = DeleteDC(mem_dc);
                return false;
            };
            if hbmp.is_invalid() || bits.is_null() {
                if !hbmp.is_invalid() {
                    let _ = DeleteObject(hbmp);
                }
                let _ = DeleteDC(mem_dc);
                return false;
            }
            let old = SelectObject(mem_dc, hbmp);
            self.mem_dc = mem_dc;
            self.hbitmap = hbmp;
            self.old_obj = old;
            self.bits_ptr = bits as *mut u32;
            self.w = w;
            self.h = h;
            true
        }
    }

    pub fn release(&mut self) {
        unsafe {
            if !self.mem_dc.is_invalid() && !self.old_obj.is_invalid() {
                let _ = SelectObject(self.mem_dc, self.old_obj);
                self.old_obj = HGDIOBJ::default();
            }
            if !self.hbitmap.is_invalid() {
                let _ = DeleteObject(self.hbitmap);
                self.hbitmap = HBITMAP::default();
            }
            if !self.mem_dc.is_invalid() {
                let _ = DeleteDC(self.mem_dc);
                self.mem_dc = HDC::default();
            }
        }
        self.bits_ptr = std::ptr::null_mut();
        self.w = 0;
        self.h = 0;
    }
}

impl Drop for ScreenDibSurface {
    fn drop(&mut self) {
        self.release();
    }
}

pub fn draw_cursor(hdc: HDC, origin_x: i32, origin_y: i32) -> u64 {
    unsafe {
        let mut ci = CURSORINFO {
            cbSize: std::mem::size_of::<CURSORINFO>() as u32,
            ..Default::default()
        };
        if GetCursorInfo(&mut ci).is_err()
            || (ci.flags.0 & CURSOR_SHOWING.0) == 0
            || ci.hCursor.is_invalid()
        {
            return 0;
        }
        let mut x = ci.ptScreenPos.x - origin_x;
        let mut y = ci.ptScreenPos.y - origin_y;
        let mut ii = ICONINFO::default();
        if GetIconInfo(ci.hCursor, &mut ii).is_ok() {
            x -= ii.xHotspot as i32;
            y -= ii.yHotspot as i32;
            if !ii.hbmMask.is_invalid() {
                let _ = DeleteObject(ii.hbmMask);
            }
            if !ii.hbmColor.is_invalid() {
                let _ = DeleteObject(ii.hbmColor);
            }
        }
        let _ = DrawIconEx(hdc, x, y, ci.hCursor, 0, 0, 0, None, DI_NORMAL);
        (((x as u32) as u64) << 32) ^ ((y as u32) as u64) ^ (ci.hCursor.0 as usize as u64)
    }
}

pub fn get_cursor_hash_inside(origin_x: i32, origin_y: i32, width: i32, height: i32) -> u64 {
    unsafe {
        let mut ci = CURSORINFO {
            cbSize: std::mem::size_of::<CURSORINFO>() as u32,
            ..Default::default()
        };
        if GetCursorInfo(&mut ci).is_err()
            || (ci.flags.0 & CURSOR_SHOWING.0) == 0
            || ci.hCursor.is_invalid()
        {
            return 0;
        }
        let x = ci.ptScreenPos.x - origin_x;
        let y = ci.ptScreenPos.y - origin_y;
        if x < -32 || y < -32 || x >= width + 32 || y >= height + 32 {
            return 0;
        }
        (((x as u32) as u64) << 32) ^ ((y as u32) as u64) ^ (ci.hCursor.0 as usize as u64)
    }
}

pub fn draw_cursor_if_inside(
    hdc: HDC,
    origin_x: i32,
    origin_y: i32,
    width: i32,
    height: i32,
) -> u64 {
    unsafe {
        let mut ci = CURSORINFO {
            cbSize: std::mem::size_of::<CURSORINFO>() as u32,
            ..Default::default()
        };
        if GetCursorInfo(&mut ci).is_err()
            || (ci.flags.0 & CURSOR_SHOWING.0) == 0
            || ci.hCursor.is_invalid()
        {
            return 0;
        }
        let rx = ci.ptScreenPos.x - origin_x;
        let ry = ci.ptScreenPos.y - origin_y;
        if rx < -32 || ry < -32 || rx >= width + 32 || ry >= height + 32 {
            return 0;
        }
        let mut x = rx;
        let mut y = ry;
        let mut ii = ICONINFO::default();
        if GetIconInfo(ci.hCursor, &mut ii).is_ok() {
            x -= ii.xHotspot as i32;
            y -= ii.yHotspot as i32;
            if !ii.hbmMask.is_invalid() {
                let _ = DeleteObject(ii.hbmMask);
            }
            if !ii.hbmColor.is_invalid() {
                let _ = DeleteObject(ii.hbmColor);
            }
        }
        let _ = DrawIconEx(hdc, x, y, ci.hCursor, 0, 0, 0, None, DI_NORMAL);
        (((rx as u32) as u64) << 32) ^ ((ry as u32) as u64) ^ (ci.hCursor.0 as usize as u64)
    }
}

// ---------------------------------------------------------------------------
// ScreenSink — IDR-gated H.264 FIFO + ACK-paced JPEG 1-slot mailbox
// ---------------------------------------------------------------------------

const MAX_IN_FLIGHT_JPEG: i32 = 3;
const ACK_TIMEOUT_MS: i64 = 150;

struct FramePacket {
    seq: u32,
    data: FrameBuf,
}

struct SinkInner {
    closed: bool,
    latest_jpeg: Option<FramePacket>,
    h264_queue: VecDeque<FramePacket>,
    awaiting_idr: bool,
    last_sent_seq: u32,
    last_ack_seq: u32,
    last_sent_at: i64,
    ring_seq: [u32; 16],
    ring_tick: [i64; 16],
    ring_pos: usize,
}

pub struct ScreenSink {
    pub id: u64,
    use_h264: AtomicBool,
    max_h264_queue: AtomicI32,
    on_need_idr: Arc<dyn Fn() + Send + Sync>,
    on_switched_to_jpeg: Option<Arc<dyn Fn() + Send + Sync>>,
    inner: Mutex<SinkInner>,
    notify: Notify,
}

impl ScreenSink {
    pub fn new(
        id: u64,
        h264: bool,
        on_need_idr: Arc<dyn Fn() + Send + Sync>,
        on_switched_to_jpeg: Option<Arc<dyn Fn() + Send + Sync>>,
    ) -> Arc<Self> {
        Arc::new(Self {
            id,
            use_h264: AtomicBool::new(h264),
            max_h264_queue: AtomicI32::new(20),
            on_need_idr,
            on_switched_to_jpeg,
            inner: Mutex::new(SinkInner {
                closed: false,
                latest_jpeg: None,
                h264_queue: VecDeque::with_capacity(32),
                awaiting_idr: true,
                last_sent_seq: 0,
                last_ack_seq: 0,
                last_sent_at: 0,
                ring_seq: [0; 16],
                ring_tick: [0; 16],
                ring_pos: 0,
            }),
            notify: Notify::new(),
        })
    }

    pub fn use_h264(&self) -> bool {
        self.use_h264.load(Ordering::Acquire)
    }

    pub fn queued_h264_count(&self) -> usize {
        if !self.use_h264() {
            return 0;
        }
        self.inner.lock().h264_queue.len()
    }

    pub fn set_max_h264_queue(&self, max: i32) {
        self.max_h264_queue.store(max.clamp(10, 32), Ordering::Release);
    }

    pub fn mark_awaiting_idr(&self) {
        if !self.use_h264() {
            return;
        }
        let mut g = self.inner.lock();
        g.h264_queue.clear();
        g.awaiting_idr = true;
    }

    pub fn switch_to_jpeg(&self) {
        let changed = {
            let mut g = self.inner.lock();
            if self.use_h264.swap(false, Ordering::AcqRel) {
                g.h264_queue.clear();
                g.latest_jpeg = None;
                g.last_sent_seq = 0;
                g.last_ack_seq = 0;
                g.last_sent_at = 0;
                true
            } else {
                false
            }
        };
        if changed {
            self.notify.notify_one();
            if let Some(cb) = &self.on_switched_to_jpeg {
                cb();
            }
        }
    }

    pub fn publish_jpeg(&self, seq: u32, frame: FrameBuf) {
        if self.use_h264() {
            return;
        }
        {
            let mut g = self.inner.lock();
            if self.use_h264() || g.closed {
                return;
            }
            g.latest_jpeg = Some(FramePacket { seq, data: frame });
        }
        self.notify.notify_one();
    }

    pub fn publish_h264(&self, seq: u32, frame: FrameBuf, is_idr: bool) {
        if !self.use_h264() {
            return;
        }
        let mut need_new_idr = false;
        {
            let mut g = self.inner.lock();
            if !self.use_h264() || g.closed {
                return;
            }
            let cap = self.max_h264_queue.load(Ordering::Acquire) as usize;
            if g.awaiting_idr {
                if !is_idr {
                    return;
                }
                g.awaiting_idr = false;
                g.h264_queue.clear();
                g.h264_queue.push_back(FramePacket { seq, data: frame });
            } else if is_idr {
                if cap <= 12 || g.h264_queue.len() > cap / 2 {
                    g.h264_queue.clear();
                }
                g.h264_queue.push_back(FramePacket { seq, data: frame });
            } else if g.h264_queue.len() >= cap {
                g.h264_queue.clear();
                g.awaiting_idr = true;
                need_new_idr = true;
            } else {
                g.h264_queue.push_back(FramePacket { seq, data: frame });
            }
        }
        if need_new_idr {
            (self.on_need_idr)();
        } else {
            self.notify.notify_one();
        }
    }

    pub fn ack(&self, seq: u32) -> i64 {
        let mut rtt = -1i64;
        let now = tick_ms();
        {
            let mut g = self.inner.lock();
            if seq.wrapping_sub(g.last_ack_seq) as i32 > 0 {
                g.last_ack_seq = seq;
            }
            for i in 0..16 {
                if g.ring_seq[i] == seq && g.ring_tick[i] > 0 {
                    rtt = (now - g.ring_tick[i]).clamp(1, 500);
                    g.ring_tick[i] = 0;
                    break;
                }
            }
        }
        self.notify.notify_one();
        rtt
    }

    pub async fn wait_frame(&self) -> Option<FrameBuf> {
        loop {
            let notified = self.notify.notified();
            let (pkt, wait_ms, is_closed) = {
                let mut g = self.inner.lock();
                if g.closed {
                    (None, 0, true)
                } else {
                    let now = tick_ms();
                    if self.use_h264() {
                        if let Some(f) = g.h264_queue.pop_front() {
                            g.last_sent_seq = f.seq;
                            g.last_sent_at = now;
                            let p = g.ring_pos;
                            g.ring_seq[p] = f.seq;
                            g.ring_tick[p] = now;
                            g.ring_pos = (p + 1) & 15;
                            (Some(f.data), 0, false)
                        } else {
                            (None, -1, false)
                        }
                    } else if g.latest_jpeg.is_some() {
                        let in_flight = g.last_sent_seq.wrapping_sub(g.last_ack_seq) as i32;
                        let since_send = if g.last_sent_at == 0 {
                            ACK_TIMEOUT_MS
                        } else {
                            now - g.last_sent_at
                        };
                        if in_flight < MAX_IN_FLIGHT_JPEG || since_send >= ACK_TIMEOUT_MS {
                            let f = g.latest_jpeg.take().unwrap();
                            g.last_sent_seq = f.seq;
                            g.last_sent_at = now;
                            let p = g.ring_pos;
                            g.ring_seq[p] = f.seq;
                            g.ring_tick[p] = now;
                            g.ring_pos = (p + 1) & 15;
                            (Some(f.data), 0, false)
                        } else {
                            (None, (ACK_TIMEOUT_MS - since_send).max(3), false)
                        }
                    } else {
                        (None, -1, false)
                    }
                }
            };

            if is_closed {
                return None;
            }
            if let Some(buf) = pkt {
                return Some(buf);
            }
            if wait_ms > 0 {
                let _ = tokio::time::timeout(Duration::from_millis(wait_ms as u64), notified).await;
            } else {
                notified.await;
            }
        }
    }

    pub fn close(&self) {
        {
            let mut g = self.inner.lock();
            g.closed = true;
            g.h264_queue.clear();
            g.latest_jpeg = None;
        }
        self.notify.notify_waiters();
    }
}

// ---------------------------------------------------------------------------
// ScreenStreamer — Coordinates H.264 GPU worker & JPEG fallback worker
// ---------------------------------------------------------------------------

const FALLBACK_MAX_WIDTH: i32 = 1024;

struct StreamerState {
    h264_stop: Option<Arc<AtomicBool>>,
    jpeg_stop: Option<Arc<AtomicBool>>,
    active_mode: String,
    current_target: ScreenTarget,
    live_input_bounds: RectI,
    on_mode_changed: Option<Arc<dyn Fn() + Send + Sync>>,
    on_idle_stopped: Option<Arc<dyn Fn() + Send + Sync>>,
    on_target_changed: Option<Arc<dyn Fn(ScreenTarget, String) + Send + Sync>>,
}

pub struct ScreenStreamer {
    monitor_index: i32,
    sinks: DashMap<u64, Arc<ScreenSink>>,
    state: Mutex<StreamerState>,
    h264_backoff_until: AtomicI64,
    idr_requested: AtomicBool,
    rebuild_requested: AtomicBool,
    smoothed_rtt_ms: AtomicI64,
    last_rtt_at: AtomicI64,
    jpeg_frame_seq: AtomicU32,
    jpeg_reg_gen: AtomicI32,
    smooth_level: AtomicI32, // 0=realtime, 1=balanced, 2=smooth
}

impl ScreenStreamer {
    pub fn new(monitor_index: i32) -> Arc<Self> {
        Arc::new(Self {
            monitor_index,
            sinks: DashMap::new(),
            state: Mutex::new(StreamerState {
                h264_stop: None,
                jpeg_stop: None,
                active_mode: String::new(),
                current_target: ScreenTarget::full(),
                live_input_bounds: RectI::default(),
                on_mode_changed: None,
                on_idle_stopped: None,
                on_target_changed: None,
            }),
            h264_backoff_until: AtomicI64::new(0),
            idr_requested: AtomicBool::new(false),
            rebuild_requested: AtomicBool::new(false),
            smoothed_rtt_ms: AtomicI64::new(14),
            last_rtt_at: AtomicI64::new(0),
            jpeg_frame_seq: AtomicU32::new(0),
            jpeg_reg_gen: AtomicI32::new(0),
            smooth_level: AtomicI32::new(1),
        })
    }

    pub fn set_callbacks(
        &self,
        on_mode_changed: Arc<dyn Fn() + Send + Sync>,
        on_idle_stopped: Arc<dyn Fn() + Send + Sync>,
        on_target_changed: Option<Arc<dyn Fn(ScreenTarget, String) + Send + Sync>>,
    ) {
        let mut g = self.state.lock();
        g.on_mode_changed = Some(on_mode_changed);
        g.on_idle_stopped = Some(on_idle_stopped);
        g.on_target_changed = on_target_changed;
    }

    pub fn has_clients(&self) -> bool {
        !self.sinks.is_empty()
    }

    pub fn active_mode(&self) -> String {
        if self.sinks.is_empty() {
            return String::new();
        }
        self.state.lock().active_mode.clone()
    }

    pub fn current_target(&self) -> ScreenTarget {
        self.state.lock().current_target.clone()
    }

    fn set_mode(&self, m: &str) {
        let cb = {
            let mut g = self.state.lock();
            if g.active_mode == m {
                return;
            }
            g.active_mode = m.to_string();
            g.on_mode_changed.clone()
        };
        if let Some(cb) = cb {
            cb();
        }
    }

    pub fn set_target(
        &self,
        kind: Option<&str>,
        hwnd: i64,
        cx: f64,
        cy: f64,
        cw: f64,
        ch: f64,
    ) -> (ScreenTarget, String) {
        if self.monitor_index != 0 {
            return (ScreenTarget::full(), String::new());
        }
        let k = kind.unwrap_or("full").trim().to_ascii_lowercase();
        let mut init_bounds = RectI::default();

        let next = if k == "window" && hwnd != 0 {
            let h = HWND(hwnd as isize as *mut _);
            let Some((proc_name, title)) = try_get_window_info(h) else {
                return (
                    self.current_target(),
                    "Window is no longer available".to_string(),
                );
            };
            if unsafe { IsIconic(h).as_bool() } {
                restore_window(h);
            }
            if let Some((_, vr, _)) = try_get_window_capture_rects(h) {
                init_bounds = vr;
            }
            ScreenTarget {
                kind: "window".to_string(),
                hwnd,
                title,
                proc: proc_name,
                crop_x: 0.0,
                crop_y: 0.0,
                crop_w: 1.0,
                crop_h: 1.0,
                minimized: false,
            }
        } else if k == "crop" {
            let nw = cw.clamp(0.08, 1.0);
            let nh = ch.clamp(0.08, 1.0);
            let nx = cx.clamp(0.0, 1.0 - nw);
            let ny = cy.clamp(0.0, 1.0 - nh);
            if nw >= 0.985 && nh >= 0.985 {
                ScreenTarget::full()
            } else {
                let pb = display::primary_monitor_bounds();
                let px_w = (((nw * pb.width as f64).round() as i32) & !1).clamp(128, pb.width & !1);
                let px_h = (((nh * pb.height as f64).round() as i32) & !1).clamp(128, pb.height & !1);
                let px_x = (((nx * pb.width as f64).round() as i32) & !1)
                    .clamp(0, (pb.width - px_w).max(0));
                let px_y = (((ny * pb.height as f64).round() as i32) & !1)
                    .clamp(0, (pb.height - px_h).max(0));
                init_bounds = RectI {
                    left: pb.left + px_x,
                    top: pb.top + px_y,
                    width: px_w,
                    height: px_h,
                };
                ScreenTarget {
                    kind: "crop".to_string(),
                    hwnd: 0,
                    title: String::new(),
                    proc: String::new(),
                    crop_x: nx,
                    crop_y: ny,
                    crop_w: nw,
                    crop_h: nh,
                    minimized: false,
                }
            }
        } else {
            ScreenTarget::full()
        };

        let cb = {
            let mut g = self.state.lock();
            g.current_target = next.clone();
            g.live_input_bounds = init_bounds;
            g.on_target_changed.clone()
        };
        self.request_rebuild();
        self.jpeg_reg_gen.fetch_add(1, Ordering::AcqRel);
        if let Some(cb) = cb {
            cb(next.clone(), String::new());
        }
        (next, String::new())
    }

    pub fn reset_target_to_full(&self, note: &str) {
        if self.monitor_index != 0 {
            return;
        }
        let cb = {
            let mut g = self.state.lock();
            if g.current_target.kind == "full" {
                return;
            }
            g.current_target = ScreenTarget::full();
            g.live_input_bounds = RectI::default();
            g.on_target_changed.clone()
        };
        self.request_rebuild();
        self.jpeg_reg_gen.fetch_add(1, Ordering::AcqRel);
        if let Some(cb) = cb {
            cb(ScreenTarget::full(), note.to_string());
        }
    }

    fn update_live_input_bounds(&self, r: RectI) {
        self.state.lock().live_input_bounds = r;
    }

    fn update_window_minimized(&self, min: bool) {
        let notify = {
            let mut g = self.state.lock();
            if g.current_target.is_window() && g.current_target.minimized != min {
                g.current_target.minimized = min;
                g.on_target_changed
                    .clone()
                    .map(|cb| (cb, g.current_target.clone()))
            } else {
                None
            }
        };
        if let Some((cb, target)) = notify {
            cb(target, String::new());
        }
    }

    pub fn try_get_direct_touch_target(&self) -> (RectI, HWND) {
        let (t, b) = {
            let g = self.state.lock();
            (g.current_target.clone(), g.live_input_bounds)
        };

        if t.is_window() {
            let h = HWND(t.hwnd as isize as *mut _);
            if let Some((_, vr, is_min)) = try_get_window_capture_rects(h) {
                if !is_min && vr.width >= 16 && vr.height >= 16 {
                    return (vr, h);
                }
            }
            if b.width >= 16 && b.height >= 16 {
                return (b, h);
            }
        } else if t.is_crop() {
            if b.width >= 16 && b.height >= 16 {
                return (b, HWND::default());
            }
            let pb = display::primary_monitor_bounds();
            let px_w = (((t.crop_w * pb.width as f64).round() as i32) & !1).clamp(128, pb.width & !1);
            let px_h = (((t.crop_h * pb.height as f64).round() as i32) & !1).clamp(128, pb.height & !1);
            let px_x = (((t.crop_x * pb.width as f64).round() as i32) & !1)
                .clamp(0, (pb.width - px_w).max(0));
            let px_y = (((t.crop_y * pb.height as f64).round() as i32) & !1)
                .clamp(0, (pb.height - px_h).max(0));
            return (
                RectI {
                    left: pb.left + px_x,
                    top: pb.top + px_y,
                    width: px_w,
                    height: px_h,
                },
                HWND::default(),
            );
        }

        let bounds = display::try_get_monitor(self.monitor_index)
            .map(|(r, _)| r)
            .unwrap_or_else(display::primary_monitor_bounds);
        (bounds, HWND::default())
    }

    pub fn request_rebuild(&self) {
        self.rebuild_requested.store(true, Ordering::Release);
        self.idr_requested.store(true, Ordering::Release);
    }

    pub fn set_stream_mode(&self, mode: Option<&str>) {
        let lvl = match mode.unwrap_or("").to_ascii_lowercase().as_str() {
            "smooth" => 2,
            "realtime" => 0,
            _ => 1,
        };
        self.smooth_level.store(lvl, Ordering::Release);
        let q_cap = if lvl == 2 {
            28
        } else if lvl == 0 {
            12
        } else {
            20
        };
        for s in self.sinks.iter() {
            s.value().set_max_h264_queue(q_cap);
        }
    }

    pub fn can_try_h264(&self, prefer_h264: bool) -> bool {
        prefer_h264 && tick_ms() >= self.h264_backoff_until.load(Ordering::Acquire)
    }

    pub fn register(
        self: &Arc<Self>,
        id: u64,
        prefer_h264: bool,
        on_switched_to_jpeg: Option<Arc<dyn Fn() + Send + Sync>>,
    ) -> (Arc<ScreenSink>, bool) {
        let use_h264 = self.can_try_h264(prefer_h264);
        let me = Arc::clone(self);
        let sink = ScreenSink::new(
            id,
            use_h264,
            Arc::new(move || me.request_key_frame(None)),
            on_switched_to_jpeg,
        );
        let lvl = self.smooth_level.load(Ordering::Acquire);
        sink.set_max_h264_queue(if lvl == 2 {
            28
        } else if lvl == 0 {
            12
        } else {
            20
        });
        self.sinks.insert(id, Arc::clone(&sink));
        if use_h264 {
            self.idr_requested.store(true, Ordering::Release);
        } else {
            self.jpeg_reg_gen.fetch_add(1, Ordering::AcqRel);
        }
        self.sync_loops();
        (sink, use_h264)
    }

    pub fn unregister(self: &Arc<Self>, id: u64) {
        if let Some((_, sink)) = self.sinks.remove(&id) {
            sink.close();
        }
        self.sync_loops();
    }

    pub fn request_key_frame(&self, sink_id: Option<u64>) {
        if let Some(id) = sink_id {
            if let Some(s) = self.sinks.get(&id) {
                s.value().mark_awaiting_idr();
            }
        }
        self.idr_requested.store(true, Ordering::Release);
    }

    pub fn switch_sink_to_jpeg(self: &Arc<Self>, id: u64) {
        if let Some(s) = self.sinks.get(&id) {
            s.value().switch_to_jpeg();
            self.jpeg_reg_gen.fetch_add(1, Ordering::AcqRel);
        }
        self.sync_loops();
    }

    pub fn report_send_time(&self, ms: i64) {
        let now = tick_ms();
        if now - self.last_rtt_at.load(Ordering::Acquire) < 1500 {
            return;
        }
        let ms = ms.clamp(2, 400);
        let prev = self.smoothed_rtt_ms.load(Ordering::Acquire);
        self.smoothed_rtt_ms
            .store((prev * 3 + ms) / 4, Ordering::Release);
    }

    pub fn report_ack_rtt(&self, rtt_ms: i64) {
        if rtt_ms <= 0 {
            return;
        }
        let rtt = rtt_ms.clamp(2, 400);
        self.last_rtt_at.store(tick_ms(), Ordering::Release);
        let prev = self.smoothed_rtt_ms.load(Ordering::Acquire);
        self.smoothed_rtt_ms
            .store((prev * 3 + rtt) / 4, Ordering::Release);
    }

    fn any_h264_sinks(&self) -> bool {
        self.sinks.iter().any(|s| s.value().use_h264())
    }

    fn any_jpeg_sinks(&self) -> bool {
        self.sinks.iter().any(|s| !s.value().use_h264())
    }

    fn sync_loops(self: &Arc<Self>) {
        let need_h264 = self.any_h264_sinks();
        let need_jpeg = self.any_jpeg_sinks();

        let mut g = self.state.lock();
        if need_h264 {
            let alive = g
                .h264_stop
                .as_ref()
                .map(|f| !f.load(Ordering::Acquire))
                .unwrap_or(false);
            if !alive {
                let stop = Arc::new(AtomicBool::new(false));
                g.h264_stop = Some(Arc::clone(&stop));
                let me = Arc::clone(self);
                let _ = std::thread::Builder::new()
                    .name(format!("AllDeck.ScreenH264.{}", self.monitor_index))
                    .spawn(move || me.h264_loop(stop));
            }
        } else if let Some(stop) = g.h264_stop.take() {
            stop.store(true, Ordering::Release);
        }

        if need_jpeg {
            let alive = g
                .jpeg_stop
                .as_ref()
                .map(|f| !f.load(Ordering::Acquire))
                .unwrap_or(false);
            if !alive {
                let stop = Arc::new(AtomicBool::new(false));
                g.jpeg_stop = Some(Arc::clone(&stop));
                let me = Arc::clone(self);
                let _ = std::thread::Builder::new()
                    .name(format!("AllDeck.ScreenJpeg.{}", self.monitor_index))
                    .spawn(move || me.jpeg_capture_loop(stop));
            }
        } else if let Some(stop) = g.jpeg_stop.take() {
            stop.store(true, Ordering::Release);
        }
    }

    fn fallback_all_h264_to_jpeg(self: &Arc<Self>) {
        self.h264_backoff_until
            .store(tick_ms() + 30_000, Ordering::Release);
        let mut any = false;
        for s in self.sinks.iter() {
            if s.value().use_h264() {
                s.value().switch_to_jpeg();
                any = true;
            }
        }
        if any {
            self.jpeg_reg_gen.fetch_add(1, Ordering::AcqRel);
            self.sync_loops();
        }
    }

    fn h264_loop(self: Arc<Self>, stop: Arc<AtomicBool>) {
        let com_ok = unsafe { CoInitializeEx(None, COINIT_MULTITHREADED).is_ok() };
        let _mm = MmcssGuard::register("Playback");
        let timer = HighResTimer::new();
        let mut rebuild_count = 0i32;

        while !stop.load(Ordering::Acquire) {
            if !self.any_h264_sinks() {
                break;
            }

            if self.monitor_index > 0 && display::try_get_monitor(self.monitor_index).is_none() {
                std::thread::sleep(Duration::from_millis(220));
                continue;
            }

            self.rebuild_requested.store(false, Ordering::Release);
            let cur_target = if self.monitor_index == 0 {
                self.current_target()
            } else {
                ScreenTarget::full()
            };
            let me_bounds = Arc::clone(&self);
            let me_min = Arc::clone(&self);
            let mut engine = H264ScreenEngine::new(
                self.monitor_index,
                cur_target.clone(),
                Some(Arc::new(move |r| me_bounds.update_live_input_bounds(r))),
                Some(Arc::new(move |m| me_min.update_window_minimized(m))),
            );

            if !engine.init() {
                if cur_target.is_window() {
                    if engine.window_closed {
                        self.reset_target_to_full("Window closed");
                        continue;
                    }
                    if rebuild_count < 1 {
                        rebuild_count += 1;
                        std::thread::sleep(Duration::from_millis(180));
                        continue;
                    }
                    rebuild_count = 0;
                    self.reset_target_to_full("Unable to capture window");
                    continue;
                }
                if self.monitor_index > 0 && rebuild_count < 3 {
                    rebuild_count += 1;
                    std::thread::sleep(Duration::from_millis(280));
                    continue;
                }
                self.fallback_all_h264_to_jpeg();
                break;
            }

            self.set_mode(engine.mode_label());
            self.idr_requested.store(true, Ordering::Release);
            let mut next_due = Instant::now();
            let mut has_emitted_frame = false;
            let mut last_idr_tick = 0i64;
            let mut last_motion_tick = 0i64;
            let mut startup_kick_at = 0i64;
            let mut static_refine_pending = false;
            let mut motion_burst_frames = 0u32;
            let mut idr_flush_left = 0i32;
            let mut do_fallback_jpeg = false;

            while !stop.load(Ordering::Acquire) && self.any_h264_sinks() {
                let iter_start = Instant::now();
                if self.rebuild_requested.swap(false, Ordering::AcqRel) {
                    for s in self.sinks.iter() {
                        if s.value().use_h264() {
                            s.value().mark_awaiting_idr();
                        }
                    }
                    break;
                }

                // Adaptive upstream backpressure (Realtime=2, Balanced=3, Smooth=5)
                let lvl = self.smooth_level.load(Ordering::Acquire);
                let bp_cap = if lvl == 2 {
                    5
                } else if lvl == 0 {
                    2
                } else {
                    3
                };
                let max_queued = self
                    .sinks
                    .iter()
                    .filter(|s| s.value().use_h264())
                    .map(|s| s.value().queued_h264_count())
                    .max()
                    .unwrap_or(0);
                if max_queued >= bp_cap && !self.idr_requested.load(Ordering::Acquire) {
                    wait_100ns(&timer, 50_000); // 5 ms
                    continue;
                }

                let rtt = self.smoothed_rtt_ms.load(Ordering::Acquire);
                engine.adjust_bitrate(rtt);

                let now_tick = tick_ms();
                let fresh_idr_req = self.idr_requested.swap(false, Ordering::AcqRel);
                if fresh_idr_req {
                    idr_flush_left = 3;
                    startup_kick_at = now_tick + 75;
                }
                let do_startup_kick = startup_kick_at > 0 && now_tick >= startup_kick_at;
                if do_startup_kick {
                    startup_kick_at = 0;
                }
                // Only emit a static-refine IDR after real sustained motion settles for 850ms
                // (prevents 240ms giant IDR spikes on every brief mouse pause!)
                let do_static_refine = static_refine_pending
                    && motion_burst_frames >= 10
                    && last_motion_tick > 0
                    && (now_tick - last_motion_tick >= 850)
                    && (now_tick - last_idr_tick >= 2500);
                if do_static_refine {
                    static_refine_pending = false;
                }
                let want_idr = fresh_idr_req
                    || last_idr_tick == 0
                    || idr_flush_left > 0
                    || do_static_refine
                    || do_startup_kick;
                let is_idle_screen =
                    last_motion_tick > 0 && (now_tick - last_motion_tick >= 1000) && !want_idr;
                let throttle_rtt = if lvl == 2 {
                    180
                } else if lvl == 0 {
                    110
                } else {
                    140
                };
                let frame_period = if rtt > throttle_rtt {
                    Duration::from_micros(33_333)
                } else {
                    Duration::from_micros(16_667)
                };

                // Precision 60.00 Hz deadline + instant External Display cursor-crossing wakeup:
                // - Idle External Display (mon > 0): 8ms wait (0-8ms cursor crossing detection vs old 42ms!)
                // - Active with cursor on monitor: wait up to next 16.67ms beat so cursor motion locks 60.00 FPS
                // - earliest_emit prevents 125-1000Hz hardware cursor polls from flooding > 60 FPS
                let (wait_ms, earliest_emit) = if want_idr {
                    (2u32, None)
                } else if is_idle_screen {
                    (if self.monitor_index > 0 { 8u32 } else { 16u32 }, None)
                } else {
                    let now_ts = Instant::now();
                    // Anchor earliest_emit to phase-locked next_due (NOT post-encode wall time!)
                    // so encode latency never stretches 16.67ms into 17.5ms (keeps exact 60.00 FPS!)
                    let min_at = if has_emitted_frame && next_due > now_ts {
                        next_due.checked_sub(Duration::from_micros(2_200))
                    } else {
                        None
                    };
                    let w = if engine.cursor_is_inside_monitor() {
                        if next_due > now_ts {
                            ((next_due - now_ts).as_millis() as u32).clamp(1, 15)
                        } else {
                            12
                        }
                    } else if self.monitor_index > 0 {
                        12
                    } else {
                        18
                    };
                    (w, min_at)
                };

                let mut got_idr_this_call = false;

                let (got_frame, fatal_err, need_rebuild) = engine.capture_and_encode(
                    want_idr,
                    wait_ms,
                    earliest_emit,
                    |f| {
                        if f.is_idr {
                            last_idr_tick = tick_ms();
                            got_idr_this_call = true;
                            idr_flush_left = 0;
                        }
                        for s in self.sinks.iter() {
                            if s.value().use_h264() {
                                s.value()
                                    .publish_h264(f.seq, f.packet.clone(), f.is_idr);
                            }
                        }
                    },
                );

                if got_frame {
                    let now_ts = Instant::now();
                    has_emitted_frame = true;
                    if next_due + frame_period < now_ts || next_due > now_ts + frame_period * 2 {
                        next_due = now_ts + frame_period;
                    } else {
                        next_due += frame_period;
                    }
                    if !do_static_refine && !do_startup_kick {
                        last_motion_tick = tick_ms();
                        motion_burst_frames = motion_burst_frames.saturating_add(1);
                        static_refine_pending = !got_idr_this_call;
                    }
                    if got_idr_this_call {
                        motion_burst_frames = 0;
                    }
                }
                if want_idr && !got_idr_this_call && idr_flush_left > 0 {
                    idr_flush_left -= 1;
                }
                self.set_mode(engine.mode_label());

                if engine.window_closed {
                    for s in self.sinks.iter() {
                        if s.value().use_h264() {
                            s.value().mark_awaiting_idr();
                        }
                    }
                    self.reset_target_to_full("Window closed");
                    break;
                }
                if need_rebuild {
                    for s in self.sinks.iter() {
                        if s.value().use_h264() {
                            s.value().mark_awaiting_idr();
                        }
                    }
                    break;
                }
                if fatal_err {
                    rebuild_count += 1;
                    if rebuild_count >= 2 {
                        do_fallback_jpeg = true;
                        break;
                    }
                    for s in self.sinks.iter() {
                        if s.value().use_h264() {
                            s.value().mark_awaiting_idr();
                        }
                    }
                    std::thread::sleep(Duration::from_millis(200));
                    break;
                }
                if got_frame {
                    rebuild_count = 0;
                }

                if !got_frame && !self.idr_requested.load(Ordering::Acquire) {
                    // Only sleep if capture returned quickly (<2ms); when AcquireNextFrame already
                    // slept 8-18ms in the kernel, do NOT stack another idle sleep on top!
                    if iter_start.elapsed() < Duration::from_millis(2) {
                        let sleep_100ns = if is_idle_screen && self.monitor_index == 0 {
                            80_000
                        } else if engine.is_using_dxgi() {
                            15_000
                        } else {
                            25_000
                        };
                        wait_100ns(&timer, sleep_100ns);
                    }
                }
            }
            drop(engine);
            if do_fallback_jpeg {
                self.fallback_all_h264_to_jpeg();
                break;
            }
        }

        if com_ok {
            unsafe { CoUninitialize() };
        }
        stop.store(true, Ordering::Release);
        self.on_loop_exit();
    }

    fn jpeg_capture_loop(self: Arc<Self>, stop: Arc<AtomicBool>) {
        let _mm = MmcssGuard::register("Playback");
        let timer = HighResTimer::new();

        let mut dib = ScreenDibSurface::new();
        let mut win_raw_dib = ScreenDibSurface::new();
        let mut src_pixels: Vec<u32> = Vec::new();

        struct JpegJob {
            rgb: Vec<u8>,
            w: usize,
            h: usize,
            refine: bool,
        }
        struct PipeState {
            pending: Option<JpegJob>,
            free: Vec<Vec<u8>>,
            done: bool,
        }

        let pipe = Arc::new((
            Mutex::new(PipeState {
                pending: None,
                free: vec![Vec::new(), Vec::new()],
                done: false,
            }),
            Condvar::new(),
        ));

        let pipe_enc = Arc::clone(&pipe);
        let me_enc = Arc::clone(&self);
        let stop_enc = Arc::clone(&stop);
        let enc_thread = std::thread::Builder::new()
            .name(format!("AllDeck.ScreenJpegEnc.{}", self.monitor_index))
            .spawn(move || {
                let _mm_enc = MmcssGuard::register("Playback");
                let mut jpg_buf = Vec::with_capacity(98_304);
                while !stop_enc.load(Ordering::Acquire) {
                    let job = {
                        let mut g = pipe_enc.0.lock();
                        while g.pending.is_none() && !g.done && !stop_enc.load(Ordering::Acquire) {
                            pipe_enc.1.wait_for(&mut g, Duration::from_millis(50));
                        }
                        if g.pending.is_none() {
                            if g.done {
                                break;
                            }
                            continue;
                        }
                        g.pending.take().unwrap()
                    };

                    if me_enc.any_jpeg_sinks() {
                        let rtt = me_enc.smoothed_rtt_ms.load(Ordering::Acquire);
                        let quality: u8 = if job.refine {
                            88
                        } else if rtt < 24 {
                            68
                        } else if rtt < 42 {
                            60
                        } else if rtt < 70 {
                            52
                        } else {
                            44
                        };
                        jpg_buf.clear();
                        let enc = jpeg_encoder::Encoder::new(&mut jpg_buf, quality);
                        if enc
                            .encode(
                                &job.rgb,
                                job.w as u16,
                                job.h as u16,
                                jpeg_encoder::ColorType::Rgb,
                            )
                            .is_ok()
                            && !jpg_buf.is_empty()
                        {
                            let seq = me_enc.jpeg_frame_seq.fetch_add(1, Ordering::AcqRel) + 1;
                            let mut pkt = Vec::with_capacity(12 + jpg_buf.len());
                            pkt.extend_from_slice(b"PSC1");
                            pkt.extend_from_slice(&(job.w as u16).to_le_bytes());
                            pkt.extend_from_slice(&(job.h as u16).to_le_bytes());
                            pkt.extend_from_slice(&seq.to_le_bytes());
                            pkt.extend_from_slice(&jpg_buf);
                            let fb = FrameBuf::from(pkt);
                            for s in me_enc.sinks.iter() {
                                if !s.value().use_h264() {
                                    s.value().publish_jpeg(seq, fb.clone());
                                }
                            }
                        }
                    }

                    pipe_enc.0.lock().free.push(job.rgb);
                }
            })
            .ok();

        let mut work_rgb = Vec::new();
        let mut last_hash = 0u64;
        let mut last_sent_at = 0i64;
        let mut last_change_at = 0i64;
        let mut needs_refine = false;
        let mut last_gen = -1i32;
        let mut last_out_w = 0usize;
        let mut last_out_h = 0usize;
        let mut next_due = Instant::now();

        self.set_mode("JPEG");

        while !stop.load(Ordering::Acquire) {
            if !self.any_jpeg_sinks() {
                break;
            }

            let cur_target = if self.monitor_index == 0 {
                self.current_target()
            } else {
                ScreenTarget::full()
            };
            let src_w: i32;
            let src_h: i32;
            let mut captured = false;
            let mut cursor_hash = 0u64;

            if cur_target.is_window() {
                let hwnd = HWND(cur_target.hwnd as isize as *mut _);
                let Some((wr, vr, is_min)) = try_get_window_capture_rects(hwnd) else {
                    self.reset_target_to_full("Window closed");
                    continue;
                };
                self.update_window_minimized(is_min);
                if is_min {
                    std::thread::sleep(Duration::from_millis(160));
                    continue;
                }
                self.update_live_input_bounds(vr);
                src_w = ((vr.width + 1) & !1).clamp(128, 3840);
                src_h = ((vr.height + 1) & !1).clamp(128, 2160);

                unsafe {
                    let src_dc = GetDC(HWND::default());
                    if !src_dc.is_invalid() {
                        if win_raw_dib.ensure(src_dc, wr.width, wr.height)
                            && dib.ensure(src_dc, src_w, src_h)
                        {
                            let mut pw_ok =
                                PrintWindow(hwnd, win_raw_dib.mem_dc, PW_RENDERFULLCONTENT) != 0;
                            if !pw_ok {
                                pw_ok = PrintWindow(hwnd, win_raw_dib.mem_dc, 0) != 0;
                            }
                            if pw_ok {
                                let off_x = (vr.left - wr.left).clamp(0, (wr.width - 1).max(0));
                                let off_y = (vr.top - wr.top).clamp(0, (wr.height - 1).max(0));
                                let copy_w = src_w.min(vr.width.min(wr.width - off_x));
                                let copy_h = src_h.min(vr.height.min(wr.height - off_y));
                                if copy_w < src_w || copy_h < src_h {
                                    let _ = BitBlt(
                                        dib.mem_dc,
                                        0,
                                        0,
                                        src_w,
                                        src_h,
                                        HDC::default(),
                                        0,
                                        0,
                                        BLACKNESS,
                                    );
                                }
                                captured = BitBlt(
                                    dib.mem_dc,
                                    0,
                                    0,
                                    copy_w,
                                    copy_h,
                                    win_raw_dib.mem_dc,
                                    off_x,
                                    off_y,
                                    SRCCOPY,
                                )
                                .is_ok();
                                if captured {
                                    cursor_hash = draw_cursor_if_inside(
                                        dib.mem_dc, vr.left, vr.top, copy_w, copy_h,
                                    );
                                }
                            }
                        }
                        ReleaseDC(HWND::default(), src_dc);
                    }
                }
            } else {
                let bounds = match display::try_get_monitor(self.monitor_index) {
                    Some((b, _)) => b,
                    None => {
                        if self.monitor_index > 0 {
                            std::thread::sleep(Duration::from_millis(200));
                            continue;
                        }
                        display::primary_monitor_bounds()
                    }
                };
                let (src_x, src_y) =
                    if cur_target.is_crop() && bounds.width >= 128 && bounds.height >= 128 {
                        let cw = (((cur_target.crop_w * bounds.width as f64).round() as i32) & !1)
                            .clamp(128, bounds.width & !1);
                        let ch = (((cur_target.crop_h * bounds.height as f64).round() as i32) & !1)
                            .clamp(128, bounds.height & !1);
                        let cx = (((cur_target.crop_x * bounds.width as f64).round() as i32) & !1)
                            .clamp(0, (bounds.width - cw).max(0));
                        let cy = (((cur_target.crop_y * bounds.height as f64).round() as i32) & !1)
                            .clamp(0, (bounds.height - ch).max(0));
                        src_w = cw;
                        src_h = ch;
                        self.update_live_input_bounds(RectI {
                            left: bounds.left + cx,
                            top: bounds.top + cy,
                            width: cw,
                            height: ch,
                        });
                        (bounds.left + cx, bounds.top + cy)
                    } else {
                        src_w = bounds.width.max(128);
                        src_h = bounds.height.max(128);
                        self.update_live_input_bounds(RectI {
                            left: bounds.left,
                            top: bounds.top,
                            width: src_w,
                            height: src_h,
                        });
                        (bounds.left, bounds.top)
                    };

                unsafe {
                    let src_dc = GetDC(HWND::default());
                    if !src_dc.is_invalid() {
                        if dib.ensure(src_dc, src_w, src_h) {
                            captured = BitBlt(
                                dib.mem_dc, 0, 0, src_w, src_h, src_dc, src_x, src_y, SRCCOPY,
                            )
                            .is_ok();
                            if captured {
                                cursor_hash = draw_cursor(dib.mem_dc, src_x, src_y);
                            }
                        }
                        ReleaseDC(HWND::default(), src_dc);
                    }
                }
            }

            let use_2x_box =
                src_w >= 1600 && (src_w & 1) == 0 && (src_h & 1) == 0 && src_w / 2 <= 1280;
            let (out_w, out_h) = if use_2x_box {
                ((src_w >> 1) as usize, (src_h >> 1) as usize)
            } else {
                let sc = 1.0f64.min(FALLBACK_MAX_WIDTH as f64 / src_w.max(src_h) as f64);
                let ow = (((src_w as f64 * sc).round() as i32) & !7).max(128) as usize;
                let oh = (((src_h as f64 * sc).round() as i32) & !7).max(128) as usize;
                (ow, oh)
            };

            if captured && !dib.bits_ptr.is_null() {
                let src_count = (src_w as usize) * (src_h as usize);
                if src_pixels.len() < src_count {
                    src_pixels.resize(src_count, 0);
                }
                unsafe {
                    std::ptr::copy_nonoverlapping(dib.bits_ptr, src_pixels.as_mut_ptr(), src_count);
                }

                let rgb_len = out_w * out_h * 3;
                if work_rgb.len() != rgb_len {
                    work_rgb.resize(rgb_len, 0);
                }

                let hash = if use_2x_box {
                    simd::downscale_2x_box_rgb_and_hash(
                        &src_pixels[..src_count],
                        src_w as usize,
                        &mut work_rgb,
                        out_w,
                        out_h,
                    )
                } else {
                    simd::scale_general_rgb_and_hash(
                        &src_pixels[..src_count],
                        src_w as usize,
                        src_h as usize,
                        &mut work_rgb,
                        out_w,
                        out_h,
                    )
                } ^ cursor_hash.wrapping_mul(1099511628211);

                let now = tick_ms();
                let gen = self.jpeg_reg_gen.load(Ordering::Acquire);
                let size_changed = out_w != last_out_w || out_h != last_out_h;
                let force_send = size_changed || gen != last_gen || now - last_sent_at >= 2500;
                last_gen = gen;

                let dispatch_refine = if force_send || hash != last_hash {
                    last_hash = hash;
                    last_sent_at = now;
                    last_change_at = now;
                    last_out_w = out_w;
                    last_out_h = out_h;
                    needs_refine = true;
                    Some(false)
                } else if needs_refine
                    && now - last_change_at >= 180
                    && last_out_w == out_w
                    && last_out_h == out_h
                {
                    needs_refine = false;
                    last_sent_at = now;
                    Some(true)
                } else {
                    None
                };

                if let Some(refine) = dispatch_refine {
                    let mut g = pipe.0.lock();
                    let next_buf = if let Some(old) = g.pending.take() {
                        old.rgb
                    } else {
                        g.free.pop().unwrap_or_default()
                    };
                    let send_buf = std::mem::replace(&mut work_rgb, next_buf);
                    g.pending = Some(JpegJob {
                        rgb: send_buf,
                        w: out_w,
                        h: out_h,
                        refine,
                    });
                    pipe.1.notify_one();
                }
            }

            let rtt = self.smoothed_rtt_ms.load(Ordering::Acquire);
            let period = if rtt < 26 {
                Duration::from_micros(16_667)
            } else if rtt < 55 {
                Duration::from_micros(33_333)
            } else {
                Duration::from_millis(50)
            };
            let now_ts = Instant::now();
            next_due += period;
            if next_due + period < now_ts {
                next_due = now_ts;
            }
            if next_due > now_ts {
                let rem = next_due - now_ts;
                if rem > Duration::from_micros(1200) {
                    wait_100ns(&timer, (rem.as_nanos() / 100) as i64);
                }
            }
        }

        {
            let mut g = pipe.0.lock();
            g.done = true;
            pipe.1.notify_all();
        }
        if let Some(th) = enc_thread {
            let _ = th.join();
        }
        stop.store(true, Ordering::Release);
        self.on_loop_exit();
    }

    fn on_loop_exit(&self) {
        let idle = self.sinks.is_empty();
        if idle {
            self.set_mode("");
            let cb = {
                let mut g = self.state.lock();
                if self.monitor_index == 0 {
                    g.current_target = ScreenTarget::full();
                    g.live_input_bounds = RectI::default();
                }
                g.on_idle_stopped.clone()
            };
            if let Some(cb) = cb {
                cb();
            }
        }
    }

    pub fn stop(&self) {
        let mut g = self.state.lock();
        if let Some(s) = g.h264_stop.take() {
            s.store(true, Ordering::Release);
        }
        if let Some(s) = g.jpeg_stop.take() {
            s.store(true, Ordering::Release);
        }
        for entry in self.sinks.iter() {
            entry.value().close();
        }
        self.sinks.clear();
    }
}

fn wait_100ns(timer: &HighResTimer, dur_100ns: i64) {
    if dur_100ns <= 0 {
        return;
    }
    timer.wait_us((dur_100ns / 10).max(1));
}
