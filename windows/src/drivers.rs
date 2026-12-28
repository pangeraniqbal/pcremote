use std::collections::HashSet;
use std::fs::{self, File};
use std::io::Write;
use std::os::windows::process::CommandExt;
use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::OnceLock;
use std::time::Duration;

use serde::{Deserialize, Serialize};
use windows::core::{GUID, PCWSTR};
use windows::Win32::Devices::DeviceAndDriverInstallation::{
    CM_Get_DevNode_Status, SetupDiCallClassInstaller, SetupDiCreateDeviceInfoList,
    SetupDiCreateDeviceInfoW, SetupDiDestroyDeviceInfoList, SetupDiEnumDeviceInfo,
    SetupDiGetClassDevsW, SetupDiGetDeviceInstanceIdW, SetupDiGetDeviceRegistryPropertyW,
    SetupDiSetClassInstallParamsW, SetupDiSetDeviceRegistryPropertyW, CM_DEVNODE_STATUS_FLAGS,
    CM_PROB, CM_PROB_DISABLED, CONFIGRET, DICD_GENERATE_ID, DICS_DISABLE, DICS_ENABLE,
    DICS_FLAG_GLOBAL, DIF_PROPERTYCHANGE, DIF_REGISTERDEVICE, DIF_REMOVE, DIGCF_PRESENT,
    DN_STARTED, SPDRP_DEVICEDESC, SPDRP_FRIENDLYNAME, SPDRP_HARDWAREID, SP_CLASSINSTALL_HEADER,
    SP_DEVINFO_DATA, SP_PROPCHANGE_PARAMS,
};
use windows::Win32::Foundation::{CloseHandle, HANDLE, INVALID_HANDLE_VALUE};
use windows::Win32::Networking::WinHttp::{
    WinHttpCloseHandle, WinHttpConnect, WinHttpCrackUrl, WinHttpOpen, WinHttpOpenRequest,
    WinHttpQueryDataAvailable, WinHttpQueryHeaders, WinHttpReadData, WinHttpReceiveResponse,
    WinHttpSendRequest, URL_COMPONENTS, WINHTTP_ACCESS_TYPE_AUTOMATIC_PROXY, WINHTTP_FLAG_SECURE,
    WINHTTP_QUERY_FLAG_NUMBER, WINHTTP_QUERY_STATUS_CODE,
};
use windows::Win32::Security::{GetTokenInformation, TokenElevation, TOKEN_ELEVATION, TOKEN_QUERY};
use windows::Win32::System::Registry::{
    RegCloseKey, RegDeleteTreeW, RegDeleteValueW, RegEnumKeyExW, RegOpenKeyExW, RegQueryValueExW,
    HKEY, HKEY_CURRENT_USER, HKEY_LOCAL_MACHINE, KEY_READ, KEY_WRITE, REG_SZ,
};
use windows::Win32::System::Threading::{
    GetCurrentProcess, GetExitCodeProcess, OpenProcessToken, WaitForSingleObject,
};
use windows::Win32::UI::Shell::{ShellExecuteExW, SEE_MASK_NOCLOSEPROCESS, SHELLEXECUTEINFOW};
use windows::Win32::UI::WindowsAndMessaging::SW_HIDE;

use crate::config::{app_data_dir, program_data_dir};
use crate::display;
use crate::native::to_wide;
use crate::usb_adb;

const CREATE_NO_WINDOW: u32 = 0x0800_0000;
const VIGEM_URL: &str = "https://github.com/nefarius/ViGEmBus/releases/download/v1.22.0/ViGEmBus_1.22.0_x64_x86_arm64.exe";
const VDD_ZIP_URL: &str = "https://github.com/VirtualDrivers/Virtual-Display-Driver/releases/download/26.12.3/VirtualDisplayDriver-x64.Driver.Only.zip";
const VBCABLE_URLS: &[&str] = &[
    "https://download.vb-audio.com/Download_CABLE/VBCABLE_Driver_Pack46.zip",
    "https://download.vb-audio.com/Download_CABLE/VBCABLE_Driver_Pack45.zip",
];
const ADB_ZIP_URL: &str = "https://dl.google.com/android/repository/platform-tools-latest-windows.zip";
const VDD_DIR: &str = r"C:\VirtualDisplayDriver";
const VDD_HW_ID: &str = r"Root\MttVDD";
const VCAM_CLSID: &str = "{B8A4E210-7C41-4F92-9A55-D31E8B740C62}";

const GUID_DEVCLASS_DISPLAY: GUID = GUID::from_u128(0x4D36E968_E325_11CE_BFC1_08002BE10318);
const GUID_DEVCLASS_MEDIA: GUID = GUID::from_u128(0x4D36E96C_E325_11CE_BFC1_08002BE10318);
const GUID_DEVCLASS_AUDIOENDPOINT: GUID = GUID::from_u128(0xC166523C_FE0C_4A94_A586_F1A80CFBBF3E);

#[derive(Clone, Debug, Default)]
#[allow(dead_code)]
pub struct DriverStatus {
    pub vigem_installed: bool,
    pub vdd_installed: bool,
    pub vbcable_installed: bool,
    pub vcam_installed: bool,
    pub adb_installed: bool,
    pub vigem_by_us: bool,
    pub vdd_by_us: bool,
    pub vbcable_by_us: bool,
    pub adb_by_us: bool,
}

impl DriverStatus {
    pub fn all_installed(&self) -> bool {
        self.vigem_installed
            && self.vdd_installed
            && self.vbcable_installed
            && self.adb_installed
            && (!is_win11() || self.vcam_installed)
    }
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "PascalCase")]
struct MarkerState {
    #[serde(default)]
    vigem_by_us: bool,
    #[serde(default)]
    vdd_by_us: bool,
    #[serde(default)]
    vbcable_by_us: bool,
    #[serde(default)]
    adb_by_us: bool,
}

// Hooks filled by Stage 3/4 modules (audio_mic & webcam) to keep modules decoupled
pub struct DriverHooks {
    pub has_vbcable_endpoints: fn() -> bool,
    pub capture_non_vb_defaults: fn() -> (Option<String>, Option<String>),
    pub find_best_real_audio: fn() -> (Option<String>, Option<String>),
    pub restore_real_defaults: fn(Option<&str>, Option<&str>),
    pub set_vbcable_enabled: fn(bool) -> bool,
    pub ensure_vbcable_idle_hidden: fn(),
    pub shutdown_webcam: fn(),
}

static HOOKS: OnceLock<DriverHooks> = OnceLock::new();

pub fn register_hooks(h: DriverHooks) {
    let _ = HOOKS.set(h);
}

#[link(name = "newdev")]
extern "system" {
    fn UpdateDriverForPlugAndPlayDevicesW(
        hwnd_parent: isize,
        hardware_id: *const u16,
        full_inf_path: *const u16,
        install_flags: u32,
        reboot_required: *mut i32,
    ) -> i32;
}

#[repr(C)]
struct RtlOsVersionInfoW {
    dw_os_version_info_size: u32,
    dw_major_version: u32,
    dw_minor_version: u32,
    dw_build_number: u32,
    dw_platform_id: u32,
    sz_csd_version: [u16; 128],
}

#[link(name = "ntdll")]
extern "system" {
    fn RtlGetVersion(lp_version_information: *mut RtlOsVersionInfoW) -> i32;
}

pub fn is_win11() -> bool {
    static CACHED: OnceLock<bool> = OnceLock::new();
    *CACHED.get_or_init(|| unsafe {
        let mut info = std::mem::zeroed::<RtlOsVersionInfoW>();
        info.dw_os_version_info_size = std::mem::size_of::<RtlOsVersionInfoW>() as u32;
        if RtlGetVersion(&mut info) == 0 {
            info.dw_major_version > 10 || (info.dw_major_version == 10 && info.dw_build_number >= 22000)
        } else {
            false
        }
    })
}

pub fn is_elevated() -> bool {
    unsafe {
        let mut token = HANDLE::default();
        if OpenProcessToken(GetCurrentProcess(), TOKEN_QUERY, &mut token).is_err() {
            return false;
        }
        let mut elev = TOKEN_ELEVATION::default();
        let mut ret = 0u32;
        let ok = GetTokenInformation(
            token,
            TokenElevation,
            Some(&mut elev as *mut _ as *mut _),
            std::mem::size_of::<TOKEN_ELEVATION>() as u32,
            &mut ret,
        )
        .is_ok();
        let _ = CloseHandle(token);
        ok && elev.TokenIsElevated != 0
    }
}

pub fn vcam_dll_path() -> PathBuf {
    std::env::current_exe()
        .ok()
        .and_then(|p| p.parent().map(|d| d.join("AllDeckVCam.dll")))
        .unwrap_or_else(|| PathBuf::from("AllDeckVCam.dll"))
}

fn reg_read_sz(root: HKEY, subkey: &str, value_name: Option<&str>) -> Option<String> {
    unsafe {
        let sk_w = to_wide(subkey);
        let mut hk = HKEY::default();
        if RegOpenKeyExW(root, PCWSTR(sk_w.as_ptr()), 0, KEY_READ, &mut hk).is_err() {
            return None;
        }
        let vn_w = value_name.map(to_wide);
        let vn_ptr = vn_w.as_ref().map(|v| PCWSTR(v.as_ptr())).unwrap_or(PCWSTR::null());
        let mut typ = windows::Win32::System::Registry::REG_VALUE_TYPE(0);
        let mut buf = [0u8; 2048];
        let mut cb = buf.len() as u32;
        let res = RegQueryValueExW(hk, vn_ptr, None, Some(&mut typ), Some(buf.as_mut_ptr()), Some(&mut cb));
        let _ = RegCloseKey(hk);
        if res.is_err() || (typ != REG_SZ && typ != windows::Win32::System::Registry::REG_EXPAND_SZ) || cb < 2 {
            return None;
        }
        let u16s: Vec<u16> = buf[..(cb as usize)]
            .chunks_exact(2)
            .map(|c| u16::from_le_bytes([c[0], c[1]]))
            .collect();
        let end = u16s.iter().position(|&c| c == 0).unwrap_or(u16s.len());
        Some(String::from_utf16_lossy(&u16s[..end]))
    }
}

pub fn is_vcam_registered() -> bool {
    if !is_win11() {
        return false;
    }
    let key = format!(r"SOFTWARE\Classes\CLSID\{VCAM_CLSID}\InprocServer32");
    reg_read_sz(HKEY_LOCAL_MACHINE, &key, None)
        .map(|s| !s.trim().is_empty() && Path::new(s.trim()).exists())
        .unwrap_or(false)
}

pub fn register_vcam() -> (bool, String) {
    if !is_win11() {
        return (true, "Windows 11 is required for Pro Webcam.".into());
    }
    if !is_elevated() {
        return (false, "Administrator privileges are required.".into());
    }
    let dll = vcam_dll_path();
    if !dll.exists() {
        return (false, "AllDeckVCam.dll not found alongside AllDeck.exe.".into());
    }
    let pdir = program_data_dir();
    let _ = run_quiet(
        "icacls.exe",
        &[
            &pdir.to_string_lossy(),
            "/grant",
            "*S-1-5-19:(OI)(CI)R",
            "/grant",
            "*S-1-5-32-545:(OI)(CI)M",
            "/grant",
            "*S-1-15-2-1:(OI)(CI)R",
        ],
    );
    let _ = run_quiet(
        "icacls.exe",
        &[
            &dll.to_string_lossy(),
            "/grant",
            "*S-1-5-19:(RX)",
            "/grant",
            "*S-1-15-2-1:(RX)",
        ],
    );
    let code = run_quiet("regsvr32.exe", &["/s", &dll.to_string_lossy()]);
    if is_vcam_registered() {
        (true, "Pro Webcam component registered.".into())
    } else {
        (false, format!("Failed to register AllDeckVCam.dll (code {code})."))
    }
}

pub fn unregister_vcam() {
    if let Some(h) = HOOKS.get() {
        (h.shutdown_webcam)();
    }
    let dll = vcam_dll_path();
    if dll.exists() {
        let _ = run_quiet("regsvr32.exe", &["/u", "/s", &dll.to_string_lossy()]);
    }
    unsafe {
        let sub = to_wide(&format!(r"SOFTWARE\Classes\CLSID\{VCAM_CLSID}"));
        let _ = RegDeleteTreeW(HKEY_LOCAL_MACHINE, PCWSTR(sub.as_ptr()));
    }
    let shm = program_data_dir().join("vcam_shm.bin");
    let _ = fs::remove_file(shm);
}

fn marker_path() -> PathBuf {
    app_data_dir().join("installed_drivers.json")
}

fn load_marker() -> MarkerState {
    fs::read_to_string(marker_path())
        .ok()
        .and_then(|s| serde_json::from_str(&s).ok())
        .unwrap_or_default()
}

fn save_marker(m: &MarkerState) {
    if let Ok(json) = serde_json::to_string_pretty(m) {
        let _ = fs::write(marker_path(), json);
    }
}

pub fn is_vigem_installed() -> bool {
    reg_read_sz(
        HKEY_LOCAL_MACHINE,
        r"SYSTEM\CurrentControlSet\Services\ViGEmBus",
        Some("ImagePath"),
    )
    .map(|s| !s.trim().is_empty())
    .unwrap_or(false)
}

pub fn is_vdd_installed() -> bool {
    !find_class_devices_matching(GUID_DEVCLASS_DISPLAY, true, &["MttVDD"]).is_empty()
}

pub fn is_vbcable_installed() -> bool {
    if !find_class_devices_matching(
        GUID_DEVCLASS_MEDIA,
        true,
        &["VBAudioVAC", "VB-Audio Virtual Cable"],
    )
    .is_empty()
    {
        return true;
    }
    HOOKS
        .get()
        .map(|h| (h.has_vbcable_endpoints)())
        .unwrap_or(false)
}

fn read_dev_prop_string(
    set: windows::Win32::Devices::DeviceAndDriverInstallation::HDEVINFO,
    data: &SP_DEVINFO_DATA,
    prop: windows::Win32::Devices::DeviceAndDriverInstallation::SETUP_DI_REGISTRY_PROPERTY,
) -> Option<String> {
    let mut buf = [0u8; 1024];
    let mut req = 0u32;
    let ok = unsafe {
        SetupDiGetDeviceRegistryPropertyW(
            set,
            data,
            prop,
            None,
            Some(&mut buf),
            Some(&mut req),
        )
        .is_ok()
    };
    if !ok || req == 0 {
        return None;
    }
    let len = (req as usize).min(buf.len());
    let u16s: Vec<u16> = buf[..len]
        .chunks_exact(2)
        .map(|c| u16::from_le_bytes([c[0], c[1]]))
        .collect();
    Some(String::from_utf16_lossy(&u16s))
}

fn find_class_devices_matching(class_guid: GUID, present_only: bool, needles: &[&str]) -> Vec<String> {
    let mut ids = Vec::new();
    let flags = if present_only { DIGCF_PRESENT } else { windows::Win32::Devices::DeviceAndDriverInstallation::SETUP_DI_GET_CLASS_DEVS_FLAGS(0) };
    let Ok(set) = (unsafe { SetupDiGetClassDevsW(Some(&class_guid), PCWSTR::null(), None, flags) }) else {
        return ids;
    };
    if set.is_invalid() {
        return ids;
    }
    let mut i = 0u32;
    loop {
        let mut data = SP_DEVINFO_DATA {
            cbSize: std::mem::size_of::<SP_DEVINFO_DATA>() as u32,
            ..Default::default()
        };
        if unsafe { SetupDiEnumDeviceInfo(set, i, &mut data).is_err() } {
            break;
        }
        let mut hit = false;
        for prop in [SPDRP_HARDWAREID, SPDRP_FRIENDLYNAME, SPDRP_DEVICEDESC] {
            if let Some(s) = read_dev_prop_string(set, &data, prop) {
                let low = s.to_ascii_lowercase();
                if needles.iter().any(|n| low.contains(&n.to_ascii_lowercase())) {
                    hit = true;
                    break;
                }
            }
        }
        if hit {
            let mut id_buf = [0u16; 512];
            if unsafe { SetupDiGetDeviceInstanceIdW(set, &data, Some(&mut id_buf), None).is_ok() } {
                let end = id_buf.iter().position(|&c| c == 0).unwrap_or(id_buf.len());
                ids.push(String::from_utf16_lossy(&id_buf[..end]));
            } else {
                ids.push(format!("idx:{i}"));
            }
        }
        i += 1;
    }
    unsafe {
        let _ = SetupDiDestroyDeviceInfoList(set);
    }
    ids
}

fn remove_class_devices_matching(class_guid: GUID, needles: &[&str]) {
    let mut instance_ids = Vec::<String>::new();
    let flags = windows::Win32::Devices::DeviceAndDriverInstallation::SETUP_DI_GET_CLASS_DEVS_FLAGS(0);
    if let Ok(set) = unsafe { SetupDiGetClassDevsW(Some(&class_guid), PCWSTR::null(), None, flags) } {
        if !set.is_invalid() {
            let mut i = 0u32;
            loop {
                let mut data = SP_DEVINFO_DATA {
                    cbSize: std::mem::size_of::<SP_DEVINFO_DATA>() as u32,
                    ..Default::default()
                };
                if unsafe { SetupDiEnumDeviceInfo(set, i, &mut data).is_err() } {
                    break;
                }
                let mut hit = false;
                for prop in [SPDRP_HARDWAREID, SPDRP_FRIENDLYNAME, SPDRP_DEVICEDESC] {
                    if let Some(s) = read_dev_prop_string(set, &data, prop) {
                        let low = s.to_ascii_lowercase();
                        if needles.iter().any(|n| low.contains(&n.to_ascii_lowercase())) {
                            hit = true;
                            break;
                        }
                    }
                }
                if hit {
                    let mut id_buf = [0u16; 512];
                    if unsafe { SetupDiGetDeviceInstanceIdW(set, &data, Some(&mut id_buf), None).is_ok() } {
                        let end = id_buf.iter().position(|&c| c == 0).unwrap_or(id_buf.len());
                        let s = String::from_utf16_lossy(&id_buf[..end]);
                        if !s.is_empty() {
                            instance_ids.push(s);
                        }
                    }
                    unsafe {
                        let _ = SetupDiCallClassInstaller(DIF_REMOVE, set, Some(&data));
                    }
                }
                i += 1;
            }
            unsafe {
                let _ = SetupDiDestroyDeviceInfoList(set);
            }
        }
    }

    let mut seen = HashSet::new();
    for inst in instance_ids {
        if seen.insert(inst.to_ascii_lowercase()) {
            let _ = run_quiet("pnputil.exe", &["/remove-device", &inst, "/subtree", "/force"]);
        }
    }
}

pub fn is_vdd_device_enabled() -> bool {
    let Ok(set) = (unsafe {
        SetupDiGetClassDevsW(Some(&GUID_DEVCLASS_DISPLAY), PCWSTR::null(), None, DIGCF_PRESENT)
    }) else {
        return false;
    };
    if set.is_invalid() {
        return false;
    }
    let mut enabled = false;
    let mut i = 0u32;
    loop {
        let mut data = SP_DEVINFO_DATA {
            cbSize: std::mem::size_of::<SP_DEVINFO_DATA>() as u32,
            ..Default::default()
        };
        if unsafe { SetupDiEnumDeviceInfo(set, i, &mut data).is_err() } {
            break;
        }
        let mut hit = false;
        for prop in [SPDRP_HARDWAREID, SPDRP_FRIENDLYNAME, SPDRP_DEVICEDESC] {
            if let Some(s) = read_dev_prop_string(set, &data, prop) {
                let low = s.to_ascii_lowercase();
                if low.contains("mttvdd") || low.contains("virtual display driver") {
                    hit = true;
                    break;
                }
            }
        }
        if hit {
            let mut status = CM_DEVNODE_STATUS_FLAGS(0);
            let mut prob = CM_PROB(0);
            if unsafe { CM_Get_DevNode_Status(&mut status, &mut prob, data.DevInst, 0) } == CONFIGRET(0) {
                if prob != CM_PROB_DISABLED && (status & DN_STARTED) != CM_DEVNODE_STATUS_FLAGS(0) {
                    enabled = true;
                    break;
                }
            }
        }
        i += 1;
    }
    unsafe {
        let _ = SetupDiDestroyDeviceInfoList(set);
    }
    enabled
}

pub fn set_vdd_device_enabled(enabled: bool) -> bool {
    if !is_elevated() {
        return false;
    }
    let mut matched = Vec::<String>::new();
    let mut any_ok = false;

    if let Ok(set) = unsafe {
        SetupDiGetClassDevsW(Some(&GUID_DEVCLASS_DISPLAY), PCWSTR::null(), None, DIGCF_PRESENT)
    } {
        if !set.is_invalid() {
            let mut i = 0u32;
            loop {
                let mut data = SP_DEVINFO_DATA {
                    cbSize: std::mem::size_of::<SP_DEVINFO_DATA>() as u32,
                    ..Default::default()
                };
                if unsafe { SetupDiEnumDeviceInfo(set, i, &mut data).is_err() } {
                    break;
                }
                let mut hit = false;
                for prop in [SPDRP_HARDWAREID, SPDRP_FRIENDLYNAME, SPDRP_DEVICEDESC] {
                    if let Some(s) = read_dev_prop_string(set, &data, prop) {
                        let low = s.to_ascii_lowercase();
                        if low.contains("mttvdd") || low.contains("virtual display driver") {
                            hit = true;
                            break;
                        }
                    }
                }
                if hit {
                    let mut id_buf = [0u16; 512];
                    if unsafe { SetupDiGetDeviceInstanceIdW(set, &data, Some(&mut id_buf), None).is_ok() } {
                        let end = id_buf.iter().position(|&c| c == 0).unwrap_or(id_buf.len());
                        let s = String::from_utf16_lossy(&id_buf[..end]);
                        if !s.is_empty() {
                            matched.push(s);
                        }
                    }
                    let params = SP_PROPCHANGE_PARAMS {
                        ClassInstallHeader: SP_CLASSINSTALL_HEADER {
                            cbSize: std::mem::size_of::<SP_CLASSINSTALL_HEADER>() as u32,
                            InstallFunction: DIF_PROPERTYCHANGE,
                        },
                        StateChange: if enabled { DICS_ENABLE } else { DICS_DISABLE },
                        Scope: DICS_FLAG_GLOBAL,
                        HwProfile: 0,
                    };
                    let ok = unsafe {
                        SetupDiSetClassInstallParamsW(
                            set,
                            Some(&data),
                            Some(&params.ClassInstallHeader),
                            std::mem::size_of::<SP_PROPCHANGE_PARAMS>() as u32,
                        )
                        .is_ok()
                            && SetupDiCallClassInstaller(DIF_PROPERTYCHANGE, set, Some(&data)).is_ok()
                    };
                    if ok {
                        any_ok = true;
                    }
                }
                i += 1;
            }
            unsafe {
                let _ = SetupDiDestroyDeviceInfoList(set);
            }
        }
    }

    if !any_ok && !matched.is_empty() {
        let verb = if enabled { "/enable-device" } else { "/disable-device" };
        for inst in matched {
            if run_quiet("pnputil.exe", &[verb, &inst]) == 0 {
                any_ok = true;
            }
        }
    }
    any_ok
}

pub fn get_status() -> DriverStatus {
    let m = load_marker();
    DriverStatus {
        vigem_installed: is_vigem_installed(),
        vdd_installed: is_vdd_installed(),
        vbcable_installed: is_vbcable_installed(),
        vcam_installed: is_vcam_registered(),
        adb_installed: usb_adb::is_adb_available(),
        vigem_by_us: m.vigem_by_us,
        vdd_by_us: m.vdd_by_us,
        vbcable_by_us: m.vbcable_by_us,
        adb_by_us: m.adb_by_us,
    }
}

pub fn run_elevated_action(arg: &str) -> bool {
    let Ok(exe) = std::env::current_exe() else {
        return false;
    };
    let exe_w = to_wide(&exe.to_string_lossy());
    let arg_w = to_wide(arg);
    let verb_w = to_wide("runas");

    let mut sei = SHELLEXECUTEINFOW {
        cbSize: std::mem::size_of::<SHELLEXECUTEINFOW>() as u32,
        fMask: SEE_MASK_NOCLOSEPROCESS,
        lpVerb: if is_elevated() { PCWSTR::null() } else { PCWSTR(verb_w.as_ptr()) },
        lpFile: PCWSTR(exe_w.as_ptr()),
        lpParameters: PCWSTR(arg_w.as_ptr()),
        nShow: SW_HIDE.0,
        ..Default::default()
    };
    unsafe {
        if ShellExecuteExW(&mut sei).is_err() || sei.hProcess.is_invalid() || sei.hProcess == INVALID_HANDLE_VALUE {
            return false;
        }
        WaitForSingleObject(sei.hProcess, 240_000);
        let mut exit_code = 1u32;
        let _ = GetExitCodeProcess(sei.hProcess, &mut exit_code);
        let _ = CloseHandle(sei.hProcess);
        exit_code == 0
    }
}

/// Pure native Windows WinHTTP client (TLS 1.3 via SChannel, zero extra crate bloat).
pub fn winhttp_request(
    method: &str,
    url: &str,
    extra_headers: Option<&str>,
    body: Option<&[u8]>,
    max_bytes: usize,
) -> Result<(u32, Vec<u8>), String> {
    let url_w = to_wide(url);
    let mut host_buf = [0u16; 256];
    let mut path_buf = [0u16; 2048];
    let mut comps = URL_COMPONENTS {
        dwStructSize: std::mem::size_of::<URL_COMPONENTS>() as u32,
        lpszHostName: windows::core::PWSTR(host_buf.as_mut_ptr()),
        dwHostNameLength: host_buf.len() as u32,
        lpszUrlPath: windows::core::PWSTR(path_buf.as_mut_ptr()),
        dwUrlPathLength: path_buf.len() as u32,
        ..Default::default()
    };
    unsafe {
        WinHttpCrackUrl(&url_w[..url_w.len() - 1], 0, &mut comps)
            .map_err(|e| format!("Invalid URL: {e}"))?;
    }
    let host = String::from_utf16_lossy(&host_buf[..comps.dwHostNameLength as usize]);
    let path_str = String::from_utf16_lossy(&path_buf[..comps.dwUrlPathLength as usize]);
    let is_https = comps.nScheme.0 == 2; // INTERNET_SCHEME_HTTPS
    let port = comps.nPort;

    unsafe {
        let ua_w = to_wide("AllDeck/27.5 (Windows)");
        let h_sess = WinHttpOpen(
            PCWSTR(ua_w.as_ptr()),
            WINHTTP_ACCESS_TYPE_AUTOMATIC_PROXY,
            PCWSTR::null(),
            PCWSTR::null(),
            0,
        );
        if h_sess.is_null() {
            return Err("WinHttpOpen failed".into());
        }
        let host_w = to_wide(&host);
        let h_conn = WinHttpConnect(h_sess, PCWSTR(host_w.as_ptr()), port, 0);
        if h_conn.is_null() {
            let _ = WinHttpCloseHandle(h_sess);
            return Err("WinHttpConnect failed".into());
        }
        let method_w = to_wide(method);
        let path_w = to_wide(if path_str.is_empty() { "/" } else { &path_str });
        let flags = if is_https { WINHTTP_FLAG_SECURE } else { windows::Win32::Networking::WinHttp::WINHTTP_OPEN_REQUEST_FLAGS(0) };
        let h_req = WinHttpOpenRequest(
            h_conn,
            PCWSTR(method_w.as_ptr()),
            PCWSTR(path_w.as_ptr()),
            PCWSTR::null(),
            PCWSTR::null(),
            std::ptr::null(),
            flags,
        );
        if h_req.is_null() {
            let _ = WinHttpCloseHandle(h_conn);
            let _ = WinHttpCloseHandle(h_sess);
            return Err("WinHttpOpenRequest failed".into());
        }

        let hdr_w = extra_headers.map(to_wide);
        let hdr_slice = hdr_w.as_ref().map(|v| &v[..v.len() - 1]);
        let body_ptr = body.map(|b| b.as_ptr() as *const _);
        let body_len = body.map(|b| b.len() as u32).unwrap_or(0);

        let send_ok = WinHttpSendRequest(
            h_req,
            hdr_slice,
            body_ptr,
            body_len,
            body_len,
            0,
        )
        .is_ok()
            && WinHttpReceiveResponse(h_req, std::ptr::null_mut()).is_ok();

        if !send_ok {
            let _ = WinHttpCloseHandle(h_req);
            let _ = WinHttpCloseHandle(h_conn);
            let _ = WinHttpCloseHandle(h_sess);
            return Err("HTTP request failed".into());
        }

        let mut status = 0u32;
        let mut status_sz = std::mem::size_of::<u32>() as u32;
        let _ = WinHttpQueryHeaders(
            h_req,
            WINHTTP_QUERY_STATUS_CODE | WINHTTP_QUERY_FLAG_NUMBER,
            PCWSTR::null(),
            Some(&mut status as *mut _ as *mut _),
            &mut status_sz,
            std::ptr::null_mut(),
        );

        let mut out = Vec::new();
        loop {
            let mut avail = 0u32;
            if WinHttpQueryDataAvailable(h_req, &mut avail).is_err() || avail == 0 {
                break;
            }
            let want = (avail as usize).min(65536);
            if out.len() + want > max_bytes {
                let _ = WinHttpCloseHandle(h_req);
                let _ = WinHttpCloseHandle(h_conn);
                let _ = WinHttpCloseHandle(h_sess);
                return Err("Download exceeded size limit".into());
            }
            let start = out.len();
            out.resize(start + want, 0);
            let mut read = 0u32;
            if WinHttpReadData(h_req, out[start..].as_mut_ptr() as *mut _, want as u32, &mut read).is_err() {
                break;
            }
            out.truncate(start + read as usize);
            if read == 0 {
                break;
            }
        }

        let _ = WinHttpCloseHandle(h_req);
        let _ = WinHttpCloseHandle(h_conn);
        let _ = WinHttpCloseHandle(h_sess);
        Ok((status, out))
    }
}

fn download_to_file(url: &str, dest: &Path) -> Result<(), String> {
    let (status, bytes) = winhttp_request("GET", url, None, None, 80 * 1024 * 1024)?;
    if !(200..300).contains(&status) {
        return Err(format!("HTTP status {status}"));
    }
    let mut f = File::create(dest).map_err(|e| format!("Create file failed: {e}"))?;
    f.write_all(&bytes).map_err(|e| format!("Write failed: {e}"))?;
    Ok(())
}

fn extract_zip(zip_path: &Path, dst_dir: &Path) -> Result<(), String> {
    fs::create_dir_all(dst_dir).map_err(|e| e.to_string())?;
    let file = File::open(zip_path).map_err(|e| e.to_string())?;
    let mut archive = zip::ZipArchive::new(file).map_err(|e| e.to_string())?;
    for i in 0..archive.len() {
        let mut entry = archive.by_index(i).map_err(|e| e.to_string())?;
        let Some(rel) = entry.enclosed_name().map(|p| p.to_path_buf()) else {
            continue;
        };
        let out_path = dst_dir.join(rel);
        if entry.is_dir() {
            let _ = fs::create_dir_all(&out_path);
        } else {
            if let Some(p) = out_path.parent() {
                let _ = fs::create_dir_all(p);
            }
            let mut out = File::create(&out_path).map_err(|e| e.to_string())?;
            std::io::copy(&mut entry, &mut out).map_err(|e| e.to_string())?;
        }
    }
    Ok(())
}

fn find_file_recursive(dir: &Path, target_name: &str) -> Option<PathBuf> {
    let entries = fs::read_dir(dir).ok()?;
    for e in entries.flatten() {
        let p = e.path();
        if p.is_dir() {
            if let Some(hit) = find_file_recursive(&p, target_name) {
                return Some(hit);
            }
        } else if let Some(name) = p.file_name().and_then(|n| n.to_str()) {
            if name.eq_ignore_ascii_case(target_name) {
                return Some(p);
            }
        }
    }
    None
}

pub fn install_missing_drivers(
    install_vigem: bool,
    install_vdd: bool,
    install_vbcable: bool,
    install_vcam: bool,
    install_adb: bool,
) -> (bool, String) {
    if !is_elevated() {
        return (false, "Administrator privileges are required.".into());
    }
    let mut marker = load_marker();
    let mut errs = Vec::<String>::new();
    let had_single_mon = display::monitor_count_live() <= 1;

    if install_vigem && !is_vigem_installed() {
        match install_vigem_driver() {
            Ok(()) => {
                marker.vigem_by_us = true;
                save_marker(&marker);
            }
            Err(e) => errs.push(format!("ViGEmBus: {e}")),
        }
    }

    if install_vdd && !is_vdd_installed() {
        match install_vdd_driver(had_single_mon) {
            Ok(()) => {
                marker.vdd_by_us = true;
                save_marker(&marker);
            }
            Err(e) => errs.push(format!("Virtual Display: {e}")),
        }
    } else if install_vdd && is_vdd_installed() {
        ensure_vdd_settings_xml(!marker.vdd_by_us);
    }

    if install_vbcable && !is_vbcable_installed() {
        match install_vbcable_driver() {
            Ok(()) => {
                marker.vbcable_by_us = true;
                save_marker(&marker);
            }
            Err(e) => errs.push(format!("VB-CABLE: {e}")),
        }
    } else if install_vbcable && is_vbcable_installed() && marker.vbcable_by_us {
        if let Some(h) = HOOKS.get() {
            (h.ensure_vbcable_idle_hidden)();
        }
    }

    if install_vcam && is_win11() && !is_vcam_registered() && vcam_dll_path().exists() {
        let (ok, err) = register_vcam();
        if !ok {
            errs.push(format!("Pro Webcam: {err}"));
        }
    }

    if install_adb && !usb_adb::is_adb_available() {
        match install_adb_tools() {
            Ok(()) => {
                marker.adb_by_us = true;
                save_marker(&marker);
            }
            Err(e) => errs.push(format!("USB Plug & Play (ADB): {e}")),
        }
    }

    if errs.is_empty() {
        (true, "Gamepad, External Display, Wireless Mic, Pro Webcam & USB Plug & Play components are ready.".into())
    } else {
        (false, errs.join("\n"))
    }
}

/// Download official Google Android Platform-Tools ZIP and extract ONLY the 3 minimal
/// user-mode ADB runtime files (`adb.exe`, `AdbWinApi.dll`, `AdbWinUsbApi.dll`) into
/// `%ProgramData%\AllDeck\adb\`. Zero kernel driver, automatically removed on uninstall.
fn install_adb_tools() -> Result<(), String> {
    let zip_path = std::env::temp_dir().join(format!("AllDeck_ADB_{}.zip", std::process::id()));
    let adb_dir = usb_adb::managed_adb_dir();
    let res = (|| -> Result<(), String> {
        download_to_file(ADB_ZIP_URL, &zip_path)?;
        fs::create_dir_all(&adb_dir).map_err(|e| e.to_string())?;
        let file = File::open(&zip_path).map_err(|e| e.to_string())?;
        let mut archive = zip::ZipArchive::new(file).map_err(|e| e.to_string())?;
        let wanted = ["adb.exe", "adbwinapi.dll", "adbwinusbapi.dll"];
        let mut extracted = 0usize;
        for i in 0..archive.len() {
            let mut entry = archive.by_index(i).map_err(|e| e.to_string())?;
            if entry.is_dir() {
                continue;
            }
            let Some(fname) = entry
                .enclosed_name()
                .and_then(|p| p.file_name().map(|n| n.to_string_lossy().into_owned()))
            else {
                continue;
            };
            if wanted.iter().any(|w| fname.eq_ignore_ascii_case(w)) {
                let dst = adb_dir.join(&fname);
                let mut out = File::create(&dst).map_err(|e| e.to_string())?;
                std::io::copy(&mut entry, &mut out).map_err(|e| e.to_string())?;
                extracted += 1;
            }
        }
        if extracted < 3 || !adb_dir.join("adb.exe").is_file() {
            return Err("ADB binaries missing from Platform-Tools archive.".into());
        }
        // Ensure standard non-Admin users can always run managed adb.exe
        let _ = run_quiet(
            "icacls.exe",
            &[&adb_dir.to_string_lossy(), "/grant", "*S-1-5-32-545:(OI)(CI)RX"],
        );
        Ok(())
    })();
    let _ = fs::remove_file(&zip_path);
    res
}

fn uninstall_adb_tools() {
    usb_adb::stop_managed_adb_server();
    let dir = usb_adb::managed_adb_dir();
    if dir.exists() {
        let _ = fs::remove_dir_all(&dir);
    }
    let user_dir = app_data_dir().join("adb");
    if user_dir.exists() {
        let _ = fs::remove_dir_all(&user_dir);
    }
}

fn install_vigem_driver() -> Result<(), String> {
    let tmp = std::env::temp_dir().join(format!("ViGEmBus_setup_{}.exe", std::process::id()));
    download_to_file(VIGEM_URL, &tmp)?;
    let code = run_quiet(&tmp.to_string_lossy(), &["/qn", "/norestart"]);
    let _ = fs::remove_file(&tmp);
    for _ in 0..15 {
        if is_vigem_installed() {
            return Ok(());
        }
        std::thread::sleep(Duration::from_millis(150));
    }
    Err(format!("Installer exited with code {code}."))
}

fn install_vdd_driver(keep_single_monitor: bool) -> Result<(), String> {
    let tmp_dir = std::env::temp_dir().join(format!("AllDeck_VDD_{}", std::process::id()));
    let zip_path = tmp_dir.join("vdd.zip");
    let extract_dir = tmp_dir.join("driver");
    let _ = fs::create_dir_all(&tmp_dir);

    let res = (|| -> Result<(), String> {
        download_to_file(VDD_ZIP_URL, &zip_path)?;
        extract_zip(&zip_path, &extract_dir)?;
        let inf = find_file_recursive(&extract_dir, "MttVDD.inf")
            .ok_or_else(|| "MttVDD.inf not found in driver archive.".to_string())?;
        ensure_vdd_settings_xml(false);

        if find_class_devices_matching(GUID_DEVCLASS_DISPLAY, false, &["MttVDD"]).is_empty() {
            create_root_mttvdd_node()?;
        }

        let hw_w = to_wide(VDD_HW_ID);
        let inf_w = to_wide(&inf.to_string_lossy());
        let mut reboot = 0i32;
        let ok = unsafe {
            UpdateDriverForPlugAndPlayDevicesW(0, hw_w.as_ptr(), inf_w.as_ptr(), 1, &mut reboot) != 0
        };
        if !ok {
            let _ = run_quiet("pnputil.exe", &["/add-driver", &inf.to_string_lossy(), "/install"]);
            if !is_vdd_installed() {
                let ok2 = unsafe {
                    UpdateDriverForPlugAndPlayDevicesW(0, hw_w.as_ptr(), inf_w.as_ptr(), 1, &mut reboot) != 0
                };
                if !ok2 {
                    return Err("UpdateDriverForPlugAndPlayDevicesW failed".into());
                }
            }
        }

        std::thread::sleep(Duration::from_millis(1500));
        if keep_single_monitor {
            display::ensure_idle_clean(true);
        }
        if is_vdd_installed() {
            Ok(())
        } else {
            Err("Virtual Display device is not active yet.".into())
        }
    })();

    let _ = fs::remove_dir_all(&tmp_dir);
    res
}

fn create_root_mttvdd_node() -> Result<(), String> {
    unsafe {
        let set = SetupDiCreateDeviceInfoList(Some(&GUID_DEVCLASS_DISPLAY), None)
            .map_err(|e| format!("SetupDiCreateDeviceInfoList: {e}"))?;
        let mut data = SP_DEVINFO_DATA {
            cbSize: std::mem::size_of::<SP_DEVINFO_DATA>() as u32,
            ..Default::default()
        };
        let disp_w = to_wide("DISPLAY");
        let desc_w = to_wide("Virtual Display Driver");
        let res = (|| -> Result<(), String> {
            SetupDiCreateDeviceInfoW(
                set,
                PCWSTR(disp_w.as_ptr()),
                &GUID_DEVCLASS_DISPLAY,
                PCWSTR(desc_w.as_ptr()),
                None,
                DICD_GENERATE_ID,
                Some(&mut data),
            )
            .map_err(|e| format!("SetupDiCreateDeviceInfoW: {e}"))?;

            let mut hw: Vec<u16> = VDD_HW_ID.encode_utf16().collect();
            hw.push(0);
            hw.push(0);
            let hw_bytes: &[u8] =
                std::slice::from_raw_parts(hw.as_ptr() as *const u8, hw.len() * 2);
            SetupDiSetDeviceRegistryPropertyW(set, &mut data, SPDRP_HARDWAREID, Some(hw_bytes))
                .map_err(|e| format!("SetupDiSetDeviceRegistryPropertyW: {e}"))?;
            SetupDiCallClassInstaller(DIF_REGISTERDEVICE, set, Some(&data))
                .map_err(|e| format!("DIF_REGISTERDEVICE: {e}"))?;
            Ok(())
        })();
        let _ = SetupDiDestroyDeviceInfoList(set);
        res
    }
}

fn ensure_vdd_settings_xml(overwrite_if_missing_only: bool) {
    let dir = Path::new(VDD_DIR);
    let _ = fs::create_dir_all(dir);
    let xml_path = dir.join("vdd_settings.xml");
    if overwrite_if_missing_only && xml_path.exists() {
        return;
    }
    const XML: &str = r#"<?xml version='1.0' encoding='utf-8'?>
<vdd_settings>
    <monitors><count>1</count></monitors>
    <gpu><friendlyname>default</friendlyname></gpu>
    <global><g_refresh_rate>60</g_refresh_rate></global>
    <resolutions>
        <resolution><width>2400</width><height>1080</height><refresh_rate>60</refresh_rate></resolution>
        <resolution><width>1800</width><height>810</height><refresh_rate>60</refresh_rate></resolution>
        <resolution><width>1600</width><height>720</height><refresh_rate>60</refresh_rate></resolution>
        <resolution><width>1920</width><height>864</height><refresh_rate>60</refresh_rate></resolution>
        <resolution><width>1920</width><height>1080</height><refresh_rate>60</refresh_rate></resolution>
        <resolution><width>1280</width><height>720</height><refresh_rate>60</refresh_rate></resolution>
        <resolution><width>1440</width><height>900</height><refresh_rate>60</refresh_rate></resolution>
    </resolutions>
    <logging><SendLogsThroughPipe>false</SendLogsThroughPipe><logging>false</logging><debuglogging>false</debuglogging></logging>
    <colour><SDR10bit>false</SDR10bit><HDRPlus>false</HDRPlus><ColourFormat>RGB</ColourFormat></colour>
    <cursor><HardwareCursor>true</HardwareCursor><CursorMaxX>128</CursorMaxX><CursorMaxY>128</CursorMaxY><AlphaCursorSupport>true</AlphaCursorSupport></cursor>
    <iddcx><D3D12SwapChain>true</D3D12SwapChain><VirtualI2c>false</VirtualI2c><StaticDesktopReencodeFrameCount>0</StaticDesktopReencodeFrameCount></iddcx>
</vdd_settings>"#;
    let _ = fs::write(xml_path, XML);
}

fn install_vbcable_driver() -> Result<(), String> {
    let (saved_r, saved_c) = HOOKS
        .get()
        .map(|h| (h.capture_non_vb_defaults)())
        .unwrap_or((None, None));
    let zip_path = std::env::temp_dir().join(format!("AllDeck_VBCable_{}.zip", std::process::id()));
    let stage_dir = program_data_dir().join("vbcable");

    let res = (|| -> Result<(), String> {
        let mut last_err = "Failed to download VB-CABLE package.".to_string();
        let mut ok = false;
        for url in VBCABLE_URLS {
            match download_to_file(url, &zip_path) {
                Ok(()) => {
                    ok = true;
                    break;
                }
                Err(e) => last_err = e,
            }
        }
        if !ok {
            return Err(last_err);
        }
        let _ = fs::remove_dir_all(&stage_dir);
        extract_zip(&zip_path, &stage_dir)?;
        let setup = find_file_recursive(&stage_dir, "VBCABLE_Setup_x64.exe")
            .ok_or_else(|| "VBCABLE_Setup_x64.exe not found in archive.".to_string())?;
        let mut cmd = Command::new(&setup);
        cmd.args(["-i", "-h"]).creation_flags(CREATE_NO_WINDOW);
        if let Some(parent) = setup.parent() {
            cmd.current_dir(parent);
        }
        let _ = cmd.status();

        for _ in 0..24 {
            if HOOKS.get().map(|h| (h.has_vbcable_endpoints)()).unwrap_or(false) {
                break;
            }
            std::thread::sleep(Duration::from_millis(200));
        }
        std::thread::sleep(Duration::from_millis(350));

        if let Some(h) = HOOKS.get() {
            (h.restore_real_defaults)(saved_r.as_deref(), saved_c.as_deref());
            (h.set_vbcable_enabled)(false);
        }
        if is_vbcable_installed() {
            Ok(())
        } else {
            Err("VB-CABLE driver did not register.".into())
        }
    })();

    let _ = fs::remove_file(&zip_path);
    if res.is_err() {
        if let Some(h) = HOOKS.get() {
            (h.restore_real_defaults)(saved_r.as_deref(), saved_c.as_deref());
        }
    }
    res
}

pub fn uninstall_drivers(only_owned_by_us: bool, cleanup_system: bool) -> (bool, String) {
    if !is_elevated() {
        return (false, "Administrator privileges are required.".into());
    }
    let mut marker = load_marker();
    let rm_vdd = !only_owned_by_us || marker.vdd_by_us;
    let rm_vigem = !only_owned_by_us || marker.vigem_by_us;
    let rm_vb = !only_owned_by_us || marker.vbcable_by_us;
    let rm_adb = !only_owned_by_us || marker.adb_by_us;

    unregister_vcam();
    if rm_adb {
        uninstall_adb_tools();
        marker.adb_by_us = false;
    }
    if rm_vb {
        uninstall_vbcable();
        marker.vbcable_by_us = false;
    }
    if rm_vdd {
        uninstall_vdd();
        marker.vdd_by_us = false;
    }
    if rm_vigem {
        uninstall_vigem();
        marker.vigem_by_us = false;
    }
    save_marker(&marker);

    if cleanup_system {
        let _ = run_quiet("schtasks.exe", &["/Delete", "/TN", "AllDeckAutoStart", "/F"]);
        let _ = run_quiet("schtasks.exe", &["/Delete", "/TN", "PCRemoteAutoStart", "/F"]);
        for name in ["AllDeck TCP", "AllDeck UDP", "PCRemote TCP", "PCRemote UDP"] {
            let _ = run_quiet(
                "netsh.exe",
                &["advfirewall", "firewall", "delete", "rule", &format!("name={name}")],
            );
        }
        unsafe {
            let run_w = to_wide(r"Software\Microsoft\Windows\CurrentVersion\Run");
            let mut hk = HKEY::default();
            if RegOpenKeyExW(HKEY_CURRENT_USER, PCWSTR(run_w.as_ptr()), 0, KEY_WRITE, &mut hk).is_ok() {
                let v1 = to_wide("AllDeck");
                let v2 = to_wide("PCRemote");
                let _ = RegDeleteValueW(hk, PCWSTR(v1.as_ptr()));
                let _ = RegDeleteValueW(hk, PCWSTR(v2.as_ptr()));
                let _ = RegCloseKey(hk);
            }
        }
        let _ = fs::remove_dir_all(program_data_dir());
    }

    (true, "Driver cleanup completed.".into())
}

fn uninstall_vbcable() {
    if let Some(h) = HOOKS.get() {
        let (r, c) = (h.find_best_real_audio)();
        (h.restore_real_defaults)(r.as_deref(), c.as_deref());
        (h.set_vbcable_enabled)(false);
        std::thread::sleep(Duration::from_millis(200));
    }
    let stage = program_data_dir().join("vbcable");
    if let Some(setup) = find_file_recursive(&stage, "VBCABLE_Setup_x64.exe") {
        let mut cmd = Command::new(&setup);
        cmd.args(["-u", "-h"]).creation_flags(CREATE_NO_WINDOW);
        if let Some(p) = setup.parent() {
            cmd.current_dir(p);
        }
        let _ = cmd.status();
    }
    remove_class_devices_matching(GUID_DEVCLASS_AUDIOENDPOINT, &["VB-Audio Virtual Cable", "VBAudioVAC"]);
    remove_class_devices_matching(GUID_DEVCLASS_MEDIA, &["VBAudioVAC", "VB-Audio Virtual Cable"]);
    for oem in find_published_driver_oems(&["vbaudio_cable", "vbcable"]) {
        let _ = run_quiet("pnputil.exe", &["/delete-driver", &oem, "/uninstall", "/force"]);
    }
    let _ = fs::remove_dir_all(&stage);
    if find_class_devices_matching(GUID_DEVCLASS_MEDIA, false, &["VBAudioVAC", "VB-Audio Virtual Cable"]).is_empty() {
        let _ = run_quiet("sc.exe", &["stop", "VBAudioVACWDM"]);
        let _ = run_quiet("sc.exe", &["delete", "VBAudioVACWDM"]);
    }
    let _ = run_quiet("pnputil.exe", &["/scan-devices"]);
}

fn uninstall_vdd() {
    if display::monitor_count_live() > 1 {
        display::apply_internal_only();
    }
    remove_class_devices_matching(GUID_DEVCLASS_DISPLAY, &["MttVDD"]);
    for oem in find_published_driver_oems(&["mttvdd.inf"]) {
        let _ = run_quiet("pnputil.exe", &["/delete-driver", &oem, "/uninstall", "/force"]);
    }
    let _ = fs::remove_dir_all(VDD_DIR);
}

fn uninstall_vigem() {
    let roots = [
        r"SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall",
        r"SOFTWARE\WOW6432Node\Microsoft\Windows\CurrentVersion\Uninstall",
    ];
    let mut guids = HashSet::<String>::new();
    let mut bundles = Vec::<String>::new();

    for root in roots {
        let root_w = to_wide(root);
        let mut hk = HKEY::default();
        if unsafe { RegOpenKeyExW(HKEY_LOCAL_MACHINE, PCWSTR(root_w.as_ptr()), 0, KEY_READ, &mut hk).is_err() } {
            continue;
        }
        let mut idx = 0u32;
        loop {
            let mut name_buf = [0u16; 256];
            let mut len = name_buf.len() as u32;
            if unsafe {
                RegEnumKeyExW(
                    hk,
                    idx,
                    windows::core::PWSTR(name_buf.as_mut_ptr()),
                    &mut len,
                    None,
                    windows::core::PWSTR::null(),
                    None,
                    None,
                )
                .is_err()
            } {
                break;
            }
            let sub = String::from_utf16_lossy(&name_buf[..len as usize]);
            let full = format!("{root}\\{sub}");
            if let Some(dname) = reg_read_sz(HKEY_LOCAL_MACHINE, &full, Some("DisplayName")) {
                if dname.to_ascii_lowercase().contains("vigem") {
                    let uninst = reg_read_sz(HKEY_LOCAL_MACHINE, &full, Some("QuietUninstallString"))
                        .or_else(|| reg_read_sz(HKEY_LOCAL_MACHINE, &full, Some("UninstallString")))
                        .unwrap_or_default();
                    let combined = format!("{uninst} {sub}");
                    if let Some(g) = extract_guid(&combined) {
                        guids.insert(g);
                    } else if uninst.to_ascii_lowercase().contains(".exe") {
                        bundles.push(uninst);
                    }
                }
            }
            idx += 1;
        }
        unsafe {
            let _ = RegCloseKey(hk);
        }
    }

    for g in guids {
        let _ = run_quiet("msiexec.exe", &["/x", &g, "/qn", "/norestart"]);
    }
    if is_vigem_installed() {
        for raw in bundles {
            let t = raw.trim();
            let exe = if let Some(rest) = t.strip_prefix('"') {
                rest.split('"').next().unwrap_or("")
            } else if let Some(pos) = t.to_ascii_lowercase().find(".exe") {
                &t[..pos + 4]
            } else {
                ""
            };
            if !exe.is_empty() && Path::new(exe).exists() {
                let _ = run_quiet(exe, &["/uninstall", "/qn", "/norestart"]);
            }
        }
    }
    if !is_vigem_installed() {
        for oem in find_published_driver_oems(&["vigembus.inf"]) {
            let _ = run_quiet("pnputil.exe", &["/delete-driver", &oem, "/uninstall", "/force"]);
        }
    }
}

fn extract_guid(s: &str) -> Option<String> {
    let bytes = s.as_bytes();
    for i in 0..bytes.len() {
        if bytes[i] == b'{' && i + 38 <= bytes.len() && bytes[i + 37] == b'}' {
            let cand = &s[i..i + 38];
            if cand[1..37].chars().all(|c| c.is_ascii_hexdigit() || c == '-') {
                return Some(cand.to_string());
            }
        }
    }
    None
}

fn find_published_driver_oems(needles: &[&str]) -> Vec<String> {
    let mut out = Vec::new();
    let Ok(res) = Command::new("pnputil.exe")
        .arg("/enum-drivers")
        .creation_flags(CREATE_NO_WINDOW)
        .output()
    else {
        return out;
    };
    let text = String::from_utf8_lossy(&res.stdout);
    let mut cur_oem: Option<String> = None;
    for raw in text.lines() {
        let line = raw.trim();
        if line.is_empty() {
            cur_oem = None;
            continue;
        }
        let low = line.to_ascii_lowercase();
        if cur_oem.is_none() {
            if let Some(tok) = low.split_whitespace().find(|t| t.starts_with("oem") && t.ends_with(".inf")) {
                cur_oem = Some(tok.to_string());
                continue;
            }
        }
        if let Some(oem) = &cur_oem {
            if needles.iter().any(|n| low.contains(&n.to_ascii_lowercase())) {
                if !out.contains(oem) {
                    out.push(oem.clone());
                }
                cur_oem = None;
            }
        }
    }
    out
}

pub fn run_quiet(exe: &str, args: &[&str]) -> i32 {
    Command::new(exe)
        .args(args)
        .creation_flags(CREATE_NO_WINDOW)
        .status()
        .ok()
        .and_then(|s| s.code())
        .unwrap_or(-1)
}
