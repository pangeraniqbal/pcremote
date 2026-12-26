use std::ffi::c_void;
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

use parking_lot::Mutex;
use windows::core::{GUID, HRESULT, PCWSTR};
use windows::Win32::Foundation::{CloseHandle, HANDLE, INVALID_HANDLE_VALUE};
use windows::Win32::Storage::FileSystem::{
    CreateFileW, FILE_FLAGS_AND_ATTRIBUTES, FILE_GENERIC_READ, FILE_GENERIC_WRITE,
    FILE_SHARE_READ, FILE_SHARE_WRITE, OPEN_EXISTING,
};
use windows::Win32::System::Com::{CoCreateInstance, CLSCTX_ALL};
use windows::Win32::System::IO::DeviceIoControl;
use windows::Win32::System::Power::{GetSystemPowerStatus, SYSTEM_POWER_STATUS};
use windows::Win32::System::ProcessStatus::EmptyWorkingSet;
use windows::Win32::System::Threading::{
    AvRevertMmThreadCharacteristics, AvSetMmThreadCharacteristicsW, CreateWaitableTimerExW,
    GetCurrentProcess, SetWaitableTimer, WaitForSingleObject,
    CREATE_WAITABLE_TIMER_HIGH_RESOLUTION, TIMER_ALL_ACCESS,
};

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct RectI {
    pub left: i32,
    pub top: i32,
    pub width: i32,
    pub height: i32,
}

impl RectI {
    pub fn right(self) -> i32 {
        self.left + self.width
    }
    pub fn bottom(self) -> i32 {
        self.top + self.height
    }
    pub fn from_ltrb(l: i32, t: i32, r: i32, b: i32) -> Self {
        Self {
            left: l,
            top: t,
            width: (r - l).max(0),
            height: (b - t).max(0),
        }
    }
}

pub fn to_wide(s: &str) -> Vec<u16> {
    s.encode_utf16().chain(std::iter::once(0)).collect()
}

pub fn tick_ms() -> i64 {
    static START: std::sync::OnceLock<Instant> = std::sync::OnceLock::new();
    START.get_or_init(Instant::now).elapsed().as_millis() as i64
}

/// RAII wrapper over Windows 10/11 High-Resolution Waitable Timer (`CREATE_WAITABLE_TIMER_HIGH_RESOLUTION`).
pub struct HighResTimer {
    handle: Option<HANDLE>,
}

impl HighResTimer {
    pub fn new() -> Self {
        let handle = unsafe {
            CreateWaitableTimerExW(
                None,
                PCWSTR::null(),
                CREATE_WAITABLE_TIMER_HIGH_RESOLUTION,
                TIMER_ALL_ACCESS.0,
            )
            .ok()
        };
        Self { handle }
    }

    #[allow(dead_code)]
    pub fn is_valid(&self) -> bool {
        self.handle.is_some()
    }

    /// Sleeps for `us` microseconds with sub-millisecond accuracy (no global `timeBeginPeriod` power tax).
    pub fn wait_us(&self, us: i64) {
        if us <= 0 {
            return;
        }
        if let Some(h) = self.handle {
            let due_100ns = -(us * 10);
            unsafe {
                if SetWaitableTimer(h, &due_100ns, 0, None, None, false).is_ok() {
                    let timeout_ms = ((us / 1000) + 25).max(5) as u32;
                    WaitForSingleObject(h, timeout_ms);
                    return;
                }
            }
        }
        std::thread::sleep(Duration::from_micros(us as u64));
    }

    pub fn wait_ms(&self, ms: i64) {
        self.wait_us(ms * 1000);
    }
}

impl Drop for HighResTimer {
    fn drop(&mut self) {
        if let Some(h) = self.handle.take() {
            unsafe {
                let _ = CloseHandle(h);
            }
        }
    }
}

/// RAII MMCSS Pro Audio registration (prevents Windows EcoQoS throttling on real-time audio/video threads).
pub struct MmcssGuard {
    handle: HANDLE,
}

impl MmcssGuard {
    pub fn register(task_name: &str) -> Option<Self> {
        let w = to_wide(task_name);
        let mut idx = 0u32;
        let h = unsafe { AvSetMmThreadCharacteristicsW(PCWSTR(w.as_ptr()), &mut idx).ok()? };
        if h.is_invalid() {
            return None;
        }
        Some(Self { handle: h })
    }
}

impl Drop for MmcssGuard {
    fn drop(&mut self) {
        unsafe {
            let _ = AvRevertMmThreadCharacteristics(self.handle);
        }
    }
}

/// Direct `\\.\LCD` panel brightness IOCTL (0 COM, 0 WMI, ~0.05 ms, works without Administrator).
#[repr(C)]
#[derive(Clone, Copy, Default)]
struct DisplayBrightness {
    uc_display_policy: u8, // 1=AC, 2=DC, 3=BOTH
    uc_ac_brightness: u8,
    uc_dc_brightness: u8,
}

const IOCTL_VIDEO_QUERY_DISPLAY_BRIGHTNESS: u32 = 0x0023_0498;
const IOCTL_VIDEO_SET_DISPLAY_BRIGHTNESS: u32 = 0x0023_049C;

pub fn lcd_get_brightness() -> Option<i32> {
    unsafe {
        let path = to_wide(r"\\.\LCD");
        let h = CreateFileW(
            PCWSTR(path.as_ptr()),
            (FILE_GENERIC_READ | FILE_GENERIC_WRITE).0,
            FILE_SHARE_READ | FILE_SHARE_WRITE,
            None,
            OPEN_EXISTING,
            FILE_FLAGS_AND_ATTRIBUTES(0),
            None,
        )
        .ok()?;
        if h == INVALID_HANDLE_VALUE {
            return None;
        }
        let mut db = DisplayBrightness::default();
        let mut ret = 0u32;
        let ok = DeviceIoControl(
            h,
            IOCTL_VIDEO_QUERY_DISPLAY_BRIGHTNESS,
            None,
            0,
            Some(&mut db as *mut _ as *mut c_void),
            std::mem::size_of::<DisplayBrightness>() as u32,
            Some(&mut ret),
            None,
        )
        .is_ok();
        let _ = CloseHandle(h);
        if !ok {
            return None;
        }
        let mut ps = SYSTEM_POWER_STATUS::default();
        let on_battery = GetSystemPowerStatus(&mut ps).is_ok() && ps.ACLineStatus == 0;
        let val = if on_battery {
            db.uc_dc_brightness
        } else {
            db.uc_ac_brightness
        };
        Some((val as i32).clamp(0, 100))
    }
}

pub fn lcd_set_brightness(pct: i32) -> bool {
    let pct = pct.clamp(0, 100) as u8;
    unsafe {
        let path = to_wide(r"\\.\LCD");
        let Ok(h) = CreateFileW(
            PCWSTR(path.as_ptr()),
            (FILE_GENERIC_READ | FILE_GENERIC_WRITE).0,
            FILE_SHARE_READ | FILE_SHARE_WRITE,
            None,
            OPEN_EXISTING,
            FILE_FLAGS_AND_ATTRIBUTES(0),
            None,
        ) else {
            return false;
        };
        if h == INVALID_HANDLE_VALUE {
            return false;
        }
        let db = DisplayBrightness {
            uc_display_policy: 3, // BOTH AC and DC
            uc_ac_brightness: pct,
            uc_dc_brightness: pct,
        };
        let mut ret = 0u32;
        let ok = DeviceIoControl(
            h,
            IOCTL_VIDEO_SET_DISPLAY_BRIGHTNESS,
            Some(&db as *const _ as *const c_void),
            std::mem::size_of::<DisplayBrightness>() as u32,
            None,
            0,
            Some(&mut ret),
            None,
        )
        .is_ok();
        let _ = CloseHandle(h);
        ok
    }
}

/// Undocumented Windows `IPolicyConfig` COM vtable (`SetDefaultEndpoint` + `SetEndpointVisibility`).
const CLSID_POLICY_CONFIG_CLIENT: GUID = GUID::from_u128(0x870af99c_171d_4f9e_af0d_e63df40c2bc9);
const IID_IPOLICY_CONFIG: GUID = GUID::from_u128(0xf8679f50_850a_41cf_9c72_430f290290c8);

#[repr(C)]
struct IPolicyConfigVtbl {
    query_interface: unsafe extern "system" fn(*mut c_void, *const GUID, *mut *mut c_void) -> HRESULT,
    add_ref: unsafe extern "system" fn(*mut c_void) -> u32,
    release: unsafe extern "system" fn(*mut c_void) -> u32,
    _get_mix_format: *const c_void,
    _get_device_format: *const c_void,
    _reset_device_format: *const c_void,
    _set_device_format: *const c_void,
    _get_processing_period: *const c_void,
    _set_processing_period: *const c_void,
    _get_share_mode: *const c_void,
    _set_share_mode: *const c_void,
    _get_property_value: *const c_void,
    _set_property_value: *const c_void,
    set_default_endpoint: unsafe extern "system" fn(*mut c_void, PCWSTR, i32) -> HRESULT,
    set_endpoint_visibility: unsafe extern "system" fn(*mut c_void, PCWSTR, i32) -> HRESULT,
}

#[repr(C)]
struct IPolicyConfigRaw {
    vtbl: *const IPolicyConfigVtbl,
}

unsafe fn with_policy_config<F, R>(f: F) -> Option<R>
where
    F: FnOnce(*mut IPolicyConfigRaw) -> R,
{
    let unk: windows::core::IUnknown =
        CoCreateInstance(&CLSID_POLICY_CONFIG_CLIENT, None, CLSCTX_ALL).ok()?;
    let mut raw: *mut c_void = std::ptr::null_mut();
    let hr = (windows::core::Interface::vtable(&unk).QueryInterface)(
        windows::core::Interface::as_raw(&unk),
        &IID_IPOLICY_CONFIG,
        &mut raw,
    );
    if hr.is_err() || raw.is_null() {
        return None;
    }
    let ptr = raw as *mut IPolicyConfigRaw;
    let out = f(ptr);
    ((*(*ptr).vtbl).release)(raw);
    Some(out)
}

pub fn policy_set_default_endpoint(dev_id: &str) -> bool {
    let w = to_wide(dev_id);
    unsafe {
        with_policy_config(|p| {
            let mut ok = false;
            for role in 0..=2 {
                if ((*(*p).vtbl).set_default_endpoint)(p as *mut c_void, PCWSTR(w.as_ptr()), role)
                    .is_ok()
                {
                    ok = true;
                }
            }
            ok
        })
        .unwrap_or(false)
    }
}

pub fn policy_set_endpoint_visibility(dev_id: &str, visible: bool) -> bool {
    let w = to_wide(dev_id);
    unsafe {
        with_policy_config(|p| {
            ((*(*p).vtbl).set_endpoint_visibility)(
                p as *mut c_void,
                PCWSTR(w.as_ptr()),
                if visible { 1 } else { 0 },
            )
            .is_ok()
        })
        .unwrap_or(false)
    }
}

/// Debounced working-set trimmer: keeps Task Manager RAM ultra-low when idle/in tray without ever interfering with streaming.
static TRIM_GEN: AtomicI64 = AtomicI64::new(0);
static LAST_TRIM_MS: AtomicI64 = AtomicI64::new(0);
static BUSY_CHECK: Mutex<Option<Arc<dyn Fn() -> bool + Send + Sync>>> = Mutex::new(None);

pub fn set_busy_check(cb: Option<Arc<dyn Fn() -> bool + Send + Sync>>) {
    *BUSY_CHECK.lock() = cb;
}

pub fn schedule_memory_trim(delay_ms: u64) {
    let gen = TRIM_GEN.fetch_add(1, Ordering::AcqRel) + 1;
    let wait = delay_ms.clamp(200, 15_000);
    std::thread::spawn(move || {
        std::thread::sleep(Duration::from_millis(wait));
        if TRIM_GEN.load(Ordering::Acquire) != gen {
            return;
        }
        let now = tick_ms();
        if now - LAST_TRIM_MS.load(Ordering::Acquire) < 1200 {
            return;
        }
        let busy = BUSY_CHECK.lock().as_ref().map(|f| f()).unwrap_or(false);
        if !busy {
            LAST_TRIM_MS.store(now, Ordering::Release);
            unsafe {
                let _ = EmptyWorkingSet(GetCurrentProcess());
            }
        }
    });
}
