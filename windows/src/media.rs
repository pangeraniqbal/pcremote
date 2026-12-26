//! Windows System Media Transport Controls (GSMTC) controller with multi-session selection
//! and asynchronous JPEG Album Art extraction (320px max, Q80, SHA-256 art ID).

#![allow(dead_code)]

use std::collections::{HashMap, HashSet};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::Duration;

use base64::engine::general_purpose::STANDARD as BASE64_STANDARD;
use base64::Engine;
use parking_lot::Mutex;
use serde::Serialize;
use sha2::{Digest, Sha256};
use windows::core::AgileReference;
use windows::Foundation::{EventRegistrationToken, TypedEventHandler};
use windows::Graphics::Imaging::{
    BitmapAlphaMode, BitmapDecoder, BitmapInterpolationMode, BitmapPixelFormat, BitmapTransform,
    ColorManagementMode, ExifOrientationMode,
};
use windows::Media::Control::{
    GlobalSystemMediaTransportControlsSession, GlobalSystemMediaTransportControlsSessionManager,
    GlobalSystemMediaTransportControlsSessionPlaybackStatus,
};
use windows::Storage::Streams::IRandomAccessStreamReference;
use std::time::{SystemTime, UNIX_EPOCH};

use crate::input;
use crate::native::tick_ms;

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct MediaSessionItem {
    pub id: String,
    pub app: String,
    pub title: String,
    pub playing: bool,
}

#[derive(Debug, Clone, Serialize)]
pub struct MediaSnap {
    pub active: bool,
    pub title: String,
    pub artist: String,
    pub app: String,
    pub playing: bool,
    pub pos: f64,
    pub dur: f64,
    #[serde(rename = "canSeek")]
    pub can_seek: bool,
    #[serde(rename = "sessionId")]
    pub session_id: String,
    #[serde(rename = "artId")]
    pub art_id: String,
    #[serde(rename = "artBase64")]
    pub art_base64: String,
    pub sessions: Vec<MediaSessionItem>,
}

impl MediaSnap {
    pub fn none() -> Self {
        Self {
            active: false,
            title: String::new(),
            artist: String::new(),
            app: String::new(),
            playing: false,
            pos: 0.0,
            dur: 0.0,
            can_seek: false,
            session_id: String::new(),
            art_id: String::new(),
            art_base64: String::new(),
            sessions: Vec::new(),
        }
    }
}

struct HookedSession {
    session: GlobalSystemMediaTransportControlsSession,
    id: String,
    tok_props: EventRegistrationToken,
    tok_pb: EventRegistrationToken,
    tok_tl: EventRegistrationToken,
}

struct MediaInner {
    mgr: Option<GlobalSystemMediaTransportControlsSessionManager>,
    hooked: Option<HookedSession>,
    preferred_session_id: String,
    cached_art_track_key: String,
    cached_art_id: String,
    cached_art_b64: String,
    art_fetching_key: String,
    last_art_miss_tick: i64,
    secondary_titles: HashMap<String, String>,
    on_state_changed: Option<Arc<dyn Fn() + Send + Sync>>,
    on_art_updated: Option<Arc<dyn Fn() + Send + Sync>>,
}

pub struct MediaController {
    inner: Arc<Mutex<MediaInner>>,
    dirty: Arc<AtomicBool>,
}

impl MediaController {
    pub fn new() -> Arc<Self> {
        Arc::new(Self {
            inner: Arc::new(Mutex::new(MediaInner {
                mgr: None,
                hooked: None,
                preferred_session_id: String::new(),
                cached_art_track_key: String::new(),
                cached_art_id: String::new(),
                cached_art_b64: String::new(),
                art_fetching_key: String::new(),
                last_art_miss_tick: 0,
                secondary_titles: HashMap::new(),
                on_state_changed: None,
                on_art_updated: None,
            })),
            dirty: Arc::new(AtomicBool::new(true)),
        })
    }

    pub fn set_callbacks(
        &self,
        on_state_changed: Arc<dyn Fn() + Send + Sync>,
        on_art_updated: Arc<dyn Fn() + Send + Sync>,
    ) {
        let mut g = self.inner.lock();
        g.on_state_changed = Some(on_state_changed);
        g.on_art_updated = Some(on_art_updated);
    }

    pub fn mark_dirty(&self) {
        self.dirty.store(true, Ordering::Release);
    }

    pub fn consume_dirty(&self) -> bool {
        self.dirty.swap(false, Ordering::AcqRel)
    }

    fn notify_changed(inner: &Arc<Mutex<MediaInner>>, dirty: &Arc<AtomicBool>) {
        dirty.store(true, Ordering::Release);
        let cb = inner.lock().on_state_changed.clone();
        if let Some(cb) = cb {
            cb();
        }
    }

    pub fn select_session(&self, session_id: Option<&str>) {
        {
            let mut g = self.inner.lock();
            g.preferred_session_id = session_id.unwrap_or("").trim().to_string();
            g.cached_art_track_key.clear();
            g.art_fetching_key.clear();
        }
        self.mark_dirty();
    }

    async fn get_mgr(&self) -> Option<GlobalSystemMediaTransportControlsSessionManager> {
        if let Some(m) = self.inner.lock().mgr.clone() {
            return Some(m);
        }

        let res = tokio::time::timeout(
            Duration::from_millis(2000),
            tokio::task::spawn_blocking(|| {
                let op = GlobalSystemMediaTransportControlsSessionManager::RequestAsync().ok()?;
                op.get().ok()
            }),
        )
        .await;

        let mgr = match res {
            Ok(Ok(Some(m))) => m,
            _ => return None,
        };

        let inner_a = Arc::clone(&self.inner);
        let dirty_a = Arc::clone(&self.dirty);
        let _ = mgr.CurrentSessionChanged(&TypedEventHandler::new(move |_, _| {
            Self::notify_changed(&inner_a, &dirty_a);
            Ok(())
        }));

        let inner_b = Arc::clone(&self.inner);
        let dirty_b = Arc::clone(&self.dirty);
        let _ = mgr.SessionsChanged(&TypedEventHandler::new(move |_, _| {
            Self::notify_changed(&inner_b, &dirty_b);
            Ok(())
        }));

        self.inner.lock().mgr = Some(mgr.clone());
        Some(mgr)
    }

    fn hook_session(&self, session: Option<&GlobalSystemMediaTransportControlsSession>) {
        let new_id = session
            .and_then(|s| s.SourceAppUserModelId().ok())
            .map(|h| h.to_string())
            .unwrap_or_default();

        let prev = {
            let mut g = self.inner.lock();
            let same = match (&g.hooked, session) {
                (Some(h), Some(_)) => h.id.eq_ignore_ascii_case(&new_id) && !new_id.is_empty(),
                (None, None) => true,
                _ => false,
            };
            if same {
                return;
            }
            g.hooked.take()
        };

        if let Some(p) = prev {
            let _ = p.session.RemoveMediaPropertiesChanged(p.tok_props);
            let _ = p.session.RemovePlaybackInfoChanged(p.tok_pb);
            let _ = p.session.RemoveTimelinePropertiesChanged(p.tok_tl);
        }

        if let Some(s) = session {
            let i1 = Arc::clone(&self.inner);
            let d1 = Arc::clone(&self.dirty);
            let tok_props = s
                .MediaPropertiesChanged(&TypedEventHandler::new(move |_, _| {
                    Self::notify_changed(&i1, &d1);
                    Ok(())
                }))
                .unwrap_or_default();

            let i2 = Arc::clone(&self.inner);
            let d2 = Arc::clone(&self.dirty);
            let tok_pb = s
                .PlaybackInfoChanged(&TypedEventHandler::new(move |_, _| {
                    Self::notify_changed(&i2, &d2);
                    Ok(())
                }))
                .unwrap_or_default();

            let i3 = Arc::clone(&self.inner);
            let d3 = Arc::clone(&self.dirty);
            let tok_tl = s
                .TimelinePropertiesChanged(&TypedEventHandler::new(move |_, _| {
                    Self::notify_changed(&i3, &d3);
                    Ok(())
                }))
                .unwrap_or_default();

            self.inner.lock().hooked = Some(HookedSession {
                session: s.clone(),
                id: new_id,
                tok_props,
                tok_pb,
                tok_tl,
            });
        }
    }

    fn resolve_session(
        &self,
        mgr: &GlobalSystemMediaTransportControlsSessionManager,
    ) -> (
        Option<GlobalSystemMediaTransportControlsSession>,
        Vec<GlobalSystemMediaTransportControlsSession>,
    ) {
        let mut all = Vec::new();
        if let Ok(list) = mgr.GetSessions() {
            if let Ok(cnt) = list.Size() {
                for i in 0..cnt {
                    if let Ok(s) = list.GetAt(i) {
                        all.push(s);
                    }
                }
            }
        }

        let pref = self.inner.lock().preferred_session_id.clone();
        if !pref.is_empty() {
            if let Some(found) = all.iter().find(|s| {
                s.SourceAppUserModelId()
                    .map(|id| id.to_string().eq_ignore_ascii_case(&pref))
                    .unwrap_or(false)
            }) {
                return (Some(found.clone()), all);
            }
            let mut g = self.inner.lock();
            if g.preferred_session_id.eq_ignore_ascii_case(&pref) {
                g.preferred_session_id.clear();
            }
        }

        let cur = mgr
            .GetCurrentSession()
            .ok()
            .or_else(|| all.first().cloned());
        (cur, all)
    }

    pub async fn snapshot(&self) -> MediaSnap {
        let Some(mgr) = self.get_mgr().await else {
            return MediaSnap::none();
        };

        let (session_opt, all) = self.resolve_session(&mgr);
        self.hook_session(session_opt.as_ref());

        let Some(session) = session_opt else {
            let mut g = self.inner.lock();
            g.cached_art_track_key.clear();
            g.cached_art_id.clear();
            g.cached_art_b64.clear();
            g.secondary_titles.clear();
            return MediaSnap::none();
        };

        let s_clone = session.clone();
        let props_res = tokio::time::timeout(
            Duration::from_millis(2000),
            tokio::task::spawn_blocking(move || {
                let op = s_clone.TryGetMediaPropertiesAsync().ok()?;
                op.get().ok()
            }),
        )
        .await;

        let props = match props_res {
            Ok(Ok(Some(p))) => p,
            _ => {
                self.inner.lock().mgr = None;
                return MediaSnap::none();
            }
        };

        let tl = match session.GetTimelineProperties() {
            Ok(t) => t,
            Err(_) => {
                self.inner.lock().mgr = None;
                return MediaSnap::none();
            }
        };
        let pb = match session.GetPlaybackInfo() {
            Ok(p) => p,
            Err(_) => {
                self.inner.lock().mgr = None;
                return MediaSnap::none();
            }
        };

        let sid = session
            .SourceAppUserModelId()
            .map(|h| h.to_string())
            .unwrap_or_default();
        let title = props.Title().map(|h| h.to_string()).unwrap_or_default();
        let artist = props.Artist().map(|h| h.to_string()).unwrap_or_default();
        let app = app_name(&sid);

        let playing = pb
            .PlaybackStatus()
            .map(|st| st == GlobalSystemMediaTransportControlsSessionPlaybackStatus::Playing)
            .unwrap_or(false);

        let start = tl.StartTime().map(|t| t.Duration as f64 / 10_000_000.0).unwrap_or(0.0);
        let end = tl.EndTime().map(|t| t.Duration as f64 / 10_000_000.0).unwrap_or(0.0);
        let raw_pos = tl.Position().map(|t| t.Duration as f64 / 10_000_000.0).unwrap_or(0.0);
        let dur = (end - start).max(0.0);
        let mut pos = raw_pos - start;

        if playing {
            if let Ok(last_upd) = tl.LastUpdatedTime() {
                // Year 2000 in Windows FILETIME 100ns ticks (1601-01-01 epoch)
                const YEAR_2000_FT: i64 = 125_911_584_000_000_000;
                if last_upd.UniversalTime > YEAR_2000_FT {
                    let now_ft = current_filetime_100ns();
                    let rate = pb
                        .PlaybackRate()
                        .ok()
                        .and_then(|r| r.Value().ok())
                        .unwrap_or(1.0);
                    let elapsed = (now_ft - last_upd.UniversalTime) as f64 / 10_000_000.0;
                    pos += elapsed * rate;
                }
            }
        }
        pos = if dur > 0.0 {
            pos.clamp(0.0, dur)
        } else {
            pos.max(0.0)
        };
        let can_seek = dur > 0.0
            && pb
                .Controls()
                .ok()
                .and_then(|c| c.IsPlaybackPositionEnabled().ok())
                .unwrap_or(false);

        // Async album art cache (metadata sent immediately at 0 ms)
        let track_key = format!("{}|{}|{}", sid, title, artist);
        let (art_id, art_b64, launch_fetch) = {
            let mut g = self.inner.lock();
            let same = track_key == g.cached_art_track_key;
            let retry_miss = same
                && g.cached_art_id.is_empty()
                && tick_ms().saturating_sub(g.last_art_miss_tick) > 3000;
            if !same {
                g.cached_art_track_key = track_key.clone();
                g.cached_art_id.clear();
                g.cached_art_b64.clear();
                g.last_art_miss_tick = 0;
            }
            let aid = g.cached_art_id.clone();
            let ab64 = g.cached_art_b64.clone();
            let launch = (!same || retry_miss) && g.art_fetching_key != track_key;
            if launch {
                g.art_fetching_key = track_key.clone();
            }
            (aid, ab64, launch)
        };

        if launch_fetch {
            let thumb_agile = props
                .Thumbnail()
                .ok()
                .and_then(|t| AgileReference::new(&t).ok());
            let inner = Arc::clone(&self.inner);
            let dirty = Arc::clone(&self.dirty);
            let tk = track_key.clone();
            tokio::spawn(async move {
                fetch_thumbnail_async(inner, dirty, tk, thumb_agile).await;
            });
        }

        // All open media sessions (parallel 150ms strict timeout per secondary session)
        let mut sessions = Vec::with_capacity(all.len());
        if all.len() > 1 {
            let mut seen = HashSet::new();
            let mut unique = Vec::with_capacity(all.len());
            for sess in all {
                let xid = sess
                    .SourceAppUserModelId()
                    .map(|h| h.to_string())
                    .unwrap_or_default();
                if xid.is_empty() || !seen.insert(xid.to_ascii_lowercase()) {
                    continue;
                }
                unique.push((xid, sess));
            }

            let mut handles = Vec::with_capacity(unique.len());
            for (xid, sess) in unique {
                if xid.eq_ignore_ascii_case(&sid) {
                    let item = MediaSessionItem {
                        id: xid,
                        app: app.clone(),
                        title: title.clone(),
                        playing,
                    };
                    handles.push(tokio::spawn(async move { Some(item) }));
                } else {
                    let inner = Arc::clone(&self.inner);
                    handles.push(tokio::spawn(async move {
                        read_secondary_session(inner, xid, sess).await
                    }));
                }
            }
            for h in handles {
                if let Ok(Some(item)) = h.await {
                    sessions.push(item);
                }
            }
        } else if !sid.is_empty() {
            sessions.push(MediaSessionItem {
                id: sid.clone(),
                app: app.clone(),
                title: title.clone(),
                playing,
            });
        }

        MediaSnap {
            active: true,
            title,
            artist,
            app,
            playing,
            pos: (pos * 10.0).round() / 10.0,
            dur: (dur * 10.0).round() / 10.0,
            can_seek,
            session_id: sid,
            art_id,
            art_base64: art_b64,
            sessions,
        }
    }

    pub async fn cmd(&self, action: &str) {
        self.mark_dirty();
        let act = action.to_string();
        if let Some(mgr) = self.get_mgr().await {
            let (sess_opt, _) = self.resolve_session(&mgr);
            if let Some(sess) = sess_opt {
                let act_c = act.clone();
                let ok = tokio::time::timeout(
                    Duration::from_millis(2000),
                    tokio::task::spawn_blocking(move || -> bool {
                        let op = match act_c.as_str() {
                            "next" => sess.TrySkipNextAsync(),
                            "prev" => sess.TrySkipPreviousAsync(),
                            "stop" => sess.TryStopAsync(),
                            _ => sess.TryTogglePlayPauseAsync(),
                        };
                        op.ok().and_then(|o| o.get().ok()).unwrap_or(false)
                    }),
                )
                .await
                .ok()
                .and_then(|r| r.ok())
                .unwrap_or(false);
                if ok {
                    return;
                }
            }
        }

        let key = match act.as_str() {
            "next" => "MediaNext",
            "prev" => "MediaPrev",
            "stop" => "MediaStop",
            _ => "MediaPlayPause",
        };
        input::combo(&[], key);
    }

    pub async fn seek(&self, sec: f64) {
        self.mark_dirty();
        let Some(mgr) = self.get_mgr().await else {
            return;
        };
        let (sess_opt, _) = self.resolve_session(&mgr);
        let Some(sess) = sess_opt else {
            return;
        };
        let _ = tokio::time::timeout(
            Duration::from_millis(2000),
            tokio::task::spawn_blocking(move || {
                let Ok(tl) = sess.GetTimelineProperties() else {
                    return;
                };
                let start_s = tl.StartTime().map(|t| t.Duration as f64 / 10_000_000.0).unwrap_or(0.0);
                let ticks = ((sec.max(0.0) + start_s) * 10_000_000.0) as i64;
                if let Ok(op) = sess.TryChangePlaybackPositionAsync(ticks) {
                    let _ = op.get();
                }
            }),
        )
        .await;
    }
}

async fn read_secondary_session(
    inner: Arc<Mutex<MediaInner>>,
    xid: String,
    sess: GlobalSystemMediaTransportControlsSession,
) -> Option<MediaSessionItem> {
    let x_play = sess
        .GetPlaybackInfo()
        .ok()
        .and_then(|p| p.PlaybackStatus().ok())
        .map(|st| st == GlobalSystemMediaTransportControlsSessionPlaybackStatus::Playing)
        .unwrap_or(false);

    let props_res = tokio::time::timeout(
        Duration::from_millis(150),
        tokio::task::spawn_blocking(move || {
            let op = sess.TryGetMediaPropertiesAsync().ok()?;
            op.get().ok()?.Title().ok().map(|h| h.to_string())
        }),
    )
    .await;

    let key = xid.to_ascii_lowercase();
    let x_title = match props_res {
        Ok(Ok(Some(t))) => {
            let mut g = inner.lock();
            if g.secondary_titles.len() > 32 {
                g.secondary_titles.clear();
            }
            g.secondary_titles.insert(key, t.clone());
            t
        }
        _ => inner
            .lock()
            .secondary_titles
            .get(&key)
            .cloned()
            .unwrap_or_default(),
    };

    Some(MediaSessionItem {
        app: app_name(&xid),
        id: xid,
        title: x_title,
        playing: x_play,
    })
}

async fn fetch_thumbnail_async(
    inner: Arc<Mutex<MediaInner>>,
    dirty: Arc<AtomicBool>,
    track_key: String,
    thumb: Option<AgileReference<IRandomAccessStreamReference>>,
) {
    let (new_id, new_b64) = match thumb {
        Some(t) => tokio::time::timeout(
            Duration::from_millis(1800),
            tokio::task::spawn_blocking(move || {
                t.resolve().ok().map(read_thumbnail_sync).unwrap_or_default()
            }),
        )
        .await
        .ok()
        .and_then(|r| r.ok())
        .unwrap_or_default(),
        None => (String::new(), String::new()),
    };

    let notify = {
        let mut g = inner.lock();
        if g.art_fetching_key == track_key {
            g.art_fetching_key.clear();
        }
        if g.cached_art_track_key == track_key {
            if !new_id.is_empty() && new_id != g.cached_art_id {
                g.cached_art_id = new_id;
                g.cached_art_b64 = new_b64;
                true
            } else {
                if new_id.is_empty() {
                    g.last_art_miss_tick = tick_ms();
                }
                false
            }
        } else {
            false
        }
    };

    if notify {
        dirty.store(true, Ordering::Release);
        let cb = inner.lock().on_art_updated.clone();
        if let Some(cb) = cb {
            cb();
        }
    }
}

fn read_thumbnail_sync(thumb: IRandomAccessStreamReference) -> (String, String) {
    let Ok(op) = thumb.OpenReadAsync() else {
        return (String::new(), String::new());
    };
    let Ok(stream) = op.get() else {
        return (String::new(), String::new());
    };
    let size = stream.Size().unwrap_or(0);
    if size == 0 || size > 8 * 1024 * 1024 {
        let _ = stream.Close();
        return (String::new(), String::new());
    }

    let res = (|| -> Option<(String, String)> {
        let decoder = BitmapDecoder::CreateAsync(&stream).ok()?.get().ok()?;
        let pw = decoder.PixelWidth().ok()?;
        let ph = decoder.PixelHeight().ok()?;
        if pw < 16 || ph < 16 {
            return None;
        }
        let max_dim = 320.0;
        let scale = (max_dim / pw.max(ph) as f64).min(1.0);
        let tw = ((pw as f64 * scale).round() as u32).max(16);
        let th = ((ph as f64 * scale).round() as u32).max(16);

        let transform = BitmapTransform::new().ok()?;
        let _ = transform.SetScaledWidth(tw);
        let _ = transform.SetScaledHeight(th);
        let _ = transform.SetInterpolationMode(BitmapInterpolationMode::Fant);

        let provider = decoder
            .GetPixelDataTransformedAsync(
                BitmapPixelFormat::Rgba8,
                BitmapAlphaMode::Premultiplied,
                &transform,
                ExifOrientationMode::RespectExifOrientation,
                ColorManagementMode::DoNotColorManage,
            )
            .ok()?
            .get()
            .ok()?;

        let rgba = provider.DetachPixelData().ok()?;
        let expected = (tw as usize) * (th as usize) * 4;
        if rgba.len() < expected {
            return None;
        }

        // Convert premultiplied RGBA (already blended over black) to RGB24
        let mut rgb = Vec::with_capacity((tw as usize) * (th as usize) * 3);
        for px in rgba[..expected].chunks_exact(4) {
            rgb.push(px[0]);
            rgb.push(px[1]);
            rgb.push(px[2]);
        }

        let mut jpg = Vec::with_capacity(16 * 1024);
        let enc = jpeg_encoder::Encoder::new(&mut jpg, 80);
        enc.encode(&rgb, tw as u16, th as u16, jpeg_encoder::ColorType::Rgb)
            .ok()?;

        if jpg.is_empty() || jpg.len() > 120 * 1024 {
            return None;
        }
        let hash = Sha256::digest(&jpg);
        let id = hex::encode(&hash[..8]);
        let b64 = BASE64_STANDARD.encode(&jpg);
        Some((id, b64))
    })();

    let _ = stream.Close();
    res.unwrap_or_default()
}

fn current_filetime_100ns() -> i64 {
    // 11,644,473,600 seconds between 1601-01-01 (Windows FILETIME) and 1970-01-01 (Unix)
    const EPOCH_DIFF_100NS: i64 = 116_444_736_000_000_000;
    let dur = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default();
    EPOCH_DIFF_100NS + (dur.as_secs() as i64) * 10_000_000 + (dur.subsec_nanos() as i64) / 100
}

pub fn app_name(raw_id: &str) -> String {
    if raw_id.is_empty() {
        return String::new();
    }
    let mut s = raw_id;
    if let Some(i) = s.find('!') {
        s = &s[i + 1..];
    }
    if s.len() >= 4 && s[s.len() - 4..].eq_ignore_ascii_case(".exe") {
        s = &s[..s.len() - 4];
    }
    if let Some(dot) = s.rfind('.') {
        if dot + 1 < s.len() {
            s = &s[dot + 1..];
        }
    }
    let mut chars = s.chars();
    match chars.next() {
        None => String::new(),
        Some(first) => first.to_uppercase().collect::<String>() + chars.as_str(),
    }
}
