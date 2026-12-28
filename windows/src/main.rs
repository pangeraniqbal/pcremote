#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod actions;
mod audio;
mod audio_mic;
mod config;
mod display;
mod drivers;
mod gamepad;
mod handoff;
mod input;
mod media;
mod native;
mod opus_codec;
mod screen;
mod screen_h264;
mod server;
mod simd;
mod ui;
mod usb_adb;
mod webcam;

use std::sync::Arc;
use std::time::Duration;

use parking_lot::Mutex;
use windows::core::PCWSTR;
use windows::Win32::Foundation::{CloseHandle, GetLastError, ERROR_ALREADY_EXISTS, HANDLE, HWND};
use windows::Win32::System::Com::{CoInitializeEx, CoUninitialize, COINIT_APARTMENTTHREADED};
use windows::Win32::System::Threading::{CreateMutexW, ReleaseMutex};

use crate::actions::ActionAudioHooks;
use crate::config::{Config, PinGuard};
use crate::drivers::DriverHooks;
use crate::native::to_wide;
use crate::server::{RemoteServer, PORT};

const MUTEX_NAME: &str = "Local\\AllDeck.SingleInstance";

struct SingleInstanceGuard(Mutex<Option<usize>>);

impl SingleInstanceGuard {
    fn acquire(wait_restart: bool) -> Option<Arc<Self>> {
        let name_w = to_wide(MUTEX_NAME);
        let max_tries = if wait_restart { 30 } else { 1 };
        for attempt in 0..max_tries {
            let res = unsafe { CreateMutexW(None, true, PCWSTR(name_w.as_ptr())) };
            if let Ok(h) = res {
                let err = unsafe { GetLastError() };
                if err != ERROR_ALREADY_EXISTS {
                    return Some(Arc::new(Self(Mutex::new(Some(h.0 as usize)))));
                }
                unsafe {
                    let _ = CloseHandle(h);
                }
            }
            if attempt + 1 < max_tries {
                std::thread::sleep(Duration::from_millis(120));
            }
        }
        None
    }

    fn release(&self) {
        if let Some(raw) = self.0.lock().take() {
            let h = HANDLE(raw as *mut _);
            unsafe {
                let _ = ReleaseMutex(h);
                let _ = CloseHandle(h);
            }
        }
    }
}

impl Drop for SingleInstanceGuard {
    fn drop(&mut self) {
        self.release();
    }
}

fn wire_cross_module_hooks() {
    input::register_hooks(
        actions::switch_window,
        actions::power_lock,
        display::monitor_rect_or_primary,
    );

    actions::register_audio_hooks(ActionAudioHooks {
        toggle_mute: audio::toggle_mute,
        toggle_mic: audio::toggle_mic,
        set_volume: audio::set_volume,
        step_volume: audio::step_volume,
        set_default_output: audio::set_default_output,
        set_app_audio: audio::set_app_sync,
        play_sound: audio::soundboard_play,
        wait_sound_done: audio::soundboard_wait_current,
        stop_all_sounds: audio::soundboard_stop_all,
    });

    drivers::register_hooks(DriverHooks {
        has_vbcable_endpoints: audio_mic::has_vbcable_endpoints,
        capture_non_vb_defaults: audio_mic::capture_current_non_vb_defaults,
        find_best_real_audio: audio_mic::find_best_real_audio_devices,
        restore_real_defaults: audio_mic::restore_real_defaults,
        set_vbcable_enabled: audio_mic::set_vbcable_enabled,
        ensure_vbcable_idle_hidden: audio_mic::ensure_idle_hidden,
        shutdown_webcam: webcam::shutdown,
    });
}

fn main() {
    wire_cross_module_hooks();

    let args: Vec<String> = std::env::args().collect();
    let has_arg = |flag: &str| args.iter().any(|a| a == flag);

    // Elevated CLI helper modes used by Inno Setup installer & 1-click UI actions
    if has_arg("--install-drivers") {
        let (ok, _) = drivers::install_missing_drivers(true, true, true, true, true);
        std::process::exit(if ok { 0 } else { 1 });
    }
    if has_arg("--install-vbcable") {
        let (ok, _) = drivers::install_missing_drivers(false, false, true, false, false);
        std::process::exit(if ok { 0 } else { 1 });
    }
    if has_arg("--register-vcam") {
        let (ok, _) = drivers::register_vcam();
        std::process::exit(if ok { 0 } else { 1 });
    }
    if has_arg("--unregister-vcam") {
        drivers::unregister_vcam();
        std::process::exit(0);
    }
    if has_arg("--uninstall-drivers-owned") {
        let (ok, _) = drivers::uninstall_drivers(true, true);
        std::process::exit(if ok { 0 } else { 1 });
    }
    if has_arg("--uninstall-drivers-all") {
        let (ok, _) = drivers::uninstall_drivers(false, false);
        std::process::exit(if ok { 0 } else { 1 });
    }
    if has_arg("--migrate-autostart") {
        ui::migrate_legacy_autostart_silent();
        std::process::exit(0);
    }
    if has_arg("--vdd-enable") {
        let ok = drivers::set_vdd_device_enabled(true);
        std::process::exit(if ok { 0 } else { 1 });
    }
    if has_arg("--vdd-disable") || has_arg("--vdd-idle-clean") {
        display::ensure_idle_clean(true);
        std::process::exit(0);
    }

    let Some(mutex_guard) = SingleInstanceGuard::acquire(has_arg("--wait-mutex")) else {
        ui::show_info(
            HWND::default(),
            "AllDeck is already running. Look for its icon in the system tray.",
        );
        return;
    };

    let com_ok = unsafe { CoInitializeEx(None, COINIT_APARTMENTTHREADED).is_ok() };

    let rt = match tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .enable_all()
        .thread_name("AllDeck.Tokio")
        .build()
    {
        Ok(r) => r,
        Err(e) => {
            ui::show_info(
                HWND::default(),
                &format!("Failed to start async runtime:\n{}", e),
            );
            return;
        }
    };

    let cfg = Config::load();
    let pin = PinGuard::new();
    let server = match RemoteServer::new(Arc::clone(&cfg), Arc::clone(&pin), rt.handle().clone()) {
        Ok(s) => s,
        Err(e) => {
            ui::show_info(
                HWND::default(),
                &format!("Failed to start server on port {}:\n{}", PORT, e),
            );
            return;
        }
    };
    server.start();
    usb_adb::start();

    let mg_rel = Arc::clone(&mutex_guard);
    ui::run_app(
        has_arg("--tray"),
        cfg,
        pin,
        server,
        rt.handle().clone(),
        Arc::new(move || mg_rel.release()),
    );

    usb_adb::shutdown();
    rt.shutdown_timeout(Duration::from_secs(2));
    mutex_guard.release();
    if com_ok {
        unsafe { CoUninitialize() };
    }
}
