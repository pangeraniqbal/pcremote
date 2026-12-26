//! Asynchronous AllDeck Server (Tokio + Native SChannel TLS 1.2/1.3 + WebSocket + UDP):
//! - 100% wire-compatible with Android AllDeck v26.x / v27.x across all 63 JSON commands,
//!   4 UDP binary channels (`PMV2`, `PMA1/PMA2+RED`, `PMG1`, `PMM1`), and 3 WebSocket
//!   binary sub-channels (`screen.sub`, `audio.sub`, `webcam.sub`).
//! - Self-healing TCP & UDP rebind on Wake-from-Sleep / network change.
//! - Zero idle CPU/RAM overhead when no phone is connected.

#![allow(dead_code)]

use std::collections::{HashSet, VecDeque};
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::os::windows::io::AsRawSocket;
use std::sync::atomic::{AtomicBool, AtomicI32, AtomicI64, AtomicU32, AtomicU64, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

use base64::engine::general_purpose::STANDARD as BASE64_STANDARD;
use base64::Engine;
use dashmap::DashMap;
use futures_util::{SinkExt, StreamExt};
use hmac::{Hmac, Mac};
use parking_lot::Mutex;
use rand::RngCore;
use serde_json::{json, Value};
use sha2::Sha256;
use subtle::ConstantTimeEq;
use tokio::net::{TcpListener, TcpStream, UdpSocket};
use tokio::sync::{mpsc, oneshot, Notify};
use tokio_tungstenite::tungstenite::protocol::WebSocketConfig;
use tokio_tungstenite::tungstenite::Message;
use windows::Win32::Foundation::HWND;
use windows::Win32::Networking::WinSock::{
    setsockopt, WSAIoctl, SOCKET, SOL_SOCKET, SO_KEEPALIVE, SO_RCVBUF, SO_SNDBUF,
};

use crate::actions::{
    self, j_bool, j_f64, j_i32, j_i64, j_str, j_str_list, ActiveApp, LiveWindowInfo, MacroRunner,
    MacroState, SysSnap,
};
use crate::audio::{self, AudioEndpointWatcher, AudioOutputDevice, AudioSnap, AudioStreamer, MixerItem};
use crate::audio_mic::{self, VirtualMicState};
use crate::config::{Config, Device, PinGuard, TlsCert};
use crate::display::{self, ExtDisplaySnap};
use crate::drivers;
use crate::gamepad::GamepadManager;
use crate::handoff::{self, FileReceiver, HandoffContext};
use crate::input;
use crate::media::{MediaController, MediaSnap};
use crate::native::{schedule_memory_trim, set_busy_check, tick_ms};
use crate::screen::{ScreenSink, ScreenStreamer, ScreenTarget};
use crate::webcam::{self, WebcamState};

pub const PORT: u16 = 45820;
pub const APP_VERSION: &str = "27.0";

type HmacSha256 = Hmac<Sha256>;

fn verify_hmac_trunc8(key: &[u8], data: &[u8], tag8: &[u8]) -> bool {
    let Ok(mut mac) = HmacSha256::new_from_slice(key) else {
        return false;
    };
    mac.update(data);
    let out = mac.finalize().into_bytes();
    out[..8].ct_eq(tag8).into()
}

// ---------------------------------------------------------------------------
// AudioSink — bounded 16-slot ring buffer for `audio.sub` WS fallback
// ---------------------------------------------------------------------------

const AUDIO_SINK_SLOTS: usize = 16;
const AUDIO_PKT_CAP: usize = 16 + 1024;

struct AudioSinkInner {
    closed: bool,
    queue: VecDeque<Vec<u8>>,
}

pub struct AudioSink {
    inner: Mutex<AudioSinkInner>,
    notify: Notify,
}

impl AudioSink {
    pub fn new() -> Arc<Self> {
        Arc::new(Self {
            inner: Mutex::new(AudioSinkInner {
                closed: false,
                queue: VecDeque::with_capacity(AUDIO_SINK_SLOTS),
            }),
            notify: Notify::new(),
        })
    }

    pub fn enqueue(&self, pkt: &[u8]) {
        if pkt.is_empty() || pkt.len() > AUDIO_PKT_CAP {
            return;
        }
        {
            let mut g = self.inner.lock();
            if g.closed {
                return;
            }
            if g.queue.len() >= AUDIO_SINK_SLOTS {
                g.queue.pop_front();
            }
            g.queue.push_back(pkt.to_vec());
        }
        self.notify.notify_one();
    }

    pub async fn wait_packet(&self) -> Option<Vec<u8>> {
        loop {
            let notified = self.notify.notified();
            {
                let mut g = self.inner.lock();
                if let Some(p) = g.queue.pop_front() {
                    return Some(p);
                }
                if g.closed {
                    return None;
                }
            }
            notified.await;
        }
    }

    pub fn close(&self) {
        self.inner.lock().closed = true;
        self.notify.notify_waiters();
    }
}

// ---------------------------------------------------------------------------
// Client session
// ---------------------------------------------------------------------------

enum WsOut {
    Text(String),
    Binary(Vec<u8>),
    BinaryArc(Arc<Vec<u8>>),
    Close,
}

struct OutboundMsg {
    payload: WsOut,
    done: Option<oneshot::Sender<()>>,
}

struct Client {
    id: u64,
    ip: String,
    tx: mpsc::Sender<OutboundMsg>,
    device_id: Mutex<Option<String>>,
    name: Mutex<String>,

    authed: AtomicBool,
    is_screen: AtomicBool,
    screen_mon: AtomicI32,
    screen_sink: Mutex<Option<Arc<ScreenSink>>>,
    screen_stop: Mutex<Option<Arc<AtomicBool>>>,

    is_audio: AtomicBool,
    is_webcam: AtomicBool,
    audio_sid: AtomicI32,
    audio_sink: Mutex<Option<Arc<AudioSink>>>,
    audio_stop: Mutex<Option<Arc<AtomicBool>>>,

    closed: AtomicBool,
    last_ws_seen: AtomicI64,
    last_input_seen: AtomicI64,
    held_btn_mask: AtomicI32,

    udp_sid: AtomicI32,
    udp_key: Mutex<Option<[u8; 16]>>,
    last_udp_seq: AtomicU32,
    last_gp_udp_seq: AtomicU32,

    audio_want: AtomicBool,
    audio_opus: AtomicBool,
    audio_want_at: AtomicI64,
    audio_udp_ever_ok: AtomicBool,
    audio_udp_ep: Mutex<Option<SocketAddr>>,
    audio_udp_last_seen: AtomicI64,
    audio_seq: AtomicU32,

    mixer_watch: AtomicBool,
    mixer_needs_initial: AtomicBool,
    live_watch: AtomicBool,
    live_needs_initial: AtomicBool,
    sent_live_icons: Mutex<HashSet<String>>,
    last_art_id: Mutex<String>,
}

impl Client {
    fn new(id: u64, ip: String, tx: mpsc::Sender<OutboundMsg>) -> Arc<Self> {
        let now = tick_ms();
        Arc::new(Self {
            id,
            ip,
            tx,
            device_id: Mutex::new(None),
            name: Mutex::new(String::new()),
            authed: AtomicBool::new(false),
            is_screen: AtomicBool::new(false),
            screen_mon: AtomicI32::new(0),
            screen_sink: Mutex::new(None),
            screen_stop: Mutex::new(None),
            is_audio: AtomicBool::new(false),
            is_webcam: AtomicBool::new(false),
            audio_sid: AtomicI32::new(0),
            audio_sink: Mutex::new(None),
            audio_stop: Mutex::new(None),
            closed: AtomicBool::new(false),
            last_ws_seen: AtomicI64::new(now),
            last_input_seen: AtomicI64::new(0),
            held_btn_mask: AtomicI32::new(0),
            udp_sid: AtomicI32::new(0),
            udp_key: Mutex::new(None),
            last_udp_seq: AtomicU32::new(0),
            last_gp_udp_seq: AtomicU32::new(0),
            audio_want: AtomicBool::new(false),
            audio_opus: AtomicBool::new(false),
            audio_want_at: AtomicI64::new(0),
            audio_udp_ever_ok: AtomicBool::new(false),
            audio_udp_ep: Mutex::new(None),
            audio_udp_last_seen: AtomicI64::new(0),
            audio_seq: AtomicU32::new(0),
            mixer_watch: AtomicBool::new(false),
            mixer_needs_initial: AtomicBool::new(false),
            live_watch: AtomicBool::new(false),
            live_needs_initial: AtomicBool::new(false),
            sent_live_icons: Mutex::new(HashSet::new()),
            last_art_id: Mutex::new(String::new()),
        })
    }

    fn send_text(&self, text: String) {
        if self.closed.load(Ordering::Acquire) {
            return;
        }
        let _ = self.tx.try_send(OutboundMsg {
            payload: WsOut::Text(text),
            done: None,
        });
    }

    fn send_json(&self, v: &Value) {
        if self.closed.load(Ordering::Acquire) {
            return;
        }
        if let Ok(s) = serde_json::to_string(v) {
            self.send_text(s);
        }
    }

    fn dev_id(&self) -> Option<String> {
        self.device_id.lock().clone()
    }

    fn dev_name(&self) -> String {
        self.name.lock().clone()
    }
}

// ---------------------------------------------------------------------------
// RemoteServer
// ---------------------------------------------------------------------------

struct AudioPktState {
    pkt: [u8; AUDIO_PKT_CAP],
    prev_opus: [u8; 512],
    prev_opus_len: usize,
    prev_opus_tick: i64,
}

type SoundJob = Box<dyn FnOnce() + Send + 'static>;

pub struct RemoteServer {
    pub cfg: Arc<Config>,
    pub pin: Arc<PinGuard>,
    pub cert_fingerprint: String,
    tls_acceptor: tokio_native_tls::TlsAcceptor,
    media: Arc<MediaController>,
    macros: Arc<MacroRunner>,
    audio_stream: Arc<AudioStreamer>,
    screen_stream: Arc<ScreenStreamer>,
    ext_screen_stream: Arc<ScreenStreamer>,
    gamepad: Arc<GamepadManager>,
    file_receiver: Arc<FileReceiver>,

    audio_watcher: Mutex<Option<AudioEndpointWatcher>>,
    audio_pkt_state: Mutex<AudioPktState>,

    clients: DashMap<u64, Arc<Client>>,
    udp_clients: DashMap<i32, Arc<Client>>,
    active_udp: Mutex<Option<Arc<UdpSocket>>>,
    tcp_alive: AtomicBool,

    next_id: AtomicU64,
    gamepad_op_gen: AtomicU64,
    ext_owner_client_id: AtomicU64,
    ext_abandoned_at: AtomicI64,
    ext_stream_detached_at: AtomicI64,
    outputs_dirty: AtomicBool,
    last_net_reset_tick: AtomicI64,
    net_gen: AtomicU64,
    stopped: AtomicBool,

    net_wake: Notify,
    state_wake: Notify,
    mixer_wake: Notify,

    sound_tx: Mutex<Option<mpsc::UnboundedSender<SoundJob>>>,
    on_changed: Mutex<Option<Arc<dyn Fn() + Send + Sync>>>,
    rt_handle: tokio::runtime::Handle,
}

impl RemoteServer {
    pub fn new(
        cfg: Arc<Config>,
        pin: Arc<PinGuard>,
        rt_handle: tokio::runtime::Handle,
    ) -> Result<Arc<Self>, String> {
        let cert = TlsCert::load_or_create()?;
        let fp = cert.fingerprint.clone();
        let acceptor = cert.make_acceptor()?;

        Ok(Arc::new(Self {
            cfg,
            pin,
            cert_fingerprint: fp,
            tls_acceptor: acceptor,
            media: MediaController::new(),
            macros: MacroRunner::new(),
            audio_stream: AudioStreamer::new(),
            screen_stream: ScreenStreamer::new(0),
            ext_screen_stream: ScreenStreamer::new(1),
            gamepad: Arc::new(GamepadManager::new()),
            file_receiver: Arc::new(FileReceiver::new()),
            audio_watcher: Mutex::new(None),
            audio_pkt_state: Mutex::new(AudioPktState {
                pkt: [0u8; AUDIO_PKT_CAP],
                prev_opus: [0u8; 512],
                prev_opus_len: 0,
                prev_opus_tick: 0,
            }),
            clients: DashMap::new(),
            udp_clients: DashMap::new(),
            active_udp: Mutex::new(None),
            tcp_alive: AtomicBool::new(false),
            next_id: AtomicU64::new(0),
            gamepad_op_gen: AtomicU64::new(0),
            ext_owner_client_id: AtomicU64::new(0),
            ext_abandoned_at: AtomicI64::new(0),
            ext_stream_detached_at: AtomicI64::new(0),
            outputs_dirty: AtomicBool::new(false),
            last_net_reset_tick: AtomicI64::new(0),
            net_gen: AtomicU64::new(0),
            stopped: AtomicBool::new(false),
            net_wake: Notify::new(),
            state_wake: Notify::new(),
            mixer_wake: Notify::new(),
            sound_tx: Mutex::new(None),
            on_changed: Mutex::new(None),
            rt_handle,
        }))
    }

    pub fn set_on_changed(&self, cb: Arc<dyn Fn() + Send + Sync>) {
        *self.on_changed.lock() = Some(cb);
    }

    fn raise_changed(&self) {
        let cb = self.on_changed.lock().clone();
        if let Some(cb) = cb {
            cb();
        }
    }

    pub fn start(self: &Arc<Self>) {
        // Soundboard serialized FIFO queue worker
        let (stx, mut srx) = mpsc::unbounded_channel::<SoundJob>();
        *self.sound_tx.lock() = Some(stx);
        self.rt_handle.spawn(async move {
            while let Some(job) = srx.recv().await {
                let _ = tokio::task::spawn_blocking(job).await;
            }
        });

        // Wire callbacks across all subsystems
        {
            let me = Arc::clone(self);
            audio::set_soundboard_cb(Arc::new(move |playing, id, name, dur_ms| {
                me.broadcast(&json!({
                    "t": "sound.state",
                    "playing": playing,
                    "id": id,
                    "name": name,
                    "durMs": dur_ms,
                }));
            }));
        }
        {
            let me = Arc::clone(self);
            actions::set_brightness_applied_cb(Arc::new(move || {
                let me2 = Arc::clone(&me);
                me.rt_handle.spawn(async move {
                    if !me2.has_authed_clients() {
                        return;
                    }
                    let snap = tokio::task::spawn_blocking(|| actions::sys_snapshot(false))
                        .await
                        .ok();
                    if let Some(s) = snap {
                        me2.broadcast(&sys_msg(&s));
                    }
                });
            }));
        }
        {
            let me_a = Arc::clone(self);
            let me_m = Arc::clone(self);
            let me_d = Arc::clone(self);
            audio::set_callbacks(
                Arc::new(move || me_a.kick(0)),
                Arc::new(move || me_m.kick_mixer_delayed(80)),
                Arc::new(move |new_id| me_d.on_default_output_changed(new_id)),
            );
            audio::start_volume_watcher();
        }
        {
            let me = Arc::clone(self);
            self.macros.set_on_state_changed(Arc::new(move |kind| {
                me.on_macro_state_changed(kind);
            }));
        }
        {
            let me_s = Arc::clone(self);
            let me_a = Arc::clone(self);
            self.media.set_callbacks(
                Arc::new(move || me_s.kick(0)),
                Arc::new(move || {
                    me_a.media.mark_dirty();
                    me_a.kick(0);
                }),
            );
        }
        {
            let me_m = Arc::clone(self);
            let me_i = Arc::clone(self);
            let me_t = Arc::clone(self);
            self.screen_stream.set_callbacks(
                Arc::new(move || me_m.on_screen_mode_changed(0)),
                Arc::new(move || schedule_memory_trim(1500)),
                Some(Arc::new(move |target, note| {
                    me_t.broadcast(&screen_target_msg(&target, &note));
                })),
            );
            let _ = me_i;
        }
        {
            let me_m = Arc::clone(self);
            self.ext_screen_stream.set_callbacks(
                Arc::new(move || me_m.on_screen_mode_changed(1)),
                Arc::new(move || schedule_memory_trim(1500)),
                None,
            );
        }
        {
            let me = Arc::clone(self);
            audio_mic::set_state_cb(Arc::new(move |st| {
                me.broadcast(&mic_state_msg(&st));
                me.broadcast(&me.drivers_msg());
                me.raise_changed();
            }));
        }
        {
            let me = Arc::clone(self);
            webcam::set_state_callback(Arc::new(move |st| {
                me.on_webcam_state_changed(&st);
            }));
        }
        {
            let me = Arc::clone(self);
            set_busy_check(Some(Arc::new(move || {
                me.screen_stream.has_clients()
                    || me.ext_screen_stream.has_clients()
                    || me.audio_stream.is_running()
                    || audio_mic::is_phone_mic_active()
                    || webcam::is_active()
            })));
        }

        // Clean up idle virtual devices in background
        self.rt_handle.spawn_blocking(|| {
            audio_mic::ensure_idle_hidden();
            display::ensure_idle_clean(true);
        });

        // Endpoint watcher (default output / plug-unplug earphone/BT)
        {
            let me_def = Arc::clone(self);
            let me_top = Arc::clone(self);
            let watcher = AudioEndpointWatcher::start(
                Arc::new(move |id| me_def.on_default_output_changed(id)),
                Arc::new(move || {
                    me_top.outputs_dirty.store(true, Ordering::Release);
                    me_top.kick_mixer_delayed(180);
                }),
            );
            *self.audio_watcher.lock() = Some(watcher);
        }

        // Launch core async loops
        let me1 = Arc::clone(self);
        self.rt_handle.spawn(async move { me1.accept_loop().await });

        let me2 = Arc::clone(self);
        self.rt_handle.spawn(async move { me2.discovery_loop().await });

        let me3 = Arc::clone(self);
        self.rt_handle.spawn(async move { me3.state_loop().await });

        let me4 = Arc::clone(self);
        self.rt_handle.spawn(async move { me4.mixer_loop().await });
    }

    fn enqueue_sound<F: FnOnce() + Send + 'static>(&self, job: F) {
        if let Some(tx) = self.sound_tx.lock().as_ref() {
            let _ = tx.send(Box::new(job));
        }
    }

    fn stream_for(&self, mon: i32) -> &Arc<ScreenStreamer> {
        if mon >= 1 {
            &self.ext_screen_stream
        } else {
            &self.screen_stream
        }
    }

    fn has_authed_clients(&self) -> bool {
        self.clients
            .iter()
            .any(|e| e.value().authed.load(Ordering::Acquire))
    }

    pub fn connected_ids(&self) -> Vec<String> {
        let mut set = HashSet::new();
        let mut out = Vec::new();
        for e in self.clients.iter() {
            if e.value().authed.load(Ordering::Acquire) {
                if let Some(id) = e.value().dev_id() {
                    if set.insert(id.clone()) {
                        out.push(id);
                    }
                }
            }
        }
        out
    }

    pub fn connected_names(&self) -> Vec<String> {
        let mut set = HashSet::new();
        let mut out = Vec::new();
        for e in self.clients.iter() {
            if e.value().authed.load(Ordering::Acquire) {
                let n = e.value().dev_name();
                if set.insert(n.clone()) {
                    out.push(n);
                }
            }
        }
        out
    }

    pub fn stream_summary(&self) -> String {
        let mut parts = Vec::with_capacity(5);
        let sm = self.screen_stream.active_mode();
        if !sm.is_empty() {
            parts.push(sm);
        }
        let em = self.ext_screen_stream.active_mode();
        if !em.is_empty() {
            parts.push(format!("Display #2 {}", em));
        }
        let gm = self.gamepad.active_mode_label();
        if !gm.is_empty() {
            parts.push(gm);
        }
        let mm = audio_mic::active_mode_label();
        if !mm.is_empty() {
            parts.push(mm);
        }
        let wm = webcam::active_mode_label();
        if !wm.is_empty() {
            parts.push(wm);
        }
        let now = tick_ms();
        let udp_aud = self.clients.iter().any(|e| {
            let c = e.value();
            c.authed.load(Ordering::Acquire)
                && c.audio_want.load(Ordering::Acquire)
                && c.audio_udp_ep.lock().is_some()
                && now - c.audio_udp_last_seen.load(Ordering::Acquire) < 12_000
        });
        let ws_aud = self
            .clients
            .iter()
            .any(|e| e.value().is_audio.load(Ordering::Acquire));
        if udp_aud || ws_aud {
            let opus = self.clients.iter().any(|e| {
                let c = e.value();
                ((c.authed.load(Ordering::Acquire) && c.audio_want.load(Ordering::Acquire))
                    || c.is_audio.load(Ordering::Acquire))
                    && c.audio_opus.load(Ordering::Acquire)
            });
            parts.push(format!(
                "{}{}",
                if opus { "Opus " } else { "PCM " },
                if udp_aud { "UDP" } else { "WS" }
            ));
        }
        parts.join(" · ")
    }

    pub fn notify_drivers_changed(self: &Arc<Self>) {
        let me = Arc::clone(self);
        self.rt_handle.spawn_blocking(move || {
            me.broadcast(&me.drivers_msg());
            me.raise_changed();
        });
    }

    pub fn shutdown_virtual_devices_before_driver_change(&self) {
        display::deactivate(true);
        audio_mic::shutdown();
        webcam::shutdown();
    }

    pub fn push_handoff_to_phones(self: &Arc<Self>) {
        if !self.has_authed_clients() {
            return;
        }
        let me = Arc::clone(self);
        self.rt_handle.spawn(async move {
            let m = Some(me.media.snapshot().await);
            let ctx = handoff::capture_pc_context(m).await;
            if ctx.kind != "empty" {
                me.broadcast(&handoff_push_msg(&ctx));
            }
        });
    }

    pub fn reset_network(self: &Arc<Self>, kill_clients: bool, force: bool) {
        if self.stopped.load(Ordering::Acquire) {
            return;
        }
        let now = tick_ms();
        let prev = self.last_net_reset_tick.load(Ordering::Acquire);
        if !force && now - prev < 1500 {
            return;
        }
        self.last_net_reset_tick.store(now, Ordering::Release);

        if kill_clients {
            let list: Vec<Arc<Client>> = self.clients.iter().map(|e| Arc::clone(e.value())).collect();
            for c in list {
                self.kill(&c);
            }
        }
        self.net_gen.fetch_add(1, Ordering::AcqRel);
        self.net_wake.notify_waiters();
        self.kick_delayed(200);
    }

    pub fn on_power_resume(self: &Arc<Self>) {
        self.reset_network(true, true);
        let me1 = Arc::clone(self);
        self.rt_handle.spawn(async move {
            tokio::time::sleep(Duration::from_millis(1500)).await;
            if !me1.stopped.load(Ordering::Acquire)
                && me1.ext_owner_client_id.load(Ordering::Acquire) == 0
                && !me1.ext_screen_stream.has_clients()
            {
                let _ = tokio::task::spawn_blocking(|| display::ensure_idle_clean(true)).await;
            }
        });
        let me2 = Arc::clone(self);
        self.rt_handle.spawn(async move {
            tokio::time::sleep(Duration::from_millis(5000)).await;
            if !me2.stopped.load(Ordering::Acquire) && me2.clients.is_empty() {
                me2.reset_network(false, true);
            }
        });
    }

    pub fn on_network_address_changed(self: &Arc<Self>) {
        actions::invalidate_radio_cache();
        let me = Arc::clone(self);
        self.rt_handle.spawn(async move {
            tokio::time::sleep(Duration::from_millis(800)).await;
            if !me.stopped.load(Ordering::Acquire)
                && (!me.tcp_alive.load(Ordering::Acquire) || me.active_udp.lock().is_none())
            {
                me.reset_network(false, false);
            }
        });
    }

    pub fn revoke(self: &Arc<Self>, device_id: &str) {
        let targets: Vec<Arc<Client>> = self
            .clients
            .iter()
            .filter(|e| e.value().dev_id().as_deref() == Some(device_id))
            .map(|e| Arc::clone(e.value()))
            .collect();
        if targets.is_empty() {
            return;
        }
        let me = Arc::clone(self);
        self.rt_handle.spawn(async move {
            let msg = json!({ "t": "unpaired", "reason": "bad_token" });
            for c in &targets {
                c.send_json(&msg);
            }
            tokio::time::sleep(Duration::from_millis(150)).await;
            for c in targets {
                me.kill(&c);
            }
        });
    }

    fn on_default_output_changed(self: &Arc<Self>, new_dev_id: String) {
        audio_mic::guard_default_render(new_dev_id.clone());
        self.audio_stream.notify_output_changed(&new_dev_id);
        self.outputs_dirty.store(true, Ordering::Release);
        self.kick_delayed(120);
        self.kick_mixer_delayed(260);
        self.kick_mixer_delayed(650);
    }

    fn on_screen_mode_changed(&self, mon: i32) {
        let mode = self.stream_for(mon).active_mode();
        if !mode.is_empty() {
            for e in self.clients.iter() {
                let c = e.value();
                if c.is_screen.load(Ordering::Acquire)
                    && c.screen_mon.load(Ordering::Acquire) == mon
                {
                    if let Some(sink) = c.screen_sink.lock().as_ref() {
                        let codec = if sink.use_h264() { "h264" } else { "jpeg" };
                        c.send_json(&json!({ "t": "screen.codec", "codec": codec, "mode": mode }));
                    }
                }
            }
        }
        self.raise_changed();
    }

    fn on_webcam_state_changed(&self, st: &WebcamState) {
        self.broadcast(&json!({
            "t": "webcam.state",
            "active": st.active,
            "available": st.available,
            "codec": st.codec,
            "w": st.width,
            "h": st.height,
            "fps": st.fps,
            "err": st.error,
        }));
        self.broadcast(&self.drivers_msg());
        self.raise_changed();
    }

    fn on_macro_state_changed(self: &Arc<Self>, kind: &str) {
        match kind {
            "output" => {
                let me = Arc::clone(self);
                self.rt_handle.spawn_blocking(move || {
                    me.broadcast(&audio_outputs_msg(None));
                });
                self.kick_delayed(120);
                self.kick_mixer_delayed(260);
                self.kick_mixer_delayed(650);
            }
            "mixer" => {
                self.kick_mixer_delayed(80);
            }
            "audio" => {
                audio::mark_dirty();
                self.kick_delayed(60);
            }
            "sys" => {
                let me = Arc::clone(self);
                self.rt_handle.spawn(async move {
                    if let Ok(s) =
                        tokio::task::spawn_blocking(|| actions::sys_snapshot(true)).await
                    {
                        me.broadcast(&sys_msg(&s));
                    }
                });
            }
            _ => {}
        }
    }

    fn drivers_msg(&self) -> Value {
        let d = drivers::get_status();
        let ext = display::get_snapshot();
        json!({
            "t": "drivers.status",
            "vigem": d.vigem_installed,
            "vdd": d.vdd_installed,
            "vbcable": d.vbcable_installed,
            "vcam": d.vcam_installed,
            "extActive": ext.active,
            "monitors": ext.monitor_count,
            "gamepadActive": self.gamepad.is_active(),
            "gamepadMode": self.gamepad.active_mode_code(),
            "micActive": audio_mic::is_phone_mic_active(),
            "soundToMic": audio_mic::is_sound_to_mic_active(),
            "webcamActive": webcam::is_active(),
        })
    }

    fn broadcast(&self, v: &Value) {
        let Ok(s) = serde_json::to_string(v) else {
            return;
        };
        for e in self.clients.iter() {
            if e.value().authed.load(Ordering::Acquire) {
                e.value().send_text(s.clone());
            }
        }
    }

    fn kick(&self, delay_ms: u64) {
        if delay_ms == 0 {
            self.state_wake.notify_one();
            return;
        }
        let me_wake_stop = self.stopped.load(Ordering::Acquire);
        if me_wake_stop {
            return;
        }
        // Spawn lightweight timer on runtime via Arc if needed — use direct wake helper where Arc is available
        self.state_wake.notify_one();
    }

    fn kick_delayed(self: &Arc<Self>, delay_ms: u64) {
        if delay_ms == 0 {
            self.state_wake.notify_one();
            return;
        }
        let me = Arc::clone(self);
        self.rt_handle.spawn(async move {
            tokio::time::sleep(Duration::from_millis(delay_ms)).await;
            if !me.stopped.load(Ordering::Acquire) {
                me.state_wake.notify_one();
            }
        });
    }

    fn kick_mixer(&self, delay_ms: u64) {
        if delay_ms == 0 {
            self.mixer_wake.notify_one();
            return;
        }
        self.mixer_wake.notify_one();
    }

    fn kick_mixer_delayed(self: &Arc<Self>, delay_ms: u64) {
        if delay_ms == 0 {
            self.mixer_wake.notify_one();
            return;
        }
        let me = Arc::clone(self);
        self.rt_handle.spawn(async move {
            tokio::time::sleep(Duration::from_millis(delay_ms)).await;
            if !me.stopped.load(Ordering::Acquire) {
                me.mixer_wake.notify_one();
            }
        });
    }

    fn kill(self: &Arc<Self>, c: &Arc<Client>) {
        let first = !c.closed.swap(true, Ordering::AcqRel);
        let was_screen = c.is_screen.swap(false, Ordering::AcqRel);
        let screen_mon = c.screen_mon.load(Ordering::Acquire);
        let was_audio = c.is_audio.swap(false, Ordering::AcqRel);
        let was_webcam = c.is_webcam.swap(false, Ordering::AcqRel);
        c.authed.store(false, Ordering::Release);
        c.audio_want.store(false, Ordering::Release);
        c.audio_opus.store(false, Ordering::Release);
        c.audio_udp_ever_ok.store(false, Ordering::Release);
        c.mixer_watch.store(false, Ordering::Release);
        *c.audio_udp_ep.lock() = None;

        if let Some(s) = c.screen_stop.lock().take() {
            s.store(true, Ordering::Release);
        }
        if let Some(sink) = c.screen_sink.lock().take() {
            sink.close();
        }
        if let Some(s) = c.audio_stop.lock().take() {
            s.store(true, Ordering::Release);
        }
        if let Some(sink) = c.audio_sink.lock().take() {
            sink.close();
        }

        if was_screen {
            self.stream_for(screen_mon).unregister(c.id);
            if screen_mon == 1 && display::is_active() && !self.ext_screen_stream.has_clients() {
                self.ext_stream_detached_at
                    .store(tick_ms(), Ordering::Release);
            }
        }
        if was_webcam {
            webcam::stop(Some(c.id));
        }

        let mut closed_gp = false;
        if !was_screen && !was_audio && !was_webcam && self.gamepad.is_owned_by(c.id) {
            self.gamepad_op_gen.fetch_add(1, Ordering::AcqRel);
            closed_gp = self.gamepad.close(Some(c.id));
        }
        if !was_screen
            && !was_audio
            && !was_webcam
            && self.ext_owner_client_id.load(Ordering::Acquire) == c.id
            && display::is_active()
        {
            self.ext_abandoned_at.store(tick_ms(), Ordering::Release);
        }
        if !was_screen && !was_audio && !was_webcam {
            self.file_receiver.abort_all_for_client(c.id);
            let any_authed = self.has_authed_clients();
            audio_mic::on_client_disconnected(c.id as i32, any_authed);
        }
        if c.held_btn_mask.swap(0, Ordering::AcqRel) != 0 {
            input::release_all_held();
        }

        self.clients.remove(&c.id);
        if !was_screen && !was_audio {
            let sid = c.udp_sid.load(Ordering::Acquire);
            if sid != 0 {
                self.udp_clients.remove(&sid);
            }
        }

        let _ = c.tx.try_send(OutboundMsg {
            payload: WsOut::Close,
            done: None,
        });

        if first {
            self.sync_audio_stream();
            if (!was_screen && !was_audio) || closed_gp {
                self.raise_changed();
            }
        }
    }

    // -----------------------------------------------------------------------
    // Self-healing TCP + TLS + WebSocket Accept Loop
    // -----------------------------------------------------------------------

    async fn accept_loop(self: Arc<Self>) {
        while !self.stopped.load(Ordering::Acquire) {
            let gen = self.net_gen.load(Ordering::Acquire);
            let listener = match TcpListener::bind(("0.0.0.0", PORT)).await {
                Ok(l) => l,
                Err(_) => {
                    tokio::time::sleep(Duration::from_millis(600)).await;
                    continue;
                }
            };
            self.tcp_alive.store(true, Ordering::Release);

            loop {
                if self.stopped.load(Ordering::Acquire)
                    || self.net_gen.load(Ordering::Acquire) != gen
                {
                    break;
                }
                tokio::select! {
                    _ = self.net_wake.notified() => {
                        if self.stopped.load(Ordering::Acquire) || self.net_gen.load(Ordering::Acquire) != gen {
                            break;
                        }
                    }
                    acc = listener.accept() => {
                        match acc {
                            Ok((tcp, addr)) => {
                                let me = Arc::clone(&self);
                                tokio::spawn(async move {
                                    me.handle_tcp(tcp, addr).await;
                                });
                            }
                            Err(_) => break,
                        }
                    }
                }
            }
            self.tcp_alive.store(false, Ordering::Release);
            drop(listener);
            if self.stopped.load(Ordering::Acquire) {
                break;
            }
            let delay = if self.net_gen.load(Ordering::Acquire) != gen {
                150
            } else {
                600
            };
            tokio::time::sleep(Duration::from_millis(delay)).await;
        }
    }

    async fn handle_tcp(self: Arc<Self>, tcp: TcpStream, addr: SocketAddr) {
        // Evict oldest inactive client if >= 16 sessions
        while self.clients.len() >= 16 {
            let oldest = self
                .clients
                .iter()
                .min_by_key(|e| e.value().last_ws_seen.load(Ordering::Acquire))
                .map(|e| Arc::clone(e.value()));
            match oldest {
                Some(o) => self.kill(&o),
                None => break,
            }
        }

        let _ = tcp.set_nodelay(true);
        configure_tcp_keepalive(&tcp);
        let ip = addr.ip().to_string();

        let Ok(Ok(tls_stream)) =
            tokio::time::timeout(Duration::from_secs(5), self.tls_acceptor.accept(tcp)).await
        else {
            return;
        };

        let mut ws_cfg = WebSocketConfig::default();
        ws_cfg.max_message_size = Some(8 * 1024 * 1024);
        ws_cfg.max_frame_size = Some(8 * 1024 * 1024);

        let Ok(Ok(ws)) = tokio::time::timeout(
            Duration::from_secs(5),
            tokio_tungstenite::accept_async_with_config(tls_stream, Some(ws_cfg)),
        )
        .await
        else {
            return;
        };

        let (mut ws_sink, mut ws_stream) = ws.split();
        let (tx, mut rx) = mpsc::channel::<OutboundMsg>(96);
        let id = self.next_id.fetch_add(1, Ordering::AcqRel) + 1;
        let client = Client::new(id, ip, tx);
        self.clients.insert(id, Arc::clone(&client));

        // Dedicated outbound writer task with deterministic timeout
        let me_w = Arc::clone(&self);
        let c_w = Arc::clone(&client);
        tokio::spawn(async move {
            while let Some(msg) = rx.recv().await {
                let to_ms = if c_w.is_screen.load(Ordering::Acquire)
                    || c_w.is_audio.load(Ordering::Acquire)
                {
                    3000
                } else {
                    8000
                };
                let ws_msg = match msg.payload {
                    WsOut::Text(s) => Message::Text(s.into()),
                    WsOut::Binary(b) => Message::Binary(b.into()),
                    WsOut::BinaryArc(arc) => Message::Binary((*arc).clone().into()),
                    WsOut::Close => {
                        let _ = tokio::time::timeout(
                            Duration::from_millis(500),
                            ws_sink.send(Message::Close(None)),
                        )
                        .await;
                        break;
                    }
                };
                let ok = matches!(
                    tokio::time::timeout(Duration::from_millis(to_ms), ws_sink.send(ws_msg)).await,
                    Ok(Ok(()))
                );
                if let Some(done) = msg.done {
                    let _ = done.send(());
                }
                if !ok {
                    me_w.kill(&c_w);
                    break;
                }
            }
        });

        // Inbound reader loop
        while let Some(item) = ws_stream.next().await {
            if self.stopped.load(Ordering::Acquire) || client.closed.load(Ordering::Acquire) {
                break;
            }
            let Ok(msg) = item else {
                break;
            };
            client.last_ws_seen.store(tick_ms(), Ordering::Release);
            match msg {
                Message::Close(_) => break,
                Message::Binary(bin) => {
                    let max_len = if client.authed.load(Ordering::Acquire)
                        || client.is_webcam.load(Ordering::Acquire)
                    {
                        8 * 1024 * 1024
                    } else {
                        65536
                    };
                    if bin.len() > max_len {
                        break;
                    }
                    if client.is_webcam.load(Ordering::Acquire) && bin.len() > 12 {
                        webcam::push_packet(client.id, &bin);
                    }
                }
                Message::Text(txt) => {
                    let max_len = if client.authed.load(Ordering::Acquire)
                        || client.is_webcam.load(Ordering::Acquire)
                    {
                        8 * 1024 * 1024
                    } else {
                        65536
                    };
                    if txt.len() > max_len {
                        break;
                    }
                    if let Ok(val) = serde_json::from_str::<Value>(&txt) {
                        self.dispatch(&client, val).await;
                    }
                }
                _ => {}
            }
        }

        self.kill(&client);
    }

    // -----------------------------------------------------------------------
    // Auth & Sub-channel upgrades
    // -----------------------------------------------------------------------

    async fn handle_hello(self: &Arc<Self>, c: &Arc<Client>, r: &Value) {
        let dev = self.cfg.find(j_str(r, "id"));
        let Some(dev) = dev else {
            c.send_json(&json!({ "t": "auth", "ok": false, "reason": "bad_token" }));
            return;
        };
        if !self.cfg.verify(&dev, j_str(r, "token")) {
            c.send_json(&json!({ "t": "auth", "ok": false, "reason": "bad_token" }));
            return;
        }
        self.authorize(c, dev, None).await;
    }

    async fn handle_pair(self: &Arc<Self>, c: &Arc<Client>, r: &Value) {
        let id = j_str(r, "id").unwrap_or("");
        if id.is_empty() || id.len() > 64 {
            self.kill(c);
            return;
        }
        let (ok, retry) = self.pin.check(j_str(r, "pin"));
        if !ok {
            c.send_json(&json!({
                "t": "auth",
                "ok": false,
                "reason": if retry > 0 { "locked" } else { "bad_pin" },
                "retry": retry,
            }));
            return;
        }
        let token = self.cfg.add_device(id, j_str(r, "name"));
        self.pin.regenerate();
        if let Some(dev) = self.cfg.find(Some(id)) {
            self.authorize(c, dev, Some(token)).await;
        }
    }

    async fn authorize(self: &Arc<Self>, c: &Arc<Client>, dev: Device, new_token: Option<String>) {
        // Close stale control sessions for the same device (preserve screen/audio streams)
        let stale: Vec<Arc<Client>> = self
            .clients
            .iter()
            .filter(|e| {
                let o = e.value();
                o.id != c.id
                    && !o.is_screen.load(Ordering::Acquire)
                    && !o.is_audio.load(Ordering::Acquire)
                    && o.dev_id().as_deref() == Some(dev.id.as_str())
            })
            .map(|e| Arc::clone(e.value()))
            .collect();
        for o in stale {
            self.kill(&o);
        }

        *c.device_id.lock() = Some(dev.id.clone());
        *c.name.lock() = dev.name.clone();

        let mut key = [0u8; 16];
        rand::thread_rng().fill_bytes(&mut key);
        let mut sid_bytes = [0u8; 4];
        rand::thread_rng().fill_bytes(&mut sid_bytes);
        let udp_sid = ((u32::from_le_bytes(sid_bytes) & 0x7FFF_FFFF) as i32).max(1);
        let udp_key_b64 = BASE64_STANDARD.encode(key);

        c.udp_sid.store(udp_sid, Ordering::Release);
        *c.udp_key.lock() = Some(key);
        c.last_udp_seq.store(0, Ordering::Release);
        self.udp_clients.insert(udp_sid, Arc::clone(c));
        // Set authed BEFORE sending auth ok to avoid race with immediate audio.stream / UDP
        c.authed.store(true, Ordering::Release);

        let msg = if let Some(tok) = new_token {
            json!({
                "t": "auth", "ok": true, "token": tok,
                "serverId": self.cfg.server_id(), "name": self.cfg.name(),
                "ver": APP_VERSION, "udpSid": udp_sid, "udpKey": udp_key_b64,
            })
        } else {
            json!({
                "t": "auth", "ok": true,
                "serverId": self.cfg.server_id(), "name": self.cfg.name(),
                "ver": APP_VERSION, "udpSid": udp_sid, "udpKey": udp_key_b64,
            })
        };
        c.send_json(&msg);

        let cfg_t = Arc::clone(&self.cfg);
        let dev_id_t = dev.id.clone();
        self.rt_handle
            .spawn_blocking(move || cfg_t.touch(&dev_id_t));

        let me_init = Arc::clone(self);
        let c_init = Arc::clone(c);
        self.rt_handle.spawn(async move {
            me_init.send_initial(&c_init).await;
        });

        self.kick(0);
        self.raise_changed();
    }

    async fn handle_screen_sub(self: &Arc<Self>, c: &Arc<Client>, r: &Value) {
        let dev = self.cfg.find(j_str(r, "id"));
        let Some(dev) = dev else {
            c.send_json(&json!({ "t": "auth", "ok": false, "reason": "bad_token" }));
            return;
        };
        if !self.cfg.verify(&dev, j_str(r, "token")) {
            c.send_json(&json!({ "t": "auth", "ok": false, "reason": "bad_token" }));
            return;
        }
        let mon = if j_i32(r, "mon", 0) >= 1 { 1 } else { 0 };

        let old_screens: Vec<Arc<Client>> = self
            .clients
            .iter()
            .filter(|e| {
                let o = e.value();
                o.id != c.id
                    && o.is_screen.load(Ordering::Acquire)
                    && o.dev_id().as_deref() == Some(dev.id.as_str())
            })
            .map(|e| Arc::clone(e.value()))
            .collect();
        for o in old_screens {
            self.kill(&o);
        }

        *c.device_id.lock() = Some(dev.id.clone());
        *c.name.lock() = dev.name.clone();
        c.screen_mon.store(mon, Ordering::Release);
        c.is_screen.store(true, Ordering::Release);
        if mon == 1 {
            self.ext_stream_detached_at.store(0, Ordering::Release);
        }

        let want_h264 = r
            .get("codecs")
            .and_then(|v| v.as_array())
            .map(|arr| {
                arr.iter()
                    .any(|e| e.as_str().map(|s| s.eq_ignore_ascii_case("h264")).unwrap_or(false))
            })
            .unwrap_or(false);

        let streamer = Arc::clone(self.stream_for(mon));
        let try_h264 = streamer.can_try_h264(want_h264);
        c.send_json(&json!({
            "t": "screen.ok",
            "codec": if try_h264 { "h264" } else { "jpeg" },
            "mode": streamer.active_mode(),
            "mon": mon,
        }));
        if c.closed.load(Ordering::Acquire) {
            return;
        }

        let c_fb = Arc::clone(c);
        let (sink, actual_h264) = streamer.register(
            c.id,
            try_h264,
            Some(Arc::new(move || {
                c_fb.send_json(&json!({ "t": "screen.codec", "codec": "jpeg", "mode": "JPEG" }));
            })),
        );
        *c.screen_sink.lock() = Some(Arc::clone(&sink));
        if try_h264 && !actual_h264 {
            c.send_json(&json!({ "t": "screen.codec", "codec": "jpeg", "mode": "JPEG" }));
        }

        let stop = Arc::new(AtomicBool::new(false));
        *c.screen_stop.lock() = Some(Arc::clone(&stop));
        if c.closed.load(Ordering::Acquire) {
            c.screen_sink.lock().take();
            streamer.unregister(c.id);
            stop.store(true, Ordering::Release);
            return;
        }

        let me = Arc::clone(self);
        let c_s = Arc::clone(c);
        self.rt_handle.spawn(async move {
            while !stop.load(Ordering::Acquire)
                && !me.stopped.load(Ordering::Acquire)
                && !c_s.closed.load(Ordering::Acquire)
            {
                let Some(frame) = sink.wait_frame().await else {
                    break;
                };
                if stop.load(Ordering::Acquire) || c_s.closed.load(Ordering::Acquire) {
                    break;
                }
                let sw = Instant::now();
                let (dtx, drx) = oneshot::channel();
                if c_s
                    .tx
                    .send(OutboundMsg {
                        payload: WsOut::BinaryArc(frame),
                        done: Some(dtx),
                    })
                    .await
                    .is_err()
                {
                    me.kill(&c_s);
                    break;
                }
                if drx.await.is_err() {
                    me.kill(&c_s);
                    break;
                }
                streamer.report_send_time(sw.elapsed().as_millis() as i64);
            }
            streamer.unregister(c_s.id);
        });
    }

    async fn handle_audio_sub(self: &Arc<Self>, c: &Arc<Client>, r: &Value) {
        let dev = self.cfg.find(j_str(r, "id"));
        let Some(dev) = dev else {
            c.send_json(&json!({ "t": "auth", "ok": false, "reason": "bad_token" }));
            return;
        };
        if !self.cfg.verify(&dev, j_str(r, "token")) {
            c.send_json(&json!({ "t": "auth", "ok": false, "reason": "bad_token" }));
            return;
        }

        let old_aud: Vec<Arc<Client>> = self
            .clients
            .iter()
            .filter(|e| {
                let o = e.value();
                o.id != c.id
                    && o.is_audio.load(Ordering::Acquire)
                    && o.dev_id().as_deref() == Some(dev.id.as_str())
            })
            .map(|e| Arc::clone(e.value()))
            .collect();
        for o in old_aud {
            self.kill(&o);
        }

        *c.device_id.lock() = Some(dev.id.clone());
        *c.name.lock() = dev.name.clone();
        c.audio_sid.store(j_i32(r, "sid", 0), Ordering::Release);
        let opus = j_str(r, "codec")
            .map(|s| s.eq_ignore_ascii_case("opus"))
            .unwrap_or(false);
        c.audio_opus.store(opus, Ordering::Release);
        c.is_audio.store(true, Ordering::Release);
        c.send_json(&json!({ "t": "audio.ok", "codec": if opus { "opus" } else { "pcm" } }));
        if c.closed.load(Ordering::Acquire) {
            return;
        }

        let sink = AudioSink::new();
        let stop = Arc::new(AtomicBool::new(false));
        *c.audio_sink.lock() = Some(Arc::clone(&sink));
        *c.audio_stop.lock() = Some(Arc::clone(&stop));
        if c.closed.load(Ordering::Acquire) {
            sink.close();
            stop.store(true, Ordering::Release);
            return;
        }

        self.sync_audio_stream();

        let me = Arc::clone(self);
        let c_a = Arc::clone(c);
        self.rt_handle.spawn(async move {
            while !stop.load(Ordering::Acquire)
                && !me.stopped.load(Ordering::Acquire)
                && !c_a.closed.load(Ordering::Acquire)
            {
                let Some(pkt) = sink.wait_packet().await else {
                    break;
                };
                if stop.load(Ordering::Acquire) || c_a.closed.load(Ordering::Acquire) {
                    break;
                }
                if c_a
                    .tx
                    .send(OutboundMsg {
                        payload: WsOut::Binary(pkt),
                        done: None,
                    })
                    .await
                    .is_err()
                {
                    me.kill(&c_a);
                    break;
                }
            }
            if let Some(s) = c_a.audio_sink.lock().take() {
                s.close();
            }
            me.sync_audio_stream();
        });
    }

    async fn handle_webcam_sub(self: &Arc<Self>, c: &Arc<Client>, r: &Value) {
        let dev = self.cfg.find(j_str(r, "id"));
        let Some(dev) = dev else {
            c.send_json(&json!({ "t": "auth", "ok": false, "reason": "bad_token" }));
            return;
        };
        if !self.cfg.verify(&dev, j_str(r, "token")) {
            c.send_json(&json!({ "t": "auth", "ok": false, "reason": "bad_token" }));
            return;
        }
        let old_wc: Vec<Arc<Client>> = self
            .clients
            .iter()
            .filter(|e| e.value().id != c.id && e.value().is_webcam.load(Ordering::Acquire))
            .map(|e| Arc::clone(e.value()))
            .collect();
        for o in old_wc {
            self.kill(&o);
        }

        *c.device_id.lock() = Some(dev.id.clone());
        *c.name.lock() = dev.name.clone();
        c.is_webcam.store(true, Ordering::Release);

        let w = j_i32(r, "w", 1920);
        let h = j_i32(r, "h", 1080);
        let cid = c.id;
        let st = tokio::task::spawn_blocking(move || webcam::start(cid, w, h))
            .await
            .unwrap_or_else(|_| webcam::get_state("Failed to start webcam"));
        c.send_json(&json!({
            "t": "webcam.ok",
            "ok": st.active,
            "available": st.available,
            "err": st.error,
        }));
        if !st.active {
            self.kill(c);
        }
    }

    // -----------------------------------------------------------------------
    // Full 63-Command JSON Dispatcher
    // -----------------------------------------------------------------------

    async fn dispatch(self: &Arc<Self>, c: &Arc<Client>, r: Value) {
        let t = j_str(&r, "t").unwrap_or("");

        if c.is_screen.load(Ordering::Acquire) || c.is_audio.load(Ordering::Acquire) {
            let streamer = Arc::clone(self.stream_for(c.screen_mon.load(Ordering::Acquire)));
            if t == "ping" {
                c.send_json(&json!({ "t": "pong" }));
            } else if t == "s.ack" && c.is_screen.load(Ordering::Acquire) {
                if let Some(sink) = c.screen_sink.lock().clone() {
                    if let Some(sv) = r.get("s") {
                        let seq = sv
                            .as_u64()
                            .map(|u| u as u32)
                            .or_else(|| sv.as_i64().map(|i| i.max(0) as u32));
                        if let Some(seq) = seq {
                            let rtt = sink.ack(seq);
                            if rtt > 0 {
                                streamer.report_ack_rtt(rtt);
                            }
                        }
                    }
                }
            } else if t == "s.idr" && c.is_screen.load(Ordering::Acquire) {
                streamer.request_key_frame(Some(c.id));
            } else if t == "s.fallback" && c.is_screen.load(Ordering::Acquire) {
                if j_str(&r, "codec")
                    .map(|s| s.eq_ignore_ascii_case("jpeg"))
                    .unwrap_or(false)
                {
                    streamer.switch_sink_to_jpeg(c.id);
                }
            } else if t == "stream.mode" && c.is_screen.load(Ordering::Acquire) {
                streamer.set_stream_mode(j_str(&r, "mode"));
            }
            return;
        }

        if c.is_webcam.load(Ordering::Acquire) {
            if t == "ping" {
                c.send_json(&json!({ "t": "pong" }));
            } else if t == "webcam.stop" {
                let cid = c.id;
                let _ = tokio::task::spawn_blocking(move || webcam::stop(Some(cid))).await;
            }
            return;
        }

        if !c.authed.load(Ordering::Acquire) {
            match t {
                "hello" => self.handle_hello(c, &r).await,
                "pair" => self.handle_pair(c, &r).await,
                "screen.sub" => self.handle_screen_sub(c, &r).await,
                "audio.sub" => self.handle_audio_sub(c, &r).await,
                "webcam.sub" => self.handle_webcam_sub(c, &r).await,
                _ => self.kill(c),
            }
            return;
        }

        match t {
            "ping" => c.send_json(&json!({ "t": "pong" })),
            "stream.mode" => {
                let m = j_str(&r, "mode");
                self.screen_stream.set_stream_mode(m);
                self.ext_screen_stream.set_stream_mode(m);
            }
            "drivers.status" => {
                let me = Arc::clone(self);
                let cl = Arc::clone(c);
                self.rt_handle.spawn_blocking(move || {
                    cl.send_json(&me.drivers_msg());
                });
            }

            // ---- Gamepad ----
            "gamepad.open" => {
                let prefer_xbox = r.get("xbox").and_then(|v| v.as_bool()).unwrap_or(true);
                let kb_rmb = j_bool(&r, "kbRmb");
                let my_gen = self.gamepad_op_gen.fetch_add(1, Ordering::AcqRel) + 1;
                let me = Arc::clone(self);
                let cl = Arc::clone(c);
                self.rt_handle.spawn_blocking(move || {
                    let me_r = Arc::clone(&me);
                    let (ok, mode, slot, warn) = me.gamepad.open(
                        cl.id,
                        prefer_xbox,
                        kb_rmb,
                        Arc::new(move |cid, lo, hi| {
                            if let Some(target) = me_r.clients.get(&cid) {
                                if target.value().authed.load(Ordering::Acquire) {
                                    target.value().send_json(&json!({
                                        "t": "gamepad.rumble",
                                        "lo": lo as i32,
                                        "hi": hi as i32,
                                    }));
                                }
                            }
                        }),
                    );
                    if me.gamepad_op_gen.load(Ordering::Acquire) != my_gen
                        || cl.closed.load(Ordering::Acquire)
                    {
                        me.gamepad.close(Some(cl.id));
                        return;
                    }
                    cl.send_json(&json!({
                        "t": "gamepad.ok",
                        "active": ok,
                        "mode": mode,
                        "slot": slot,
                        "warn": warn,
                    }));
                    me.broadcast(&me.drivers_msg());
                    me.raise_changed();
                });
            }
            "gamepad.config" => {
                self.gamepad.set_kb_options(c.id, j_bool(&r, "kbRmb"));
            }
            "gamepad.close" => {
                self.gamepad_op_gen.fetch_add(1, Ordering::AcqRel);
                self.gamepad.close(Some(c.id));
                c.send_json(&json!({
                    "t": "gamepad.ok", "active": false, "mode": "", "slot": -1, "warn": ""
                }));
                self.broadcast(&self.drivers_msg());
                self.raise_changed();
            }
            "gamepad.state" => {
                c.last_input_seen.store(tick_ms(), Ordering::Release);
                let btn = j_i32(&r, "b", 0).clamp(0, 65535) as u16;
                let lx = j_i32(&r, "lx", 0).clamp(-32768, 32767) as i16;
                let ly = j_i32(&r, "ly", 0).clamp(-32768, 32767) as i16;
                let rx = j_i32(&r, "rx", 0).clamp(-32768, 32767) as i16;
                let ry = j_i32(&r, "ry", 0).clamp(-32768, 32767) as i16;
                let lt = j_i32(&r, "lt", 0).clamp(0, 255) as u8;
                let rt = j_i32(&r, "rt", 0).clamp(0, 255) as u8;
                self.gamepad.update(c.id, btn, lx, ly, rx, ry, lt, rt);
            }

            // ---- External Display ----
            "ext.start" => {
                let w = j_i32(&r, "w", 1800);
                let h = j_i32(&r, "h", 810);
                let side = j_str(&r, "side").unwrap_or("right").to_string();
                let port = j_bool(&r, "portrait");
                self.ext_owner_client_id.store(c.id, Ordering::Release);
                self.ext_abandoned_at.store(0, Ordering::Release);
                self.ext_stream_detached_at.store(0, Ordering::Release);
                let me = Arc::clone(self);
                let cl = Arc::clone(c);
                self.rt_handle.spawn_blocking(move || {
                    let snap = display::activate(w, h, &side, port);
                    if me.ext_owner_client_id.load(Ordering::Acquire) != cl.id {
                        if snap.active {
                            display::deactivate(true);
                        }
                        return;
                    }
                    if snap.active {
                        me.ext_screen_stream.request_rebuild();
                    }
                    cl.send_json(&ext_msg(&snap));
                    me.broadcast(&me.drivers_msg());
                    me.raise_changed();
                });
            }
            "ext.config" => {
                let w = j_i32(&r, "w", 1800);
                let h = j_i32(&r, "h", 810);
                let side = j_str(&r, "side").unwrap_or("right").to_string();
                let port = j_bool(&r, "portrait");
                self.ext_owner_client_id.store(c.id, Ordering::Release);
                self.ext_abandoned_at.store(0, Ordering::Release);
                self.ext_stream_detached_at.store(0, Ordering::Release);
                let me = Arc::clone(self);
                let cl = Arc::clone(c);
                self.rt_handle.spawn_blocking(move || {
                    let snap = display::configure(w, h, &side, port);
                    if snap.active {
                        me.ext_screen_stream.request_rebuild();
                    }
                    cl.send_json(&ext_msg(&snap));
                });
            }
            "ext.stop" => {
                self.ext_owner_client_id.store(0, Ordering::Release);
                self.ext_abandoned_at.store(0, Ordering::Release);
                self.ext_stream_detached_at.store(0, Ordering::Release);
                let me = Arc::clone(self);
                let cl = Arc::clone(c);
                self.rt_handle.spawn(async move {
                    let ext_screens: Vec<Arc<Client>> = me
                        .clients
                        .iter()
                        .filter(|e| {
                            e.value().is_screen.load(Ordering::Acquire)
                                && e.value().screen_mon.load(Ordering::Acquire) == 1
                        })
                        .map(|e| Arc::clone(e.value()))
                        .collect();
                    for sc in ext_screens {
                        me.kill(&sc);
                    }
                    tokio::time::sleep(Duration::from_millis(120)).await;
                    let snap = tokio::task::spawn_blocking(|| display::deactivate(true))
                        .await
                        .unwrap_or_else(|_| display::get_snapshot());
                    cl.send_json(&ext_msg(&snap));
                    me.broadcast(&me.drivers_msg());
                    me.raise_changed();
                });
            }

            // ---- Media & Volume ----
            "media.cmd" => {
                let a = j_str(&r, "a").unwrap_or("playpause").to_string();
                let me = Arc::clone(self);
                self.rt_handle.spawn(async move {
                    me.media.cmd(&a).await;
                    me.media.mark_dirty();
                    me.kick_delayed(180);
                });
            }
            "media.seek" => {
                let pos = j_f64(&r, "pos", 0.0);
                let me = Arc::clone(self);
                self.rt_handle.spawn(async move {
                    me.media.seek(pos).await;
                    me.media.mark_dirty();
                    me.kick_delayed(220);
                });
            }
            "media.session" => {
                self.media.select_session(j_str(&r, "id"));
                self.media.mark_dirty();
                self.kick(0);
            }
            "audio.outputs" => {
                let cl = Arc::clone(c);
                self.rt_handle.spawn_blocking(move || {
                    cl.send_json(&audio_outputs_msg(None));
                });
            }
            "audio.output.set" => {
                let oid = j_str(&r, "id").unwrap_or("").to_string();
                let me = Arc::clone(self);
                let cl = Arc::clone(c);
                self.rt_handle.spawn_blocking(move || {
                    let (ok, err) = audio::set_default_output(&oid);
                    if !ok {
                        if let Some(e) = err {
                            cl.send_json(&json!({ "t": "err", "msg": e }));
                        }
                    }
                    me.broadcast(&audio_outputs_msg(None));
                    if !ok {
                        me.kick_delayed(120);
                    }
                });
            }
            "mouse.pos" => {
                let (mx, my) = input::get_cursor_permille();
                c.send_json(&json!({ "t": "mouse.pos", "x": mx, "y": my }));
            }
            "windows.list" => {
                let cl = Arc::clone(c);
                self.rt_handle.spawn_blocking(move || {
                    let items: Vec<Value> = actions::list_open_windows()
                        .into_iter()
                        .map(|x| json!({ "proc": x.proc, "title": x.title }))
                        .collect();
                    cl.send_json(&json!({ "t": "windows.list", "items": items }));
                });
            }
            "peek.list" => {
                let cl = Arc::clone(c);
                self.rt_handle.spawn_blocking(move || {
                    let items: Vec<Value> = actions::list_peek_windows()
                        .into_iter()
                        .map(|x| {
                            json!({
                                "hwnd": x.hwnd, "proc": x.proc, "title": x.title,
                                "w": x.w, "h": x.h, "min": x.min, "active": x.active
                            })
                        })
                        .collect();
                    cl.send_json(&json!({ "t": "peek.list", "items": items }));
                });
            }
            "screen.target" => {
                let kind = j_str(&r, "kind").unwrap_or("full").to_string();
                let hwnd = j_i64(&r, "hwnd", 0);
                let cx = j_f64(&r, "x", 0.0);
                let cy = j_f64(&r, "y", 0.0);
                let cw = j_f64(&r, "w", 1.0);
                let ch = j_f64(&r, "h", 1.0);
                let me = Arc::clone(self);
                let cl = Arc::clone(c);
                self.rt_handle.spawn_blocking(move || {
                    let (applied, err) = me
                        .screen_stream
                        .set_target(Some(&kind), hwnd, cx, cy, cw, ch);
                    if !err.is_empty() {
                        cl.send_json(&json!({ "t": "err", "msg": err }));
                        cl.send_json(&screen_target_msg(&applied, ""));
                    }
                });
            }
            "window.restore" => {
                let hwnd = j_i64(&r, "hwnd", 0);
                if hwnd != 0 {
                    let me = Arc::clone(self);
                    self.rt_handle.spawn_blocking(move || {
                        actions::restore_window(HWND(hwnd as isize as *mut _));
                        me.kick_delayed(80);
                    });
                }
            }
            "live.watch" => {
                let on = j_bool(&r, "on");
                c.live_watch.store(on, Ordering::Release);
                if on {
                    c.sent_live_icons.lock().clear();
                    c.live_needs_initial.store(true, Ordering::Release);
                    self.kick(0);
                } else {
                    c.live_needs_initial.store(false, Ordering::Release);
                }
            }
            "win.focus" => {
                let hwnd = j_i64(&r, "hwnd", 0);
                if hwnd != 0 {
                    let me = Arc::clone(self);
                    self.rt_handle.spawn_blocking(move || {
                        actions::restore_window(HWND(hwnd as isize as *mut _));
                        me.kick_delayed(80);
                        me.kick_delayed(260);
                    });
                }
            }
            "win.act" => {
                let hwnd = j_i64(&r, "hwnd", 0);
                let act = j_str(&r, "act").unwrap_or("focus").to_ascii_lowercase();
                if hwnd != 0 {
                    let me = Arc::clone(self);
                    self.rt_handle.spawn_blocking(move || {
                        let ptr = HWND(hwnd as isize as *mut _);
                        match act.as_str() {
                            "min" => {
                                actions::minimize_window(ptr);
                            }
                            "close" => {
                                actions::close_window(ptr);
                            }
                            _ => {
                                actions::restore_window(ptr);
                            }
                        }
                        me.kick_delayed(120);
                        me.kick_delayed(420);
                    });
                }
            }
            "vol.set" => audio::queue_volume(j_i32(&r, "v", 0)),
            "vol.step" => audio::queue_step(j_i32(&r, "d", 0)),
            "vol.mute" => {
                let me = Arc::clone(self);
                self.rt_handle.spawn_blocking(move || {
                    audio::toggle_mute();
                    me.kick(0);
                });
            }
            "mic.toggle" => {
                let me = Arc::clone(self);
                let cl = Arc::clone(c);
                self.rt_handle.spawn_blocking(move || {
                    if !audio::toggle_mic() {
                        cl.send_json(&json!({ "t": "err", "msg": "No active microphone found on PC" }));
                    }
                    me.kick(0);
                });
            }

            // ---- Mixer & Phone Speaker ----
            "mixer.get" => {
                let cl = Arc::clone(c);
                self.rt_handle.spawn_blocking(move || {
                    cl.send_json(&mixer_msg(None));
                });
            }
            "mixer.watch" => {
                let on = j_bool(&r, "on");
                c.mixer_watch.store(on, Ordering::Release);
                if on {
                    c.mixer_needs_initial.store(true, Ordering::Release);
                    self.outputs_dirty.store(true, Ordering::Release);
                    self.kick_mixer(0);
                } else {
                    c.mixer_needs_initial.store(false, Ordering::Release);
                }
            }
            "mixer.set" => {
                let pid = j_i32(&r, "pid", 0);
                let app_name = j_str(&r, "name");
                let dev_id = j_str(&r, "devId");
                let v = r
                    .get("v")
                    .and_then(|x| x.as_f64())
                    .map(|f| f.round() as i32);
                let m = r.get("m").and_then(|x| x.as_bool());
                audio::queue_app(
                    pid,
                    app_name.map(|s| s.to_string()),
                    dev_id.map(|s| s.to_string()),
                    v,
                    m,
                );
            }
            "audio.stream" => {
                let on = j_bool(&r, "on");
                let now = tick_ms();
                if r.get("codec").is_some() {
                    let opus = j_str(&r, "codec")
                        .map(|s| s.eq_ignore_ascii_case("opus"))
                        .unwrap_or(false);
                    c.audio_opus.store(opus, Ordering::Release);
                }
                c.audio_want.store(on, Ordering::Release);
                if on {
                    c.audio_want_at.store(now, Ordering::Release);
                } else {
                    *c.audio_udp_ep.lock() = None;
                    c.audio_udp_ever_ok.store(false, Ordering::Release);
                    if let Some(did) = c.dev_id() {
                        let audio_subs: Vec<Arc<Client>> = self
                            .clients
                            .iter()
                            .filter(|e| {
                                e.value().is_audio.load(Ordering::Acquire)
                                    && e.value().dev_id().as_deref() == Some(did.as_str())
                            })
                            .map(|e| Arc::clone(e.value()))
                            .collect();
                        for a in audio_subs {
                            self.kill(&a);
                        }
                    }
                }
                self.sync_audio_stream();
                let udp_alive = c.audio_udp_ep.lock().is_some()
                    && now - c.audio_udp_last_seen.load(Ordering::Acquire) < 12_000;
                let ws_alive = c.dev_id().map(|did| {
                    self.clients.iter().any(|e| {
                        e.value().is_audio.load(Ordering::Acquire)
                            && e.value().dev_id().as_deref() == Some(did.as_str())
                    })
                }).unwrap_or(false);
                let mode = if !on {
                    ""
                } else if udp_alive {
                    "udp"
                } else if ws_alive {
                    "ws"
                } else {
                    ""
                };
                c.send_json(&json!({ "t": "audio.stream", "on": on, "mode": mode }));
            }

            // ---- Launcher ----
            "apps.list" => {
                let force = j_bool(&r, "force");
                let cl = Arc::clone(c);
                self.rt_handle.spawn_blocking(move || {
                    let items: Vec<Value> = actions::launcher_scan(force)
                        .into_iter()
                        .map(|a| json!({ "id": a.id, "name": a.name, "icon": a.icon }))
                        .collect();
                    cl.send_json(&json!({ "t": "apps", "items": items }));
                });
            }
            "app.launch" => {
                let id = j_str(&r, "id").unwrap_or("").to_string();
                let me = Arc::clone(self);
                self.rt_handle.spawn_blocking(move || {
                    actions::launcher_launch(&id);
                    me.kick_delayed(500);
                });
            }

            // ---- Keyboard & Mouse ----
            "key.combo" => {
                c.last_input_seen.store(tick_ms(), Ordering::Release);
                let mods = j_str_list(&r, "mods");
                let key = j_str(&r, "key").unwrap_or("").to_string();
                let me = Arc::clone(self);
                input::enqueue_combo(
                    mods,
                    key,
                    Some(Box::new(move || me.kick_delayed(150))),
                );
            }
            "key.text" => {
                c.last_input_seen.store(tick_ms(), Ordering::Release);
                input::enqueue_type(j_i32(&r, "del", 0), j_str(&r, "ins").unwrap_or("").to_string());
            }
            "mouse.move" => {
                c.last_input_seen.store(tick_ms(), Ordering::Release);
                let lin = j_bool(&r, "lin");
                let (dx, dy) = if r.get("dx4").is_some() || r.get("dy4").is_some() {
                    (j_i32(&r, "dx4", 0) as f64 / 4.0, j_i32(&r, "dy4", 0) as f64 / 4.0)
                } else {
                    (j_i32(&r, "dx", 0) as f64, j_i32(&r, "dy", 0) as f64)
                };
                if lin {
                    input::move_linear(dx, dy);
                } else {
                    input::move_smooth(dx, dy);
                }
            }
            "mouse.btn" => {
                c.last_input_seen.store(tick_ms(), Ordering::Release);
                let b = j_str(&r, "b").unwrap_or("left");
                let s = j_str(&r, "s").unwrap_or("click");
                let bit = match b {
                    "right" => 2,
                    "middle" => 4,
                    _ => 1,
                };
                if s == "down" {
                    c.held_btn_mask.fetch_or(bit, Ordering::AcqRel);
                } else {
                    c.held_btn_mask.fetch_and(!bit, Ordering::AcqRel);
                }
                input::button(b, s);
            }
            "mouse.scroll" => {
                c.last_input_seen.store(tick_ms(), Ordering::Release);
                input::scroll(j_i32(&r, "dx", 0), j_i32(&r, "dy", 0));
            }
            "mouse.abs" => {
                c.last_input_seen.store(tick_ms(), Ordering::Release);
                let nx = j_f64(&r, "x", 0.0);
                let ny = j_f64(&r, "y", 0.0);
                let act = j_str(&r, "a").unwrap_or("move");
                let mon = j_i32(&r, "mon", 0);
                match act {
                    "down" => {
                        c.held_btn_mask.fetch_or(1, Ordering::AcqRel);
                    }
                    "up" | "click" => {
                        c.held_btn_mask.fetch_and(!1, Ordering::AcqRel);
                    }
                    "rclick" => {
                        c.held_btn_mask.fetch_and(!2, Ordering::AcqRel);
                    }
                    _ => {}
                }
                if mon == 0 {
                    let (bounds, focus_hwnd) = self.screen_stream.try_get_direct_touch_target();
                    if !focus_hwnd.is_invalid()
                        && matches!(act, "click" | "dclick" | "rclick" | "mclick" | "down")
                    {
                        actions::bring_to_front(focus_hwnd);
                    }
                    input::move_abs_in_rect(bounds, nx, ny, act);
                } else {
                    input::move_abs(nx, ny, act, mon);
                }
            }

            // ---- System, Power, & Macros ----
            "sys.get" => {
                let cl = Arc::clone(c);
                self.rt_handle.spawn_blocking(move || {
                    cl.send_json(&sys_msg(&actions::sys_snapshot(true)));
                });
            }
            "pc.wifi" => {
                let me = Arc::clone(self);
                let cl = Arc::clone(c);
                self.rt_handle.spawn_blocking(move || {
                    let (ok, err) = actions::toggle_wifi();
                    if !ok {
                        if let Some(e) = err {
                            cl.send_json(&json!({ "t": "err", "msg": e }));
                        }
                    }
                    me.broadcast(&sys_msg(&actions::sys_snapshot(true)));
                });
            }
            "pc.bt" => {
                let me = Arc::clone(self);
                let cl = Arc::clone(c);
                self.rt_handle.spawn_blocking(move || {
                    let (ok, err) = actions::toggle_bluetooth();
                    if !ok {
                        if let Some(e) = err {
                            cl.send_json(&json!({ "t": "err", "msg": e }));
                        }
                    }
                    me.broadcast(&sys_msg(&actions::sys_snapshot(true)));
                });
            }
            "pc.brightness" => actions::queue_brightness(j_i32(&r, "v", 50)),
            "pc.power" => {
                let a = j_str(&r, "a").unwrap_or("").to_string();
                self.rt_handle.spawn_blocking(move || actions::power_do(&a));
            }
            "pc.timer" => {
                let a = j_str(&r, "a").unwrap_or("").to_string();
                let min = j_i32(&r, "min", 0);
                let me = Arc::clone(self);
                actions::power_timer_schedule(
                    &a,
                    min,
                    Some(Arc::new(move || {
                        let me2 = Arc::clone(&me);
                        me.rt_handle.spawn_blocking(move || {
                            me2.broadcast(&sys_msg(&actions::sys_snapshot(false)));
                        });
                    })),
                );
            }
            "macro.run" => {
                if let Some(steps) = r.get("steps").and_then(|v| v.as_array()) {
                    let steps_vec = steps.clone();
                    let mid = j_str(&r, "id").unwrap_or("").to_string();
                    let mname = j_str(&r, "name").unwrap_or("Macro").to_string();
                    let mrep = j_i32(&r, "repeat", 1);
                    let mdelay = j_i32(&r, "stepDelay", 100);
                    let has_sound = steps_vec.iter().any(|s| j_str(s, "k") == Some("sound"));

                    let me_p = Arc::clone(self);
                    let on_prog: Arc<dyn Fn(MacroState) + Send + Sync> =
                        Arc::new(move |st| me_p.broadcast(&macro_msg(&st)));
                    let cl_e = Arc::clone(c);
                    let on_err: Arc<dyn Fn(String) + Send + Sync> =
                        Arc::new(move |msg| cl_e.send_json(&json!({ "t": "err", "msg": msg })));

                    if has_sound {
                        let run_gen = self.macros.cancel_gen();
                        let macros = Arc::clone(&self.macros);
                        self.enqueue_sound(move || {
                            if macros.cancel_gen() != run_gen {
                                return;
                            }
                            macros.run(mid, mname, steps_vec, mrep, mdelay, on_prog, on_err);
                        });
                    } else {
                        self.macros
                            .run(mid, mname, steps_vec, mrep, mdelay, on_prog, on_err);
                    }
                }
            }
            "macro.cancel" => {
                self.macros.cancel();
                audio::soundboard_stop_all();
                self.broadcast(&macro_msg(&MacroState {
                    running: false,
                    id: String::new(),
                    name: String::new(),
                    step: 0,
                    total_steps: 0,
                    r#loop: 0,
                    total_loops: 0,
                    label: String::new(),
                }));
            }

            // ---- Soundboard ----
            "sound.upload" => {
                let sid = j_str(&r, "id").unwrap_or("").to_string();
                let ext = j_str(&r, "ext").unwrap_or("mp3").to_string();
                let b64 = j_str(&r, "data").unwrap_or("").to_string();
                let cl = Arc::clone(c);
                self.enqueue_sound(move || {
                    let (ok, err) = audio::soundboard_save(&sid, &ext, &b64);
                    if ok {
                        cl.send_json(&json!({ "t": "sound.saved", "id": sid }));
                    } else {
                        let msg = err.unwrap_or_else(|| "Failed to save sound".to_string());
                        cl.send_json(&json!({ "t": "sound.err", "id": sid, "msg": msg }));
                        cl.send_json(&json!({ "t": "err", "msg": msg }));
                    }
                });
            }
            "sound.play" => {
                let sid = j_str(&r, "id").unwrap_or("").to_string();
                let vol = j_i32(&r, "vol", 100);
                let sname = j_str(&r, "name").map(|s| s.to_string());
                let cl = Arc::clone(c);
                self.enqueue_sound(move || {
                    let (ok, err, _) = audio::soundboard_play(&sid, vol, sname.as_deref());
                    if !ok {
                        if let Some(e) = err {
                            cl.send_json(&json!({ "t": "err", "msg": e }));
                        }
                    }
                });
            }
            "sound.stop" => audio::soundboard_stop_all(),

            // ---- Wireless Pro Mic ----
            "mic.stream" => {
                let on = j_bool(&r, "on");
                let auto_def = r.get("autoDefault").and_then(|v| v.as_bool()).unwrap_or(true);
                let s2m = j_bool(&r, "soundToMic");
                let cid = c.id as i32;
                let cl = Arc::clone(c);
                self.rt_handle.spawn_blocking(move || {
                    let st = if on {
                        audio_mic::start_phone_mic(cid, auto_def, s2m)
                    } else {
                        audio_mic::stop_phone_mic(cid);
                        audio_mic::get_state("")
                    };
                    cl.send_json(&mic_state_msg(&st));
                });
            }
            "mic.config" => {
                let auto_def = r.get("autoDefault").and_then(|v| v.as_bool()).unwrap_or(true);
                let s2m = j_bool(&r, "soundToMic");
                let cid = c.id as i32;
                self.rt_handle.spawn_blocking(move || {
                    audio_mic::update_config(cid, auto_def, s2m);
                });
            }
            "mic.sound_route" => {
                let to_mic = j_bool(&r, "toMic");
                let cl = Arc::clone(c);
                self.rt_handle.spawn_blocking(move || {
                    let st = audio_mic::set_sound_to_mic(to_mic);
                    cl.send_json(&mic_state_msg(&st));
                });
            }
            "mic.opus" => {
                let seq = r
                    .get("seq")
                    .and_then(|v| v.as_u64().or_else(|| v.as_i64().map(|i| i.max(0) as u64)))
                    .unwrap_or(0) as u32;
                let muted = j_bool(&r, "muted");
                let b64 = j_str(&r, "data").unwrap_or("");
                if muted || b64.is_empty() {
                    audio_mic::push_voice_opus(c.id as i32, seq, &[], true, "ws", None);
                } else if let Ok(raw) = BASE64_STANDARD.decode(b64) {
                    audio_mic::push_voice_opus(c.id as i32, seq, &raw, false, "ws", None);
                }
            }

            // ---- Snap-to-PC & Continuity Handoff ----
            "handoff.snap" => {
                let req_id = j_str(&r, "reqId").unwrap_or("").to_string();
                let action = j_str(&r, "action").unwrap_or("paste_image").to_string();
                let auto_paste = r.get("autoPaste").and_then(|v| v.as_bool()).unwrap_or(true);
                let b64 = j_str(&r, "data").unwrap_or("").to_string();
                let cl = Arc::clone(c);
                self.rt_handle.spawn(async move {
                    match BASE64_STANDARD.decode(&b64) {
                        Ok(bytes) => {
                            let res = handoff::process_snap(Some(&action), bytes, auto_paste).await;
                            cl.send_json(&json!({
                                "t": "handoff.snap.res",
                                "reqId": req_id,
                                "ok": res.ok,
                                "action": res.action,
                                "text": res.text,
                                "path": res.path,
                                "err": res.err,
                            }));
                        }
                        Err(e) => {
                            cl.send_json(&json!({
                                "t": "handoff.snap.res",
                                "reqId": req_id,
                                "ok": false,
                                "action": action,
                                "text": "",
                                "path": "",
                                "err": format!("Invalid image: {}", e),
                            }));
                        }
                    }
                });
            }
            "handoff.send" => {
                let req_id = j_str(&r, "reqId").unwrap_or("").to_string();
                let kind = j_str(&r, "kind").unwrap_or("text").to_string();
                let val = j_str(&r, "v").unwrap_or("").to_string();
                let action = j_str(&r, "action").unwrap_or("").to_string();
                let cl = Arc::clone(c);
                self.rt_handle.spawn(async move {
                    let res = handoff::handle_send(Some(&kind), Some(&val), Some(&action)).await;
                    cl.send_json(&json!({
                        "t": "handoff.send.res",
                        "reqId": req_id,
                        "ok": res.ok,
                        "msg": res.msg,
                        "err": res.err,
                    }));
                });
            }
            "handoff.file.start" => {
                let id = j_str(&r, "id").unwrap_or("");
                let name = j_str(&r, "name");
                let size = j_i64(&r, "size", 0);
                let action = j_str(&r, "action");
                if let Err(err) = self.file_receiver.start(c.id, id, name, size, action) {
                    c.send_json(&json!({
                        "t": "handoff.file.res", "id": id, "ok": false,
                        "path": "", "text": "", "msg": "", "err": err
                    }));
                }
            }
            "handoff.file.chunk" => {
                let id = j_str(&r, "id").unwrap_or("");
                let seq = j_i32(&r, "seq", 0);
                let data_b64 = j_str(&r, "data");
                match self.file_receiver.write_chunk(c.id, id, seq, data_b64) {
                    Ok(true) => c.send_json(&json!({ "t": "handoff.file.ack", "id": id, "seq": seq })),
                    Ok(false) => {}
                    Err(err) => c.send_json(&json!({
                        "t": "handoff.file.res", "id": id, "ok": false,
                        "path": "", "text": "", "msg": "", "err": err
                    })),
                }
            }
            "handoff.file.end" => {
                let id = j_str(&r, "id").unwrap_or("").to_string();
                let auto_paste = r.get("autoPaste").and_then(|v| v.as_bool()).unwrap_or(true);
                let fr = Arc::clone(&self.file_receiver);
                let cl = Arc::clone(c);
                self.rt_handle.spawn(async move {
                    match fr.finish(cl.id, &id, auto_paste).await {
                        Ok((path, text, msg)) => cl.send_json(&json!({
                            "t": "handoff.file.res", "id": id, "ok": true,
                            "path": path, "text": text, "msg": msg, "err": ""
                        })),
                        Err(err) => cl.send_json(&json!({
                            "t": "handoff.file.res", "id": id, "ok": false,
                            "path": "", "text": "", "msg": "", "err": err
                        })),
                    }
                });
            }
            "handoff.file.abort" => {
                self.file_receiver
                    .abort(c.id, j_str(&r, "id").unwrap_or(""));
            }
            "handoff.pull" => {
                let me = Arc::clone(self);
                let cl = Arc::clone(c);
                self.rt_handle.spawn(async move {
                    let m = Some(me.media.snapshot().await);
                    let ctx = handoff::capture_pc_context(m).await;
                    cl.send_json(&handoff_push_msg(&ctx));
                });
            }

            "unpair" => {
                if let Some(dev_id) = c.dev_id() {
                    self.cfg.remove(&dev_id);
                    let matching: Vec<Arc<Client>> = self
                        .clients
                        .iter()
                        .filter(|e| e.value().dev_id().as_deref() == Some(dev_id.as_str()))
                        .map(|e| Arc::clone(e.value()))
                        .collect();
                    for other in matching {
                        self.kill(&other);
                    }
                } else {
                    self.kill(c);
                }
                self.raise_changed();
            }
            _ => {}
        }
    }

    // -----------------------------------------------------------------------
    // Initial snapshot + StateLoop + MixerLoop
    // -----------------------------------------------------------------------

    async fn send_initial(self: &Arc<Self>, c: &Arc<Client>) {
        let act = tokio::task::spawn_blocking(actions::get_active_app)
            .await
            .unwrap_or(ActiveApp {
                proc: String::new(),
                title: String::new(),
            });
        c.send_json(&active_msg(&act));

        if let Ok(a) = tokio::task::spawn_blocking(audio::snapshot).await {
            c.send_json(&audio_msg(&a));
        }
        c.send_json(&json!({ "t": "sounds", "ids": audio::soundboard_cached_ids() }));
        c.send_json(&screen_target_msg(&self.screen_stream.current_target(), ""));
        c.send_json(&mic_state_msg(&audio_mic::get_state("")));

        let m = self.media.snapshot().await;
        *c.last_art_id.lock() = m.art_id.clone();
        c.send_json(&media_msg(&m, true));

        let me1 = Arc::clone(self);
        let c1 = Arc::clone(c);
        self.rt_handle.spawn_blocking(move || {
            c1.send_json(&me1.drivers_msg());
        });

        let c2 = Arc::clone(c);
        self.rt_handle.spawn_blocking(move || {
            c2.send_json(&sys_msg(&actions::sys_snapshot(true)));
        });
    }

    fn broadcast_media(&self, m: &MediaSnap) {
        let mut with_art: Option<String> = None;
        let mut no_art: Option<String> = None;
        for e in self.clients.iter() {
            let c = e.value();
            if !c.authed.load(Ordering::Acquire) {
                continue;
            }
            let need_art = {
                let mut prev = c.last_art_id.lock();
                if *prev != m.art_id {
                    *prev = m.art_id.clone();
                    true
                } else {
                    false
                }
            };
            let txt = if need_art {
                with_art
                    .get_or_insert_with(|| {
                        serde_json::to_string(&media_msg(m, true)).unwrap_or_default()
                    })
                    .clone()
            } else {
                no_art
                    .get_or_insert_with(|| {
                        serde_json::to_string(&media_msg(m, false)).unwrap_or_default()
                    })
                    .clone()
            };
            if !txt.is_empty() {
                c.send_text(txt);
            }
        }
    }

    fn check_auto_collapse_ext(self: &Arc<Self>, now: i64, notify_clients: bool) {
        if !display::is_active() {
            return;
        }
        let ab = self.ext_abandoned_at.load(Ordering::Acquire);
        let det = self.ext_stream_detached_at.load(Ordering::Acquire);
        let abandoned = ab > 0 && now - ab > 12_000;
        let detached = det > 0 && now - det > 14_000 && !self.ext_screen_stream.has_clients();
        if !abandoned && !detached {
            return;
        }
        self.ext_abandoned_at.store(0, Ordering::Release);
        self.ext_stream_detached_at.store(0, Ordering::Release);
        self.ext_owner_client_id.store(0, Ordering::Release);

        let ext_screens: Vec<Arc<Client>> = self
            .clients
            .iter()
            .filter(|e| {
                e.value().is_screen.load(Ordering::Acquire)
                    && e.value().screen_mon.load(Ordering::Acquire) == 1
            })
            .map(|e| Arc::clone(e.value()))
            .collect();
        for sc in ext_screens {
            self.kill(&sc);
        }
        let me = Arc::clone(self);
        self.rt_handle.spawn_blocking(move || {
            let snap = display::deactivate(true);
            if notify_clients {
                me.broadcast(&ext_msg(&snap));
                me.broadcast(&me.drivers_msg());
            }
            me.raise_changed();
        });
    }

    async fn state_loop(self: Arc<Self>) {
        let mut last_m: Option<MediaSnap> = None;
        let mut last_m_at = 0i64;
        let mut last_media_poll_at = 0i64;
        let mut last_a: Option<AudioSnap> = None;
        let mut last_audio_poll_at = 0i64;
        let mut last_act: Option<ActiveApp> = None;
        let mut last_sys: Option<SysSnap> = None;
        let mut last_live_fp = String::new();
        let mut last_sys_check_at = 0i64;
        let mut last_sys_sent_at = 0i64;
        let mut had_authed = false;

        while !self.stopped.load(Ordering::Acquire) {
            let any_live_wait = self.clients.iter().any(|e| {
                e.value().authed.load(Ordering::Acquire)
                    && e.value().live_watch.load(Ordering::Acquire)
            });
            let wait_ms = if input::has_held_buttons() {
                400
            } else if any_live_wait {
                600
            } else {
                1000
            };
            let _ = tokio::time::timeout(
                Duration::from_millis(wait_ms),
                self.state_wake.notified(),
            )
            .await;
            if self.stopped.load(Ordering::Acquire) {
                break;
            }

            let now = tick_ms();
            let all_clients: Vec<Arc<Client>> =
                self.clients.iter().map(|e| Arc::clone(e.value())).collect();
            for c in all_clients {
                let is_known = c.authed.load(Ordering::Acquire)
                    || c.is_screen.load(Ordering::Acquire)
                    || c.is_audio.load(Ordering::Acquire)
                    || c.is_webcam.load(Ordering::Acquire);
                let max_idle = if is_known { 35_000 } else { 10_000 };
                let last_ws = c.last_ws_seen.load(Ordering::Acquire);
                if now - last_ws > max_idle {
                    self.kill(&c);
                } else if c.held_btn_mask.load(Ordering::Acquire) != 0 {
                    let last_seen = last_ws.max(c.last_input_seen.load(Ordering::Acquire));
                    if now - last_seen > 6500 {
                        c.held_btn_mask.store(0, Ordering::Release);
                        input::release_all_held();
                    }
                }
            }

            if !self.has_authed_clients() {
                if input::has_held_buttons() {
                    input::release_all_held();
                }
                self.gamepad.check_watchdog();
                self.check_auto_collapse_ext(now, false);
                last_m = None;
                last_a = None;
                last_act = None;
                last_sys = None;
                last_live_fp.clear();
                last_media_poll_at = 0;
                last_audio_poll_at = 0;
                if had_authed {
                    had_authed = false;
                    let _ = tokio::task::spawn_blocking(|| {
                        audio::trim_idle();
                        actions::launcher_trim_cache();
                    })
                    .await;
                    schedule_memory_trim(2000);
                }
                continue;
            }
            had_authed = true;

            self.gamepad.check_watchdog();
            self.check_auto_collapse_ext(now, true);

            // Active window detection
            if let Ok(act) = tokio::task::spawn_blocking(actions::get_active_app).await {
                if last_act.as_ref() != Some(&act) {
                    self.broadcast(&active_msg(&act));
                    last_act = Some(act);
                }
            }

            // Live windows watcher (Launcher Live category)
            let any_live = self.clients.iter().any(|e| {
                e.value().authed.load(Ordering::Acquire)
                    && e.value().live_watch.load(Ordering::Acquire)
            });
            if any_live {
                let need_init = self.clients.iter().any(|e| {
                    e.value().authed.load(Ordering::Acquire)
                        && e.value().live_watch.load(Ordering::Acquire)
                        && e.value().live_needs_initial.load(Ordering::Acquire)
                });
                if let Ok(live_list) = tokio::task::spawn_blocking(actions::list_live_windows).await
                {
                    let fp = live_fingerprint(&live_list);
                    let changed = fp != last_live_fp;
                    if changed {
                        last_live_fp = fp;
                    }
                    if changed || need_init {
                        for e in self.clients.iter() {
                            let cl = e.value();
                            if cl.authed.load(Ordering::Acquire)
                                && cl.live_watch.load(Ordering::Acquire)
                                && (changed || cl.live_needs_initial.load(Ordering::Acquire))
                            {
                                cl.live_needs_initial.store(false, Ordering::Release);
                                cl.send_json(&live_windows_msg_for_client(cl, &live_list));
                            }
                        }
                    }
                }
            } else {
                last_live_fp.clear();
            }

            // Event-driven GSMTC Media
            let need_media = last_m.is_none()
                || self.media.consume_dirty()
                || (last_m.as_ref().map(|m| m.playing).unwrap_or(false)
                    && now - last_media_poll_at >= 2000)
                || (now - last_media_poll_at >= 7000);
            if need_media {
                last_media_poll_at = now;
                let m = self.media.snapshot().await;
                if media_changed(last_m.as_ref(), &m, now, last_m_at) {
                    self.broadcast_media(&m);
                    last_m = Some(m);
                    last_m_at = now;
                }
            }

            // Event-driven WASAPI Volume
            let need_audio =
                last_a.is_none() || audio::consume_dirty() || (now - last_audio_poll_at >= 6000);
            if need_audio {
                last_audio_poll_at = now;
                if let Ok(a) = tokio::task::spawn_blocking(audio::snapshot).await {
                    if last_a.as_ref() != Some(&a) {
                        self.broadcast(&audio_msg(&a));
                        last_a = Some(a);
                    }
                }
            }

            // 5-second Live-sync System (Brightness, Wi-Fi, Bluetooth, Power Timer)
            if now - last_sys_check_at >= 5000 {
                last_sys_check_at = now;
                if let Ok(sys_snap) =
                    tokio::task::spawn_blocking(|| actions::sys_snapshot(false)).await
                {
                    if sys_changed(last_sys.as_ref(), &sys_snap, now, last_sys_sent_at) {
                        self.broadcast(&sys_msg(&sys_snap));
                        last_sys = Some(sys_snap);
                        last_sys_sent_at = now;
                    }
                }
            }
        }
    }

    async fn mixer_loop(self: Arc<Self>) {
        let mut last: Option<Vec<MixerItem>> = None;
        let mut last_outputs: Option<Vec<AudioOutputDevice>> = None;
        let mut last_out_check_at = 0i64;

        while !self.stopped.load(Ordering::Acquire) {
            let any_watch = self.clients.iter().any(|e| {
                e.value().authed.load(Ordering::Acquire)
                    && e.value().mixer_watch.load(Ordering::Acquire)
            });
            if !any_watch {
                last = None;
                last_outputs = None;
                self.mixer_wake.notified().await;
                continue;
            }

            let need_initial = self.clients.iter().any(|e| {
                e.value().authed.load(Ordering::Acquire)
                    && e.value().mixer_watch.load(Ordering::Acquire)
                    && e.value().mixer_needs_initial.load(Ordering::Acquire)
            });
            let since_touch = tick_ms() - audio::last_app_touch_tick();
            if !need_initial && since_touch < 260 {
                tokio::time::sleep(Duration::from_millis((260 - since_touch).max(1) as u64)).await;
                continue;
            }

            if let Ok(cur) = tokio::task::spawn_blocking(audio::mixer).await {
                let changed = last.as_ref() != Some(&cur);
                if changed || need_initial {
                    let msg = mixer_msg(Some(&cur));
                    for e in self.clients.iter() {
                        let cl = e.value();
                        if cl.authed.load(Ordering::Acquire)
                            && cl.mixer_watch.load(Ordering::Acquire)
                            && (changed || cl.mixer_needs_initial.load(Ordering::Acquire))
                        {
                            cl.mixer_needs_initial.store(false, Ordering::Release);
                            cl.send_json(&msg);
                        }
                    }
                }
                if changed {
                    last = Some(cur);
                }
            }

            let now = tick_ms();
            if self.outputs_dirty.swap(false, Ordering::AcqRel)
                || last_outputs.is_none()
                || now - last_out_check_at >= 1500
            {
                last_out_check_at = now;
                if let Ok(outs) = tokio::task::spawn_blocking(audio::list_outputs).await {
                    if last_outputs.as_ref() != Some(&outs) {
                        let out_msg = audio_outputs_msg(Some(&outs));
                        for e in self.clients.iter() {
                            let cl = e.value();
                            if cl.authed.load(Ordering::Acquire)
                                && cl.mixer_watch.load(Ordering::Acquire)
                            {
                                cl.send_json(&out_msg);
                            }
                        }
                        last_outputs = Some(outs);
                    }
                }
            }

            let _ = tokio::time::timeout(
                Duration::from_millis(350),
                self.mixer_wake.notified(),
            )
            .await;
        }
    }

    // -----------------------------------------------------------------------
    // Outbound Audio Streaming (PMA2+RED Opus / PMA1 PCM -> UDP & audio.sub)
    // -----------------------------------------------------------------------

    fn has_pcm_audio_client(&self) -> bool {
        self.clients.iter().any(|e| {
            let c = e.value();
            ((c.authed.load(Ordering::Acquire) && c.audio_want.load(Ordering::Acquire))
                || c.is_audio.load(Ordering::Acquire))
                && !c.audio_opus.load(Ordering::Acquire)
        })
    }

    fn has_opus_audio_client(&self) -> bool {
        self.clients.iter().any(|e| {
            let c = e.value();
            ((c.authed.load(Ordering::Acquire) && c.audio_want.load(Ordering::Acquire))
                || c.is_audio.load(Ordering::Acquire))
                && c.audio_opus.load(Ordering::Acquire)
        })
    }

    fn sync_audio_stream(self: &Arc<Self>) {
        let any = self.clients.iter().any(|e| {
            let c = e.value();
            (c.authed.load(Ordering::Acquire) && c.audio_want.load(Ordering::Acquire))
                || c.is_audio.load(Ordering::Acquire)
        });
        if any {
            let me_pcm = Arc::clone(self);
            let me_opus = Arc::clone(self);
            let me_np = Arc::clone(self);
            let me_no = Arc::clone(self);
            self.audio_stream.start(
                Arc::new(move |pcm, sr| me_pcm.on_audio_pcm_packet(pcm, sr)),
                Arc::new(move |opus, fs| me_opus.on_audio_opus_packet(opus, fs)),
                Arc::new(move || me_np.has_pcm_audio_client()),
                Arc::new(move || me_no.has_opus_audio_client()),
            );
        } else {
            self.audio_stream.stop();
        }
    }

    fn on_audio_opus_packet(&self, opus: &[u8], frame_samples: usize) {
        let len = opus.len();
        if len == 0 || len > 1024 {
            return;
        }
        let now = tick_ms();
        let udp = self.active_udp.lock().clone();
        let mut st = self.audio_pkt_state.lock();

        let attach_red = st.prev_opus_len > 0
            && now - st.prev_opus_tick < 80
            && (len + 2 + st.prev_opus_len) <= 1024;
        let prev_len = st.prev_opus_len;
        let total = 16 + len + if attach_red { 2 + prev_len } else { 0 };

        st.pkt[0..4].copy_from_slice(b"PMA2");
        st.pkt[12..14].copy_from_slice(&(frame_samples as u16).to_le_bytes());
        st.pkt[14..16].copy_from_slice(&(len as u16).to_le_bytes());
        st.pkt[16..16 + len].copy_from_slice(opus);
        if attach_red {
            st.pkt[16 + len..18 + len].copy_from_slice(&(prev_len as u16).to_le_bytes());
            let prev_copy: [u8; 512] = st.prev_opus;
            st.pkt[18 + len..18 + len + prev_len].copy_from_slice(&prev_copy[..prev_len]);
        }

        if len <= st.prev_opus.len() {
            st.prev_opus[..len].copy_from_slice(opus);
            st.prev_opus_len = len;
            st.prev_opus_tick = now;
        } else {
            st.prev_opus_len = 0;
        }

        for e in self.clients.iter() {
            let c = e.value();
            if !c.audio_opus.load(Ordering::Acquire) {
                continue;
            }
            if c.authed.load(Ordering::Acquire) && c.audio_want.load(Ordering::Acquire) {
                let ep = *c.audio_udp_ep.lock();
                if let (Some(ep), Some(sock)) = (ep, udp.as_ref()) {
                    if now - c.audio_udp_last_seen.load(Ordering::Acquire) < 12_000 {
                        let sid = c.udp_sid.load(Ordering::Acquire);
                        let seq = c.audio_seq.fetch_add(1, Ordering::AcqRel) + 1;
                        st.pkt[4..8].copy_from_slice(&sid.to_le_bytes());
                        st.pkt[8..12].copy_from_slice(&seq.to_le_bytes());
                        let _ = sock.try_send_to(&st.pkt[..total], ep);
                    }
                }
            } else if c.is_audio.load(Ordering::Acquire) {
                if let Some(sink) = c.audio_sink.lock().as_ref() {
                    let sid = c.audio_sid.load(Ordering::Acquire);
                    let seq = c.audio_seq.fetch_add(1, Ordering::AcqRel) + 1;
                    st.pkt[4..8].copy_from_slice(&sid.to_le_bytes());
                    st.pkt[8..12].copy_from_slice(&seq.to_le_bytes());
                    sink.enqueue(&st.pkt[..total]);
                }
            }
        }
    }

    fn on_audio_pcm_packet(&self, pcm: &[u8], sample_rate: i32) {
        let len = pcm.len();
        if len == 0 || len > 1024 {
            return;
        }
        let total = 16 + len;
        let now = tick_ms();
        let udp = self.active_udp.lock().clone();
        let mut st = self.audio_pkt_state.lock();

        st.pkt[0..4].copy_from_slice(b"PMA1");
        st.pkt[12..14].copy_from_slice(&((sample_rate / 100) as u16).to_le_bytes());
        st.pkt[14..16].copy_from_slice(&(len as u16).to_le_bytes());
        st.pkt[16..16 + len].copy_from_slice(pcm);

        for e in self.clients.iter() {
            let c = e.value();
            if c.audio_opus.load(Ordering::Acquire) {
                continue;
            }
            if c.authed.load(Ordering::Acquire) && c.audio_want.load(Ordering::Acquire) {
                let ep = *c.audio_udp_ep.lock();
                if let (Some(ep), Some(sock)) = (ep, udp.as_ref()) {
                    if now - c.audio_udp_last_seen.load(Ordering::Acquire) < 12_000 {
                        let sid = c.udp_sid.load(Ordering::Acquire);
                        let seq = c.audio_seq.fetch_add(1, Ordering::AcqRel) + 1;
                        st.pkt[4..8].copy_from_slice(&sid.to_le_bytes());
                        st.pkt[8..12].copy_from_slice(&seq.to_le_bytes());
                        let _ = sock.try_send_to(&st.pkt[..total], ep);
                    }
                }
            } else if c.is_audio.load(Ordering::Acquire) {
                if let Some(sink) = c.audio_sink.lock().as_ref() {
                    let sid = c.audio_sid.load(Ordering::Acquire);
                    let seq = c.audio_seq.fetch_add(1, Ordering::AcqRel) + 1;
                    st.pkt[4..8].copy_from_slice(&sid.to_le_bytes());
                    st.pkt[8..12].copy_from_slice(&seq.to_le_bytes());
                    sink.enqueue(&st.pkt[..total]);
                }
            }
        }
    }

    // -----------------------------------------------------------------------
    // UDP Discovery + Low-Latency Input / Audio / Gamepad / Mic Fast-Path
    // -----------------------------------------------------------------------

    fn handle_udp_mouse(&self, buf: &[u8]) {
        let sid = i32::from_le_bytes([buf[4], buf[5], buf[6], buf[7]]);
        let Some(entry) = self.udp_clients.get(&sid) else {
            return;
        };
        let c = Arc::clone(entry.value());
        drop(entry);
        if !c.authed.load(Ordering::Acquire) {
            return;
        }
        let Some(key) = *c.udp_key.lock() else {
            return;
        };
        if !verify_hmac_trunc8(&key, &buf[..20], &buf[20..28]) {
            return;
        }

        let seq = u32::from_le_bytes([buf[8], buf[9], buf[10], buf[11]]);
        let kind = buf[12];
        let dx = i16::from_le_bytes([buf[13], buf[14]]);
        let dy = i16::from_le_bytes([buf[15], buf[16]]);

        if kind == 0 {
            c.send_json(&json!({ "t": "udp.ok" }));
            return;
        }
        let prev = c.last_udp_seq.load(Ordering::Acquire);
        if seq != 0 && (seq.wrapping_sub(prev) as i32) <= 0 {
            return;
        }
        c.last_udp_seq.store(seq, Ordering::Release);
        c.last_input_seen.store(tick_ms(), Ordering::Release);

        match kind {
            1 => input::move_smooth(dx as f64 / 4.0, dy as f64 / 4.0),
            2 => input::scroll(dx as i32, dy as i32),
            3 => input::move_linear(dx as f64 / 4.0, dy as f64 / 4.0),
            _ => {}
        }
    }

    fn handle_udp_audio(self: &Arc<Self>, buf: &[u8], ep: SocketAddr) {
        let sid = i32::from_le_bytes([buf[4], buf[5], buf[6], buf[7]]);
        let Some(entry) = self.udp_clients.get(&sid) else {
            return;
        };
        let c = Arc::clone(entry.value());
        drop(entry);
        if !c.authed.load(Ordering::Acquire) {
            return;
        }
        let Some(key) = *c.udp_key.lock() else {
            return;
        };
        if !verify_hmac_trunc8(&key, &buf[..20], &buf[20..28]) {
            return;
        }

        let seq = u32::from_le_bytes([buf[8], buf[9], buf[10], buf[11]]);
        let cmd = buf[12];
        let want_opus = (buf[13] & 1) != 0;

        if cmd == 1 {
            let prev_ep = *c.audio_udp_ep.lock();
            let notify = seq == 1
                || !c.audio_want.load(Ordering::Acquire)
                || prev_ep != Some(ep);
            c.audio_opus.store(want_opus, Ordering::Release);
            *c.audio_udp_ep.lock() = Some(ep);
            c.audio_udp_ever_ok.store(true, Ordering::Release);
            c.audio_udp_last_seen.store(tick_ms(), Ordering::Release);
            c.audio_want.store(true, Ordering::Release);
            self.sync_audio_stream();
            if notify {
                c.send_json(&json!({
                    "t": "audio.stream",
                    "on": true,
                    "mode": "udp",
                    "codec": if want_opus { "opus" } else { "pcm" },
                }));
                self.raise_changed();
            }
        } else {
            c.audio_want.store(false, Ordering::Release);
            *c.audio_udp_ep.lock() = None;
            c.audio_udp_ever_ok.store(false, Ordering::Release);
            self.sync_audio_stream();
            c.send_json(&json!({ "t": "audio.stream", "on": false, "mode": "" }));
        }
    }

    fn handle_udp_gamepad(&self, buf: &[u8]) {
        let sid = i32::from_le_bytes([buf[4], buf[5], buf[6], buf[7]]);
        let Some(entry) = self.udp_clients.get(&sid) else {
            return;
        };
        let c = Arc::clone(entry.value());
        drop(entry);
        if !c.authed.load(Ordering::Acquire) {
            return;
        }
        let Some(key) = *c.udp_key.lock() else {
            return;
        };
        if !verify_hmac_trunc8(&key, &buf[..24], &buf[24..32]) {
            return;
        }

        let seq = u32::from_le_bytes([buf[8], buf[9], buf[10], buf[11]]);
        let prev = c.last_gp_udp_seq.load(Ordering::Acquire);
        if seq != 0 && (seq.wrapping_sub(prev) as i32) <= 0 {
            return;
        }
        c.last_gp_udp_seq.store(seq, Ordering::Release);
        c.last_input_seen.store(tick_ms(), Ordering::Release);

        let buttons = u16::from_le_bytes([buf[12], buf[13]]);
        let lx = i16::from_le_bytes([buf[14], buf[15]]);
        let ly = i16::from_le_bytes([buf[16], buf[17]]);
        let rx = i16::from_le_bytes([buf[18], buf[19]]);
        let ry = i16::from_le_bytes([buf[20], buf[21]]);
        let lt = buf[22];
        let rt = buf[23];
        self.gamepad.update(c.id, buttons, lx, ly, rx, ry, lt, rt);
    }

    fn handle_udp_mic(&self, buf: &[u8]) {
        if buf.len() < 28 {
            return;
        }
        let sid = i32::from_le_bytes([buf[4], buf[5], buf[6], buf[7]]);
        let Some(entry) = self.udp_clients.get(&sid) else {
            return;
        };
        let c = Arc::clone(entry.value());
        drop(entry);
        if !c.authed.load(Ordering::Acquire) {
            return;
        }
        let Some(key) = *c.udp_key.lock() else {
            return;
        };

        let opus_len = u16::from_le_bytes([buf[14], buf[15]]) as usize;
        let red_len = u16::from_le_bytes([buf[16], buf[17]]) as usize;
        let body_len = 20 + opus_len + red_len;
        if opus_len > 512 || red_len > 512 || body_len + 8 != buf.len() {
            return;
        }
        if !verify_hmac_trunc8(&key, &buf[..body_len], &buf[body_len..body_len + 8]) {
            return;
        }

        let seq = u32::from_le_bytes([buf[8], buf[9], buf[10], buf[11]]);
        let muted = (buf[18] & 1) != 0;
        let opus_slice = &buf[20..20 + opus_len];
        let red_slice = if red_len > 0 {
            Some(&buf[20 + opus_len..20 + opus_len + red_len])
        } else {
            None
        };
        audio_mic::push_voice_opus(c.id as i32, seq, opus_slice, muted, "udp", red_slice);
    }

    async fn discovery_loop(self: Arc<Self>) {
        let mut buf = vec![0u8; 2048];
        while !self.stopped.load(Ordering::Acquire) {
            let gen = self.net_gen.load(Ordering::Acquire);
            let sock = match UdpSocket::bind(SocketAddr::new(IpAddr::V4(Ipv4Addr::UNSPECIFIED), PORT)).await {
                Ok(s) => Arc::new(s),
                Err(_) => {
                    tokio::time::sleep(Duration::from_millis(800)).await;
                    continue;
                }
            };
            let _ = sock.set_broadcast(true);
            configure_udp_socket(&sock);
            *self.active_udp.lock() = Some(Arc::clone(&sock));

            loop {
                if self.stopped.load(Ordering::Acquire)
                    || self.net_gen.load(Ordering::Acquire) != gen
                {
                    break;
                }
                tokio::select! {
                    _ = self.net_wake.notified() => {
                        if self.stopped.load(Ordering::Acquire) || self.net_gen.load(Ordering::Acquire) != gen {
                            break;
                        }
                    }
                    res = sock.recv_from(&mut buf) => {
                        match res {
                            Ok((n, ep)) => {
                                let b = &buf[..n];
                                if n == 28 && &b[0..4] == b"PMV2" {
                                    self.handle_udp_mouse(b);
                                } else if n == 28 && &b[0..4] == b"PMA1" {
                                    self.handle_udp_audio(b, ep);
                                } else if n == 32 && &b[0..4] == b"PMG1" {
                                    self.handle_udp_gamepad(b);
                                } else if n >= 28 && &b[0..4] == b"PMM1" {
                                    self.handle_udp_mic(b);
                                } else if n == 17 && b == b"PCREMOTE_DISCOVER" {
                                    let reply = json!({
                                        "id": self.cfg.server_id(),
                                        "name": self.cfg.name(),
                                        "port": PORT,
                                    }).to_string();
                                    let _ = sock.send_to(reply.as_bytes(), ep).await;
                                }
                            }
                            Err(e) => {
                                // Ignore WSAECONNRESET (10054), recreate socket on network/sleep errors
                                if e.raw_os_error() == Some(10054) {
                                    continue;
                                }
                                break;
                            }
                        }
                    }
                }
            }

            {
                let mut cur = self.active_udp.lock();
                if cur.as_ref().map(|a| Arc::ptr_eq(a, &sock)).unwrap_or(false) {
                    *cur = None;
                }
            }
            if self.stopped.load(Ordering::Acquire) {
                break;
            }
            let delay = if self.net_gen.load(Ordering::Acquire) != gen {
                150
            } else {
                800
            };
            tokio::time::sleep(Duration::from_millis(delay)).await;
        }
    }

    pub fn shutdown(self: &Arc<Self>) {
        if self.stopped.swap(true, Ordering::AcqRel) {
            return;
        }
        set_busy_check(None);
        audio::stop_volume_watcher();
        *self.audio_watcher.lock() = None;
        self.net_wake.notify_waiters();
        self.state_wake.notify_waiters();
        self.mixer_wake.notify_waiters();

        webcam::shutdown();
        audio_mic::shutdown();
        self.gamepad.shutdown();
        self.audio_stream.stop();
        self.screen_stream.stop();
        self.ext_screen_stream.stop();
        display::deactivate(true);
        audio::soundboard_stop_all();
        input::release_all_held();
        audio::trim_idle();
        actions::launcher_trim_cache();

        let all: Vec<Arc<Client>> = self.clients.iter().map(|e| Arc::clone(e.value())).collect();
        for c in all {
            self.kill(&c);
        }
        *self.sound_tx.lock() = None;
    }
}

// ---------------------------------------------------------------------------
// Socket tuning & JSON formatting helpers
// ---------------------------------------------------------------------------

#[repr(C)]
struct TcpKeepAlive {
    onoff: u32,
    keepalivetime: u32,
    keepaliveinterval: u32,
}

fn configure_tcp_keepalive(tcp: &TcpStream) {
    const SIO_KEEPALIVE_VALS: u32 = 0x9800_0004;
    let raw = SOCKET(tcp.as_raw_socket() as usize);
    unsafe {
        let buf_sz: i32 = 524_288;
        let _ = setsockopt(raw, SOL_SOCKET, SO_SNDBUF, Some(&buf_sz.to_ne_bytes()));
        let _ = setsockopt(raw, SOL_SOCKET, SO_RCVBUF, Some(&buf_sz.to_ne_bytes()));
        let on: i32 = 1;
        let _ = setsockopt(
            raw,
            SOL_SOCKET,
            SO_KEEPALIVE,
            Some(&on.to_ne_bytes()),
        );
        let ka = TcpKeepAlive {
            onoff: 1,
            keepalivetime: 15_000,
            keepaliveinterval: 5_000,
        };
        let mut bytes_ret = 0u32;
        let _ = WSAIoctl(
            raw,
            SIO_KEEPALIVE_VALS,
            Some(&ka as *const TcpKeepAlive as *const _),
            std::mem::size_of::<TcpKeepAlive>() as u32,
            None,
            0,
            &mut bytes_ret,
            None,
            None,
        );
    }
}

fn configure_udp_socket(sock: &UdpSocket) {
    const SIO_UDP_CONNRESET: u32 = 0x9800_000C;
    let raw = SOCKET(sock.as_raw_socket() as usize);
    unsafe {
        let sz: i32 = 262_144;
        let _ = setsockopt(raw, SOL_SOCKET, SO_RCVBUF, Some(&sz.to_ne_bytes()));
        let _ = setsockopt(raw, SOL_SOCKET, SO_SNDBUF, Some(&sz.to_ne_bytes()));
        let disable: u32 = 0;
        let mut bytes_ret = 0u32;
        let _ = WSAIoctl(
            raw,
            SIO_UDP_CONNRESET,
            Some(&disable as *const u32 as *const _),
            std::mem::size_of::<u32>() as u32,
            None,
            0,
            &mut bytes_ret,
            None,
            None,
        );
    }
}

fn screen_target_msg(t: &ScreenTarget, note: &str) -> Value {
    json!({
        "t": "screen.target",
        "kind": t.kind,
        "hwnd": t.hwnd,
        "title": t.title,
        "proc": t.proc,
        "x": t.crop_x,
        "y": t.crop_y,
        "w": t.crop_w,
        "h": t.crop_h,
        "minimized": t.minimized,
        "note": note,
    })
}

fn mic_state_msg(st: &VirtualMicState) -> Value {
    json!({
        "t": "mic.state",
        "active": st.active,
        "mode": st.mode,
        "vbcable": st.vbcable,
        "soundToMic": st.sound_to_mic,
        "autoDefault": st.auto_default,
        "err": st.err,
    })
}

fn ext_msg(s: &ExtDisplaySnap) -> Value {
    json!({
        "t": "ext.state",
        "active": s.active,
        "w": s.width,
        "h": s.height,
        "side": s.side,
        "portrait": s.portrait,
        "byUs": s.extended_by_us,
        "vdd": s.vdd_installed,
        "monitors": s.monitor_count,
        "err": s.error,
    })
}

fn handoff_push_msg(h: &HandoffContext) -> Value {
    json!({
        "t": "handoff.push",
        "kind": h.kind,
        "url": h.url,
        "title": h.title,
        "text": h.text,
        "data": h.image_b64,
        "tsSec": h.ts_sec,
        "source": h.source,
    })
}

fn media_msg(m: &MediaSnap, include_art: bool) -> Value {
    let sess: Vec<Value> = m
        .sessions
        .iter()
        .map(|x| json!({ "id": x.id, "app": x.app, "title": x.title, "playing": x.playing }))
        .collect();
    if include_art {
        json!({
            "t": "media", "active": m.active, "title": m.title, "artist": m.artist, "app": m.app,
            "playing": m.playing, "pos": m.pos, "dur": m.dur, "canSeek": m.can_seek,
            "sessionId": m.session_id, "artId": m.art_id, "art": m.art_base64, "sessions": sess,
        })
    } else {
        json!({
            "t": "media", "active": m.active, "title": m.title, "artist": m.artist, "app": m.app,
            "playing": m.playing, "pos": m.pos, "dur": m.dur, "canSeek": m.can_seek,
            "sessionId": m.session_id, "artId": m.art_id, "sessions": sess,
        })
    }
}

fn audio_outputs_msg(devs: Option<&[AudioOutputDevice]>) -> Value {
    let owned;
    let slice = match devs {
        Some(s) => s,
        None => {
            owned = audio::list_outputs();
            &owned
        }
    };
    let items: Vec<Value> = slice
        .iter()
        .map(|x| json!({ "id": x.id, "name": x.name, "active": x.is_default }))
        .collect();
    json!({ "t": "audio.outputs", "items": items })
}

fn audio_msg(a: &AudioSnap) -> Value {
    json!({ "t": "audio", "vol": a.vol, "muted": a.muted, "mic": a.mic })
}

fn sys_msg(s: &SysSnap) -> Value {
    json!({
        "t": "sys",
        "wifi": s.wifi,
        "bt": s.bt,
        "brightness": s.brightness,
        "timerAction": s.timer_action,
        "timerSec": s.timer_sec,
    })
}

fn active_msg(a: &ActiveApp) -> Value {
    json!({ "t": "active", "proc": a.proc, "title": a.title })
}

fn macro_msg(s: &MacroState) -> Value {
    json!({
        "t": "macro.state",
        "running": s.running,
        "id": s.id,
        "name": s.name,
        "step": s.step,
        "totalSteps": s.total_steps,
        "loop": s.r#loop,
        "totalLoops": s.total_loops,
        "label": s.label,
    })
}

fn mixer_msg(items: Option<&[MixerItem]>) -> Value {
    let owned;
    let slice = match items {
        Some(s) => s,
        None => {
            owned = audio::mixer();
            &owned
        }
    };
    let list: Vec<Value> = slice
        .iter()
        .map(|x| {
            json!({
                "pid": x.pid, "name": x.name, "vol": x.vol, "muted": x.muted,
                "dev": x.dev, "devId": x.dev_id,
            })
        })
        .collect();
    json!({ "t": "mixer", "items": list })
}

fn live_fingerprint(list: &[LiveWindowInfo]) -> String {
    let mut s = String::with_capacity(list.len() * 40);
    for x in list {
        s.push_str(&x.hwnd.to_string());
        s.push('|');
        s.push(if x.active { '1' } else { '0' });
        s.push(if x.minimized { '1' } else { '0' });
        s.push('|');
        s.push_str(&x.proc);
        s.push('|');
        s.push_str(&x.title);
        s.push('\n');
    }
    s
}

fn live_windows_msg_for_client(c: &Client, list: &[LiveWindowInfo]) -> Value {
    let mut sent = c.sent_live_icons.lock();
    let mut items = Vec::with_capacity(list.len());
    for x in list {
        let send_icon = !x.icon.is_empty() && sent.insert(x.icon_key.to_ascii_lowercase());
        items.push(json!({
            "hwnd": x.hwnd,
            "proc": x.proc,
            "title": x.title,
            "iconKey": x.icon_key,
            "icon": if send_icon { x.icon.as_str() } else { "" },
            "min": x.minimized,
            "active": x.active,
        }));
    }
    json!({ "t": "live.windows", "items": items })
}

fn media_changed(o: Option<&MediaSnap>, n: &MediaSnap, now: i64, sent_at: i64) -> bool {
    let Some(o) = o else {
        return true;
    };
    if o.active != n.active
        || o.title != n.title
        || o.artist != n.artist
        || o.app != n.app
        || o.playing != n.playing
        || o.can_seek != n.can_seek
        || (o.dur - n.dur).abs() > 0.5
        || o.session_id != n.session_id
        || o.art_id != n.art_id
        || o.sessions != n.sessions
    {
        return true;
    }
    let expected = o.pos + if n.playing { (now - sent_at) as f64 / 1000.0 } else { 0.0 };
    if (expected - n.pos).abs() > 1.5 {
        return true;
    }
    now - sent_at > 8000
}

fn sys_changed(o: Option<&SysSnap>, n: &SysSnap, now: i64, sent_at: i64) -> bool {
    let Some(o) = o else {
        return true;
    };
    if o.wifi != n.wifi
        || o.bt != n.bt
        || o.brightness != n.brightness
        || o.timer_action != n.timer_action
    {
        return true;
    }
    if !n.timer_action.is_empty() {
        let expected_sec = (o.timer_sec - ((now - sent_at) / 1000) as i32).max(0);
        if (expected_sec - n.timer_sec).abs() > 3 {
            return true;
        }
    }
    false
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn hmac_trunc8_matches_known_vector() {
        let key = b"0123456789abcdef";
        let data = b"PMV2\x01\x00\x00\x00\x01\x00\x00\x00\x01\x04\x00\xfc\xff\x00\x00\x00";
        let mut mac = HmacSha256::new_from_slice(key).unwrap();
        mac.update(data);
        let full = mac.finalize().into_bytes();
        assert!(verify_hmac_trunc8(key, data, &full[..8]));
        let mut bad = [0u8; 8];
        bad.copy_from_slice(&full[..8]);
        bad[0] ^= 0xFF;
        assert!(!verify_hmac_trunc8(key, data, &bad));
    }
}
