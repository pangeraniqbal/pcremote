//! Snap-to-PC (Auto-Paste Image, Windows 11 Native Offline OCR, Save & Open)
//! and bidirectional Continuity Handoff (Phone -> PC & Continue on Phone with UIA Browser URL
//! + YouTube Timestamp + Chunked File Streaming up to 100 MB with < 256 KB RAM).

#![allow(dead_code)]

use std::collections::{HashMap, VecDeque};
use std::fs::{self, File};
use std::io::{BufWriter, Write};
use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::mpsc;
use std::time::Duration;

use base64::engine::general_purpose::STANDARD as BASE64_STANDARD;
use base64::Engine;
use chrono::Local;
use parking_lot::Mutex;
use serde::Serialize;
use windows::core::{PCWSTR, PWSTR};
use windows::Graphics::Imaging::{
    BitmapAlphaMode, BitmapDecoder, BitmapInterpolationMode, BitmapPixelFormat, BitmapTransform,
    ColorManagementMode, ExifOrientationMode,
};
use windows::Media::Ocr::OcrEngine;
use windows::Storage::Streams::{DataWriter, InMemoryRandomAccessStream};
use windows::Win32::Foundation::{BOOL, HANDLE, HGLOBAL, HWND, LPARAM};
use windows::Win32::Graphics::Dwm::{DwmGetWindowAttribute, DWMWA_CLOAKED};
use windows::Win32::Graphics::Gdi::{BITMAPINFOHEADER, BI_BITFIELDS, BI_RGB};
use windows::Win32::System::Com::{
    CoCreateInstance, CoInitializeEx, CoTaskMemFree, CoUninitialize, CLSCTX_INPROC_SERVER,
    COINIT_MULTITHREADED,
};
use windows::Win32::System::DataExchange::{
    CloseClipboard, EmptyClipboard, GetClipboardData, IsClipboardFormatAvailable, OpenClipboard,
    SetClipboardData,
};
use windows::Win32::System::Memory::{
    GlobalAlloc, GlobalLock, GlobalSize, GlobalUnlock, GMEM_MOVEABLE,
};
use windows::Win32::System::Ole::CF_DIB;
use windows::Win32::System::Threading::{
    GetCurrentProcessId, OpenProcess, QueryFullProcessImageNameW, PROCESS_NAME_WIN32,
    PROCESS_QUERY_LIMITED_INFORMATION,
};
use windows::Win32::UI::Accessibility::{
    CUIAutomation, CUIAutomation8, IUIAutomation, IUIAutomation2, IUIAutomationElement,
    IUIAutomationValuePattern, UIA_DocumentControlTypeId, UIA_EditControlTypeId,
    UIA_ValuePatternId,
};
use windows::Win32::UI::Shell::{
    FOLDERID_Downloads, SHGetKnownFolderPath, ShellExecuteW, KNOWN_FOLDER_FLAG,
};
use windows::Win32::UI::WindowsAndMessaging::{
    EnumWindows, GetClassNameW, GetForegroundWindow, GetShellWindow, GetWindowLongW,
    GetWindowTextLengthW, GetWindowTextW, GetWindowThreadProcessId, IsIconic, IsWindowVisible,
    GWL_EXSTYLE, SW_SHOWNORMAL, WS_EX_TOOLWINDOW,
};

use crate::actions::{clipboard_get_text, clipboard_set_text};
use crate::input;
use crate::media::MediaSnap;
use crate::native::to_wide;

#[derive(Debug, Clone, Serialize)]
pub struct SnapResult {
    pub ok: bool,
    pub action: String,
    pub text: String,
    pub path: String,
    pub err: String,
}

#[derive(Debug, Clone, Serialize)]
pub struct SendResult {
    pub ok: bool,
    pub msg: String,
    pub err: String,
}

#[derive(Debug, Clone, Serialize)]
pub struct HandoffContext {
    pub kind: String,
    pub url: String,
    pub title: String,
    pub text: String,
    #[serde(rename = "imageB64")]
    pub image_b64: String,
    #[serde(rename = "tsSec")]
    pub ts_sec: i32,
    pub source: String,
}

impl HandoffContext {
    pub fn empty() -> Self {
        Self {
            kind: "empty".to_string(),
            url: String::new(),
            title: String::new(),
            text: String::new(),
            image_b64: String::new(),
            ts_sec: 0,
            source: String::new(),
        }
    }
}

const BROWSER_PROCS: &[&str] = &[
    "chrome", "msedge", "brave", "firefox", "opera", "vivaldi", "arc", "zen", "thorium",
    "waterfox",
];

const SHELL_CLASSES: &[&str] = &[
    "Shell_TrayWnd",
    "Shell_SecondaryTrayWnd",
    "NotifyIconOverflowWindow",
    "TopLevelWindowForOverflowXamlIsland",
    "Progman",
    "WorkerW",
    "TaskListThumbnailWnd",
    "Windows.UI.Core.CoreWindow",
    "Xaml_WindowedPopupClass",
];

const DANGEROUS_EXTS: &[&str] = &[
    ".exe", ".msi", ".msp", ".bat", ".cmd", ".ps1", ".vbs", ".vbe", ".js", ".jse", ".wsf", ".wsh",
    ".scr", ".pif", ".com", ".cpl", ".hta", ".reg", ".lnk", ".jar",
];

pub fn get_downloads_root() -> PathBuf {
    unsafe {
        if let Ok(pwstr) = SHGetKnownFolderPath(&FOLDERID_Downloads, KNOWN_FOLDER_FLAG(0), None) {
            let s = pwstr.to_string().unwrap_or_default();
            CoTaskMemFree(Some(pwstr.0 as *const _));
            if !s.trim().is_empty() {
                let p = PathBuf::from(s);
                if p.is_dir() {
                    return p.join("AllDeck");
                }
            }
        }
    }
    let profile = std::env::var("USERPROFILE").unwrap_or_else(|_| ".".to_string());
    PathBuf::from(profile).join("Downloads").join("AllDeck")
}

pub fn sanitize_file_name(raw: Option<&str>, fallback: &str) -> String {
    let trimmed = raw.unwrap_or("").trim();
    let base = Path::new(trimmed)
        .file_name()
        .and_then(|s| s.to_str())
        .unwrap_or("");
    let name = if base.trim().is_empty() {
        fallback
    } else {
        base
    };

    let mut clean = String::with_capacity(name.len());
    for ch in name.chars() {
        let invalid = matches!(ch, '<' | '>' | ':' | '"' | '/' | '\\' | '|' | '?' | '*')
            || (ch as u32) < 32;
        clean.push(if invalid { '_' } else { ch });
    }
    let mut clean = clean.trim().trim_matches('.').to_string();
    if clean.is_empty() {
        clean = fallback.to_string();
    }
    if clean.chars().count() > 140 {
        let p = Path::new(&clean);
        let ext = p
            .extension()
            .and_then(|e| e.to_str())
            .map(|e| format!(".{}", e))
            .unwrap_or_default();
        let stem = p.file_stem().and_then(|s| s.to_str()).unwrap_or("file");
        let keep = 140usize.saturating_sub(ext.chars().count()).max(1);
        let short_stem: String = stem.chars().take(keep).collect();
        clean = format!("{}{}", short_stem, ext);
    }
    clean
}

pub fn unique_path(dir: &Path, file_name: &str) -> PathBuf {
    let _ = fs::create_dir_all(dir);
    let p = dir.join(file_name);
    if !p.exists() {
        return p;
    }
    let path_ref = Path::new(file_name);
    let stem = path_ref
        .file_stem()
        .and_then(|s| s.to_str())
        .unwrap_or("file");
    let ext = path_ref
        .extension()
        .and_then(|e| e.to_str())
        .map(|e| format!(".{}", e))
        .unwrap_or_default();
    for i in 2..10000 {
        let cand = dir.join(format!("{} ({}){}", stem, i, ext));
        if !cand.exists() {
            return cand;
        }
    }
    dir.join(format!(
        "{}_{}{}",
        stem,
        Local::now().format("%H%M%S%3f"),
        ext
    ))
}

fn open_with_shell(target: &str) -> Result<(), String> {
    let verb = to_wide("open");
    let file = to_wide(target);
    let r = unsafe {
        ShellExecuteW(
            HWND::default(),
            PCWSTR(verb.as_ptr()),
            PCWSTR(file.as_ptr()),
            PCWSTR::null(),
            PCWSTR::null(),
            SW_SHOWNORMAL,
        )
    };
    if (r.0 as isize) > 32 {
        Ok(())
    } else {
        Err(format!("ShellExecute failed ({})", r.0 as isize))
    }
}

fn set_clipboard_image(img_bytes: &[u8]) -> Result<(), String> {
    // Decode image via WinRT BitmapDecoder (respects EXIF rotation) into BGRA8
    let (w, h, bgra) = decode_image_to_bgra(img_bytes)?;
    let row_bytes = (w as usize) * 4;
    let dib_header_size = std::mem::size_of::<BITMAPINFOHEADER>();
    let total_size = dib_header_size + row_bytes * (h as usize);

    let hdr = BITMAPINFOHEADER {
        biSize: dib_header_size as u32,
        biWidth: w as i32,
        biHeight: h as i32, // bottom-up DIB for maximum app compatibility
        biPlanes: 1,
        biBitCount: 32,
        biCompression: BI_RGB.0,
        biSizeImage: (row_bytes * (h as usize)) as u32,
        biXPelsPerMeter: 0,
        biYPelsPerMeter: 0,
        biClrUsed: 0,
        biClrImportant: 0,
    };

    for attempt in 0..4 {
        let res = unsafe {
            let hmem = GlobalAlloc(GMEM_MOVEABLE, total_size)
                .map_err(|e| format!("GlobalAlloc: {}", e))?;
            let ptr = GlobalLock(hmem) as *mut u8;
            if ptr.is_null() {
                return Err("GlobalLock returned null".to_string());
            }
            std::ptr::copy_nonoverlapping(
                &hdr as *const BITMAPINFOHEADER as *const u8,
                ptr,
                dib_header_size,
            );
            let dst_pixels = ptr.add(dib_header_size);
            // Flip rows to bottom-up
            for y in 0..(h as usize) {
                let src_row = (h as usize - 1 - y) * row_bytes;
                std::ptr::copy_nonoverlapping(
                    bgra.as_ptr().add(src_row),
                    dst_pixels.add(y * row_bytes),
                    row_bytes,
                );
            }
            let _ = GlobalUnlock(hmem);

            if OpenClipboard(HWND::default()).is_ok() {
                let _ = EmptyClipboard();
                let set_ok = SetClipboardData(CF_DIB.0 as u32, HANDLE(hmem.0)).is_ok();
                let _ = CloseClipboard();
                if set_ok {
                    Ok(())
                } else {
                    Err("SetClipboardData failed".to_string())
                }
            } else {
                Err("OpenClipboard busy".to_string())
            }
        };
        if res.is_ok() {
            return Ok(());
        }
        if attempt == 3 {
            return res;
        }
        std::thread::sleep(Duration::from_millis(45));
    }
    Err("Clipboard unavailable".to_string())
}

fn decode_image_to_bgra(img_bytes: &[u8]) -> Result<(u32, u32, Vec<u8>), String> {
    let stream = InMemoryRandomAccessStream::new().map_err(|e| e.to_string())?;
    {
        let out = stream.GetOutputStreamAt(0).map_err(|e| e.to_string())?;
        let writer = DataWriter::CreateDataWriter(&out).map_err(|e| e.to_string())?;
        writer.WriteBytes(img_bytes).map_err(|e| e.to_string())?;
        writer
            .StoreAsync()
            .map_err(|e| e.to_string())?
            .get()
            .map_err(|e| e.to_string())?;
        let _ = writer.DetachStream();
    }
    stream.Seek(0).map_err(|e| e.to_string())?;

    let decoder = BitmapDecoder::CreateAsync(&stream)
        .map_err(|e| e.to_string())?
        .get()
        .map_err(|e| e.to_string())?;
    let w = decoder.OrientedPixelWidth().map_err(|e| e.to_string())?;
    let h = decoder.OrientedPixelHeight().map_err(|e| e.to_string())?;
    if w == 0 || h == 0 || w > 12000 || h > 12000 {
        let _ = stream.Close();
        return Err("Invalid image dimensions".to_string());
    }

    let transform = BitmapTransform::new().map_err(|e| e.to_string())?;
    let provider = decoder
        .GetPixelDataTransformedAsync(
            BitmapPixelFormat::Bgra8,
            BitmapAlphaMode::Premultiplied,
            &transform,
            ExifOrientationMode::RespectExifOrientation,
            ColorManagementMode::DoNotColorManage,
        )
        .map_err(|e| e.to_string())?
        .get()
        .map_err(|e| e.to_string())?;
    let data = provider.DetachPixelData().map_err(|e| e.to_string())?;
    let _ = stream.Close();
    let expected = (w as usize) * (h as usize) * 4;
    if data.len() < expected {
        return Err("Truncated decoded image".to_string());
    }
    Ok((w, h, data[..expected].to_vec()))
}

pub async fn process_snap(action: Option<&str>, img_bytes: Vec<u8>, auto_paste: bool) -> SnapResult {
    let act = action.unwrap_or("paste_image").trim().to_ascii_lowercase();
    if img_bytes.is_empty() {
        return SnapResult {
            ok: false,
            action: act,
            text: String::new(),
            path: String::new(),
            err: "Empty image data".to_string(),
        };
    }
    if img_bytes.len() > 12 * 1024 * 1024 {
        return SnapResult {
            ok: false,
            action: act,
            text: String::new(),
            path: String::new(),
            err: "Image too large (max 12 MB)".to_string(),
        };
    }

    match act.as_str() {
        "paste_image" => {
            let res = tokio::task::spawn_blocking(move || set_clipboard_image(&img_bytes))
                .await
                .unwrap_or_else(|e| Err(e.to_string()));
            if let Err(err) = res {
                return SnapResult {
                    ok: false,
                    action: act,
                    text: String::new(),
                    path: String::new(),
                    err: if err.is_empty() {
                        "Failed to copy image to clipboard".to_string()
                    } else {
                        err
                    },
                };
            }
            if auto_paste {
                tokio::time::sleep(Duration::from_millis(55)).await;
                input::enqueue_combo(vec!["ctrl".to_string()], "V".to_string(), None);
            }
            SnapResult {
                ok: true,
                action: act,
                text: String::new(),
                path: String::new(),
                err: String::new(),
            }
        }
        "ocr" => {
            let ocr_res = tokio::task::spawn_blocking(move || run_windows_ocr(&img_bytes))
                .await
                .unwrap_or_else(|e| Err(format!("OCR task failed: {}", e)));
            match ocr_res {
                Err(err) => SnapResult {
                    ok: false,
                    action: act,
                    text: String::new(),
                    path: String::new(),
                    err,
                },
                Ok(text) => {
                    if text.trim().is_empty() {
                        return SnapResult {
                            ok: false,
                            action: act,
                            text: String::new(),
                            path: String::new(),
                            err: "No text detected in image".to_string(),
                        };
                    }
                    let _ = clipboard_set_text(&text);
                    if auto_paste {
                        tokio::time::sleep(Duration::from_millis(55)).await;
                        input::enqueue_combo(vec!["ctrl".to_string()], "V".to_string(), None);
                    }
                    let preview: String = text.chars().take(12000).collect();
                    SnapResult {
                        ok: true,
                        action: act,
                        text: preview,
                        path: String::new(),
                        err: String::new(),
                    }
                }
            }
        }
        "save_open" | "save" => {
            let open_after = act == "save_open";
            let res = tokio::task::spawn_blocking(move || -> Result<String, String> {
                let dir = get_downloads_root().join("Scans");
                let fname = format!("Snap_{}.jpg", Local::now().format("%Y%m%d_%H%M%S"));
                let file = unique_path(&dir, &fname);
                fs::write(&file, &img_bytes)
                    .map_err(|e| format!("Failed to save image: {}", e))?;
                let path_str = file.to_string_lossy().to_string();
                if open_after {
                    let _ = open_with_shell(&path_str);
                }
                Ok(path_str)
            })
            .await
            .unwrap_or_else(|e| Err(e.to_string()));

            match res {
                Ok(path) => SnapResult {
                    ok: true,
                    action: act,
                    text: String::new(),
                    path,
                    err: String::new(),
                },
                Err(err) => SnapResult {
                    ok: false,
                    action: act,
                    text: String::new(),
                    path: String::new(),
                    err,
                },
            }
        }
        _ => SnapResult {
            ok: false,
            action: act,
            text: String::new(),
            path: String::new(),
            err: "Unsupported snap action".to_string(),
        },
    }
}

fn run_windows_ocr(img_bytes: &[u8]) -> Result<String, String> {
    let mut engine = OcrEngine::TryCreateFromUserProfileLanguages().ok();
    if engine.is_none() {
        if let Ok(avail) = OcrEngine::AvailableRecognizerLanguages() {
            let count = avail.Size().unwrap_or(0);
            let mut chosen = None;
            for i in 0..count {
                if let Ok(lang) = avail.GetAt(i) {
                    let tag = lang.LanguageTag().map(|h| h.to_string()).unwrap_or_default();
                    if tag.to_ascii_lowercase().starts_with("en") {
                        chosen = Some(lang);
                        break;
                    }
                    if chosen.is_none() {
                        chosen = Some(lang);
                    }
                }
            }
            if let Some(lang) = chosen {
                engine = OcrEngine::TryCreateFromLanguage(&lang).ok();
            }
        }
    }
    let Some(engine) = engine else {
        return Err("Windows OCR language pack is not installed on this PC.".to_string());
    };

    let stream = InMemoryRandomAccessStream::new().map_err(|e| format!("OCR failed: {}", e))?;
    {
        let out = stream
            .GetOutputStreamAt(0)
            .map_err(|e| format!("OCR failed: {}", e))?;
        let writer =
            DataWriter::CreateDataWriter(&out).map_err(|e| format!("OCR failed: {}", e))?;
        writer
            .WriteBytes(img_bytes)
            .map_err(|e| format!("OCR failed: {}", e))?;
        writer
            .StoreAsync()
            .map_err(|e| format!("OCR failed: {}", e))?
            .get()
            .map_err(|e| format!("OCR failed: {}", e))?;
        let _ = writer.DetachStream();
    }
    stream.Seek(0).map_err(|e| format!("OCR failed: {}", e))?;

    let decoder = BitmapDecoder::CreateAsync(&stream)
        .map_err(|e| format!("OCR failed: {}", e))?
        .get()
        .map_err(|e| format!("OCR failed: {}", e))?;
    let pw = decoder
        .PixelWidth()
        .map_err(|e| format!("OCR failed: {}", e))?;
    let ph = decoder
        .PixelHeight()
        .map_err(|e| format!("OCR failed: {}", e))?;
    let max_dim = OcrEngine::MaxImageDimension().unwrap_or(2600);

    let transform = BitmapTransform::new().map_err(|e| format!("OCR failed: {}", e))?;
    if pw > max_dim || ph > max_dim {
        let scale = (max_dim as f64 / pw as f64).min(max_dim as f64 / ph as f64);
        let _ = transform.SetScaledWidth(((pw as f64 * scale).round() as u32).max(1));
        let _ = transform.SetScaledHeight(((ph as f64 * scale).round() as u32).max(1));
        let _ = transform.SetInterpolationMode(BitmapInterpolationMode::Fant);
    }

    let sb = decoder
        .GetSoftwareBitmapTransformedAsync(
            BitmapPixelFormat::Bgra8,
            BitmapAlphaMode::Premultiplied,
            &transform,
            ExifOrientationMode::RespectExifOrientation,
            ColorManagementMode::DoNotColorManage,
        )
        .map_err(|e| format!("OCR failed: {}", e))?
        .get()
        .map_err(|e| format!("OCR failed: {}", e))?;

    let res = engine
        .RecognizeAsync(&sb)
        .map_err(|e| format!("OCR failed: {}", e))?
        .get()
        .map_err(|e| format!("OCR failed: {}", e))?;

    let _ = sb.Close();
    let _ = stream.Close();

    let lines = res.Lines().map_err(|e| format!("OCR failed: {}", e))?;
    let count = lines.Size().unwrap_or(0);
    let mut out_lines = Vec::with_capacity(count as usize);
    for i in 0..count {
        if let Ok(line) = lines.GetAt(i) {
            if let Ok(t) = line.Text() {
                let s = t.to_string();
                let trimmed = s.trim();
                if !trimmed.is_empty() {
                    out_lines.push(trimmed.to_string());
                }
            }
        }
    }
    Ok(out_lines.join("\r\n"))
}

pub async fn handle_send(
    kind: Option<&str>,
    value: Option<&str>,
    action: Option<&str>,
) -> SendResult {
    let v = value.unwrap_or("").trim();
    if v.is_empty() {
        return SendResult {
            ok: false,
            msg: String::new(),
            err: "Content is empty".to_string(),
        };
    }
    let k = kind.unwrap_or("text").trim().to_ascii_lowercase();
    let default_act = if k == "url" { "open" } else { "paste" };
    let act = action.unwrap_or(default_act).trim().to_ascii_lowercase();

    if k == "url" && act == "open" {
        let Some(clean_url) = try_normalize_http_url(v) else {
            return SendResult {
                ok: false,
                msg: String::new(),
                err: "Invalid HTTP/HTTPS link".to_string(),
            };
        };
        return match open_with_shell(&clean_url) {
            Ok(()) => SendResult {
                ok: true,
                msg: "Opened in PC browser".to_string(),
                err: String::new(),
            },
            Err(e) => SendResult {
                ok: false,
                msg: String::new(),
                err: format!("Failed to open link: {}", e),
            },
        };
    }

    if act == "paste" {
        if !clipboard_set_text(v) {
            return SendResult {
                ok: false,
                msg: String::new(),
                err: "Failed to access PC clipboard".to_string(),
            };
        }
        tokio::time::sleep(Duration::from_millis(50)).await;
        input::enqueue_combo(vec!["ctrl".to_string()], "V".to_string(), None);
        return SendResult {
            ok: true,
            msg: "Pasted on PC".to_string(),
            err: String::new(),
        };
    }

    if !clipboard_set_text(v) {
        return SendResult {
            ok: false,
            msg: String::new(),
            err: "Failed to copy to PC clipboard".to_string(),
        };
    }
    SendResult {
        ok: true,
        msg: "Copied to PC clipboard".to_string(),
        err: String::new(),
    }
}

pub fn try_normalize_http_url(raw: &str) -> Option<String> {
    let s = raw.trim();
    if s.is_empty() || s.contains('\r') || s.contains('\n') || s.contains(' ') {
        return None;
    }
    let low = s.to_ascii_lowercase();
    if low.starts_with("http://") || low.starts_with("https://") {
        let after = if low.starts_with("https://") {
            &s[8..]
        } else {
            &s[7..]
        };
        let host_part = after.split(&['/', '?', '#'][..]).next().unwrap_or("");
        let host = host_part.split(':').next().unwrap_or("");
        if host.is_empty() {
            return None;
        }
        return Some(s.to_string());
    }
    if is_localhost_like(s) {
        return Some(format!("http://{}", s));
    }
    if is_domain_like(s) {
        return Some(format!("https://{}", s));
    }
    None
}

fn is_localhost_like(s: &str) -> bool {
    let authority = s.split(&['/', '?', '#'][..]).next().unwrap_or("");
    let Some((host, port)) = authority.split_once(':') else {
        return false;
    };
    if port.is_empty() || port.len() > 5 || !port.bytes().all(|b| b.is_ascii_digit()) {
        return false;
    }
    if host.eq_ignore_ascii_case("localhost") {
        return true;
    }
    let parts: Vec<&str> = host.split('.').collect();
    parts.len() == 4
        && parts
            .iter()
            .all(|p| !p.is_empty() && p.len() <= 3 && p.bytes().all(|b| b.is_ascii_digit()))
}

fn is_domain_like(s: &str) -> bool {
    let authority = s.split(&['/', '?', '#'][..]).next().unwrap_or("");
    let (host, port_opt) = match authority.split_once(':') {
        Some((h, p)) => (h, Some(p)),
        None => (authority, None),
    };
    if let Some(port) = port_opt {
        if port.is_empty() || port.len() > 5 || !port.bytes().all(|b| b.is_ascii_digit()) {
            return false;
        }
    }
    let labels: Vec<&str> = host.split('.').collect();
    if labels.len() < 2 {
        return false;
    }
    let tld = *labels.last().unwrap();
    if tld.len() < 2 || tld.len() > 24 || !tld.bytes().all(|b| b.is_ascii_alphabetic()) {
        return false;
    }
    for &label in &labels[..labels.len() - 1] {
        if label.is_empty() || label.len() > 63 {
            return false;
        }
        let bytes = label.as_bytes();
        if !bytes[0].is_ascii_alphanumeric() || !bytes[bytes.len() - 1].is_ascii_alphanumeric() {
            return false;
        }
        if !bytes
            .iter()
            .all(|b| b.is_ascii_alphanumeric() || *b == b'-')
        {
            return false;
        }
    }
    true
}

// ---------------------------------------------------------------------------
// Continue on Phone (Windows -> Android)
// ---------------------------------------------------------------------------

pub async fn capture_pc_context(cur_media: Option<MediaSnap>) -> HandoffContext {
    tokio::task::spawn_blocking(move || capture_pc_context_core(cur_media.as_ref()))
        .await
        .unwrap_or_else(|_| HandoffContext::empty())
}

fn capture_pc_context_core(cur_media: Option<&MediaSnap>) -> HandoffContext {
    let (hwnd, proc_name, win_title) = find_top_user_window();
    if !hwnd.is_invalid()
        && BROWSER_PROCS
            .iter()
            .any(|b| b.eq_ignore_ascii_case(&proc_name))
    {
        if let Some(raw_url) = read_browser_url_with_timeout(hwnd, 450) {
            if let Some(url) = try_normalize_http_url(&raw_url) {
                let (url, ts_sec) =
                    maybe_attach_youtube_timestamp(&url, &win_title, &proc_name, cur_media);
                let clean_title = if win_title.trim().is_empty() {
                    url.clone()
                } else {
                    win_title
                };
                return HandoffContext {
                    kind: "url".to_string(),
                    url,
                    title: clean_title,
                    text: String::new(),
                    image_b64: String::new(),
                    ts_sec,
                    source: friendly_browser_name(&proc_name),
                };
            }
        }
    }

    read_clipboard_context()
}

fn find_top_user_window() -> (HWND, String, String) {
    let my_pid = unsafe { GetCurrentProcessId() };
    let shell = unsafe { GetShellWindow() };
    let fg = unsafe { GetForegroundWindow() };
    if let Some((p, t)) = inspect_candidate_window(fg, my_pid, shell) {
        return (fg, p, t);
    }

    struct SearchState {
        my_pid: u32,
        shell: HWND,
        found: Option<(HWND, String, String)>,
    }

    unsafe extern "system" fn enum_cb(hwnd: HWND, lparam: LPARAM) -> BOOL {
        let st = &mut *(lparam.0 as *mut SearchState);
        if let Some((p, t)) = inspect_candidate_window(hwnd, st.my_pid, st.shell) {
            st.found = Some((hwnd, p, t));
            return BOOL(0);
        }
        BOOL(1)
    }

    let mut state = SearchState {
        my_pid,
        shell,
        found: None,
    };
    unsafe {
        let _ = EnumWindows(Some(enum_cb), LPARAM(&mut state as *mut SearchState as isize));
    }
    state
        .found
        .unwrap_or_else(|| (HWND::default(), String::new(), String::new()))
}

fn inspect_candidate_window(hwnd: HWND, my_pid: u32, shell: HWND) -> Option<(String, String)> {
    unsafe {
        if hwnd.0.is_null() || hwnd == shell {
            return None;
        }
        if !IsWindowVisible(hwnd).as_bool() || IsIconic(hwnd).as_bool() {
            return None;
        }
        let ex = GetWindowLongW(hwnd, GWL_EXSTYLE);
        if (ex & (WS_EX_TOOLWINDOW.0 as i32)) != 0 {
            return None;
        }
        let mut cloaked: i32 = 0;
        if DwmGetWindowAttribute(
            hwnd,
            DWMWA_CLOAKED,
            &mut cloaked as *mut i32 as *mut _,
            std::mem::size_of::<i32>() as u32,
        )
        .is_ok()
            && cloaked != 0
        {
            return None;
        }

        let mut cls_buf = [0u16; 128];
        let clen = GetClassNameW(hwnd, &mut cls_buf);
        if clen > 0 {
            let cls = String::from_utf16_lossy(&cls_buf[..clen as usize]);
            if SHELL_CLASSES.iter().any(|s| s.eq_ignore_ascii_case(&cls)) {
                return None;
            }
        }

        let tlen = GetWindowTextLengthW(hwnd);
        if tlen <= 0 {
            return None;
        }
        let mut tbuf = vec![0u16; (tlen as usize + 1).min(512)];
        let got = GetWindowTextW(hwnd, &mut tbuf);
        let title = String::from_utf16_lossy(&tbuf[..got as usize])
            .trim()
            .to_string();
        if title.is_empty() {
            return None;
        }

        let mut pid: u32 = 0;
        GetWindowThreadProcessId(hwnd, Some(&mut pid));
        if pid == 0 || pid == my_pid {
            return None;
        }

        let proc_name = process_name_for_pid(pid)?;
        if proc_name.eq_ignore_ascii_case("explorer")
            && title.eq_ignore_ascii_case("Program Manager")
        {
            return None;
        }
        Some((proc_name, title))
    }
}

fn process_name_for_pid(pid: u32) -> Option<String> {
    unsafe {
        let h = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, false, pid).ok()?;
        let mut buf = [0u16; 512];
        let mut len = buf.len() as u32;
        let ok = QueryFullProcessImageNameW(
            h,
            PROCESS_NAME_WIN32,
            PWSTR(buf.as_mut_ptr()),
            &mut len,
        )
        .is_ok();
        let _ = windows::Win32::Foundation::CloseHandle(h);
        if !ok || len == 0 {
            return None;
        }
        let full = String::from_utf16_lossy(&buf[..len as usize]);
        Path::new(&full)
            .file_stem()
            .and_then(|s| s.to_str())
            .map(|s| s.to_string())
    }
}

fn friendly_browser_name(proc_name: &str) -> String {
    match proc_name.to_ascii_lowercase().as_str() {
        "chrome" => "Chrome".to_string(),
        "msedge" => "Edge".to_string(),
        "brave" => "Brave".to_string(),
        "firefox" => "Firefox".to_string(),
        "opera" => "Opera".to_string(),
        "vivaldi" => "Vivaldi".to_string(),
        "arc" => "Arc".to_string(),
        "zen" => "Zen".to_string(),
        "thorium" => "Thorium".to_string(),
        "waterfox" => "Waterfox".to_string(),
        other => other.to_string(),
    }
}

fn read_browser_url_with_timeout(hwnd: HWND, timeout_ms: u64) -> Option<String> {
    let raw_hwnd = hwnd.0 as usize;
    let (tx, rx) = mpsc::channel();
    std::thread::spawn(move || {
        let _ = tx.send(read_browser_url_uia(HWND(raw_hwnd as *mut _)));
    });
    rx.recv_timeout(Duration::from_millis(timeout_ms)).ok().flatten()
}

fn read_browser_url_uia(hwnd: HWND) -> Option<String> {
    unsafe {
        let hr = CoInitializeEx(None, COINIT_MULTITHREADED);
        let init_ok = hr.is_ok();

        let result = (|| -> Option<String> {
            let uia: IUIAutomation =
                CoCreateInstance(&CUIAutomation8, None, CLSCTX_INPROC_SERVER)
                    .or_else(|_| CoCreateInstance(&CUIAutomation, None, CLSCTX_INPROC_SERVER))
                    .ok()?;
            if let Ok(uia2) = windows::core::Interface::cast::<IUIAutomation2>(&uia) {
                let _ = uia2.SetTransactionTimeout(400);
                let _ = uia2.SetConnectionTimeout(400);
            }
            let walker = uia.ControlViewWalker().ok()?;
            let root = uia.ElementFromHandle(hwnd).ok()?;

            let mut queue: VecDeque<(IUIAutomationElement, u8)> = VecDeque::new();
            queue.push_back((root, 0));

            let mut visited = 0u32;
            let mut fallback_url: Option<String> = None;

            while let Some((cur, depth)) = queue.pop_front() {
                if visited >= 150 {
                    break;
                }
                visited += 1;

                let ct = cur.CurrentControlType().unwrap_or_default();
                // Never descend into web page DOM (Document)
                if ct == UIA_DocumentControlTypeId {
                    continue;
                }

                if ct == UIA_EditControlTypeId {
                    if let Ok(vp) =
                        cur.GetCurrentPatternAs::<IUIAutomationValuePattern>(UIA_ValuePatternId)
                    {
                        if let Ok(val) = vp.CurrentValue() {
                            let val_s = val.to_string();
                            if let Some(clean_url) = try_normalize_http_url(&val_s) {
                                let name = cur
                                    .CurrentName()
                                    .map(|b| b.to_string().to_ascii_lowercase())
                                    .unwrap_or_default();
                                let acc = cur
                                    .CurrentAccessKey()
                                    .map(|b| b.to_string().to_ascii_lowercase())
                                    .unwrap_or_default();
                                let high_conf = acc.contains("ctrl+l")
                                    || name.contains("address")
                                    || name.contains("url")
                                    || name.contains("alamat")
                                    || name.contains("bilah")
                                    || name.contains("search");
                                if high_conf {
                                    return Some(clean_url);
                                }
                                if fallback_url.is_none() {
                                    fallback_url = Some(clean_url);
                                }
                            }
                        }
                    }
                    continue;
                }

                if depth >= 9 {
                    continue;
                }

                let mut child_opt = walker.GetFirstChildElement(&cur).ok();
                let mut sibs = 0u32;
                while let Some(child) = child_opt {
                    if sibs >= 40 {
                        break;
                    }
                    sibs += 1;
                    let next = walker.GetNextSiblingElement(&child).ok();
                    queue.push_back((child, depth + 1));
                    child_opt = next;
                }
            }
            fallback_url
        })();

        if init_ok {
            CoUninitialize();
        }
        result
    }
}

fn maybe_attach_youtube_timestamp(
    url: &str,
    win_title: &str,
    proc_name: &str,
    media: Option<&MediaSnap>,
) -> (String, i32) {
    let Some(m) = media else {
        return (url.to_string(), 0);
    };
    if !m.active || m.pos < 2.0 {
        return (url.to_string(), 0);
    }
    if m.dur > 5.0 && m.pos >= m.dur - 3.0 {
        return (url.to_string(), 0);
    }

    // Extract host & path
    let after = url
        .strip_prefix("https://")
        .or_else(|| url.strip_prefix("http://"))
        .unwrap_or(url);
    let (host_port, rest) = match after.find('/') {
        Some(idx) => (&after[..idx], &after[idx..]),
        None => (after, ""),
    };
    let host = host_port
        .split(':')
        .next()
        .unwrap_or("")
        .to_ascii_lowercase();
    let (path, query_frag) = match rest.find('?') {
        Some(idx) => (&rest[..idx], Some(&rest[idx + 1..])),
        None => (rest, None),
    };
    let is_yt_watch = (host.ends_with("youtube.com") && path.eq_ignore_ascii_case("/watch"))
        || (host == "youtu.be" && path.len() > 2);
    if !is_yt_watch {
        return (url.to_string(), 0);
    }

    let friendly = friendly_browser_name(proc_name).to_ascii_lowercase();
    let m_app = m.app.to_ascii_lowercase();
    let match_browser =
        !m_app.is_empty() && (m_app.contains(&friendly) || m_app.contains(&proc_name.to_ascii_lowercase()));
    let match_title = !m.title.trim().is_empty()
        && win_title
            .to_ascii_lowercase()
            .contains(&m.title.to_ascii_lowercase());
    if !match_browser && !match_title {
        return (url.to_string(), 0);
    }

    let ts = m.pos.floor() as i32;
    if ts < 2 {
        return (url.to_string(), 0);
    }

    let (base_no_q, existing_q, frag) = match url.split_once('#') {
        Some((before_f, f)) => {
            if let Some((b, q)) = before_f.split_once('?') {
                (b, q, Some(f))
            } else {
                (before_f, "", Some(f))
            }
        }
        None => {
            if let Some((b, q)) = url.split_once('?') {
                (b, q, None)
            } else {
                (url, "", None)
            }
        }
    };
    let _ = query_frag;

    let mut parts: Vec<String> = existing_q
        .split('&')
        .filter(|p| !p.is_empty() && !p.to_ascii_lowercase().starts_with("t="))
        .map(|s| s.to_string())
        .collect();
    parts.push(format!("t={}s", ts));
    let mut out = format!("{}?{}", base_no_q, parts.join("&"));
    if let Some(f) = frag {
        out.push('#');
        out.push_str(f);
    }
    (out, ts)
}

fn read_clipboard_context() -> HandoffContext {
    let txt = clipboard_get_text();
    let t = txt.trim();
    if !t.is_empty() {
        let low = t.to_ascii_lowercase();
        if (low.starts_with("http://") || low.starts_with("https://"))
            && try_normalize_http_url(t).is_some()
        {
            return HandoffContext {
                kind: "url".to_string(),
                url: t.to_string(),
                title: "Clipboard Link".to_string(),
                text: String::new(),
                image_b64: String::new(),
                ts_sec: 0,
                source: "Clipboard".to_string(),
            };
        }
        let capped: String = t.chars().take(32000).collect();
        return HandoffContext {
            kind: "text".to_string(),
            url: String::new(),
            title: "PC Clipboard".to_string(),
            text: capped,
            image_b64: String::new(),
            ts_sec: 0,
            source: "Clipboard".to_string(),
        };
    }

    if let Some(b64) = read_clipboard_image_jpeg_b64() {
        if b64.len() <= 3_500_000 {
            return HandoffContext {
                kind: "image".to_string(),
                url: String::new(),
                title: "PC Clipboard Image".to_string(),
                text: String::new(),
                image_b64: b64,
                ts_sec: 0,
                source: "Clipboard".to_string(),
            };
        }
    }

    HandoffContext::empty()
}

fn read_clipboard_image_jpeg_b64() -> Option<String> {
    unsafe {
        if IsClipboardFormatAvailable(CF_DIB.0 as u32).is_err() {
            return None;
        }
        for _ in 0..3 {
            if OpenClipboard(HWND::default()).is_ok() {
                let res = (|| -> Option<String> {
                    let h = GetClipboardData(CF_DIB.0 as u32).ok()?;
                    let hmem = HGLOBAL(h.0);
                    let total = GlobalSize(hmem);
                    if total < std::mem::size_of::<BITMAPINFOHEADER>() {
                        return None;
                    }
                    let ptr = GlobalLock(hmem) as *const u8;
                    if ptr.is_null() {
                        return None;
                    }
                    let slice = std::slice::from_raw_parts(ptr, total);
                    let out = encode_dib_slice_to_jpeg_b64(slice, 1920, 86);
                    let _ = GlobalUnlock(hmem);
                    out
                })();
                let _ = CloseClipboard();
                return res;
            }
            std::thread::sleep(Duration::from_millis(40));
        }
        None
    }
}

fn encode_dib_slice_to_jpeg_b64(dib: &[u8], max_side: u32, quality: u8) -> Option<String> {
    if dib.len() < std::mem::size_of::<BITMAPINFOHEADER>() {
        return None;
    }
    let hdr = unsafe { std::ptr::read_unaligned(dib.as_ptr() as *const BITMAPINFOHEADER) };
    let w = hdr.biWidth.unsigned_abs();
    let h = hdr.biHeight.unsigned_abs();
    let top_down = hdr.biHeight < 0;
    let bpp = hdr.biBitCount;
    if w == 0 || h == 0 || w > 12000 || h > 12000 || (bpp != 24 && bpp != 32) {
        return None;
    }
    let mut offset = hdr.biSize as usize;
    if hdr.biCompression == BI_BITFIELDS.0 && hdr.biSize == 40 {
        offset += 12;
    } else if hdr.biCompression != BI_RGB.0 && hdr.biCompression != BI_BITFIELDS.0 {
        return None;
    }
    let bpp_bytes = (bpp / 8) as usize;
    let stride = ((w as usize * bpp_bytes + 3) / 4) * 4;
    if offset + stride * (h as usize) > dib.len() {
        return None;
    }
    let pixels = &dib[offset..];

    let scale = (max_side as f64 / w.max(h) as f64).min(1.0);
    let tw = ((w as f64 * scale).round() as u32).max(1);
    let th = ((h as f64 * scale).round() as u32).max(1);

    let mut rgb = Vec::with_capacity((tw as usize) * (th as usize) * 3);
    for dy in 0..th {
        let sy = ((dy as f64 * h as f64) / th as f64).min((h - 1) as f64) as usize;
        let src_row_idx = if top_down { sy } else { h as usize - 1 - sy };
        let row = &pixels[src_row_idx * stride..];
        for dx in 0..tw {
            let sx = ((dx as f64 * w as f64) / tw as f64).min((w - 1) as f64) as usize;
            let px = &row[sx * bpp_bytes..];
            rgb.push(px[2]); // R
            rgb.push(px[1]); // G
            rgb.push(px[0]); // B
        }
    }

    let mut jpg = Vec::with_capacity(64 * 1024);
    let enc = jpeg_encoder::Encoder::new(&mut jpg, quality);
    enc.encode(&rgb, tw as u16, th as u16, jpeg_encoder::ColorType::Rgb)
        .ok()?;
    Some(BASE64_STANDARD.encode(&jpg))
}

// ---------------------------------------------------------------------------
// Streaming Chunked File Receiver (Android Share -> PC Downloads\AllDeck)
// ---------------------------------------------------------------------------

const MAX_UPLOAD_BYTES: u64 = 100 * 1024 * 1024;

struct UploadEntry {
    client_id: u64,
    file_name: String,
    action: String,
    part_path: PathBuf,
    writer: BufWriter<File>,
    written: u64,
    expected_seq: i32,
}

pub struct FileReceiver {
    uploads: Mutex<HashMap<String, UploadEntry>>,
}

impl FileReceiver {
    pub fn new() -> Self {
        Self {
            uploads: Mutex::new(HashMap::new()),
        }
    }

    pub fn start(
        &self,
        client_id: u64,
        id: &str,
        raw_name: Option<&str>,
        expected_size: i64,
        action: Option<&str>,
    ) -> Result<(), String> {
        if id.trim().is_empty() {
            return Err("Invalid transfer ID".to_string());
        }
        if expected_size < 0 || (expected_size as u64) > MAX_UPLOAD_BYTES {
            return Err("File too large (max 100 MB)".to_string());
        }
        let fallback = format!("Shared_{}.bin", Local::now().format("%Y%m%d_%H%M%S"));
        let clean_name = sanitize_file_name(raw_name, &fallback);
        let dir = get_downloads_root();
        let act = action.unwrap_or("save_open").trim().to_ascii_lowercase();
        let rand_id: u64 = rand::random();
        let part_path = dir.join(format!(".{:016x}.part", rand_id));

        fs::create_dir_all(&dir).map_err(|e| format!("Failed to start transfer: {}", e))?;
        let file =
            File::create(&part_path).map_err(|e| format!("Failed to start transfer: {}", e))?;
        let writer = BufWriter::with_capacity(65536, file);

        let mut g = self.uploads.lock();
        let old_ids: Vec<String> = g
            .iter()
            .filter(|(_, u)| u.client_id == client_id)
            .map(|(k, _)| k.clone())
            .collect();
        for old_id in old_ids {
            Self::abort_locked(&mut g, &old_id);
        }

        g.insert(
            id.to_string(),
            UploadEntry {
                client_id,
                file_name: clean_name,
                action: act,
                part_path,
                writer,
                written: 0,
                expected_seq: 0,
            },
        );
        Ok(())
    }

    pub fn write_chunk(
        &self,
        client_id: u64,
        id: &str,
        seq: i32,
        b64: Option<&str>,
    ) -> Result<bool, String> {
        let Some(b64) = b64 else {
            return Ok(false);
        };
        if b64.is_empty() {
            return Ok(false);
        }
        let bytes = BASE64_STANDARD
            .decode(b64)
            .map_err(|_| "Corrupt chunk data".to_string())?;

        let mut g = self.uploads.lock();
        let valid_client = g
            .get(id)
            .map(|u| u.client_id == client_id)
            .unwrap_or(false);
        if !valid_client {
            return Err("Transfer session not found".to_string());
        }

        let u = g.get_mut(id).unwrap();
        if seq != u.expected_seq {
            Self::abort_locked(&mut g, id);
            return Err("Out-of-order chunk".to_string());
        }
        if u.written + bytes.len() as u64 > MAX_UPLOAD_BYTES {
            Self::abort_locked(&mut g, id);
            return Err("File exceeds 100 MB limit".to_string());
        }
        if let Err(e) = u.writer.write_all(&bytes) {
            Self::abort_locked(&mut g, id);
            return Err(format!("Write failed: {}", e));
        }
        u.written += bytes.len() as u64;
        u.expected_seq += 1;
        let should_ack = (u.expected_seq % 8) == 0;
        Ok(should_ack)
    }

    pub async fn finish(
        &self,
        client_id: u64,
        id: &str,
        auto_paste: bool,
    ) -> Result<(String, String, String), String> {
        let entry = {
            let mut g = self.uploads.lock();
            match g.get(id) {
                Some(u) if u.client_id == client_id => g.remove(id).unwrap(),
                _ => return Err("Transfer session not found".to_string()),
            }
        };

        let UploadEntry {
            file_name,
            action,
            part_path,
            mut writer,
            ..
        } = entry;

        if let Err(e) = writer.flush() {
            drop(writer);
            let _ = fs::remove_file(&part_path);
            return Err(format!("Failed to finalize file: {}", e));
        }
        drop(writer);

        if action == "paste_image" || action == "ocr" {
            let img_bytes = match fs::read(&part_path) {
                Ok(b) => {
                    let _ = fs::remove_file(&part_path);
                    b
                }
                Err(e) => {
                    let _ = fs::remove_file(&part_path);
                    return Err(format!("Failed to finalize file: {}", e));
                }
            };
            let sr = process_snap(Some(&action), img_bytes, auto_paste).await;
            if !sr.ok {
                return Err(sr.err);
            }
            let msg = if action == "ocr" {
                if auto_paste {
                    "OCR text pasted on PC"
                } else {
                    "OCR text copied to PC"
                }
            } else if auto_paste {
                "Image pasted on PC"
            } else {
                "Image copied to PC"
            };
            return Ok((String::new(), sr.text, msg.to_string()));
        }

        let dir = get_downloads_root();
        let final_path = unique_path(&dir, &file_name);
        if let Err(e) = fs::rename(&part_path, &final_path) {
            let _ = fs::remove_file(&part_path);
            return Err(format!("Failed to finalize file: {}", e));
        }

        let final_str = final_path.to_string_lossy().to_string();
        let display_name = final_path
            .file_name()
            .and_then(|s| s.to_str())
            .unwrap_or(&file_name)
            .to_string();

        if action == "save_open" {
            let ext = final_path
                .extension()
                .and_then(|e| e.to_str())
                .map(|e| format!(".{}", e.to_ascii_lowercase()))
                .unwrap_or_default();
            if DANGEROUS_EXTS.iter().any(|d| *d == ext) {
                let _ = Command::new("explorer.exe")
                    .arg(format!("/select,\"{}\"", final_str))
                    .spawn();
                return Ok((
                    final_str,
                    String::new(),
                    format!("Saved safely: {}", display_name),
                ));
            }
            let _ = open_with_shell(&final_str);
            return Ok((final_str, String::new(), format!("Opened: {}", display_name)));
        }

        Ok((
            final_str,
            String::new(),
            format!("Saved to Downloads\\AllDeck\\{}", display_name),
        ))
    }

    pub fn abort(&self, client_id: u64, id: &str) {
        let mut g = self.uploads.lock();
        if g.get(id).map(|u| u.client_id == client_id).unwrap_or(false) {
            Self::abort_locked(&mut g, id);
        }
    }

    pub fn abort_all_for_client(&self, client_id: u64) {
        let mut g = self.uploads.lock();
        let ids: Vec<String> = g
            .iter()
            .filter(|(_, u)| u.client_id == client_id)
            .map(|(k, _)| k.clone())
            .collect();
        for id in ids {
            Self::abort_locked(&mut g, &id);
        }
    }

    fn abort_locked(map: &mut HashMap<String, UploadEntry>, id: &str) {
        if let Some(u) = map.remove(id) {
            drop(u.writer);
            let _ = fs::remove_file(&u.part_path);
        }
    }
}

impl Drop for FileReceiver {
    fn drop(&mut self) {
        let mut g = self.uploads.lock();
        let ids: Vec<String> = g.keys().cloned().collect();
        for id in ids {
            Self::abort_locked(&mut g, &id);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn url_normalization_handles_browser_and_localhost() {
        assert_eq!(
            try_normalize_http_url("youtube.com/watch?v=abc"),
            Some("https://youtube.com/watch?v=abc".to_string())
        );
        assert_eq!(
            try_normalize_http_url("localhost:3000/test"),
            Some("http://localhost:3000/test".to_string())
        );
        assert_eq!(
            try_normalize_http_url("https://example.com/a?b=1"),
            Some("https://example.com/a?b=1".to_string())
        );
        assert_eq!(try_normalize_http_url("not a url with spaces"), None);
        assert_eq!(try_normalize_http_url("javascript:alert(1)"), None);
    }

    #[test]
    fn sanitize_file_name_blocks_traversal_and_invalid_chars() {
        assert_eq!(sanitize_file_name(Some("../../evil:name?.txt"), "fb.bin"), "evil_name_.txt");
        assert_eq!(sanitize_file_name(Some("   "), "fb.bin"), "fb.bin");
    }
}
