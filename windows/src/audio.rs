use std::collections::{HashMap, HashSet, VecDeque};
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicI32, AtomicI64, AtomicU64, Ordering};
use std::sync::{Arc, OnceLock};
use std::time::Duration;

use base64::engine::general_purpose::STANDARD as B64;
use base64::Engine;
use parking_lot::{Condvar, Mutex};
use serde::Serialize;

use windows::core::{implement, Interface, PCWSTR};
use windows::Win32::Devices::FunctionDiscovery::PKEY_Device_FriendlyName;
use windows::Win32::Media::Audio::Endpoints::{
    IAudioEndpointVolume, IAudioEndpointVolumeCallback, IAudioEndpointVolumeCallback_Impl,
};
use windows::Win32::Media::Audio::{
    eCapture, eMultimedia, eRender, AudioSessionStateActive, AudioSessionStateExpired,
    IAudioCaptureClient, IAudioClient, IAudioRenderClient, IAudioSessionControl2,
    IAudioSessionManager2, IMMDevice, IMMDeviceEnumerator, IMMNotificationClient,
    IMMNotificationClient_Impl, ISimpleAudioVolume, MMDeviceEnumerator,
    AUDCLNT_BUFFERFLAGS_SILENT, AUDCLNT_SHAREMODE_SHARED, AUDCLNT_STREAMFLAGS_LOOPBACK,
    AUDIO_VOLUME_NOTIFICATION_DATA, DEVICE_STATE, DEVICE_STATE_ACTIVE, EDataFlow, ERole,
    WAVEFORMATEXTENSIBLE,
};
use windows::Win32::System::Com::{
    CoCreateInstance, CoInitializeEx, CoTaskMemFree, CoUninitialize, CLSCTX_ALL,
    COINIT_MULTITHREADED, STGM_READ,
};
use windows::Win32::UI::Shell::PropertiesSystem::PROPERTYKEY;

use crate::actions::try_get_process_exe_path;
use crate::audio_mic;
use crate::config::app_data_dir;
use crate::native::{policy_set_default_endpoint, tick_ms, to_wide, HighResTimer, MmcssGuard};
use crate::opus_codec::OpusEnc;

pub const SYSTEM_SOUNDS_NAME: &str = "System Sounds";
pub const OPUS_FRAME_SAMPLES: usize = 480; // 10.0 ms @ 48 kHz stereo

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct AudioSnap {
    pub vol: i32,
    pub muted: bool,
    pub mic: String,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct MixerItem {
    pub pid: i32,
    pub name: String,
    pub vol: i32,
    pub muted: bool,
    pub dev: String,
    #[serde(rename = "devId")]
    pub dev_id: String,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct AudioOutputDevice {
    pub id: String,
    pub name: String,
    #[serde(rename = "def")]
    pub is_default: bool,
}

// ---- Shared COM device helpers ----
pub fn read_device_id(dev: &IMMDevice) -> Option<String> {
    unsafe {
        let p = dev.GetId().ok()?;
        let s = p.to_string().ok();
        CoTaskMemFree(Some(p.0 as *const _));
        s
    }
}

pub fn read_device_friendly_name(dev: &IMMDevice) -> String {
    unsafe {
        let Ok(store) = dev.OpenPropertyStore(STGM_READ) else {
            return String::new();
        };
        let Ok(pv) = store.GetValue(&PKEY_Device_FriendlyName) else {
            return String::new();
        };
        pv.to_string()
    }
}

// ---- AudioController (Event-driven volume + coalescing queues + per-app mixer) ----
static DEVICE_EPOCH: AtomicI32 = AtomicI32::new(0);
static AUDIO_DIRTY: AtomicI32 = AtomicI32::new(1);
static LAST_APP_TOUCH: AtomicI64 = AtomicI64::new(0);

static AUDIO_CHANGED_CB: Mutex<Option<Arc<dyn Fn() + Send + Sync>>> = Mutex::new(None);
static MIXER_DIRTY_CB: Mutex<Option<Arc<dyn Fn() + Send + Sync>>> = Mutex::new(None);
static DEFAULT_OUT_CHANGED_CB: Mutex<Option<Arc<dyn Fn(String) + Send + Sync>>> = Mutex::new(None);

pub fn set_callbacks(
    on_audio: Arc<dyn Fn() + Send + Sync>,
    on_mixer: Arc<dyn Fn() + Send + Sync>,
    on_default_out: Arc<dyn Fn(String) + Send + Sync>,
) {
    *AUDIO_CHANGED_CB.lock() = Some(on_audio);
    *MIXER_DIRTY_CB.lock() = Some(on_mixer);
    *DEFAULT_OUT_CHANGED_CB.lock() = Some(on_default_out);
}

pub fn mark_dirty() {
    AUDIO_DIRTY.store(1, Ordering::Release);
}

pub fn consume_dirty() -> bool {
    AUDIO_DIRTY.swap(0, Ordering::AcqRel) != 0
}

pub fn bump_device_epoch() {
    DEVICE_EPOCH.fetch_add(1, Ordering::AcqRel);
    AUDIO_DIRTY.store(1, Ordering::Release);
}

pub fn last_app_touch_tick() -> i64 {
    LAST_APP_TOUCH.load(Ordering::Acquire)
}

fn fire_audio_changed() {
    AUDIO_DIRTY.store(1, Ordering::Release);
    if let Some(cb) = AUDIO_CHANGED_CB.lock().clone() {
        cb();
    }
}

fn fire_mixer_dirty() {
    if let Some(cb) = MIXER_DIRTY_CB.lock().clone() {
        cb();
    }
}

#[implement(IAudioEndpointVolumeCallback)]
struct VolumeNotifyCb;

impl IAudioEndpointVolumeCallback_Impl for VolumeNotifyCb_Impl {
    fn OnNotify(&self, _pdata: *mut AUDIO_VOLUME_NOTIFICATION_DATA) -> windows::core::Result<()> {
        fire_audio_changed();
        Ok(())
    }
}

struct CachedMic {
    state: String,
    epoch: i32,
    tick: i64,
}

static MIC_CACHE: Mutex<CachedMic> = Mutex::new(CachedMic {
    state: String::new(),
    epoch: -1,
    tick: 0,
});

// Persistent volume watcher thread so COM endpoint callback stays alive in MTA cleanly
static VOL_WATCH_STOP: Mutex<Option<Arc<AtomicBool>>> = Mutex::new(None);

pub fn start_volume_watcher() {
    let mut g = VOL_WATCH_STOP.lock();
    if g.is_some() {
        return;
    }
    let stop = Arc::new(AtomicBool::new(false));
    *g = Some(stop.clone());
    drop(g);
    let _ = std::thread::Builder::new()
        .name("AllDeck.VolWatch".into())
        .spawn(move || unsafe {
            let _ = CoInitializeEx(None, COINIT_MULTITHREADED);
            let cb: IAudioEndpointVolumeCallback = VolumeNotifyCb.into();
            let mut hooked_vol: Option<IAudioEndpointVolume> = None;
            let mut last_epoch = -1;
            while !stop.load(Ordering::Acquire) {
                let ep = DEVICE_EPOCH.load(Ordering::Acquire);
                if ep != last_epoch || hooked_vol.is_none() {
                    if let Some(old) = hooked_vol.take() {
                        let _ = old.UnregisterControlChangeNotify(&cb);
                    }
                    if let Ok(en) = CoCreateInstance::<_, IMMDeviceEnumerator>(&MMDeviceEnumerator, None, CLSCTX_ALL) {
                        if let Ok(dev) = en.GetDefaultAudioEndpoint(eRender, eMultimedia) {
                            if let Ok(vol) = dev.Activate::<IAudioEndpointVolume>(CLSCTX_ALL, None) {
                                if vol.RegisterControlChangeNotify(&cb).is_ok() {
                                    hooked_vol = Some(vol);
                                    last_epoch = ep;
                                }
                            }
                        }
                    }
                }
                std::thread::sleep(Duration::from_millis(400));
            }
            if let Some(old) = hooked_vol.take() {
                let _ = old.UnregisterControlChangeNotify(&cb);
            }
            CoUninitialize();
        });
}

pub fn stop_volume_watcher() {
    if let Some(s) = VOL_WATCH_STOP.lock().take() {
        s.store(true, Ordering::Release);
    }
}

pub fn trim_idle() {
    let mut m = MIC_CACHE.lock();
    m.epoch = -1;
    m.tick = 0;
    drop(m);
    PROC_NAMES.get_or_init(|| Mutex::new(HashMap::new())).lock().clear();
    AUDIO_DIRTY.store(1, Ordering::Release);
}

pub fn snapshot() -> AudioSnap {
    let mut vol = 0i32;
    let mut muted = false;
    let cur_epoch = DEVICE_EPOCH.load(Ordering::Acquire);
    let now = tick_ms();

    unsafe {
        let _ = CoInitializeEx(None, COINIT_MULTITHREADED);
        if let Ok(en) = CoCreateInstance::<_, IMMDeviceEnumerator>(&MMDeviceEnumerator, None, CLSCTX_ALL) {
            if let Ok(dev) = en.GetDefaultAudioEndpoint(eRender, eMultimedia) {
                if let Ok(ev) = dev.Activate::<IAudioEndpointVolume>(CLSCTX_ALL, None) {
                    if let Ok(v) = ev.GetMasterVolumeLevelScalar() {
                        vol = (v * 100.0).round() as i32;
                    }
                    if let Ok(m) = ev.GetMute() {
                        muted = m.as_bool();
                    }
                }
            }
            let need_mic = {
                let mc = MIC_CACHE.lock();
                mc.epoch != cur_epoch || now - mc.tick >= 5000 || mc.state.is_empty()
            };
            if need_mic {
                let mic_st = read_mic_state(&en);
                let mut mc = MIC_CACHE.lock();
                mc.state = mic_st;
                mc.epoch = cur_epoch;
                mc.tick = now;
            }
        }
        CoUninitialize();
    }

    let mic = {
        let mc = MIC_CACHE.lock();
        if mc.state.is_empty() { "none".to_string() } else { mc.state.clone() }
    };
    AudioSnap { vol, muted, mic }
}

unsafe fn read_mic_state(en: &IMMDeviceEnumerator) -> String {
    let Ok(col) = en.EnumAudioEndpoints(eCapture, DEVICE_STATE_ACTIVE) else {
        return "none".into();
    };
    let cnt = col.GetCount().unwrap_or(0);
    if cnt == 0 {
        return "none".into();
    }
    let mut any_on = false;
    for i in 0..cnt {
        if let Ok(d) = col.Item(i) {
            if let Ok(ev) = d.Activate::<IAudioEndpointVolume>(CLSCTX_ALL, None) {
                if let Ok(m) = ev.GetMute() {
                    if !m.as_bool() {
                        any_on = true;
                        break;
                    }
                }
            }
        }
    }
    if any_on { "on".into() } else { "off".into() }
}

// ---- Coalescing master volume worker ----
struct VolQueue {
    abs_vol: Option<i32>,
    step: i32,
    running: bool,
}
static VOL_SYNC: OnceLock<(Mutex<VolQueue>, Condvar)> = OnceLock::new();

fn vol_sync() -> &'static (Mutex<VolQueue>, Condvar) {
    VOL_SYNC.get_or_init(|| {
        (
            Mutex::new(VolQueue {
                abs_vol: None,
                step: 0,
                running: false,
            }),
            Condvar::new(),
        )
    })
}

pub fn queue_volume(v: i32) {
    let v = v.clamp(0, 100);
    let (mtx, cv) = vol_sync();
    let start = {
        let mut q = mtx.lock();
        q.abs_vol = Some(v);
        q.step = 0;
        if q.running {
            cv.notify_one();
            false
        } else {
            q.running = true;
            true
        }
    };
    if start {
        std::thread::spawn(vol_worker_loop);
    }
}

pub fn queue_step(delta: i32) {
    if delta == 0 {
        return;
    }
    let (mtx, cv) = vol_sync();
    let start = {
        let mut q = mtx.lock();
        if let Some(av) = q.abs_vol {
            q.abs_vol = Some((av + delta).clamp(0, 100));
        } else {
            q.step += delta;
        }
        if q.running {
            cv.notify_one();
            false
        } else {
            q.running = true;
            true
        }
    };
    if start {
        std::thread::spawn(vol_worker_loop);
    }
}

fn vol_worker_loop() {
    let (mtx, cv) = vol_sync();
    let mut last_notify = 0i64;
    unsafe {
        let _ = CoInitializeEx(None, COINIT_MULTITHREADED);
        let en = CoCreateInstance::<_, IMMDeviceEnumerator>(&MMDeviceEnumerator, None, CLSCTX_ALL).ok();
        let mut cached_vol: Option<IAudioEndpointVolume> = None;
        let mut cached_epoch = -1;

        loop {
            let (abs_vol, step) = {
                let mut q = mtx.lock();
                if q.abs_vol.is_none() && q.step == 0 {
                    cv.wait_for(&mut q, Duration::from_millis(140));
                    if q.abs_vol.is_none() && q.step == 0 {
                        q.running = false;
                        break;
                    }
                }
                let r = (q.abs_vol.take(), q.step);
                q.step = 0;
                r
            };

            let ep = DEVICE_EPOCH.load(Ordering::Acquire);
            if cached_vol.is_none() || cached_epoch != ep {
                cached_vol = en
                    .as_ref()
                    .and_then(|e| e.GetDefaultAudioEndpoint(eRender, eMultimedia).ok())
                    .and_then(|d| d.Activate::<IAudioEndpointVolume>(CLSCTX_ALL, None).ok());
                cached_epoch = ep;
            }
            if let Some(ref ev) = cached_vol {
                let target = match abs_vol {
                    Some(v) => v.clamp(0, 100),
                    None => {
                        let cur = (ev.GetMasterVolumeLevelScalar().unwrap_or(0.0) * 100.0).round() as i32;
                        (cur + step).clamp(0, 100)
                    }
                };
                if ev.SetMasterVolumeLevelScalar(target as f32 / 100.0, std::ptr::null()).is_err() {
                    cached_vol = None;
                } else if target > 0 && ev.GetMute().map(|m| m.as_bool()).unwrap_or(false) {
                    let _ = ev.SetMute(false, std::ptr::null());
                }
            }

            let now = tick_ms();
            if now - last_notify >= 150 {
                last_notify = now;
                fire_audio_changed();
            }
        }
        drop(cached_vol);
        drop(en);
        CoUninitialize();
    }
    fire_audio_changed();
}

pub fn set_volume(v: i32) {
    let v = v.clamp(0, 100);
    unsafe {
        let _ = CoInitializeEx(None, COINIT_MULTITHREADED);
        if let Ok(en) = CoCreateInstance::<_, IMMDeviceEnumerator>(&MMDeviceEnumerator, None, CLSCTX_ALL) {
            if let Ok(d) = en.GetDefaultAudioEndpoint(eRender, eMultimedia) {
                if let Ok(ev) = d.Activate::<IAudioEndpointVolume>(CLSCTX_ALL, None) {
                    let _ = ev.SetMasterVolumeLevelScalar(v as f32 / 100.0, std::ptr::null());
                    if v > 0 && ev.GetMute().map(|m| m.as_bool()).unwrap_or(false) {
                        let _ = ev.SetMute(false, std::ptr::null());
                    }
                    mark_dirty();
                }
            }
        }
        CoUninitialize();
    }
}

pub fn step_volume(delta: i32) {
    unsafe {
        let _ = CoInitializeEx(None, COINIT_MULTITHREADED);
        if let Ok(en) = CoCreateInstance::<_, IMMDeviceEnumerator>(&MMDeviceEnumerator, None, CLSCTX_ALL) {
            if let Ok(d) = en.GetDefaultAudioEndpoint(eRender, eMultimedia) {
                if let Ok(ev) = d.Activate::<IAudioEndpointVolume>(CLSCTX_ALL, None) {
                    let cur = (ev.GetMasterVolumeLevelScalar().unwrap_or(0.0) * 100.0).round() as i32;
                    let v = (cur + delta).clamp(0, 100);
                    let _ = ev.SetMasterVolumeLevelScalar(v as f32 / 100.0, std::ptr::null());
                    if v > 0 && ev.GetMute().map(|m| m.as_bool()).unwrap_or(false) {
                        let _ = ev.SetMute(false, std::ptr::null());
                    }
                    mark_dirty();
                }
            }
        }
        CoUninitialize();
    }
}

pub fn toggle_mute() {
    unsafe {
        let _ = CoInitializeEx(None, COINIT_MULTITHREADED);
        if let Ok(en) = CoCreateInstance::<_, IMMDeviceEnumerator>(&MMDeviceEnumerator, None, CLSCTX_ALL) {
            if let Ok(d) = en.GetDefaultAudioEndpoint(eRender, eMultimedia) {
                if let Ok(ev) = d.Activate::<IAudioEndpointVolume>(CLSCTX_ALL, None) {
                    if let Ok(m) = ev.GetMute() {
                        let _ = ev.SetMute(!m.as_bool(), std::ptr::null());
                        mark_dirty();
                    }
                }
            }
        }
        CoUninitialize();
    }
}

pub fn toggle_mic() -> bool {
    let mut ok = false;
    let mut next_state = "off";
    unsafe {
        let _ = CoInitializeEx(None, COINIT_MULTITHREADED);
        if let Ok(en) = CoCreateInstance::<_, IMMDeviceEnumerator>(&MMDeviceEnumerator, None, CLSCTX_ALL) {
            if let Ok(col) = en.EnumAudioEndpoints(eCapture, DEVICE_STATE_ACTIVE) {
                let cnt = col.GetCount().unwrap_or(0);
                if cnt > 0 {
                    let mut devs = Vec::with_capacity(cnt as usize);
                    let mut any_on = false;
                    for i in 0..cnt {
                        if let Ok(d) = col.Item(i) {
                            if let Ok(ev) = d.Activate::<IAudioEndpointVolume>(CLSCTX_ALL, None) {
                                if !ev.GetMute().map(|m| m.as_bool()).unwrap_or(true) {
                                    any_on = true;
                                }
                                devs.push(ev);
                            }
                        }
                    }
                    for ev in devs {
                        let _ = ev.SetMute(any_on, std::ptr::null());
                    }
                    next_state = if any_on { "off" } else { "on" };
                    ok = true;
                }
            }
        }
        CoUninitialize();
    }
    if ok {
        let mut mc = MIC_CACHE.lock();
        mc.state = next_state.to_string();
        mc.tick = tick_ms();
        mc.epoch = DEVICE_EPOCH.load(Ordering::Acquire);
        drop(mc);
        mark_dirty();
    }
    ok
}

// ---- Process name cache for per-app Mixer ----
static PROC_NAMES: OnceLock<Mutex<HashMap<u32, (String, i64)>>> = OnceLock::new();

fn proc_friendly_name(pid: u32) -> String {
    if pid == 0 {
        return SYSTEM_SOUNDS_NAME.to_string();
    }
    let now = tick_ms();
    let map = PROC_NAMES.get_or_init(|| Mutex::new(HashMap::new()));
    if let Some((name, ts)) = map.lock().get(&pid) {
        if now - *ts < 1500 {
            return name.clone();
        }
    }
    let exe = try_get_process_exe_path(pid);
    let friendly = Path::new(&exe)
        .file_stem()
        .and_then(|s| s.to_str())
        .filter(|s| !s.is_empty())
        .map(|s| {
            let mut c = s.chars();
            match c.next() {
                None => String::new(),
                Some(first) => first.to_uppercase().collect::<String>() + c.as_str(),
            }
        })
        .unwrap_or_else(|| format!("PID {pid}"));
    let mut g = map.lock();
    if g.len() > 300 {
        g.clear();
    }
    g.insert(pid, (friendly.clone(), now));
    friendly
}

pub fn list_outputs() -> Vec<AudioOutputDevice> {
    let mut res = Vec::new();
    unsafe {
        let _ = CoInitializeEx(None, COINIT_MULTITHREADED);
        if let Ok(en) = CoCreateInstance::<_, IMMDeviceEnumerator>(&MMDeviceEnumerator, None, CLSCTX_ALL) {
            let def_id = en
                .GetDefaultAudioEndpoint(eRender, eMultimedia)
                .ok()
                .and_then(|d| read_device_id(&d))
                .unwrap_or_default();
            if let Ok(col) = en.EnumAudioEndpoints(eRender, DEVICE_STATE_ACTIVE) {
                let cnt = col.GetCount().unwrap_or(0);
                for i in 0..cnt {
                    if let Ok(d) = col.Item(i) {
                        let id = read_device_id(&d).unwrap_or_default();
                        let name = read_device_friendly_name(&d);
                        if !id.is_empty() && !name.is_empty() && !audio_mic::is_vbcable_name(&name) {
                            let is_default = id.eq_ignore_ascii_case(&def_id);
                            res.push(AudioOutputDevice { id, name, is_default });
                        }
                    }
                }
            }
        }
        CoUninitialize();
    }
    res
}

pub fn set_default_output(id_or_name: &str) -> (bool, Option<String>) {
    let target = id_or_name.trim();
    if target.is_empty() {
        return (false, Some("No audio device selected".into()));
    }
    if target.starts_with('{') && target.contains("}.") {
        let ok = unsafe {
            let _ = CoInitializeEx(None, COINIT_MULTITHREADED);
            let r = policy_set_default_endpoint(target);
            CoUninitialize();
            r
        };
        if ok {
            bump_device_epoch();
            if let Some(cb) = DEFAULT_OUT_CHANGED_CB.lock().clone() {
                cb(target.to_string());
            }
            return (true, None);
        }
    }
    let outputs = list_outputs();
    if outputs.is_empty() {
        return (false, Some("No active audio output devices found".into()));
    }
    let low = target.to_ascii_lowercase();
    let matched = outputs
        .iter()
        .find(|x| x.id.eq_ignore_ascii_case(target))
        .or_else(|| outputs.iter().find(|x| x.name.eq_ignore_ascii_case(target)))
        .or_else(|| outputs.iter().find(|x| x.name.to_ascii_lowercase().contains(&low)));
    let Some(m) = matched else {
        return (false, Some(format!("Audio device \"{target}\" not found")));
    };
    let ok = unsafe {
        let _ = CoInitializeEx(None, COINIT_MULTITHREADED);
        let r = policy_set_default_endpoint(&m.id);
        CoUninitialize();
        r
    };
    if !ok {
        return (false, Some("Windows rejected the audio output device change".into()));
    }
    bump_device_epoch();
    if let Some(cb) = DEFAULT_OUT_CHANGED_CB.lock().clone() {
        cb(m.id.clone());
    }
    (true, None)
}

pub fn mixer() -> Vec<MixerItem> {
    let mut by_app_dev: HashMap<String, (MixerItem, bool)> = HashMap::new();
    let mut active_apps: HashSet<String> = HashSet::new();
    let mut seen_pids: HashSet<u32> = HashSet::new();

    unsafe {
        let _ = CoInitializeEx(None, COINIT_MULTITHREADED);
        if let Ok(en) = CoCreateInstance::<_, IMMDeviceEnumerator>(&MMDeviceEnumerator, None, CLSCTX_ALL) {
            let def_id = en
                .GetDefaultAudioEndpoint(eRender, eMultimedia)
                .ok()
                .and_then(|d| read_device_id(&d))
                .unwrap_or_default();
            if let Ok(col) = en.EnumAudioEndpoints(eRender, DEVICE_STATE_ACTIVE) {
                let cnt = col.GetCount().unwrap_or(0);
                for i in 0..cnt {
                    let Ok(d) = col.Item(i) else { continue };
                    let dev_id = read_device_id(&d).unwrap_or_default();
                    let dev_name = read_device_friendly_name(&d);
                    if audio_mic::is_vbcable_name(&dev_name) {
                        continue;
                    }
                    let is_def = dev_id.eq_ignore_ascii_case(&def_id);
                    let Ok(sm) = d.Activate::<IAudioSessionManager2>(CLSCTX_ALL, None) else { continue };
                    let Ok(se) = sm.GetSessionEnumerator() else { continue };
                    let scnt = se.GetCount().unwrap_or(0);
                    for j in 0..scnt {
                        let Ok(sc) = se.GetSession(j) else { continue };
                        let Ok(sc2) = sc.cast::<IAudioSessionControl2>() else { continue };
                        let Ok(sv) = sc.cast::<ISimpleAudioVolume>() else { continue };
                        let is_sys = sc2.IsSystemSoundsSession() == windows::Win32::Foundation::S_OK;
                        if is_sys {
                            if !is_def {
                                continue;
                            }
                            let key = format!("{}|{}", SYSTEM_SOUNDS_NAME.to_ascii_lowercase(), dev_id.to_ascii_lowercase());
                            by_app_dev.entry(key).or_insert_with(|| {
                                let vol = (sv.GetMasterVolume().unwrap_or(1.0) * 100.0).round() as i32;
                                let muted = sv.GetMute().map(|m| m.as_bool()).unwrap_or(false);
                                (
                                    MixerItem {
                                        pid: 0,
                                        name: SYSTEM_SOUNDS_NAME.to_string(),
                                        vol,
                                        muted,
                                        dev: dev_name.clone(),
                                        dev_id: dev_id.clone(),
                                    },
                                    true,
                                )
                            });
                            continue;
                        }
                        let pid = sc2.GetProcessId().unwrap_or(0);
                        if pid == 0 {
                            continue;
                        }
                        let st = sc.GetState().unwrap_or(AudioSessionStateExpired);
                        if st == AudioSessionStateExpired {
                            continue;
                        }
                        seen_pids.insert(pid);
                        let name = proc_friendly_name(pid);
                        let is_act = st == AudioSessionStateActive;
                        if is_act {
                            active_apps.insert(name.to_ascii_lowercase());
                        }
                        let key = format!("{}|{}", name.to_ascii_lowercase(), dev_id.to_ascii_lowercase());
                        if let Some((_, prev_act)) = by_app_dev.get(&key) {
                            if *prev_act || !is_act {
                                continue;
                            }
                        }
                        let vol = (sv.GetMasterVolume().unwrap_or(1.0) * 100.0).round() as i32;
                        let muted = sv.GetMute().map(|m| m.as_bool()).unwrap_or(false);
                        by_app_dev.insert(
                            key,
                            (
                                MixerItem {
                                    pid: pid as i32,
                                    name,
                                    vol,
                                    muted,
                                    dev: dev_name.clone(),
                                    dev_id: dev_id.clone(),
                                },
                                is_act,
                            ),
                        );
                    }
                }
            }
        }
        CoUninitialize();
    }

    // Prune dead PIDs from cache
    if let Some(map) = PROC_NAMES.get() {
        let mut g = map.lock();
        g.retain(|pid, _| seen_pids.contains(pid));
    }

    let mut res: Vec<MixerItem> = by_app_dev
        .into_values()
        .filter(|(item, active)| *active || !active_apps.contains(&item.name.to_ascii_lowercase()))
        .map(|(item, _)| item)
        .collect();
    res.sort_by(|a, b| {
        let pa = if a.pid == 0 { 1 } else { 0 };
        let pb = if b.pid == 0 { 1 } else { 0 };
        pa.cmp(&pb)
            .then_with(|| a.name.to_ascii_lowercase().cmp(&b.name.to_ascii_lowercase()))
            .then_with(|| a.dev.to_ascii_lowercase().cmp(&b.dev.to_ascii_lowercase()))
    });
    res
}

unsafe fn apply_app_to_device(
    dev: &IMMDevice,
    pid: i32,
    app_name: Option<&str>,
    vol: Option<i32>,
    mute: Option<bool>,
) -> bool {
    let trimmed = app_name.unwrap_or("").trim();
    let want_sys = pid == 0
        && (trimmed.is_empty()
            || trimmed.eq_ignore_ascii_case(SYSTEM_SOUNDS_NAME)
            || trimmed.eq_ignore_ascii_case("Suara Sistem"));
    let target_name = if !trimmed.is_empty() {
        trimmed.to_string()
    } else {
        proc_friendly_name(pid.max(0) as u32)
    };
    let target_low = target_name.to_ascii_lowercase();

    let Ok(sm) = dev.Activate::<IAudioSessionManager2>(CLSCTX_ALL, None) else {
        return false;
    };
    let Ok(se) = sm.GetSessionEnumerator() else {
        return false;
    };
    let cnt = se.GetCount().unwrap_or(0);
    let mut hit = false;
    for i in 0..cnt {
        let Ok(sc) = se.GetSession(i) else { continue };
        let Ok(sc2) = sc.cast::<IAudioSessionControl2>() else { continue };
        let Ok(sv) = sc.cast::<ISimpleAudioVolume>() else { continue };
        let is_sys = sc2.IsSystemSoundsSession() == windows::Win32::Foundation::S_OK;
        if is_sys {
            if !want_sys {
                continue;
            }
            if let Some(v) = vol {
                let _ = sv.SetMasterVolume(v.clamp(0, 100) as f32 / 100.0, std::ptr::null());
            }
            if let Some(m) = mute {
                let _ = sv.SetMute(m, std::ptr::null());
            }
            hit = true;
            continue;
        }
        if want_sys {
            continue;
        }
        let spid = sc2.GetProcessId().unwrap_or(0);
        if spid == 0 {
            continue;
        }
        let sname = proc_friendly_name(spid);
        let slow = sname.to_ascii_lowercase();
        let matched = (pid > 0 && spid == pid as u32)
            || slow == target_low
            || (pid <= 0 && target_low.len() >= 2 && slow.contains(&target_low));
        if !matched {
            continue;
        }
        if let Some(v) = vol {
            let _ = sv.SetMasterVolume(v.clamp(0, 100) as f32 / 100.0, std::ptr::null());
        }
        if let Some(m) = mute {
            let _ = sv.SetMute(m, std::ptr::null());
        }
        hit = true;
    }
    hit
}

// ---- Coalescing per-app mixer worker ----
struct PendingAppReq {
    pid: i32,
    app_name: Option<String>,
    dev_id: Option<String>,
    vol: Option<i32>,
    mute: Option<bool>,
}

struct AppQueue {
    map: HashMap<String, PendingAppReq>,
    order: VecDeque<String>,
    running: bool,
}

static APP_SYNC: OnceLock<(Mutex<AppQueue>, Condvar)> = OnceLock::new();

fn app_sync() -> &'static (Mutex<AppQueue>, Condvar) {
    APP_SYNC.get_or_init(|| {
        (
            Mutex::new(AppQueue {
                map: HashMap::new(),
                order: VecDeque::new(),
                running: false,
            }),
            Condvar::new(),
        )
    })
}

pub fn queue_app(
    pid: i32,
    app_name: Option<String>,
    dev_id: Option<String>,
    vol: Option<i32>,
    mute: Option<bool>,
) {
    LAST_APP_TOUCH.store(tick_ms(), Ordering::Release);
    let key = format!(
        "{}|{}|{}",
        pid,
        app_name.as_deref().unwrap_or("").trim().to_ascii_lowercase(),
        dev_id.as_deref().unwrap_or("").trim().to_ascii_lowercase()
    );
    let (mtx, cv) = app_sync();
    let start = {
        let mut q = mtx.lock();
        if let Some(prev) = q.map.get_mut(&key) {
            if app_name.is_some() { prev.app_name = app_name; }
            if dev_id.is_some() { prev.dev_id = dev_id; }
            if vol.is_some() { prev.vol = vol; }
            if mute.is_some() { prev.mute = mute; }
        } else {
            q.map.insert(
                key.clone(),
                PendingAppReq { pid, app_name, dev_id, vol, mute },
            );
            q.order.push_back(key);
        }
        if q.running {
            cv.notify_one();
            false
        } else {
            q.running = true;
            true
        }
    };
    if start {
        std::thread::spawn(app_worker_loop);
    }
}

fn app_worker_loop() {
    let (mtx, cv) = app_sync();
    unsafe {
        let _ = CoInitializeEx(None, COINIT_MULTITHREADED);
        let en = CoCreateInstance::<_, IMMDeviceEnumerator>(&MMDeviceEnumerator, None, CLSCTX_ALL).ok();
        let mut dev_cache: HashMap<String, IMMDevice> = HashMap::new();
        let mut epoch = DEVICE_EPOCH.load(Ordering::Acquire);

        loop {
            let req = {
                let mut q = mtx.lock();
                if q.order.is_empty() {
                    cv.wait_for(&mut q, Duration::from_millis(160));
                    if q.order.is_empty() {
                        q.running = false;
                        break;
                    }
                }
                let k = q.order.pop_front().unwrap();
                match q.map.remove(&k) {
                    Some(r) => r,
                    None => continue,
                }
            };

            let cur_ep = DEVICE_EPOCH.load(Ordering::Acquire);
            if cur_ep != epoch {
                dev_cache.clear();
                epoch = cur_ep;
            }
            if let Some(ref e) = en {
                let mut applied = false;
                if let Some(ref did) = req.dev_id {
                    if !did.is_empty() {
                        if !dev_cache.contains_key(did) {
                            let w = to_wide(did);
                            if let Ok(d) = e.GetDevice(PCWSTR(w.as_ptr())) {
                                dev_cache.insert(did.clone(), d);
                            }
                        }
                        if let Some(d) = dev_cache.get(did) {
                            applied = apply_app_to_device(d, req.pid, req.app_name.as_deref(), req.vol, req.mute);
                        }
                    }
                }
                if !applied {
                    if let Ok(col) = e.EnumAudioEndpoints(eRender, DEVICE_STATE_ACTIVE) {
                        let cnt = col.GetCount().unwrap_or(0);
                        for i in 0..cnt {
                            if let Ok(d) = col.Item(i) {
                                apply_app_to_device(&d, req.pid, req.app_name.as_deref(), req.vol, req.mute);
                            }
                        }
                    }
                }
            }
        }
        dev_cache.clear();
        drop(en);
        CoUninitialize();
    }
    fire_mixer_dirty();
}

pub fn set_app_sync(pid: i32, app_name: Option<&str>, dev_id: Option<&str>, vol: Option<i32>, mute: Option<bool>) {
    unsafe {
        let _ = CoInitializeEx(None, COINIT_MULTITHREADED);
        if let Ok(en) = CoCreateInstance::<_, IMMDeviceEnumerator>(&MMDeviceEnumerator, None, CLSCTX_ALL) {
            if let Some(did) = dev_id {
                if !did.is_empty() {
                    let w = to_wide(did);
                    if let Ok(d) = en.GetDevice(PCWSTR(w.as_ptr())) {
                        if apply_app_to_device(&d, pid, app_name, vol, mute) {
                            CoUninitialize();
                            return;
                        }
                    }
                }
            }
            if let Ok(col) = en.EnumAudioEndpoints(eRender, DEVICE_STATE_ACTIVE) {
                let cnt = col.GetCount().unwrap_or(0);
                for i in 0..cnt {
                    if let Ok(d) = col.Item(i) {
                        if let Some(did) = dev_id {
                            if !did.is_empty() {
                                if !read_device_id(&d).map(|x| x.eq_ignore_ascii_case(did)).unwrap_or(false) {
                                    continue;
                                }
                            }
                        }
                        apply_app_to_device(&d, pid, app_name, vol, mute);
                    }
                }
            }
        }
        CoUninitialize();
    }
}

// ---- AudioEndpointWatcher (IMMNotificationClient) ----
#[implement(IMMNotificationClient)]
struct EndpointNotifClient {
    on_default: Arc<dyn Fn(String) + Send + Sync>,
    on_topo: Arc<dyn Fn() + Send + Sync>,
}

impl IMMNotificationClient_Impl for EndpointNotifClient_Impl {
    fn OnDeviceStateChanged(&self, _pwstrdeviceid: &PCWSTR, _dwnewstate: DEVICE_STATE) -> windows::core::Result<()> {
        bump_device_epoch();
        (self.on_topo)();
        Ok(())
    }
    fn OnDeviceAdded(&self, _pwstrdeviceid: &PCWSTR) -> windows::core::Result<()> {
        bump_device_epoch();
        (self.on_topo)();
        Ok(())
    }
    fn OnDeviceRemoved(&self, _pwstrdeviceid: &PCWSTR) -> windows::core::Result<()> {
        bump_device_epoch();
        (self.on_topo)();
        Ok(())
    }
    fn OnDefaultDeviceChanged(
        &self,
        flow: EDataFlow,
        role: ERole,
        pwstrdefaultdeviceid: &PCWSTR,
    ) -> windows::core::Result<()> {
        if flow == eRender && role == eMultimedia {
            bump_device_epoch();
            let id = unsafe { pwstrdefaultdeviceid.to_string().unwrap_or_default() };
            (self.on_default)(id);
        }
        Ok(())
    }
    fn OnPropertyValueChanged(&self, _pwstrdeviceid: &PCWSTR, _key: &PROPERTYKEY) -> windows::core::Result<()> {
        Ok(())
    }
}

pub struct AudioEndpointWatcher {
    stop: Arc<AtomicBool>,
}

impl AudioEndpointWatcher {
    pub fn start(
        on_default: Arc<dyn Fn(String) + Send + Sync>,
        on_topo: Arc<dyn Fn() + Send + Sync>,
    ) -> Self {
        let stop = Arc::new(AtomicBool::new(false));
        let st = stop.clone();
        let _ = std::thread::Builder::new()
            .name("AllDeck.AudioWatcher".into())
            .spawn(move || unsafe {
                let _ = CoInitializeEx(None, COINIT_MULTITHREADED);
                if let Ok(en) = CoCreateInstance::<_, IMMDeviceEnumerator>(&MMDeviceEnumerator, None, CLSCTX_ALL) {
                    let cb: IMMNotificationClient = EndpointNotifClient { on_default, on_topo }.into();
                    if en.RegisterEndpointNotificationCallback(&cb).is_ok() {
                        while !st.load(Ordering::Acquire) {
                            std::thread::sleep(Duration::from_millis(250));
                        }
                        let _ = en.UnregisterEndpointNotificationCallback(&cb);
                    }
                }
                CoUninitialize();
            });
        Self { stop }
    }
}

impl Drop for AudioEndpointWatcher {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Release);
    }
}

// ============================================================================
// AudioStreamer (WASAPI Loopback 48 kHz -> Native C SIMD libopus + PCM Fallback)
// ============================================================================
pub struct AudioStreamer {
    running: Arc<AtomicBool>,
    run_gen: Arc<AtomicU64>,
    out_change_gen: Arc<AtomicU64>,
    signaled_dev: Arc<Mutex<String>>,
    callbacks: Arc<Mutex<Option<StreamCallbacks>>>,
}

struct StreamCallbacks {
    on_pcm: Arc<dyn Fn(&[u8], i32) + Send + Sync>,
    on_opus: Arc<dyn Fn(&[u8], usize) + Send + Sync>,
    need_pcm: Arc<dyn Fn() -> bool + Send + Sync>,
    need_opus: Arc<dyn Fn() -> bool + Send + Sync>,
}

impl AudioStreamer {
    pub fn new() -> Arc<Self> {
        Arc::new(Self {
            running: Arc::new(AtomicBool::new(false)),
            run_gen: Arc::new(AtomicU64::new(0)),
            out_change_gen: Arc::new(AtomicU64::new(0)),
            signaled_dev: Arc::new(Mutex::new(String::new())),
            callbacks: Arc::new(Mutex::new(None)),
        })
    }

    pub fn is_running(&self) -> bool {
        self.running.load(Ordering::Acquire)
    }

    pub fn notify_output_changed(&self, new_dev_id: &str) {
        if !new_dev_id.is_empty() {
            *self.signaled_dev.lock() = new_dev_id.to_string();
        }
        self.out_change_gen.fetch_add(1, Ordering::AcqRel);
    }

    pub fn start(
        self: &Arc<Self>,
        on_pcm: Arc<dyn Fn(&[u8], i32) + Send + Sync>,
        on_opus: Arc<dyn Fn(&[u8], usize) + Send + Sync>,
        need_pcm: Arc<dyn Fn() -> bool + Send + Sync>,
        need_opus: Arc<dyn Fn() -> bool + Send + Sync>,
    ) {
        *self.callbacks.lock() = Some(StreamCallbacks {
            on_pcm,
            on_opus,
            need_pcm,
            need_opus,
        });
        if self.running.swap(true, Ordering::AcqRel) {
            return;
        }
        let my_gen = self.run_gen.fetch_add(1, Ordering::AcqRel) + 1;
        let me = Arc::clone(self);
        let _ = std::thread::Builder::new()
            .name("AllDeck.AudioLoopback".into())
            .spawn(move || me.capture_loop(my_gen));
    }

    pub fn stop(&self) {
        self.run_gen.fetch_add(1, Ordering::AcqRel);
        self.running.store(false, Ordering::Release);
    }

    fn capture_loop(&self, my_gen: u64) {
        let _mmcss = MmcssGuard::register("Pro Audio");
        let timer = HighResTimer::new();

        let mut opus_enc = OpusEnc::new_audio(48_000, 2, 128_000, 3);
        let mut silent_opus_buf = [0u8; 64];
        let mut silent_opus_len = 0usize;
        if let Some(ref mut enc) = opus_enc {
            let zero = [0i16; OPUS_FRAME_SAMPLES * 2];
            if let Some(n) = enc.encode(&zero, OPUS_FRAME_SAMPLES, &mut silent_opus_buf) {
                silent_opus_len = n;
            }
        }

        let mut raw_buf = Vec::<u8>::with_capacity(16_384);
        let mut pkt_buf = [0u8; 960];
        let mut pkt_pos;
        let mut opus_pcm = [0i16; OPUS_FRAME_SAMPLES * 2];
        let mut opus_pos;
        let mut opus_out = [0u8; 1024];
        let mut silent_streak = 0i32;
        let mut rs_phase;
        let mut prev_l;
        let mut prev_r;

        unsafe {
            let _ = CoInitializeEx(None, COINIT_MULTITHREADED);

            while self.running.load(Ordering::Acquire) && self.run_gen.load(Ordering::Acquire) == my_gen {
                let local_out_gen = self.out_change_gen.load(Ordering::Acquire);
                let Ok(en) = CoCreateInstance::<_, IMMDeviceEnumerator>(&MMDeviceEnumerator, None, CLSCTX_ALL) else {
                    std::thread::sleep(Duration::from_millis(120));
                    continue;
                };
                let Ok(dev) = en.GetDefaultAudioEndpoint(eRender, eMultimedia) else {
                    std::thread::sleep(Duration::from_millis(120));
                    continue;
                };
                let cur_dev_id = read_device_id(&dev).unwrap_or_default();
                *self.signaled_dev.lock() = cur_dev_id.clone();

                let Ok(ac) = dev.Activate::<IAudioClient>(CLSCTX_ALL, None) else {
                    std::thread::sleep(Duration::from_millis(120));
                    continue;
                };
                let Ok(fmt_ptr) = ac.GetMixFormat() else {
                    std::thread::sleep(Duration::from_millis(120));
                    continue;
                };
                let fmt = *fmt_ptr;
                let is_float = fmt.wFormatTag == 3
                    || (fmt.wFormatTag == 0xFFFE && {
                        let ext = *(fmt_ptr as *const WAVEFORMATEXTENSIBLE);
                        ext.SubFormat.data1 == 3
                    });
                let bits = fmt.wBitsPerSample as usize;
                let ch = (fmt.nChannels as usize).max(1);
                let in_rate = (fmt.nSamplesPerSec as usize).max(8000);
                let frame_bytes = ((bits / 8) * ch).max(1);

                let init_ok = ac
                    .Initialize(
                        AUDCLNT_SHAREMODE_SHARED,
                        AUDCLNT_STREAMFLAGS_LOOPBACK,
                        600_000,
                        0,
                        fmt_ptr,
                        None,
                    )
                    .is_ok();
                CoTaskMemFree(Some(fmt_ptr as *const _));

                if !init_ok {
                    std::thread::sleep(Duration::from_millis(120));
                    continue;
                }
                let Ok(cap) = ac.GetService::<IAudioCaptureClient>() else {
                    std::thread::sleep(Duration::from_millis(120));
                    continue;
                };
                if ac.Start().is_err() {
                    std::thread::sleep(Duration::from_millis(120));
                    continue;
                }

                pkt_pos = 0;
                opus_pos = 0;
                rs_phase = 0.0;
                prev_l = 0.0;
                prev_r = 0.0;
                let mut last_backup_check = tick_ms();

                while self.running.load(Ordering::Acquire) && self.run_gen.load(Ordering::Acquire) == my_gen {
                    loop {
                        let next_frames = cap.GetNextPacketSize().unwrap_or(0);
                        if next_frames == 0 {
                            break;
                        }
                        let mut data_ptr: *mut u8 = std::ptr::null_mut();
                        let mut frames = 0u32;
                        let mut flags = 0u32;
                        if cap.GetBuffer(&mut data_ptr, &mut frames, &mut flags, None, None).is_err() {
                            break;
                        }
                        let fcnt = frames as usize;
                        if fcnt > 0 {
                            let is_silent = (flags & AUDCLNT_BUFFERFLAGS_SILENT.0 as u32) != 0 || data_ptr.is_null();
                            let cbs = self.callbacks.lock().as_ref().map(|c| {
                                (c.on_pcm.clone(), c.on_opus.clone(), (c.need_pcm)(), (c.need_opus)())
                            });
                            if let Some((on_pcm, on_opus, want_pcm, want_opus)) = cbs {
                                if is_silent {
                                    let out_frames = if in_rate == 48_000 {
                                        fcnt
                                    } else {
                                        ((fcnt as f64) * 48_000.0 / in_rate as f64).round() as usize
                                    };
                                    prev_l = 0.0;
                                    prev_r = 0.0;
                                    if !want_pcm && want_opus && silent_streak >= 15 && silent_opus_len > 0 {
                                        silent_streak = (silent_streak + 1).min(1000);
                                        let mut total_s = opus_pos + out_frames * 2;
                                        let chunk = OPUS_FRAME_SAMPLES * 2;
                                        while total_s >= chunk {
                                            total_s -= chunk;
                                            on_opus(&silent_opus_buf[..silent_opus_len], OPUS_FRAME_SAMPLES);
                                        }
                                        if total_s > 0 {
                                            opus_pcm[..total_s].fill(0);
                                        }
                                        opus_pos = total_s;
                                    } else {
                                        silent_streak = (silent_streak + 1).min(1000);
                                        for _ in 0..out_frames {
                                            emit_stereo_sample(
                                                0.0, 0.0, want_pcm, want_opus,
                                                &mut pkt_buf, &mut pkt_pos,
                                                &mut opus_pcm, &mut opus_pos, &mut opus_out,
                                                opus_enc.as_mut(), &on_pcm, &on_opus,
                                            );
                                        }
                                    }
                                } else if want_pcm || want_opus {
                                    silent_streak = 0;
                                    let bytes = fcnt * frame_bytes;
                                    if raw_buf.len() < bytes {
                                        raw_buf.resize(bytes, 0);
                                    }
                                    std::ptr::copy_nonoverlapping(data_ptr, raw_buf.as_mut_ptr(), bytes);

                                    // Ultra-fast batch 48 kHz f32 stereo path (99% of Windows devices)
                                    if in_rate == 48_000 && is_float && bits == 32 && ch == 2 && !want_pcm {
                                        let floats = std::slice::from_raw_parts(raw_buf.as_ptr() as *const f32, fcnt * 2);
                                        const CHUNK: usize = OPUS_FRAME_SAMPLES * 2;
                                        for &fv in floats {
                                            let iv = (fv * 32767.0).round().clamp(-32768.0, 32767.0) as i16;
                                            opus_pcm[opus_pos] = iv;
                                            opus_pos += 1;
                                            if opus_pos >= CHUNK {
                                                opus_pos = 0;
                                                if let Some(ref mut enc) = opus_enc {
                                                    if let Some(n) = enc.encode(&opus_pcm, OPUS_FRAME_SAMPLES, &mut opus_out) {
                                                        on_opus(&opus_out[..n], OPUS_FRAME_SAMPLES);
                                                    }
                                                }
                                            }
                                        }
                                    } else if in_rate == 48_000 {
                                        let bps = bits / 8;
                                        for i in 0..fcnt {
                                            let (l, r) = read_stereo_sample(&raw_buf, i * frame_bytes, ch, bps, bits, is_float);
                                            emit_stereo_sample(
                                                l, r, want_pcm, want_opus,
                                                &mut pkt_buf, &mut pkt_pos,
                                                &mut opus_pcm, &mut opus_pos, &mut opus_out,
                                                opus_enc.as_mut(), &on_pcm, &on_opus,
                                            );
                                        }
                                    } else {
                                        let bps = bits / 8;
                                        let step = in_rate as f64 / 48_000.0;
                                        let mut pos = rs_phase;
                                        while pos < fcnt as f64 {
                                            let idx = pos as usize;
                                            let frac = (pos - idx as f64) as f32;
                                            let (l0, r0, l1, r1) = if idx == 0 {
                                                let (nl, nr) = read_stereo_sample(&raw_buf, 0, ch, bps, bits, is_float);
                                                (prev_l, prev_r, nl, nr)
                                            } else {
                                                let (al, ar) = read_stereo_sample(&raw_buf, (idx - 1) * frame_bytes, ch, bps, bits, is_float);
                                                let (bl, br) = read_stereo_sample(&raw_buf, idx * frame_bytes, ch, bps, bits, is_float);
                                                (al, ar, bl, br)
                                            };
                                            emit_stereo_sample(
                                                l0 + (l1 - l0) * frac,
                                                r0 + (r1 - r0) * frac,
                                                want_pcm, want_opus,
                                                &mut pkt_buf, &mut pkt_pos,
                                                &mut opus_pcm, &mut opus_pos, &mut opus_out,
                                                opus_enc.as_mut(), &on_pcm, &on_opus,
                                            );
                                            pos += step;
                                        }
                                        rs_phase = pos - fcnt as f64;
                                        let (pl, pr) = read_stereo_sample(&raw_buf, (fcnt - 1) * frame_bytes, ch, bps, bits, is_float);
                                        prev_l = pl;
                                        prev_r = pr;
                                    }
                                }
                            }
                        }
                        let _ = cap.ReleaseBuffer(frames);
                    }

                    // Instant output change detection (< 5 ms)
                    if self.out_change_gen.load(Ordering::Acquire) != local_out_gen {
                        let sig = self.signaled_dev.lock().clone();
                        if sig.is_empty() || !sig.eq_ignore_ascii_case(&cur_dev_id) {
                            break;
                        }
                    }
                    // 15 s backup check
                    let now = tick_ms();
                    if now - last_backup_check >= 15_000 {
                        last_backup_check = now;
                        if let Ok(d) = en.GetDefaultAudioEndpoint(eRender, eMultimedia) {
                            let latest = read_device_id(&d).unwrap_or_default();
                            if !latest.is_empty() && !latest.eq_ignore_ascii_case(&cur_dev_id) {
                                break;
                            }
                        }
                    }

                    timer.wait_us(if silent_streak >= 25 { 8_500 } else { 4_500 });
                }

                let _ = ac.Stop();
            }

            CoUninitialize();
        }
    }
}

#[inline]
fn read_sample(buf: &[u8], off: usize, is_float: bool, bits: usize) -> f32 {
    if is_float && bits == 32 && off + 4 <= buf.len() {
        f32::from_le_bytes([buf[off], buf[off + 1], buf[off + 2], buf[off + 3]])
    } else if bits == 16 && off + 2 <= buf.len() {
        i16::from_le_bytes([buf[off], buf[off + 1]]) as f32 / 32768.0
    } else if bits == 24 && off + 3 <= buf.len() {
        let v = (buf[off] as i32) | ((buf[off + 1] as i32) << 8) | (((buf[off + 2] as i8) as i32) << 16);
        v as f32 / 8_388_608.0
    } else if bits == 32 && off + 4 <= buf.len() {
        i32::from_le_bytes([buf[off], buf[off + 1], buf[off + 2], buf[off + 3]]) as f32 / 2_147_483_648.0
    } else {
        0.0
    }
}

#[inline]
fn read_stereo_sample(buf: &[u8], o: usize, ch: usize, bps: usize, bits: usize, is_float: bool) -> (f32, f32) {
    if ch == 1 {
        let s = read_sample(buf, o, is_float, bits);
        (s, s)
    } else if ch >= 6 {
        let fl = read_sample(buf, o, is_float, bits);
        let fr = read_sample(buf, o + bps, is_float, bits);
        let fc = read_sample(buf, o + bps * 2, is_float, bits) * 0.707;
        ((fl + fc).clamp(-1.0, 1.0), (fr + fc).clamp(-1.0, 1.0))
    } else {
        (read_sample(buf, o, is_float, bits), read_sample(buf, o + bps, is_float, bits))
    }
}

#[allow(clippy::too_many_arguments)]
#[inline]
fn emit_stereo_sample(
    l: f32,
    r: f32,
    want_pcm: bool,
    want_opus: bool,
    pkt_buf: &mut [u8; 960],
    pkt_pos: &mut usize,
    opus_pcm: &mut [i16; OPUS_FRAME_SAMPLES * 2],
    opus_pos: &mut usize,
    opus_out: &mut [u8; 1024],
    opus_enc: Option<&mut OpusEnc>,
    on_pcm: &Arc<dyn Fn(&[u8], i32) + Send + Sync>,
    on_opus: &Arc<dyn Fn(&[u8], usize) + Send + Sync>,
) {
    let sl = (l * 32767.0).round().clamp(-32768.0, 32767.0) as i16;
    let sr = (r * 32767.0).round().clamp(-32768.0, 32767.0) as i16;

    if want_pcm {
        let lb = sl.to_le_bytes();
        let rb = sr.to_le_bytes();
        pkt_buf[*pkt_pos] = lb[0];
        pkt_buf[*pkt_pos + 1] = lb[1];
        pkt_buf[*pkt_pos + 2] = rb[0];
        pkt_buf[*pkt_pos + 3] = rb[1];
        *pkt_pos += 4;
        if *pkt_pos >= 960 {
            *pkt_pos = 0;
            on_pcm(pkt_buf, 48_000);
        }
    }
    if want_opus {
        opus_pcm[*opus_pos] = sl;
        opus_pcm[*opus_pos + 1] = sr;
        *opus_pos += 2;
        if *opus_pos >= OPUS_FRAME_SAMPLES * 2 {
            *opus_pos = 0;
            if let Some(enc) = opus_enc {
                if let Some(n) = enc.encode(opus_pcm, OPUS_FRAME_SAMPLES, opus_out) {
                    on_opus(&opus_out[..n], OPUS_FRAME_SAMPLES);
                }
            }
        }
    }
}

// ============================================================================
// Soundboard (Monophonic Generation-Guarded, Pure-Rust Symphonia + Native WASAPI)
// ============================================================================
struct SoundPlayHandle {
    stop: Arc<AtomicBool>,
    done_txs: Mutex<Vec<tokio::sync::oneshot::Sender<()>>>,
    finished: AtomicBool,
}

impl SoundPlayHandle {
    fn mark_done(&self) {
        if !self.finished.swap(true, Ordering::AcqRel) {
            for tx in self.done_txs.lock().drain(..) {
                let _ = tx.send(());
            }
        }
    }

    fn subscribe_done(&self) -> tokio::sync::oneshot::Receiver<()> {
        let (tx, rx) = tokio::sync::oneshot::channel();
        if self.finished.load(Ordering::Acquire) {
            let _ = tx.send(());
        } else {
            self.done_txs.lock().push(tx);
        }
        rx
    }
}

static SB_CURRENT: Mutex<Option<Arc<SoundPlayHandle>>> = Mutex::new(None);
static SB_GEN: AtomicU64 = AtomicU64::new(0);
static SB_STATE_CB: Mutex<Option<Arc<dyn Fn(bool, String, String, i32) + Send + Sync>>> = Mutex::new(None);

pub fn set_soundboard_cb(cb: Arc<dyn Fn(bool, String, String, i32) + Send + Sync>) {
    *SB_STATE_CB.lock() = Some(cb);
}

fn emit_sb_state(playing: bool, id: &str, name: &str, dur_ms: i32) {
    if let Some(cb) = SB_STATE_CB.lock().clone() {
        cb(playing, id.to_string(), name.to_string(), dur_ms);
    }
}

fn sounds_dir() -> PathBuf {
    app_data_dir().join("sounds")
}

fn clean_sound_id(id: &str) -> String {
    id.chars()
        .filter(|c| c.is_ascii_alphanumeric() || *c == '_' || *c == '-')
        .take(64)
        .collect()
}

fn clean_sound_ext(ext: &str) -> &'static str {
    match ext.trim().trim_start_matches('.').to_ascii_lowercase().as_str() {
        "wav" => ".wav",
        "m4a" => ".m4a",
        "aac" => ".aac",
        "flac" => ".flac",
        "ogg" => ".ogg",
        "aiff" => ".aiff",
        _ => ".mp3",
    }
}

pub fn soundboard_cached_ids() -> Vec<String> {
    let dir = sounds_dir();
    let Ok(rd) = fs::read_dir(&dir) else {
        return Vec::new();
    };
    let mut seen = HashSet::new();
    let mut out = Vec::new();
    for e in rd.flatten() {
        if let Some(stem) = e.path().file_stem().and_then(|s| s.to_str()) {
            if !stem.is_empty() && seen.insert(stem.to_ascii_lowercase()) {
                out.push(stem.to_string());
            }
        }
    }
    out
}

pub fn soundboard_save(id: &str, ext: &str, b64: &str) -> (bool, Option<String>) {
    let cid = clean_sound_id(id);
    if cid.is_empty() {
        return (false, Some("Invalid sound ID".into()));
    }
    if b64.trim().is_empty() {
        return (false, Some("Empty sound data".into()));
    }
    let Ok(bytes) = B64.decode(b64.trim()) else {
        return (false, Some("Invalid base64 sound data".into()));
    };
    if bytes.is_empty() || bytes.len() > 5 * 1024 * 1024 {
        return (false, Some("Sound file too large (max 5 MB)".into()));
    }
    let dir = sounds_dir();
    let _ = fs::create_dir_all(&dir);
    if let Ok(rd) = fs::read_dir(&dir) {
        for e in rd.flatten() {
            if let Some(stem) = e.path().file_stem().and_then(|s| s.to_str()) {
                if stem.eq_ignore_ascii_case(&cid) {
                    let _ = fs::remove_file(e.path());
                }
            }
        }
    }
    let path = dir.join(format!("{cid}{}", clean_sound_ext(ext)));
    match fs::write(&path, &bytes) {
        Ok(()) => (true, None),
        Err(e) => (false, Some(format!("Failed to save sound: {e}"))),
    }
}

fn resolve_sound_path(id_or_path: &str) -> Option<PathBuf> {
    let s = id_or_path.trim();
    if s.is_empty() {
        return None;
    }
    let direct = Path::new(s);
    if direct.is_file() {
        return Some(direct.to_path_buf());
    }
    let cid = clean_sound_id(s);
    if cid.is_empty() {
        return None;
    }
    let dir = sounds_dir();
    let rd = fs::read_dir(&dir).ok()?;
    for e in rd.flatten() {
        let p = e.path();
        if p.is_file() {
            if let Some(stem) = p.file_stem().and_then(|x| x.to_str()) {
                if stem.eq_ignore_ascii_case(&cid) {
                    return Some(p);
                }
            }
        }
    }
    None
}

pub fn soundboard_play(
    id_or_path: &str,
    vol_pct: i32,
    label: Option<&str>,
) -> (bool, Option<String>, Option<tokio::sync::oneshot::Receiver<()>>) {
    let Some(path) = resolve_sound_path(id_or_path) else {
        return (false, Some("Sound file is not available on PC".into()), None);
    };
    let vol = vol_pct.clamp(0, 100) as f32 / 100.0;
    let cid = clean_sound_id(id_or_path);
    let clip_name = label
        .map(|s| s.trim())
        .filter(|s| !s.is_empty())
        .map(|s| s.to_string())
        .or_else(|| path.file_stem().and_then(|s| s.to_str()).map(|s| s.to_string()))
        .unwrap_or_else(|| "Sound".into());

    let my_gen = SB_GEN.fetch_add(1, Ordering::AcqRel) + 1;
    let handle = Arc::new(SoundPlayHandle {
        stop: Arc::new(AtomicBool::new(false)),
        done_txs: Mutex::new(Vec::new()),
        finished: AtomicBool::new(false),
    });
    let done_rx = handle.subscribe_done();

    if let Some(prev) = SB_CURRENT.lock().replace(handle.clone()) {
        prev.stop.store(true, Ordering::Release);
        prev.mark_done();
    }

    if audio_mic::should_inject_soundboard() {
        audio_mic::play_sound_clip(&path, vol);
    }

    let h_clone = handle.clone();
    std::thread::spawn(move || {
        play_sound_wasapi(&path, vol, &cid, &clip_name, my_gen, &h_clone);
        let was_cur = {
            let mut g = SB_CURRENT.lock();
            if g.as_ref().map(|c| Arc::ptr_eq(c, &h_clone)).unwrap_or(false) {
                *g = None;
                true
            } else {
                false
            }
        };
        h_clone.mark_done();
        if was_cur {
            emit_sb_state(false, "", "", 0);
        }
    });

    (true, None, Some(done_rx))
}

pub fn soundboard_wait_current() -> Option<tokio::sync::oneshot::Receiver<()>> {
    SB_CURRENT.lock().as_ref().map(|h| h.subscribe_done())
}

pub fn soundboard_stop_all() {
    SB_GEN.fetch_add(1, Ordering::AcqRel);
    if let Some(prev) = SB_CURRENT.lock().take() {
        prev.stop.store(true, Ordering::Release);
        prev.mark_done();
    }
    audio_mic::stop_sound_clip();
    emit_sb_state(false, "", "", 0);
}

fn play_sound_wasapi(
    path: &Path,
    vol: f32,
    cid: &str,
    clip_name: &str,
    my_gen: u64,
    handle: &SoundPlayHandle,
) {
    let timer = HighResTimer::new();
    unsafe {
        let _ = CoInitializeEx(None, COINIT_MULTITHREADED);
        let Ok(en) = CoCreateInstance::<_, IMMDeviceEnumerator>(&MMDeviceEnumerator, None, CLSCTX_ALL) else {
            CoUninitialize();
            return;
        };
        let Ok(dev) = en.GetDefaultAudioEndpoint(eRender, eMultimedia) else {
            CoUninitialize();
            return;
        };
        let Ok(ac) = dev.Activate::<IAudioClient>(CLSCTX_ALL, None) else {
            CoUninitialize();
            return;
        };
        let Ok(fmt_ptr) = ac.GetMixFormat() else {
            CoUninitialize();
            return;
        };
        let fmt = *fmt_ptr;
        let out_rate = fmt.nSamplesPerSec.clamp(16_000, 192_000);
        let out_ch = fmt.nChannels.max(1) as usize;
        let out_bits = fmt.wBitsPerSample;
        let is_float = fmt.wFormatTag == 3
            || (fmt.wFormatTag == 0xFFFE && {
                let ext = *(fmt_ptr as *const WAVEFORMATEXTENSIBLE);
                ext.SubFormat.data1 == 3
            });

        let Ok((samples, dur_ms)) = audio_mic::decode_audio_file_stereo_f32(path, out_rate, vol) else {
            CoTaskMemFree(Some(fmt_ptr as *const _));
            CoUninitialize();
            return;
        };
        if SB_GEN.load(Ordering::Acquire) != my_gen || handle.stop.load(Ordering::Acquire) {
            CoTaskMemFree(Some(fmt_ptr as *const _));
            CoUninitialize();
            return;
        }
        emit_sb_state(true, cid, clip_name, dur_ms);

        let init_ok = ac.Initialize(AUDCLNT_SHAREMODE_SHARED, 0, 600_000, 0, fmt_ptr, None).is_ok();
        CoTaskMemFree(Some(fmt_ptr as *const _));
        if !init_ok {
            CoUninitialize();
            return;
        }
        if let (Ok(buf_frames), Ok(render)) = (ac.GetBufferSize(), ac.GetService::<IAudioRenderClient>()) {
            let _ = ac.Start();
            let total_frames = samples.len() / 2;
            let mut pos_frame = 0usize;

            while pos_frame < total_frames
                && !handle.stop.load(Ordering::Acquire)
                && SB_GEN.load(Ordering::Acquire) == my_gen
            {
                let pad = ac.GetCurrentPadding().unwrap_or(buf_frames);
                let avail = (buf_frames.saturating_sub(pad) as usize).min(total_frames - pos_frame);
                if avail > 0 {
                    if let Ok(ptr) = render.GetBuffer(avail as u32) {
                        for f in 0..avail {
                            let l = samples[(pos_frame + f) * 2];
                            let r = samples[(pos_frame + f) * 2 + 1];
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
                        let _ = render.ReleaseBuffer(avail as u32, 0);
                        pos_frame += avail;
                    }
                }
                timer.wait_us(8_000);
            }

            // Wait for remaining buffered tail to play cleanly unless stopped
            while !handle.stop.load(Ordering::Acquire) && SB_GEN.load(Ordering::Acquire) == my_gen {
                if ac.GetCurrentPadding().unwrap_or(0) == 0 {
                    break;
                }
                timer.wait_us(10_000);
            }
            let _ = ac.Stop();
        }
        CoUninitialize();
    }
}
