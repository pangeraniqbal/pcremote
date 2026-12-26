use std::fs::File;
use std::path::Path;
use std::sync::atomic::{AtomicBool, AtomicI32, AtomicU64, Ordering};
use std::sync::{Arc, OnceLock};
use std::time::Duration;

use parking_lot::Mutex;
use symphonia::core::audio::SampleBuffer;
use symphonia::core::codecs::DecoderOptions;
use symphonia::core::formats::FormatOptions;
use symphonia::core::io::MediaSourceStream;
use symphonia::core::meta::MetadataOptions;
use symphonia::core::probe::Hint;
use windows::core::PCWSTR;
use windows::Win32::Media::Audio::{
    eCapture, eMultimedia, eRender, IAudioClient, IAudioRenderClient, IMMDevice,
    IMMDeviceEnumerator, MMDeviceEnumerator, AUDCLNT_SHAREMODE_SHARED, DEVICE_STATE,
    DEVICE_STATE_ACTIVE, DEVICE_STATE_DISABLED, WAVEFORMATEXTENSIBLE,
};
use windows::Win32::System::Com::{
    CoCreateInstance, CoInitializeEx, CoTaskMemFree, CoUninitialize, CLSCTX_ALL,
    COINIT_MULTITHREADED, STGM_READ,
};
use windows::Win32::UI::Shell::PropertiesSystem::PROPERTYKEY;

use crate::audio::{bump_device_epoch, read_device_friendly_name, read_device_id};
use crate::drivers;
use crate::native::{
    policy_set_default_endpoint, policy_set_endpoint_visibility, tick_ms, HighResTimer, MmcssGuard,
};
use crate::opus_codec::OpusDec;

const MIX_RATE: u32 = 48_000;
const FRAME_SAMPLES: usize = 960; // 20 ms @ 48 kHz mono
const SLOTS: usize = 32;
const SLOT_MASK: usize = SLOTS - 1;

#[derive(Clone, Debug)]
pub struct VirtualMicState {
    pub active: bool,
    pub mode: String,
    pub vbcable: bool,
    pub sound_to_mic: bool,
    pub auto_default: bool,
    pub err: String,
}

#[derive(Clone)]
struct OpusSlot {
    valid: bool,
    seq: u32,
    muted: bool,
    len: usize,
    data: [u8; 512],
}

impl Default for OpusSlot {
    fn default() -> Self {
        Self {
            valid: false,
            seq: 0,
            muted: false,
            len: 0,
            data: [0u8; 512],
        }
    }
}

struct VoiceBuffer {
    slots: [OpusSlot; SLOTS],
    has_sync: bool,
    next_play_seq: u32,
    highest_seq: u32,
    plc_streak: i32,
}

impl Default for VoiceBuffer {
    fn default() -> Self {
        Self {
            slots: std::array::from_fn(|_| OpusSlot::default()),
            has_sync: false,
            next_play_seq: 0,
            highest_seq: 0,
            plc_streak: 0,
        }
    }
}

struct SoundClipPcm {
    samples: Vec<f32>, // interleaved stereo @ target render rate
    pos: usize,
}

struct MicCore {
    phone_mic_active: bool,
    mix_sound_with_mic: bool,
    standalone_sound_to_mic: bool,
    auto_default_mic: bool,
    owner_client_id: i32,
    active_mode: String,
    saved_real_capture_id: Option<String>,
    last_real_render_id: Option<String>,
    pipeline_stop: Option<Arc<AtomicBool>>,
    pipeline_running: bool,
    last_packet_tick: i64,
}

static CORE: Mutex<MicCore> = Mutex::new(MicCore {
    phone_mic_active: false,
    mix_sound_with_mic: true,
    standalone_sound_to_mic: false,
    auto_default_mic: true,
    owner_client_id: -1,
    active_mode: String::new(),
    saved_real_capture_id: None,
    last_real_render_id: None,
    pipeline_stop: None,
    pipeline_running: false,
    last_packet_tick: 0,
});

static VOICE_BUF: OnceLock<Mutex<VoiceBuffer>> = OnceLock::new();
static SB_CLIP: Mutex<Option<SoundClipPcm>> = Mutex::new(None);
static TARGET_RATE: AtomicI32 = AtomicI32::new(48_000);
static STATE_CB: Mutex<Option<Arc<dyn Fn(VirtualMicState) + Send + Sync>>> = Mutex::new(None);
static PIPE_GEN: AtomicU64 = AtomicU64::new(0);

fn voice_buf() -> &'static Mutex<VoiceBuffer> {
    VOICE_BUF.get_or_init(|| Mutex::new(VoiceBuffer::default()))
}

pub fn set_state_cb(cb: Arc<dyn Fn(VirtualMicState) + Send + Sync>) {
    *STATE_CB.lock() = Some(cb);
}

pub fn is_phone_mic_active() -> bool {
    CORE.lock().phone_mic_active
}

pub fn is_sound_to_mic_active() -> bool {
    let g = CORE.lock();
    (g.phone_mic_active && g.mix_sound_with_mic) || g.standalone_sound_to_mic
}

pub fn should_inject_soundboard() -> bool {
    is_sound_to_mic_active()
}

pub fn active_mode_label() -> String {
    let g = CORE.lock();
    if !g.phone_mic_active {
        return if g.standalone_sound_to_mic {
            "Soundboard Mic".into()
        } else {
            String::new()
        };
    }
    match g.active_mode.as_str() {
        "udp" => "Mic Opus UDP".into(),
        "ws" => "Mic Opus WS".into(),
        _ => "Mic".into(),
    }
}

pub fn is_vbcable_name(name: &str) -> bool {
    if name.trim().is_empty() {
        return false;
    }
    let low = name.to_ascii_lowercase();
    (low.contains("vb-audio") && low.contains("cable"))
        || low.contains("cable input")
        || low.contains("cable output")
}

pub fn find_vbcable_endpoints(include_disabled: bool) -> (Option<String>, Option<String>) {
    let mut render_id = None;
    let mut capture_id = None;
    let mask = if include_disabled {
        DEVICE_STATE(DEVICE_STATE_ACTIVE.0 | DEVICE_STATE_DISABLED.0)
    } else {
        DEVICE_STATE_ACTIVE
    };
    unsafe {
        let _ = CoInitializeEx(None, COINIT_MULTITHREADED);
        if let Ok(en) = CoCreateInstance::<_, IMMDeviceEnumerator>(&MMDeviceEnumerator, None, CLSCTX_ALL) {
            if let Ok(col) = en.EnumAudioEndpoints(eRender, mask) {
                if let Ok(cnt) = col.GetCount() {
                    for i in 0..cnt {
                        if let Ok(dev) = col.Item(i) {
                            let name = read_device_friendly_name(&dev);
                            if render_id.is_none() && is_vbcable_name(&name) {
                                render_id = read_device_id(&dev);
                                break;
                            }
                        }
                    }
                }
            }
            if let Ok(col) = en.EnumAudioEndpoints(eCapture, mask) {
                if let Ok(cnt) = col.GetCount() {
                    for i in 0..cnt {
                        if let Ok(dev) = col.Item(i) {
                            let name = read_device_friendly_name(&dev);
                            if capture_id.is_none() && is_vbcable_name(&name) {
                                capture_id = read_device_id(&dev);
                                break;
                            }
                        }
                    }
                }
            }
        }
        CoUninitialize();
    }
    (render_id, capture_id)
}

pub fn has_vbcable_endpoints() -> bool {
    let (r, c) = find_vbcable_endpoints(true);
    r.is_some() && c.is_some()
}

pub fn capture_current_non_vb_defaults() -> (Option<String>, Option<String>) {
    let mut render = None;
    let mut capture = None;
    unsafe {
        let _ = CoInitializeEx(None, COINIT_MULTITHREADED);
        if let Ok(en) = CoCreateInstance::<_, IMMDeviceEnumerator>(&MMDeviceEnumerator, None, CLSCTX_ALL) {
            if let Ok(d) = en.GetDefaultAudioEndpoint(eRender, eMultimedia) {
                if !is_vbcable_name(&read_device_friendly_name(&d)) {
                    render = read_device_id(&d);
                }
            }
            if let Ok(d) = en.GetDefaultAudioEndpoint(eCapture, eMultimedia) {
                if !is_vbcable_name(&read_device_friendly_name(&d)) {
                    capture = read_device_id(&d);
                }
            }
        }
        CoUninitialize();
    }
    if let Some(ref r) = render {
        CORE.lock().last_real_render_id = Some(r.clone());
    }
    (render, capture)
}

pub fn find_best_real_audio_devices() -> (Option<String>, Option<String>) {
    let (mut cur_r, mut cur_c) = capture_current_non_vb_defaults();
    unsafe {
        let _ = CoInitializeEx(None, COINIT_MULTITHREADED);
        if let Ok(en) = CoCreateInstance::<_, IMMDeviceEnumerator>(&MMDeviceEnumerator, None, CLSCTX_ALL) {
            if cur_r.is_none() {
                if let Ok(col) = en.EnumAudioEndpoints(eRender, DEVICE_STATE_ACTIVE) {
                    if let Ok(cnt) = col.GetCount() {
                        for i in 0..cnt {
                            if let Ok(d) = col.Item(i) {
                                if !is_vbcable_name(&read_device_friendly_name(&d)) {
                                    cur_r = read_device_id(&d);
                                    break;
                                }
                            }
                        }
                    }
                }
            }
            if cur_c.is_none() {
                if let Ok(col) = en.EnumAudioEndpoints(eCapture, DEVICE_STATE_ACTIVE) {
                    if let Ok(cnt) = col.GetCount() {
                        for i in 0..cnt {
                            if let Ok(d) = col.Item(i) {
                                if !is_vbcable_name(&read_device_friendly_name(&d)) {
                                    cur_c = read_device_id(&d);
                                    break;
                                }
                            }
                        }
                    }
                }
            }
        }
        CoUninitialize();
    }
    (cur_r, cur_c)
}

pub fn restore_real_defaults(render_id: Option<&str>, capture_id: Option<&str>) {
    let mut changed = false;
    unsafe {
        let _ = CoInitializeEx(None, COINIT_MULTITHREADED);
        if let Some(r) = render_id {
            if !r.is_empty() && policy_set_default_endpoint(r) {
                changed = true;
            }
        }
        if let Some(c) = capture_id {
            if !c.is_empty() && policy_set_default_endpoint(c) {
                changed = true;
            }
        }
        CoUninitialize();
    }
    if changed {
        bump_device_epoch();
    }
}

fn ensure_not_default_vbcable(vb_r: Option<&str>, vb_c: Option<&str>) {
    let (mut cur_r, mut cur_c) = (String::new(), String::new());
    unsafe {
        let _ = CoInitializeEx(None, COINIT_MULTITHREADED);
        if let Ok(en) = CoCreateInstance::<_, IMMDeviceEnumerator>(&MMDeviceEnumerator, None, CLSCTX_ALL) {
            if let Ok(d) = en.GetDefaultAudioEndpoint(eRender, eMultimedia) {
                cur_r = read_device_id(&d).unwrap_or_default();
            }
            if let Ok(d) = en.GetDefaultAudioEndpoint(eCapture, eMultimedia) {
                cur_c = read_device_id(&d).unwrap_or_default();
            }
        }
        CoUninitialize();
    }
    let bad_r = vb_r.map(|id| id.eq_ignore_ascii_case(&cur_r)).unwrap_or(false);
    let bad_c = vb_c.map(|id| id.eq_ignore_ascii_case(&cur_c)).unwrap_or(false);
    if !bad_r && !bad_c {
        return;
    }
    let (best_r, best_c) = find_best_real_audio_devices();
    let (saved_r, saved_c) = {
        let g = CORE.lock();
        (g.last_real_render_id.clone(), g.saved_real_capture_id.clone())
    };
    restore_real_defaults(
        if bad_r { saved_r.as_deref().or(best_r.as_deref()) } else { None },
        if bad_c { saved_c.as_deref().or(best_c.as_deref()) } else { None },
    );
}

pub fn set_vbcable_enabled(enabled: bool) -> bool {
    let (r_id, c_id) = find_vbcable_endpoints(true);
    if r_id.is_none() && c_id.is_none() {
        return false;
    }
    if !enabled {
        ensure_not_default_vbcable(r_id.as_deref(), c_id.as_deref());
    }
    let mut ok = false;
    unsafe {
        let _ = CoInitializeEx(None, COINIT_MULTITHREADED);
        if let Some(ref r) = r_id {
            ok |= policy_set_endpoint_visibility(r, enabled);
        }
        if let Some(ref c) = c_id {
            ok |= policy_set_endpoint_visibility(c, enabled);
        }
        CoUninitialize();
    }
    if ok {
        bump_device_epoch();
    }
    ok
}

pub fn ensure_idle_hidden() {
    {
        let g = CORE.lock();
        if g.phone_mic_active || g.standalone_sound_to_mic {
            return;
        }
    }
    if !has_vbcable_endpoints() {
        return;
    }
    set_vbcable_enabled(false);
}

pub fn guard_default_render(new_default_id: String) {
    if new_default_id.trim().is_empty() {
        return;
    }
    std::thread::spawn(move || {
        let mut is_vb = false;
        unsafe {
            let _ = CoInitializeEx(None, COINIT_MULTITHREADED);
            if let Ok(en) = CoCreateInstance::<_, IMMDeviceEnumerator>(&MMDeviceEnumerator, None, CLSCTX_ALL) {
                let id_w = crate::native::to_wide(&new_default_id);
                if let Ok(dev) = en.GetDevice(PCWSTR(id_w.as_ptr())) {
                    is_vb = is_vbcable_name(&read_device_friendly_name(&dev));
                }
            }
            CoUninitialize();
        }
        if !is_vb {
            CORE.lock().last_real_render_id = Some(new_default_id);
            return;
        }
        let (best_r, _) = find_best_real_audio_devices();
        let saved = CORE.lock().last_real_render_id.clone();
        let fallback = saved
            .filter(|s| !s.eq_ignore_ascii_case(&new_default_id))
            .or(best_r);
        if let Some(fb) = fallback {
            restore_real_defaults(Some(&fb), None);
        }
    });
}

pub fn get_state(err: &str) -> VirtualMicState {
    let g = CORE.lock();
    let eff = (g.phone_mic_active && g.mix_sound_with_mic) || g.standalone_sound_to_mic;
    VirtualMicState {
        active: g.phone_mic_active,
        mode: if g.phone_mic_active { g.active_mode.clone() } else { String::new() },
        vbcable: drivers::is_vbcable_installed(),
        sound_to_mic: eff,
        auto_default: g.auto_default_mic,
        err: err.to_string(),
    }
}

fn notify_state(err: &str) {
    let st = get_state(err);
    if let Some(cb) = STATE_CB.lock().clone() {
        cb(st);
    }
}

pub fn start_phone_mic(client_id: i32, auto_default: bool, sound_to_mic: bool) -> VirtualMicState {
    if !has_vbcable_endpoints() {
        {
            let mut g = CORE.lock();
            g.auto_default_mic = auto_default;
            g.mix_sound_with_mic = sound_to_mic;
            g.phone_mic_active = false;
            g.active_mode.clear();
        }
        let st = VirtualMicState {
            active: false,
            mode: String::new(),
            vbcable: false,
            sound_to_mic: false,
            auto_default,
            err: "VB-CABLE driver is not installed. Click 'Extra Drivers' in AllDeck on Windows to install.".into(),
        };
        if let Some(cb) = STATE_CB.lock().clone() {
            cb(st.clone());
        }
        return st;
    }

    let was_active = CORE.lock().phone_mic_active;
    if !was_active {
        let (real_r, real_c) = capture_current_non_vb_defaults();
        let mut g = CORE.lock();
        if real_r.is_some() {
            g.last_real_render_id = real_r;
        }
        if real_c.is_some() {
            g.saved_real_capture_id = real_c;
        }
    }
    {
        let mut g = CORE.lock();
        g.auto_default_mic = auto_default;
        g.mix_sound_with_mic = sound_to_mic;
        g.owner_client_id = client_id;
        g.phone_mic_active = true;
        g.last_packet_tick = tick_ms();
    }

    if let Err(err) = ensure_cable_and_pipeline(auto_default) {
        let hide = {
            let mut g = CORE.lock();
            g.phone_mic_active = false;
            g.active_mode.clear();
            !g.standalone_sound_to_mic
        };
        if hide {
            teardown_pipeline(true);
        }
        let st = get_state(&err);
        if let Some(cb) = STATE_CB.lock().clone() {
            cb(st.clone());
        }
        return st;
    }

    notify_state("");
    get_state("")
}

pub fn update_config(_client_id: i32, auto_default: bool, sound_to_mic: bool) {
    let (change_def, saved_cap) = {
        let mut g = CORE.lock();
        let prev = g.auto_default_mic;
        g.auto_default_mic = auto_default;
        g.mix_sound_with_mic = sound_to_mic;
        (g.phone_mic_active && prev != auto_default, g.saved_real_capture_id.clone())
    };
    if change_def {
        let (_, cap_id) = find_vbcable_endpoints(true);
        if auto_default {
            restore_real_defaults(None, cap_id.as_deref());
        } else if let Some(s) = saved_cap {
            restore_real_defaults(None, Some(&s));
        }
    }
    notify_state("");
}

pub fn set_sound_to_mic(on: bool) -> VirtualMicState {
    if on && !has_vbcable_endpoints() {
        CORE.lock().standalone_sound_to_mic = false;
        let err = "VB-CABLE driver is not installed. Click 'Extra Drivers' in AllDeck on Windows to install.";
        notify_state(err);
        return get_state(err);
    }

    let (need_start, need_stop) = {
        let mut g = CORE.lock();
        if g.phone_mic_active {
            g.mix_sound_with_mic = on;
            if !on {
                g.standalone_sound_to_mic = false;
            }
            (false, false)
        } else {
            g.standalone_sound_to_mic = on;
            if on && !g.pipeline_running {
                (true, false)
            } else if !on {
                (false, true)
            } else {
                (false, false)
            }
        }
    };

    if need_start {
        let (real_r, real_c) = capture_current_non_vb_defaults();
        {
            let mut g = CORE.lock();
            if real_r.is_some() {
                g.last_real_render_id = real_r;
            }
            if g.saved_real_capture_id.is_none() {
                g.saved_real_capture_id = real_c;
            }
        }
        if let Err(err) = ensure_cable_and_pipeline(false) {
            CORE.lock().standalone_sound_to_mic = false;
            notify_state(&err);
            return get_state(&err);
        }
    } else if need_stop {
        teardown_pipeline(true);
    }

    notify_state("");
    get_state("")
}

pub fn stop_phone_mic(client_id: i32) {
    let (changed, hide_all, restore_cap) = {
        let mut g = CORE.lock();
        if client_id >= 0 && g.owner_client_id >= 0 && client_id != g.owner_client_id {
            return;
        }
        let changed = g.phone_mic_active;
        g.phone_mic_active = false;
        g.active_mode.clear();
        g.owner_client_id = -1;
        if !g.standalone_sound_to_mic {
            (changed, true, None)
        } else {
            (changed, false, g.saved_real_capture_id.clone())
        }
    };
    reset_voice();
    if hide_all {
        teardown_pipeline(true);
    } else if let Some(cap) = restore_cap {
        restore_real_defaults(None, Some(&cap));
    }
    if changed {
        notify_state("");
    }
}

pub fn on_client_disconnected(client_id: i32, any_authed_left: bool) {
    let (changed, teardown) = {
        let mut g = CORE.lock();
        let mut ch = false;
        if g.phone_mic_active && (g.owner_client_id == client_id || !any_authed_left) {
            g.phone_mic_active = false;
            g.active_mode.clear();
            g.owner_client_id = -1;
            ch = true;
        }
        if !any_authed_left && g.standalone_sound_to_mic {
            g.standalone_sound_to_mic = false;
            ch = true;
        }
        (ch, !g.phone_mic_active && !g.standalone_sound_to_mic)
    };
    if teardown {
        teardown_pipeline(true);
    }
    if changed {
        notify_state("");
    }
}

pub fn shutdown() {
    {
        let mut g = CORE.lock();
        g.phone_mic_active = false;
        g.standalone_sound_to_mic = false;
        g.active_mode.clear();
        g.owner_client_id = -1;
    }
    teardown_pipeline(true);
}

fn reset_voice() {
    let mut vb = voice_buf().lock();
    for s in &mut vb.slots {
        s.valid = false;
    }
    vb.has_sync = false;
    vb.plc_streak = 0;
}

fn ensure_cable_and_pipeline(want_default_capture: bool) -> Result<(), String> {
    set_vbcable_enabled(true);
    let (mut render_id, mut capture_id) = (None, None);
    for _ in 0..14 {
        let (r, c) = find_vbcable_endpoints(false);
        if r.is_some() {
            render_id = r;
            capture_id = c;
            break;
        }
        std::thread::sleep(Duration::from_millis(100));
    }
    let Some(rid) = render_id else {
        return Err("VB-CABLE audio device is disabled or unavailable. Try restarting PC after first install.".into());
    };

    // Guard real default speaker
    let (best_r, _) = find_best_real_audio_devices();
    let keep_r = CORE.lock().last_real_render_id.clone().or(best_r);
    if let Some(ref kr) = keep_r {
        restore_real_defaults(Some(kr), None);
    }
    if want_default_capture {
        if let Some(ref cid) = capture_id {
            restore_real_defaults(None, Some(cid));
        }
    }

    let mut g = CORE.lock();
    if !g.phone_mic_active && !g.standalone_sound_to_mic {
        drop(g);
        teardown_pipeline(true);
        return Err(String::new());
    }
    if g.pipeline_running {
        return Ok(());
    }
    let stop = Arc::new(AtomicBool::new(false));
    g.pipeline_stop = Some(stop.clone());
    g.pipeline_running = true;
    let gen = PIPE_GEN.fetch_add(1, Ordering::AcqRel) + 1;
    drop(g);

    let _ = std::thread::Builder::new()
        .name("AllDeck.VirtualMicRender".into())
        .spawn(move || virtual_mic_render_loop(rid, stop, gen));
    Ok(())
}

fn teardown_pipeline(hide_cable: bool) {
    let (stop, saved_cap) = {
        let mut g = CORE.lock();
        g.pipeline_running = false;
        PIPE_GEN.fetch_add(1, Ordering::AcqRel);
        (g.pipeline_stop.take(), g.saved_real_capture_id.take())
    };
    if let Some(s) = stop {
        s.store(true, Ordering::Release);
    }
    *SB_CLIP.lock() = None;
    reset_voice();

    if let Some(cap) = saved_cap {
        restore_real_defaults(None, Some(&cap));
    }
    if hide_cable {
        set_vbcable_enabled(false);
    }
    bump_device_epoch();
}

pub fn push_voice_opus(
    client_id: i32,
    seq: u32,
    opus_data: &[u8],
    muted: bool,
    mode: &str,
    red_data: Option<&[u8]>,
) {
    let mode_changed = {
        let mut g = CORE.lock();
        if !g.phone_mic_active || (g.owner_client_id >= 0 && g.owner_client_id != client_id) {
            return;
        }
        g.last_packet_tick = tick_ms();
        if g.active_mode != mode {
            g.active_mode = mode.to_string();
            true
        } else {
            false
        }
    };
    if let Some(red) = red_data {
        if !red.is_empty() && seq > 0 {
            enqueue_opus(seq.wrapping_sub(1), red, false);
        }
    }
    enqueue_opus(seq, opus_data, muted);
    if mode_changed {
        notify_state("");
    }
}

fn enqueue_opus(seq: u32, data: &[u8], muted: bool) {
    if data.len() > 512 {
        return;
    }
    let mut vb = voice_buf().lock();
    if !vb.has_sync {
        vb.has_sync = true;
        vb.next_play_seq = seq;
        vb.highest_seq = seq;
    } else {
        let delta = seq.wrapping_sub(vb.next_play_seq) as i32;
        if delta < -2 {
            return;
        }
        if delta > 24 {
            for s in &mut vb.slots {
                s.valid = false;
            }
            vb.next_play_seq = seq;
            vb.highest_seq = seq;
        } else if (seq.wrapping_sub(vb.highest_seq) as i32) > 0 {
            vb.highest_seq = seq;
        }
    }
    let sl = &mut vb.slots[(seq as usize) & SLOT_MASK];
    if sl.valid && sl.seq == seq {
        return;
    }
    sl.valid = true;
    sl.seq = seq;
    sl.muted = muted;
    sl.len = data.len();
    if !data.is_empty() {
        sl.data[..data.len()].copy_from_slice(data);
    }
}

pub fn play_sound_clip(path: &Path, vol: f32) {
    if !should_inject_soundboard() {
        return;
    }
    if !CORE.lock().pipeline_running {
        if ensure_cable_and_pipeline(false).is_err() {
            return;
        }
    }
    let rate = TARGET_RATE.load(Ordering::Acquire).max(16_000) as u32;
    let path_buf = path.to_path_buf();
    std::thread::spawn(move || {
        if let Ok((samples, _dur_ms)) = decode_audio_file_stereo_f32(&path_buf, rate, vol) {
            *SB_CLIP.lock() = Some(SoundClipPcm { samples, pos: 0 });
        }
    });
}

pub fn stop_sound_clip() {
    *SB_CLIP.lock() = None;
}

/// Decodes MP3/WAV/OGG/FLAC/M4A via pure-Rust `symphonia` into stereo f32 at `target_rate`.
pub fn decode_audio_file_stereo_f32(
    path: &Path,
    target_rate: u32,
    vol: f32,
) -> Result<(Vec<f32>, i32), String> {
    let file = File::open(path).map_err(|e| e.to_string())?;
    let mss = MediaSourceStream::new(Box::new(file), Default::default());
    let mut hint = Hint::new();
    if let Some(ext) = path.extension().and_then(|e| e.to_str()) {
        hint.with_extension(ext);
    }
    let probed = symphonia::default::get_probe()
        .format(&hint, mss, &FormatOptions::default(), &MetadataOptions::default())
        .map_err(|e| format!("Audio format unsupported: {e}"))?;
    let mut format = probed.format;
    let track = format
        .default_track()
        .ok_or_else(|| "No audio track found".to_string())?;
    let track_id = track.id;
    let src_rate = track.codec_params.sample_rate.unwrap_or(48_000);
    let mut decoder = symphonia::default::get_codecs()
        .make(&track.codec_params, &DecoderOptions::default())
        .map_err(|e| format!("Audio codec error: {e}"))?;

    let mut raw_stereo = Vec::<f32>::new();
    let mut sample_buf: Option<SampleBuffer<f32>> = None;

    while let Ok(pkt) = format.next_packet() {
        if pkt.track_id() != track_id {
            continue;
        }
        let Ok(decoded) = decoder.decode(&pkt) else {
            continue;
        };
        let spec = *decoded.spec();
        let ch = spec.channels.count().max(1);
        let frames = decoded.frames();
        let buf = sample_buf.get_or_insert_with(|| SampleBuffer::<f32>::new(decoded.capacity() as u64, spec));
        buf.copy_interleaved_ref(decoded);
        let samples = buf.samples();
        raw_stereo.reserve(frames * 2);
        if ch == 1 {
            for &s in samples.iter().take(frames) {
                let v = s * vol;
                raw_stereo.push(v);
                raw_stereo.push(v);
            }
        } else {
            for f in 0..frames {
                let base = f * ch;
                raw_stereo.push(samples[base] * vol);
                raw_stereo.push(samples[base + 1] * vol);
            }
        }
        // Cap at 180 seconds stereo (~68 MB max) for safety
        if raw_stereo.len() > (src_rate as usize) * 2 * 180 {
            break;
        }
    }

    let in_frames = raw_stereo.len() / 2;
    let dur_ms = ((in_frames as f64 * 1000.0) / src_rate.max(1) as f64).round() as i32;
    if src_rate == target_rate || in_frames < 2 {
        return Ok((raw_stereo, dur_ms));
    }

    // Fast linear resample to target WASAPI mix rate
    let out_frames = ((in_frames as f64) * (target_rate as f64) / (src_rate as f64)).round() as usize;
    let mut out = Vec::with_capacity(out_frames * 2);
    let step = src_rate as f64 / target_rate as f64;
    let mut pos = 0.0f64;
    for _ in 0..out_frames {
        let i0 = (pos as usize).min(in_frames - 1);
        let i1 = (i0 + 1).min(in_frames - 1);
        let frac = (pos - i0 as f64) as f32;
        let l = raw_stereo[i0 * 2] + (raw_stereo[i1 * 2] - raw_stereo[i0 * 2]) * frac;
        let r = raw_stereo[i0 * 2 + 1] + (raw_stereo[i1 * 2 + 1] - raw_stereo[i0 * 2 + 1]) * frac;
        out.push(l);
        out.push(r);
        pos += step;
    }
    Ok((out, dur_ms))
}

fn virtual_mic_render_loop(render_id: String, stop: Arc<AtomicBool>, my_gen: u64) {
    let _mmcss = MmcssGuard::register("Pro Audio");
    let timer = HighResTimer::new();
    let mut decoder = OpusDec::new(MIX_RATE as i32, 1);
    let mut dec_pcm = [0i16; FRAME_SAMPLES];
    let mut voice_carry = [0f32; FRAME_SAMPLES];
    let mut carry_pos = FRAME_SAMPLES;

    unsafe {
        let _ = CoInitializeEx(None, COINIT_MULTITHREADED);
        if let Ok(en) = CoCreateInstance::<_, IMMDeviceEnumerator>(&MMDeviceEnumerator, None, CLSCTX_ALL) {
            let id_w = crate::native::to_wide(&render_id);
            if let Ok(dev) = en.GetDevice(PCWSTR(id_w.as_ptr())) {
                if let Ok(ac) = dev.Activate::<IAudioClient>(CLSCTX_ALL, None) {
                    if let Ok(fmt_ptr) = ac.GetMixFormat() {
                        let fmt = *fmt_ptr;
                        let out_rate = fmt.nSamplesPerSec.clamp(16_000, 192_000);
                        let out_ch = fmt.nChannels.max(1) as usize;
                        let out_bits = fmt.wBitsPerSample;
                        let is_float = fmt.wFormatTag == 3
                            || (fmt.wFormatTag == 0xFFFE && {
                                let ext = *(fmt_ptr as *const WAVEFORMATEXTENSIBLE);
                                ext.SubFormat.data1 == 3
                            });
                        TARGET_RATE.store(out_rate as i32, Ordering::Release);

                        // 40 ms shared buffer
                        let init_ok = ac
                            .Initialize(AUDCLNT_SHAREMODE_SHARED, 0, 400_000, 0, fmt_ptr, None)
                            .is_ok();
                        CoTaskMemFree(Some(fmt_ptr as *const _));

                        if init_ok {
                            if let (Ok(buf_frames), Ok(render)) =
                                (ac.GetBufferSize(), ac.GetService::<IAudioRenderClient>())
                            {
                                let _ = ac.Start();
                                let rs_step = MIX_RATE as f64 / out_rate as f64;
                                let mut rs_phase = 0.0f64;
                                let mut cur_v = 0.0f32;
                                let mut next_v = 0.0f32;

                                while !stop.load(Ordering::Acquire)
                                    && PIPE_GEN.load(Ordering::Acquire) == my_gen
                                {
                                    let pad = ac.GetCurrentPadding().unwrap_or(buf_frames);
                                    let avail = buf_frames.saturating_sub(pad);
                                    if avail > 0 {
                                        if let Ok(ptr) = render.GetBuffer(avail) {
                                            let frames = avail as usize;
                                            let mut sb_lock = SB_CLIP.lock();

                                            for f in 0..frames {
                                                // Pull 48 kHz mono voice sample (resampled if device != 48 kHz)
                                                let voice_s = if out_rate == MIX_RATE {
                                                    if carry_pos >= FRAME_SAMPLES {
                                                        decode_next_voice_frame(
                                                            decoder.as_mut(),
                                                            &mut dec_pcm,
                                                            &mut voice_carry,
                                                        );
                                                        carry_pos = 0;
                                                    }
                                                    let s = voice_carry[carry_pos];
                                                    carry_pos += 1;
                                                    s
                                                } else {
                                                    while rs_phase >= 1.0 {
                                                        rs_phase -= 1.0;
                                                        cur_v = next_v;
                                                        if carry_pos >= FRAME_SAMPLES {
                                                            decode_next_voice_frame(
                                                                decoder.as_mut(),
                                                                &mut dec_pcm,
                                                                &mut voice_carry,
                                                            );
                                                            carry_pos = 0;
                                                        }
                                                        next_v = voice_carry[carry_pos];
                                                        carry_pos += 1;
                                                    }
                                                    let s = cur_v + (next_v - cur_v) * (rs_phase as f32);
                                                    rs_phase += rs_step;
                                                    s
                                                };

                                                // Mix stereo Soundboard clip if playing
                                                let (mut l, mut r) = (voice_s, voice_s);
                                                if let Some(clip) = sb_lock.as_mut() {
                                                    if clip.pos + 1 < clip.samples.len() {
                                                        l += clip.samples[clip.pos];
                                                        r += clip.samples[clip.pos + 1];
                                                        clip.pos += 2;
                                                    } else {
                                                        *sb_lock = None;
                                                    }
                                                }
                                                if l.abs() > 0.92 {
                                                    l = l.tanh();
                                                }
                                                if r.abs() > 0.92 {
                                                    r = r.tanh();
                                                }

                                                if is_float && out_bits == 32 {
                                                    let dst = (ptr as *mut f32).add(f * out_ch);
                                                    if out_ch == 1 {
                                                        *dst = (l + r) * 0.5;
                                                    } else {
                                                        *dst = l;
                                                        *dst.add(1) = r;
                                                        for c in 2..out_ch {
                                                            *dst.add(c) = 0.0;
                                                        }
                                                    }
                                                } else if out_bits == 16 {
                                                    let dst = (ptr as *mut i16).add(f * out_ch);
                                                    let sl = (l * 32767.0).clamp(-32768.0, 32767.0) as i16;
                                                    let sr = (r * 32767.0).clamp(-32768.0, 32767.0) as i16;
                                                    if out_ch == 1 {
                                                        *dst = ((sl as i32 + sr as i32) / 2) as i16;
                                                    } else {
                                                        *dst = sl;
                                                        *dst.add(1) = sr;
                                                        for c in 2..out_ch {
                                                            *dst.add(c) = 0;
                                                        }
                                                    }
                                                }
                                            }
                                            drop(sb_lock);
                                            let _ = render.ReleaseBuffer(avail, 0);
                                        }
                                    }
                                    timer.wait_us(8_000);
                                }
                                let _ = ac.Stop();
                            }
                        }
                    }
                }
            }
        }
        CoUninitialize();
    }
    let mut g = CORE.lock();
    if PIPE_GEN.load(Ordering::Acquire) == my_gen {
        g.pipeline_running = false;
    }
}

fn decode_next_voice_frame(
    decoder: Option<&mut OpusDec>,
    dec_pcm: &mut [i16; FRAME_SAMPLES],
    out: &mut [f32; FRAME_SAMPLES],
) {
    let mut pkt_buf = [0u8; 512];
    let mut pkt_len = 0usize;
    let mut has_pkt = false;
    let mut muted = false;
    let mut run_plc = false;

    {
        let mut vb = voice_buf().lock();
        if !vb.has_sync {
            out.fill(0.0);
            return;
        }
        let queued = vb.highest_seq.wrapping_sub(vb.next_play_seq) as i32 + 1;
        if queued > 5 {
            vb.next_play_seq = vb.highest_seq.wrapping_sub(1);
        }
        let idx = (vb.next_play_seq as usize) & SLOT_MASK;
        if vb.slots[idx].valid && vb.slots[idx].seq == vb.next_play_seq {
            let sl = &mut vb.slots[idx];
            sl.valid = false;
            muted = sl.muted;
            pkt_len = sl.len;
            if !muted && pkt_len > 0 {
                pkt_buf[..pkt_len].copy_from_slice(&sl.data[..pkt_len]);
                has_pkt = true;
            }
            vb.next_play_seq = vb.next_play_seq.wrapping_add(1);
            vb.plc_streak = 0;
        } else if (vb.highest_seq.wrapping_sub(vb.next_play_seq) as i32) >= 1 {
            vb.next_play_seq = vb.next_play_seq.wrapping_add(1);
            vb.plc_streak += 1;
            run_plc = vb.plc_streak <= 3;
        } else {
            vb.plc_streak += 1;
            run_plc = vb.plc_streak == 1;
            if vb.plc_streak > 12 {
                vb.has_sync = false;
            }
        }
    }

    if muted || (!has_pkt && !run_plc) {
        out.fill(0.0);
        return;
    }
    let Some(dec) = decoder else {
        out.fill(0.0);
        return;
    };
    let slice = if has_pkt { Some(&pkt_buf[..pkt_len]) } else { None };
    if let Some(n) = dec.decode(slice, dec_pcm, FRAME_SAMPLES) {
        let lim = n.min(FRAME_SAMPLES);
        for i in 0..lim {
            out[i] = dec_pcm[i] as f32 / 32768.0;
        }
        out[lim..].fill(0.0);
    } else {
        out.fill(0.0);
    }
}

#[allow(dead_code)]
pub const PKEY_DEVICE_FRIENDLY_NAME: PROPERTYKEY = PROPERTYKEY {
    fmtid: windows::core::GUID::from_u128(0xa45c254e_df1c_4efd_8020_67d146a850e0),
    pid: 14,
};
pub const _STGM_READ: windows::Win32::System::Com::STGM = STGM_READ;
pub const _IMM_DEV_MARKER: Option<IMMDevice> = None;
