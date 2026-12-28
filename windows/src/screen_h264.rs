//! DXGI Desktop Duplication + GPU VideoProcessorMFT (BGRA -> NV12) +
//! Hardware H.264 MFT (Intel QuickSync / NVENC / AMF) with deterministic zero-leak COM RAII,
//! Window Peek (PrintWindow), GPU zero-copy Live Area Crop, Portrait GDI + 256-point hash,
//! AVX2 CPU NV12 fallback, and Software H.264 MFT fallback.

#![allow(dead_code)]

use std::ffi::c_void;
use std::mem::ManuallyDrop;
use std::sync::{Arc, OnceLock};
use std::time::{Duration, Instant};

use windows::core::{Interface, GUID, PCSTR, PCWSTR, VARIANT};
use windows::Win32::Foundation::{E_ACCESSDENIED, E_NOTIMPL, HWND, RECT};
use windows::Win32::Graphics::Direct3D::{
    ID3DBlob, D3D11_SRV_DIMENSION_TEXTURE2D, D3D_DRIVER_TYPE_HARDWARE, D3D_DRIVER_TYPE_UNKNOWN,
    D3D_FEATURE_LEVEL_10_0, D3D_FEATURE_LEVEL_10_1, D3D_FEATURE_LEVEL_11_0, D3D_FEATURE_LEVEL_11_1,
    D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST,
};
use windows::Win32::Graphics::Direct3D10::ID3D10Multithread;
use windows::Win32::Graphics::Direct3D11::{
    D3D11CreateDevice, ID3D11Buffer, ID3D11Device, ID3D11DeviceContext, ID3D11PixelShader,
    ID3D11RasterizerState, ID3D11RenderTargetView, ID3D11Resource, ID3D11ShaderResourceView,
    ID3D11Texture2D, ID3D11VertexShader, D3D11_BIND_CONSTANT_BUFFER, D3D11_BIND_RENDER_TARGET,
    D3D11_BIND_SHADER_RESOURCE, D3D11_BOX, D3D11_BUFFER_DESC, D3D11_CPU_ACCESS_READ,
    D3D11_CREATE_DEVICE_BGRA_SUPPORT, D3D11_CREATE_DEVICE_VIDEO_SUPPORT, D3D11_CULL_NONE,
    D3D11_FILL_SOLID, D3D11_MAPPED_SUBRESOURCE, D3D11_MAP_READ, D3D11_RASTERIZER_DESC,
    D3D11_RESOURCE_MISC_GDI_COMPATIBLE, D3D11_SDK_VERSION, D3D11_SHADER_RESOURCE_VIEW_DESC,
    D3D11_SHADER_RESOURCE_VIEW_DESC_0, D3D11_SUBRESOURCE_DATA, D3D11_TEX2D_SRV,
    D3D11_TEXTURE2D_DESC, D3D11_USAGE_DEFAULT, D3D11_USAGE_STAGING, D3D11_VIEWPORT,
};
use windows::Win32::Graphics::Dxgi::Common::{
    DXGI_FORMAT_B8G8R8A8_UNORM, DXGI_FORMAT_NV12, DXGI_MODE_ROTATION,
    DXGI_MODE_ROTATION_IDENTITY, DXGI_MODE_ROTATION_ROTATE180, DXGI_MODE_ROTATION_ROTATE270,
    DXGI_MODE_ROTATION_ROTATE90, DXGI_MODE_ROTATION_UNSPECIFIED, DXGI_SAMPLE_DESC,
};
use windows::Win32::Graphics::Dxgi::{
    CreateDXGIFactory1, IDXGIAdapter, IDXGIDevice, IDXGIFactory1, IDXGIOutput1,
    IDXGIOutputDuplication, IDXGISurface1, DXGI_ERROR_ACCESS_LOST, DXGI_ERROR_INVALID_CALL,
    DXGI_ERROR_WAIT_TIMEOUT, DXGI_OUTDUPL_FRAME_INFO,
};
use windows::Win32::Graphics::Gdi::{
    BitBlt, DeleteObject, GetDC, GetObjectW, ReleaseDC, BITMAP, BLACKNESS, HDC, SRCCOPY,
};
use windows::Win32::System::LibraryLoader::{GetProcAddress, LoadLibraryW};
use windows::Win32::Media::MediaFoundation::{
    ICodecAPI, IMF2DBuffer, IMFActivate, IMFDXGIDeviceManager, IMFMediaBuffer, IMFMediaEvent,
    IMFMediaEventGenerator, IMFSample, IMFShutdown, IMFTransform,
    MFCreateDXGIDeviceManager, MFCreateDXGISurfaceBuffer, MFCreateMediaType, MFCreateMemoryBuffer,
    MFCreateSample, MFShutdown, MFStartup, MFTEnumEx, MFMediaType_Video, MFSampleExtension_CleanPoint,
    MFSTARTUP_NOSOCKET, MFVideoFormat_ARGB32, MFVideoFormat_H264, MFVideoFormat_NV12,
    MFVideoFormat_RGB32, MFVideoInterlace_Progressive, MF_E_NOTACCEPTING,
    MF_E_NO_EVENTS_AVAILABLE, MF_E_TRANSFORM_NEED_MORE_INPUT, MF_E_TRANSFORM_STREAM_CHANGE,
    MF_EVENT_FLAG_NO_WAIT, MF_MT_ALL_SAMPLES_INDEPENDENT, MF_MT_AVG_BITRATE,
    MF_MT_DEFAULT_STRIDE, MF_MT_FRAME_RATE, MF_MT_FRAME_SIZE, MF_MT_INTERLACE_MODE,
    MF_MT_MAJOR_TYPE, MF_MT_MPEG2_PROFILE, MF_MT_MPEG_SEQUENCE_HEADER,
    MF_MT_PIXEL_ASPECT_RATIO, MF_MT_SUBTYPE, MF_SA_D3D11_AWARE, MF_TRANSFORM_ASYNC,
    MF_TRANSFORM_ASYNC_UNLOCK, MF_VERSION, MF_XVP_DISABLE_FRC, MFT_CATEGORY_VIDEO_ENCODER,
    MFT_ENUM_FLAG_ASYNCMFT, MFT_ENUM_FLAG_HARDWARE, MFT_ENUM_FLAG_SORTANDFILTER,
    MFT_MESSAGE_COMMAND_FLUSH, MFT_MESSAGE_NOTIFY_BEGIN_STREAMING,
    MFT_MESSAGE_NOTIFY_END_OF_STREAM, MFT_MESSAGE_NOTIFY_END_STREAMING,
    MFT_MESSAGE_NOTIFY_START_OF_STREAM, MFT_MESSAGE_SET_D3D_MANAGER,
    MFT_OUTPUT_DATA_BUFFER, MFT_OUTPUT_STREAM_CAN_PROVIDE_SAMPLES,
    MFT_OUTPUT_STREAM_PROVIDES_SAMPLES, MFT_REGISTER_TYPE_INFO,
};
use windows::Win32::System::Com::{
    CoCreateInstance, CoTaskMemFree, CLSCTX_INPROC_SERVER,
};
use windows::Win32::UI::WindowsAndMessaging::{
    DrawIconEx, GetCursorInfo, GetIconInfo, GetSystemMetrics, IsWindow, CURSORINFO, CURSOR_SHOWING,
    DI_NORMAL, HCURSOR, ICONINFO, SM_CXCURSOR, SM_CYCURSOR,
};

use crate::actions::{restore_window, try_get_window_capture_rects};
use crate::display;
use crate::native::{tick_ms, to_wide, HighResTimer, RectI};
use crate::screen::{
    draw_cursor, draw_cursor_if_inside, get_cursor_hash_inside, FrameBuf, ScreenDibSurface,
    ScreenTarget,
};
use crate::simd;

// CodecAPI & CLSID constants matching Windows SDK codecapi.h / wmcodecdsp.h
const CLSID_VIDEO_PROCESSOR_MFT: GUID = GUID::from_u128(0x88753b26_5b24_49bd_b2e7_0c445c78c982);
const CLSID_CMSH264_ENCODER_MFT: GUID = GUID::from_u128(0x6ca50344_051a_4ded_9779_a43305165e35);

const CODECAPI_AV_LOW_LATENCY_MODE: GUID =
    GUID::from_u128(0x9c27891a_ed7a_40e1_88e8_b22727a024ee);
const CODECAPI_AV_ENC_COMMON_RATE_CONTROL_MODE: GUID =
    GUID::from_u128(0x1c0608e9_370c_4710_8a58_cb6181c42423);
const CODECAPI_AV_ENC_COMMON_MEAN_BITRATE: GUID =
    GUID::from_u128(0xf7222374_2144_4815_b550_a37f8e12ee52);
const CODECAPI_AV_ENC_MPV_DEFAULT_BPICTURE_COUNT: GUID =
    GUID::from_u128(0x8d390aac_dc5c_4200_b57f_814d04babab2);
const CODECAPI_AV_ENC_MPV_GOP_SIZE: GUID =
    GUID::from_u128(0x95f31b26_95a4_41aa_9303_246a7fc6eef1);
const CODECAPI_AV_ENC_VIDEO_FORCE_KEY_FRAME: GUID =
    GUID::from_u128(0x398c1b98_8353_475a_9ef2_8f265d260345);
const CODECAPI_AV_ENC_COMMON_QUALITY_VS_SPEED: GUID =
    GUID::from_u128(0x98332df8_03cd_476b_89fa_3f9e442dec9f);

const E_AVENC_H264_PROFILE_BASE: u32 = 66;
const E_AVENC_H264_PROFILE_MAIN: u32 = 77;
const E_AVENC_H264_PROFILE_HIGH: u32 = 100;
const E_AVENC_RATE_CONTROL_CBR: u32 = 0;
const E_AVENC_RATE_CONTROL_LOW_DELAY_VBR: u32 = 4;

const ME_TRANSFORM_NEED_INPUT: u32 = 601;
const ME_TRANSFORM_HAVE_OUTPUT: u32 = 602;
const PW_RENDERFULLCONTENT: u32 = 0x0000_0002;

#[link(name = "user32")]
extern "system" {
    fn PrintWindow(hwnd: HWND, hdc_blt: HDC, n_flags: u32) -> i32;
}

#[inline]
fn pack_u64(high: u32, low: u32) -> u64 {
    ((high as u64) << 32) | (low as u64)
}

// ---------------------------------------------------------------------------
// GpuRotator — Zero-copy D3D11 pixel-exact rotation for Portrait / rotated DXGI
// Uses inbox Windows d3dcompiler_47.dll (SM 4.0) with SV_VertexID fullscreen
// triangle and Texture2D.Load() so zero vertex buffer / sampler / CPU copy is needed.
// Pixel mapping verified 1:1 against Microsoft DXGIDesktopDuplication DisplayManager.cpp
// & OBS Studio duplicator-monitor-capture.c:
//   ROTATE90  (DMDO_90):  dst(dx, dy) <- src(dy, sh - 1 - dx)
//   ROTATE180 (DMDO_180): dst(dx, dy) <- src(sw - 1 - dx, sh - 1 - dy)
//   ROTATE270 (DMDO_270): dst(dx, dy) <- src(sw - 1 - dy, dx)
// ---------------------------------------------------------------------------

type D3DCompileFn = unsafe extern "system" fn(
    p_src_data: *const c_void,
    src_data_size: usize,
    p_source_name: *const u8,
    p_defines: *const c_void,
    p_include: *const c_void,
    p_entrypoint: *const u8,
    p_target: *const u8,
    flags1: u32,
    flags2: u32,
    pp_code: *mut Option<ID3DBlob>,
    pp_error_msgs: *mut Option<ID3DBlob>,
) -> i32;

static D3D_COMPILE_FN: OnceLock<Option<D3DCompileFn>> = OnceLock::new();

fn load_d3d_compile() -> Option<D3DCompileFn> {
    *D3D_COMPILE_FN.get_or_init(|| unsafe {
        let name = to_wide("d3dcompiler_47.dll");
        let hmod = LoadLibraryW(PCWSTR(name.as_ptr())).ok()?;
        let proc = GetProcAddress(hmod, PCSTR(b"D3DCompile\0".as_ptr()))?;
        Some(std::mem::transmute::<_, D3DCompileFn>(proc))
    })
}

const ROTATE_HLSL: &str = r#"
Texture2D<float4> SrcTex : register(t0);

float4 VSMain(uint id : SV_VertexID) : SV_Position {
    // Clockwise fullscreen triangle covering [-1, 1] x [-1, 1] in NDC
    float2 pos = float2((id == 1) ? 3.0 : -1.0, (id == 2) ? -3.0 : 1.0);
    return float4(pos, 0.0, 1.0);
}

float4 PSMain90(float4 pos : SV_Position) : SV_Target {
    uint sw, sh;
    SrcTex.GetDimensions(sw, sh);
    int dx = (int)pos.x;
    int dy = (int)pos.y;
    return SrcTex.Load(int3(dy, (int)sh - 1 - dx, 0));
}

float4 PSMain180(float4 pos : SV_Position) : SV_Target {
    uint sw, sh;
    SrcTex.GetDimensions(sw, sh);
    int dx = (int)pos.x;
    int dy = (int)pos.y;
    return SrcTex.Load(int3((int)sw - 1 - dx, (int)sh - 1 - dy, 0));
}

float4 PSMain270(float4 pos : SV_Position) : SV_Target {
    uint sw, sh;
    SrcTex.GetDimensions(sw, sh);
    int dx = (int)pos.x;
    int dy = (int)pos.y;
    return SrcTex.Load(int3((int)sw - 1 - dy, dx, 0));
}
"#;

fn compile_hlsl_src(src: &str, entry: &[u8], target: &[u8]) -> Option<Vec<u8>> {
    let compile = load_d3d_compile()?;
    let mut code: Option<ID3DBlob> = None;
    let mut err: Option<ID3DBlob> = None;
    let hr = unsafe {
        compile(
            src.as_ptr() as *const c_void,
            src.len(),
            std::ptr::null(),
            std::ptr::null(),
            std::ptr::null(),
            entry.as_ptr(),
            target.as_ptr(),
            0,
            0,
            &mut code,
            &mut err,
        )
    };
    drop(err);
    if hr < 0 {
        return None;
    }
    let blob = code?;
    unsafe {
        let ptr = blob.GetBufferPointer() as *const u8;
        let len = blob.GetBufferSize();
        if ptr.is_null() || len == 0 {
            return None;
        }
        Some(std::slice::from_raw_parts(ptr, len).to_vec())
    }
}

fn compile_hlsl(entry: &[u8], target: &[u8]) -> Option<Vec<u8>> {
    compile_hlsl_src(ROTATE_HLSL, entry, target)
}

// ---------------------------------------------------------------------------
// GpuCursorOverlay — Zero-stall D3D11 GPU cursor compositor (eliminates per-frame
// IDXGISurface1::GetDC GPU-GDI sync bubble & 60Hz GetIconInfo bitmap churn).
// Uses exact Black/White dual-render formula: out = B + (W - B) * bg
// which handles transparent, opaque, premultiplied drop-shadow, AND XOR (I-beam)
// cursors bit-accurately in a single 0.01ms GPU draw over only the cursor rect!
// ---------------------------------------------------------------------------

const CURSOR_HLSL: &str = r#"
Texture2D<float4> CleanTex : register(t0);
Texture2D<float4> CurBlack : register(t1);
Texture2D<float4> CurWhite : register(t2);

cbuffer CurParams : register(b0) {
    int2 CurOrigin;
    int2 CurSize;
};

float4 VSMain(uint id : SV_VertexID) : SV_Position {
    float2 pos = float2((id == 1) ? 3.0 : -1.0, (id == 2) ? -3.0 : 1.0);
    return float4(pos, 0.0, 1.0);
}

float4 PSCursor(float4 pos : SV_Position) : SV_Target {
    int2 dst = int2((int)pos.x, (int)pos.y);
    int2 loc = dst - CurOrigin;
    float4 bg = CleanTex.Load(int3(dst, 0));
    if (loc.x < 0 || loc.y < 0 || loc.x >= CurSize.x || loc.y >= CurSize.y) {
        return float4(bg.rgb, 1.0);
    }
    float3 b = CurBlack.Load(int3(loc, 0)).rgb;
    float3 w = CurWhite.Load(int3(loc, 0)).rgb;
    float3 outRgb = b + (w - b) * bg.rgb;
    return float4(saturate(outRgb), 1.0);
}
"#;

#[repr(C)]
struct CursorCbData {
    origin_x: i32,
    origin_y: i32,
    cur_w: i32,
    cur_h: i32,
}

struct CachedCursorSprite {
    handle: isize,
    w: i32,
    h: i32,
    hot_x: i32,
    hot_y: i32,
    is_animated: bool,
    ani_step: u32,
    last_ani_tick: i64,
    black_tex: ID3D11Texture2D,
    black_srv: ID3D11ShaderResourceView,
    white_tex: ID3D11Texture2D,
    white_srv: ID3D11ShaderResourceView,
}

struct GpuCursorOverlay {
    vs: ID3D11VertexShader,
    ps: ID3D11PixelShader,
    rs: ID3D11RasterizerState,
    cb: ID3D11Buffer,
    clean_srv: Option<ID3D11ShaderResourceView>,
    bgra_rtv: Option<ID3D11RenderTargetView>,
    black_dib: ScreenDibSurface,
    white_dib: ScreenDibSurface,
    cache: Vec<CachedCursorSprite>,
}

impl GpuCursorOverlay {
    fn new(dev: &ID3D11Device) -> Option<Self> {
        let vs_bc = compile_hlsl_src(CURSOR_HLSL, b"VSMain\0", b"vs_4_0\0")?;
        let ps_bc = compile_hlsl_src(CURSOR_HLSL, b"PSCursor\0", b"ps_4_0\0")?;
        unsafe {
            let mut vs = None;
            dev.CreateVertexShader(&vs_bc, None, Some(&mut vs)).ok()?;
            let mut ps = None;
            dev.CreatePixelShader(&ps_bc, None, Some(&mut ps)).ok()?;

            let rs_desc = D3D11_RASTERIZER_DESC {
                FillMode: D3D11_FILL_SOLID,
                CullMode: D3D11_CULL_NONE,
                FrontCounterClockwise: false.into(),
                DepthBias: 0,
                DepthBiasClamp: 0.0,
                SlopeScaledDepthBias: 0.0,
                DepthClipEnable: false.into(),
                ScissorEnable: false.into(),
                MultisampleEnable: false.into(),
                AntialiasedLineEnable: false.into(),
            };
            let mut rs = None;
            dev.CreateRasterizerState(&rs_desc, Some(&mut rs)).ok()?;

            let cb_desc = D3D11_BUFFER_DESC {
                ByteWidth: std::mem::size_of::<CursorCbData>() as u32,
                Usage: D3D11_USAGE_DEFAULT,
                BindFlags: D3D11_BIND_CONSTANT_BUFFER.0 as u32,
                CPUAccessFlags: 0,
                MiscFlags: 0,
                StructureByteStride: 0,
            };
            let mut cb = None;
            dev.CreateBuffer(&cb_desc, None, Some(&mut cb)).ok()?;

            Some(Self {
                vs: vs?,
                ps: ps?,
                rs: rs?,
                cb: cb?,
                clean_srv: None,
                bgra_rtv: None,
                black_dib: ScreenDibSurface::new(),
                white_dib: ScreenDibSurface::new(),
                cache: Vec::with_capacity(8),
            })
        }
    }

    fn invalidate_targets(&mut self) {
        self.clean_srv = None;
        self.bgra_rtv = None;
    }

    fn animated_due(&self, handle: isize, now_ms: i64) -> bool {
        self.cache
            .iter()
            .find(|c| c.handle == handle)
            .map(|c| c.is_animated && (now_ms - c.last_ani_tick) >= 66)
            .unwrap_or(false)
    }

    fn rasterize_into_dibs(&mut self, hcur: HCURSOR, w: i32, h: i32, step: u32) -> bool {
        unsafe {
            let scr_dc = GetDC(HWND::default());
            if scr_dc.is_invalid() {
                return false;
            }
            let ok_b = self.black_dib.ensure(scr_dc, w, h);
            let ok_w = self.white_dib.ensure(scr_dc, w, h);
            ReleaseDC(HWND::default(), scr_dc);
            if !ok_b || !ok_w || self.black_dib.bits_ptr.is_null() || self.white_dib.bits_ptr.is_null() {
                return false;
            }
            let n = (w as usize) * (h as usize);
            std::slice::from_raw_parts_mut(self.black_dib.bits_ptr, n).fill(0xFF00_0000);
            std::slice::from_raw_parts_mut(self.white_dib.bits_ptr, n).fill(0xFFFF_FFFF);

            let r_b = DrawIconEx(
                self.black_dib.mem_dc,
                0,
                0,
                hcur,
                w,
                h,
                step,
                None,
                DI_NORMAL,
            );
            let r_w = DrawIconEx(
                self.white_dib.mem_dc,
                0,
                0,
                hcur,
                w,
                h,
                step,
                None,
                DI_NORMAL,
            );
            r_b.is_ok() && r_w.is_ok()
        }
    }

    fn upload_sprite_tex(
        dev: &ID3D11Device,
        w: i32,
        h: i32,
        pixels: *const u32,
    ) -> Option<(ID3D11Texture2D, ID3D11ShaderResourceView)> {
        let desc = D3D11_TEXTURE2D_DESC {
            Width: w as u32,
            Height: h as u32,
            MipLevels: 1,
            ArraySize: 1,
            Format: DXGI_FORMAT_B8G8R8A8_UNORM,
            SampleDesc: DXGI_SAMPLE_DESC { Count: 1, Quality: 0 },
            Usage: D3D11_USAGE_DEFAULT,
            BindFlags: D3D11_BIND_SHADER_RESOURCE.0 as u32,
            CPUAccessFlags: 0,
            MiscFlags: 0,
        };
        let init = D3D11_SUBRESOURCE_DATA {
            pSysMem: pixels as *const c_void,
            SysMemPitch: (w * 4) as u32,
            SysMemSlicePitch: 0,
        };
        unsafe {
            let mut tex = None;
            dev.CreateTexture2D(&desc, Some(&init), Some(&mut tex)).ok()?;
            let tex = tex?;
            let mut srv = None;
            dev.CreateShaderResourceView(&tex, None, Some(&mut srv)).ok()?;
            Some((tex, srv?))
        }
    }

    fn ensure_cursor(
        &mut self,
        dev: &ID3D11Device,
        ctx: &ID3D11DeviceContext,
        hcur: HCURSOR,
    ) -> Option<usize> {
        let handle = hcur.0 as isize;
        let now = tick_ms();
        if let Some(idx) = self.cache.iter().position(|c| c.handle == handle) {
            let (is_ani, due, w, h, cur_step) = {
                let c = &self.cache[idx];
                (c.is_animated, (now - c.last_ani_tick) >= 66, c.w, c.h, c.ani_step)
            };
            if is_ani && due {
                let mut next_step = cur_step.wrapping_add(1);
                if !self.rasterize_into_dibs(hcur, w, h, next_step) {
                    next_step = 0;
                    let _ = self.rasterize_into_dibs(hcur, w, h, 0);
                }
                let c = &mut self.cache[idx];
                c.ani_step = next_step;
                c.last_ani_tick = now;
                unsafe {
                    if let (Ok(br), Ok(wr)) = (
                        c.black_tex.cast::<ID3D11Resource>(),
                        c.white_tex.cast::<ID3D11Resource>(),
                    ) {
                        ctx.UpdateSubresource(
                            &br,
                            0,
                            None,
                            self.black_dib.bits_ptr as *const c_void,
                            (w * 4) as u32,
                            0,
                        );
                        ctx.UpdateSubresource(
                            &wr,
                            0,
                            None,
                            self.white_dib.bits_ptr as *const c_void,
                            (w * 4) as u32,
                            0,
                        );
                    }
                }
            }
            return Some(idx);
        }

        // First encounter of this HCURSOR: query exact size & hotspot once
        let (cw, ch, hot_x, hot_y) = unsafe {
            let mut ii = ICONINFO::default();
            let mut cw = GetSystemMetrics(SM_CXCURSOR).clamp(16, 128);
            let mut ch = GetSystemMetrics(SM_CYCURSOR).clamp(16, 128);
            let mut hx = 0i32;
            let mut hy = 0i32;
            if GetIconInfo(hcur, &mut ii).is_ok() {
                hx = ii.xHotspot as i32;
                hy = ii.yHotspot as i32;
                let mut bm = BITMAP::default();
                if !ii.hbmColor.is_invalid()
                    && GetObjectW(
                        ii.hbmColor,
                        std::mem::size_of::<BITMAP>() as i32,
                        Some(&mut bm as *mut _ as *mut c_void),
                    ) > 0
                {
                    cw = bm.bmWidth.clamp(16, 128);
                    ch = bm.bmHeight.abs().clamp(16, 128);
                } else if !ii.hbmMask.is_invalid()
                    && GetObjectW(
                        ii.hbmMask,
                        std::mem::size_of::<BITMAP>() as i32,
                        Some(&mut bm as *mut _ as *mut c_void),
                    ) > 0
                {
                    cw = bm.bmWidth.clamp(16, 128);
                    ch = (bm.bmHeight.abs() / 2).max(1).clamp(16, 128);
                }
                if !ii.hbmMask.is_invalid() {
                    let _ = DeleteObject(ii.hbmMask);
                }
                if !ii.hbmColor.is_invalid() {
                    let _ = DeleteObject(ii.hbmColor);
                }
            }
            (cw, ch, hx, hy)
        };

        if !self.rasterize_into_dibs(hcur, cw, ch, 0) {
            return None;
        }
        let (black_tex, black_srv) = Self::upload_sprite_tex(dev, cw, ch, self.black_dib.bits_ptr)?;
        let (white_tex, white_srv) = Self::upload_sprite_tex(dev, cw, ch, self.white_dib.bits_ptr)?;

        // Probe once whether this HCURSOR is an animated cursor (.ani)
        let is_animated = unsafe {
            DrawIconEx(self.black_dib.mem_dc, 0, 0, hcur, cw, ch, 1, None, DI_NORMAL).is_ok()
        };

        if self.cache.len() >= 8 {
            self.cache.remove(0);
        }
        self.cache.push(CachedCursorSprite {
            handle,
            w: cw,
            h: ch,
            hot_x,
            hot_y,
            is_animated,
            ani_step: 0,
            last_ani_tick: now,
            black_tex,
            black_srv,
            white_tex,
            white_srv,
        });
        Some(self.cache.len() - 1)
    }

    fn composite_from_srvs(
        &mut self,
        dev: &ID3D11Device,
        ctx: &ID3D11DeviceContext,
        clean_tex: &ID3D11Texture2D,
        bgra_tex: &ID3D11Texture2D,
        dst_w: i32,
        dst_h: i32,
        origin_x: i32,
        origin_y: i32,
        cur_w: i32,
        cur_h: i32,
        black_srv: &ID3D11ShaderResourceView,
        white_srv: &ID3D11ShaderResourceView,
    ) -> bool {
        let vx0 = origin_x.max(0);
        let vy0 = origin_y.max(0);
        let vx1 = (origin_x + cur_w).min(dst_w);
        let vy1 = (origin_y + cur_h).min(dst_h);
        if vx1 <= vx0 || vy1 <= vy0 {
            return true;
        }

        unsafe {
            if self.clean_srv.is_none() {
                let mut srv = None;
                if dev
                    .CreateShaderResourceView(clean_tex, None, Some(&mut srv))
                    .is_err()
                    || srv.is_none()
                {
                    return false;
                }
                self.clean_srv = srv;
            }
            if self.bgra_rtv.is_none() {
                let mut rtv = None;
                if dev
                    .CreateRenderTargetView(bgra_tex, None, Some(&mut rtv))
                    .is_err()
                    || rtv.is_none()
                {
                    return false;
                }
                self.bgra_rtv = rtv;
            }
            let (Some(clean_srv), Some(bgra_rtv)) = (&self.clean_srv, &self.bgra_rtv) else {
                return false;
            };

            let cb_data = CursorCbData {
                origin_x,
                origin_y,
                cur_w,
                cur_h,
            };
            if let Ok(cb_res) = self.cb.cast::<ID3D11Resource>() {
                ctx.UpdateSubresource(
                    &cb_res,
                    0,
                    None,
                    &cb_data as *const CursorCbData as *const c_void,
                    0,
                    0,
                );
            }

            let vp = D3D11_VIEWPORT {
                TopLeftX: vx0 as f32,
                TopLeftY: vy0 as f32,
                Width: (vx1 - vx0) as f32,
                Height: (vy1 - vy0) as f32,
                MinDepth: 0.0,
                MaxDepth: 1.0,
            };

            ctx.IASetInputLayout(None);
            ctx.IASetPrimitiveTopology(D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
            ctx.VSSetShader(&self.vs, None);
            ctx.GSSetShader(None, None);
            ctx.HSSetShader(None, None);
            ctx.DSSetShader(None, None);
            ctx.PSSetShader(&self.ps, None);
            ctx.RSSetState(&self.rs);
            ctx.RSSetViewports(Some(&[vp]));
            ctx.OMSetBlendState(None, None, 0xFFFF_FFFF);
            ctx.OMSetDepthStencilState(None, 0);
            ctx.OMSetRenderTargets(Some(&[Some(bgra_rtv.clone())]), None);
            ctx.PSSetConstantBuffers(0, Some(&[Some(self.cb.clone())]));
            ctx.PSSetShaderResources(
                0,
                Some(&[
                    Some(clean_srv.clone()),
                    Some(black_srv.clone()),
                    Some(white_srv.clone()),
                ]),
            );

            ctx.Draw(3, 0);

            ctx.PSSetShaderResources(0, Some(&[None, None, None]));
            ctx.OMSetRenderTargets(Some(&[None]), None);
            true
        }
    }

    fn draw(
        &mut self,
        dev: &ID3D11Device,
        ctx: &ID3D11DeviceContext,
        clean_tex: &ID3D11Texture2D,
        bgra_tex: &ID3D11Texture2D,
        dst_w: i32,
        dst_h: i32,
        hcur: HCURSOR,
        rel_x: i32,
        rel_y: i32,
    ) -> bool {
        let Some(idx) = self.ensure_cursor(dev, ctx, hcur) else {
            return false;
        };
        let (ox, oy, cw, ch, bsrv, wsrv) = {
            let c = &self.cache[idx];
            (
                rel_x - c.hot_x,
                rel_y - c.hot_y,
                c.w,
                c.h,
                c.black_srv.clone(),
                c.white_srv.clone(),
            )
        };
        self.composite_from_srvs(dev, ctx, clean_tex, bgra_tex, dst_w, dst_h, ox, oy, cw, ch, &bsrv, &wsrv)
    }
}

struct GpuRotator {
    vs: ID3D11VertexShader,
    ps_90: ID3D11PixelShader,
    ps_180: ID3D11PixelShader,
    ps_270: ID3D11PixelShader,
    rs: ID3D11RasterizerState,
    rtv: Option<ID3D11RenderTargetView>,
}

impl GpuRotator {
    fn new(dev: &ID3D11Device) -> Option<Self> {
        let vs_bc = compile_hlsl(b"VSMain\0", b"vs_4_0\0")?;
        let ps90_bc = compile_hlsl(b"PSMain90\0", b"ps_4_0\0")?;
        let ps180_bc = compile_hlsl(b"PSMain180\0", b"ps_4_0\0")?;
        let ps270_bc = compile_hlsl(b"PSMain270\0", b"ps_4_0\0")?;

        unsafe {
            let mut vs = None;
            dev.CreateVertexShader(&vs_bc, None, Some(&mut vs)).ok()?;
            let mut ps_90 = None;
            dev.CreatePixelShader(&ps90_bc, None, Some(&mut ps_90)).ok()?;
            let mut ps_180 = None;
            dev.CreatePixelShader(&ps180_bc, None, Some(&mut ps_180)).ok()?;
            let mut ps_270 = None;
            dev.CreatePixelShader(&ps270_bc, None, Some(&mut ps_270)).ok()?;

            let rs_desc = D3D11_RASTERIZER_DESC {
                FillMode: D3D11_FILL_SOLID,
                CullMode: D3D11_CULL_NONE,
                FrontCounterClockwise: false.into(),
                DepthBias: 0,
                DepthBiasClamp: 0.0,
                SlopeScaledDepthBias: 0.0,
                DepthClipEnable: false.into(),
                ScissorEnable: false.into(),
                MultisampleEnable: false.into(),
                AntialiasedLineEnable: false.into(),
            };
            let mut rs = None;
            dev.CreateRasterizerState(&rs_desc, Some(&mut rs)).ok()?;

            Some(Self {
                vs: vs?,
                ps_90: ps_90?,
                ps_180: ps_180?,
                ps_270: ps_270?,
                rs: rs?,
                rtv: None,
            })
        }
    }

    fn invalidate_rtv(&mut self) {
        self.rtv = None;
    }

    fn rotate(
        &mut self,
        dev: &ID3D11Device,
        ctx: &ID3D11DeviceContext,
        src_tex: &ID3D11Texture2D,
        dst_tex: &ID3D11Texture2D,
        dst_w: u32,
        dst_h: u32,
        rot: DXGI_MODE_ROTATION,
    ) -> bool {
        let ps = if rot == DXGI_MODE_ROTATION_ROTATE90 {
            &self.ps_90
        } else if rot == DXGI_MODE_ROTATION_ROTATE180 {
            &self.ps_180
        } else if rot == DXGI_MODE_ROTATION_ROTATE270 {
            &self.ps_270
        } else {
            return false;
        };

        unsafe {
            if self.rtv.is_none() {
                let mut rtv = None;
                if dev
                    .CreateRenderTargetView(dst_tex, None, Some(&mut rtv))
                    .is_err()
                    || rtv.is_none()
                {
                    return false;
                }
                self.rtv = rtv;
            }
            let Some(rtv) = &self.rtv else {
                return false;
            };

            let mut srv: Option<ID3D11ShaderResourceView> = None;
            if dev
                .CreateShaderResourceView(src_tex, None, Some(&mut srv))
                .is_err()
                || srv.is_none()
            {
                // Fallback for typeless DXGI swapchain textures
                let srv_desc = D3D11_SHADER_RESOURCE_VIEW_DESC {
                    Format: DXGI_FORMAT_B8G8R8A8_UNORM,
                    ViewDimension: D3D11_SRV_DIMENSION_TEXTURE2D,
                    Anonymous: D3D11_SHADER_RESOURCE_VIEW_DESC_0 {
                        Texture2D: D3D11_TEX2D_SRV {
                            MostDetailedMip: 0,
                            MipLevels: 1,
                        },
                    },
                };
                srv = None;
                if dev
                    .CreateShaderResourceView(src_tex, Some(&srv_desc), Some(&mut srv))
                    .is_err()
                    || srv.is_none()
                {
                    return false;
                }
            }

            let vp = D3D11_VIEWPORT {
                TopLeftX: 0.0,
                TopLeftY: 0.0,
                Width: dst_w as f32,
                Height: dst_h as f32,
                MinDepth: 0.0,
                MaxDepth: 1.0,
            };

            // Explicit pipeline state so VideoProcessorMFT / QuickSync MFT state cannot interfere
            ctx.IASetInputLayout(None);
            ctx.IASetPrimitiveTopology(D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
            ctx.VSSetShader(&self.vs, None);
            ctx.GSSetShader(None, None);
            ctx.HSSetShader(None, None);
            ctx.DSSetShader(None, None);
            ctx.PSSetShader(ps, None);
            ctx.RSSetState(&self.rs);
            ctx.RSSetViewports(Some(&[vp]));
            ctx.OMSetBlendState(None, None, 0xFFFF_FFFF);
            ctx.OMSetDepthStencilState(None, 0);
            ctx.OMSetRenderTargets(Some(&[Some(rtv.clone())]), None);
            ctx.PSSetShaderResources(0, Some(&[srv]));

            ctx.Draw(3, 0);

            // Unbind SRV & RTV immediately before DXGI ReleaseFrame()
            ctx.PSSetShaderResources(0, Some(&[None]));
            ctx.OMSetRenderTargets(Some(&[None]), None);
            true
        }
    }
}

pub struct EncodedFrame {
    pub packet: FrameBuf,
    pub width: i32,
    pub height: i32,
    pub is_idr: bool,
    pub seq: u32,
}

pub struct H264ScreenEngine {
    mf_started: bool,
    d3d_dev: Option<ID3D11Device>,
    d3d_ctx: Option<ID3D11DeviceContext>,
    dxgi_mgr: Option<IMFDXGIDeviceManager>,
    dup: Option<IDXGIOutputDuplication>,
    gpu_rotator: Option<GpuRotator>,
    gpu_rotator_failed: bool,
    gpu_cursor: Option<GpuCursorOverlay>,
    gpu_cursor_failed: bool,
    dup_rotation: DXGI_MODE_ROTATION,
    clean_tex: Option<ID3D11Texture2D>,
    bgra_tex: Option<ID3D11Texture2D>,
    xvp_in_tex: Option<ID3D11Texture2D>,
    staging_tex: Option<ID3D11Texture2D>,
    xvp_nv12_tex: Option<ID3D11Texture2D>,
    win_dib: ScreenDibSurface,
    gdi_dib: ScreenDibSurface,
    can_gdi_cursor: bool,
    wait_timer: Option<HighResTimer>,

    xvp_mft: Option<IMFTransform>,
    xvp_in_buf: Option<IMFMediaBuffer>,
    xvp_in_sample: Option<IMFSample>,
    xvp_provides_samples: bool,

    // Kept alive so ShutdownObject() terminates Intel QuickSync MFX worker threads & surface pools!
    enc_activate: Option<IMFActivate>,
    enc_mft: Option<IMFTransform>,
    enc_events: Option<IMFMediaEventGenerator>,
    enc_codec_api: Option<ICodecAPI>,
    enc_pre_buf: Option<IMFMediaBuffer>,
    enc_pre_sample: Option<IMFSample>,
    enc_pre_cap: u32,
    enc_is_hardware: bool,
    enc_is_async: bool,
    enc_uses_gpu_input: bool,
    enc_provides_samples: bool,
    enc_out_buf_size: u32,
    enc_in_id: u32,
    enc_out_id: u32,
    need_input_count: i32,

    cached_sps: Option<Vec<u8>>,
    cached_pps: Option<Vec<u8>>,
    nv12_cpu_buf: Vec<u8>,

    monitor_index: i32,
    target: ScreenTarget,
    on_input_bounds: Option<Arc<dyn Fn(RectI) + Send + Sync>>,
    on_minimized: Option<Arc<dyn Fn(bool) + Send + Sync>>,
    is_window: bool,
    is_crop: bool,
    target_hwnd: HWND,
    target_dev_name: String,
    last_bounds_check_tick: i64,
    mon_left: i32,
    mon_top: i32,
    mon_w: i32,
    mon_h: i32,
    crop_x: i32,
    crop_y: i32,
    src_w: i32,
    src_h: i32,
    out_w: i32,
    out_h: i32,
    win_vis_w: i32,
    win_vis_h: i32,
    pending_resize_since: i64,
    last_win_poll_tick: i64,
    last_win_change_tick: i64,
    last_win_hash: u64,
    last_gdi_poll_tick: i64,
    last_gdi_change_tick: i64,
    last_gdi_hash: u64,
    last_win_minimized: bool,
    last_reported_bounds: RectI,
    pub window_closed: bool,

    cur_bitrate: i32,
    last_bitrate_adjust_tick: i64,
    last_dup_retry_tick: i64,
    sample_time_100ns: i64,
    has_valid_clean: bool,
    has_valid_bgra: bool,
    resolution_changed: bool,
    last_cur_x: i32,
    last_cur_y: i32,
    last_cur_vis: bool,
    last_cur_in_mon: bool,
    last_cur_handle: isize,
    frame_seq: u32,
    consec_enc_errors: i32,
}

impl H264ScreenEngine {
    pub fn new(
        monitor_index: i32,
        target: ScreenTarget,
        on_input_bounds: Option<Arc<dyn Fn(RectI) + Send + Sync>>,
        on_minimized: Option<Arc<dyn Fn(bool) + Send + Sync>>,
    ) -> Self {
        let effective = if monitor_index == 0 {
            target
        } else {
            ScreenTarget::full()
        };
        let is_window = effective.is_window();
        let is_crop = !is_window && effective.is_crop();
        let target_hwnd = if is_window {
            HWND(effective.hwnd as isize as *mut _)
        } else {
            HWND::default()
        };
        Self {
            mf_started: false,
            d3d_dev: None,
            d3d_ctx: None,
            dxgi_mgr: None,
            dup: None,
            gpu_rotator: None,
            gpu_rotator_failed: false,
            gpu_cursor: None,
            gpu_cursor_failed: false,
            dup_rotation: DXGI_MODE_ROTATION_IDENTITY,
            clean_tex: None,
            bgra_tex: None,
            xvp_in_tex: None,
            staging_tex: None,
            xvp_nv12_tex: None,
            win_dib: ScreenDibSurface::new(),
            gdi_dib: ScreenDibSurface::new(),
            can_gdi_cursor: false,
            wait_timer: None,
            xvp_mft: None,
            xvp_in_buf: None,
            xvp_in_sample: None,
            xvp_provides_samples: false,
            enc_activate: None,
            enc_mft: None,
            enc_events: None,
            enc_codec_api: None,
            enc_pre_buf: None,
            enc_pre_sample: None,
            enc_pre_cap: 0,
            enc_is_hardware: false,
            enc_is_async: false,
            enc_uses_gpu_input: false,
            enc_provides_samples: false,
            enc_out_buf_size: 512 * 1024,
            enc_in_id: 0,
            enc_out_id: 0,
            need_input_count: 0,
            cached_sps: None,
            cached_pps: None,
            nv12_cpu_buf: Vec::new(),
            monitor_index,
            target: effective,
            on_input_bounds,
            on_minimized,
            is_window,
            is_crop,
            target_hwnd,
            target_dev_name: String::new(),
            last_bounds_check_tick: 0,
            mon_left: 0,
            mon_top: 0,
            mon_w: 0,
            mon_h: 0,
            crop_x: 0,
            crop_y: 0,
            src_w: 0,
            src_h: 0,
            out_w: 0,
            out_h: 0,
            win_vis_w: 0,
            win_vis_h: 0,
            pending_resize_since: 0,
            last_win_poll_tick: 0,
            last_win_change_tick: 0,
            last_win_hash: 0,
            last_gdi_poll_tick: 0,
            last_gdi_change_tick: 0,
            last_gdi_hash: 0,
            last_win_minimized: false,
            last_reported_bounds: RectI::default(),
            window_closed: false,
            cur_bitrate: 12_000_000,
            last_bitrate_adjust_tick: 0,
            last_dup_retry_tick: 0,
            sample_time_100ns: 0,
            has_valid_clean: false,
            has_valid_bgra: false,
            resolution_changed: false,
            last_cur_x: i32::MIN,
            last_cur_y: i32::MIN,
            last_cur_vis: false,
            last_cur_in_mon: false,
            last_cur_handle: 0,
            frame_seq: 0,
            consec_enc_errors: 0,
        }
    }

    pub fn is_hardware(&self) -> bool {
        self.enc_is_hardware
    }

    pub fn uses_gpu_pipeline(&self) -> bool {
        self.enc_is_hardware && self.enc_uses_gpu_input && self.xvp_mft.is_some()
    }

    pub fn is_using_dxgi(&self) -> bool {
        self.dup.is_some()
    }

    /// Fast 1us check whether the mouse cursor is currently inside this monitor (including edge margin).
    pub fn cursor_is_inside_monitor(&self) -> bool {
        let mut ci = CURSORINFO {
            cbSize: std::mem::size_of::<CURSORINFO>() as u32,
            ..Default::default()
        };
        let vis = unsafe { GetCursorInfo(&mut ci).is_ok() }
            && (ci.flags.0 & CURSOR_SHOWING.0) != 0
            && !ci.hCursor.is_invalid();
        vis && self.is_point_inside_monitor(ci.ptScreenPos.x, ci.ptScreenPos.y)
    }

    pub fn mode_label(&self) -> &'static str {
        if self.enc_is_hardware {
            if self.uses_gpu_pipeline() {
                "H.264 GPU"
            } else {
                "H.264 HW"
            }
        } else {
            "H.264 SW"
        }
    }

    pub fn width(&self) -> i32 {
        self.out_w
    }

    pub fn height(&self) -> i32 {
        self.out_h
    }

    pub fn init(&mut self) -> bool {
        self.wait_timer = Some(HighResTimer::new());

        unsafe {
            if MFStartup(MF_VERSION, MFSTARTUP_NOSOCKET).is_err() {
                return false;
            }
        }
        self.mf_started = true;

        if self.is_window {
            let Some((_, mut vr, mut is_min)) = try_get_window_capture_rects(self.target_hwnd)
            else {
                self.window_closed = true;
                return false;
            };
            if is_min {
                restore_window(self.target_hwnd);
                std::thread::sleep(std::time::Duration::from_millis(90));
                match try_get_window_capture_rects(self.target_hwnd) {
                    Some((_, vr2, min2)) if !min2 => {
                        vr = vr2;
                        is_min = false;
                    }
                    _ => {
                        if unsafe { !IsWindow(self.target_hwnd).as_bool() } {
                            self.window_closed = true;
                        }
                        return false;
                    }
                }
            }
            let _ = is_min;
            if !self.init_d3d11(None) {
                return false;
            }
            self.win_vis_w = vr.width;
            self.win_vis_h = vr.height;
            self.mon_left = vr.left;
            self.mon_top = vr.top;
            self.mon_w = ((vr.width + 1) & !1).clamp(128, 3840);
            self.mon_h = ((vr.height + 1) & !1).clamp(128, 2160);
            self.src_w = self.mon_w;
            self.src_h = self.mon_h;
            self.last_reported_bounds = vr;
            if let Some(cb) = &self.on_input_bounds {
                cb(vr);
            }
        } else if self.monitor_index > 0 {
            let Some((mon_b, dev_name)) = display::try_get_monitor(self.monitor_index) else {
                return false;
            };
            self.target_dev_name = dev_name.clone();
            self.mon_left = mon_b.left;
            self.mon_top = mon_b.top;
            self.mon_w = mon_b.width;
            self.mon_h = mon_b.height;

            // Use GPU DXGI Desktop Duplication for BOTH Landscape AND Portrait (zero-copy GPU rotation!)
            if !self.init_d3d11_for_secondary_monitor(&dev_name) && !self.init_d3d11(None) {
                return false;
            }
        } else {
            if !self.init_d3d11(None) {
                return false;
            }
            let _ = self.init_duplication();
        }

        self.determine_dimensions();
        if self.src_w < 64 || self.src_h < 64 {
            return false;
        }
        if !self.create_capture_textures() {
            return false;
        }
        if self.is_window && !self.can_gdi_cursor {
            return false;
        }

        // Tier 1 & 2: Hardware H.264 MFT (Intel QuickSync / NVENC / AMF)
        let mut ok = self.try_init_hardware_pipeline();
        if !ok && self.monitor_index > 0 && self.dup.is_some() {
            // Secondary adapter lacked HW H.264 -> move D3D11 to primary GPU (QuickSync) + GDI BitBlt
            self.dup = None;
            self.gpu_rotator = None;
            self.gpu_cursor = None;
            self.staging_tex = None;
            self.xvp_in_tex = None;
            self.bgra_tex = None;
            self.clean_tex = None;
            self.dxgi_mgr = None;
            if let Some(ctx) = &self.d3d_ctx {
                unsafe {
                    ctx.ClearState();
                    ctx.Flush();
                }
            }
            self.d3d_ctx = None;
            self.d3d_dev = None;
            if self.init_d3d11(None) && self.create_capture_textures() {
                ok = self.try_init_hardware_pipeline();
            }
        }
        // Tier 3: Software H.264 MFT at 720p
        if !ok {
            ok = self.try_init_software_pipeline();
        }
        if !ok {
            return false;
        }

        let now = tick_ms();
        self.last_bitrate_adjust_tick = now;
        self.last_bounds_check_tick = now;
        true
    }

    fn init_d3d11(&mut self, adapter: Option<&IDXGIAdapter>) -> bool {
        let levels = [
            D3D_FEATURE_LEVEL_11_1,
            D3D_FEATURE_LEVEL_11_0,
            D3D_FEATURE_LEVEL_10_1,
            D3D_FEATURE_LEVEL_10_0,
        ];
        let drv_type = if adapter.is_some() {
            D3D_DRIVER_TYPE_UNKNOWN
        } else {
            D3D_DRIVER_TYPE_HARDWARE
        };

        let mut dev = None;
        let mut ctx = None;
        let mut ok = unsafe {
            D3D11CreateDevice(
                adapter,
                drv_type,
                None,
                D3D11_CREATE_DEVICE_BGRA_SUPPORT | D3D11_CREATE_DEVICE_VIDEO_SUPPORT,
                Some(&levels),
                D3D11_SDK_VERSION,
                Some(&mut dev),
                None,
                Some(&mut ctx),
            )
            .is_ok()
        };
        if !ok || dev.is_none() || ctx.is_none() {
            dev = None;
            ctx = None;
            ok = unsafe {
                D3D11CreateDevice(
                    adapter,
                    drv_type,
                    None,
                    D3D11_CREATE_DEVICE_BGRA_SUPPORT,
                    Some(&levels),
                    D3D11_SDK_VERSION,
                    Some(&mut dev),
                    None,
                    Some(&mut ctx),
                )
                .is_ok()
            };
        }
        if !ok {
            return false;
        }
        let (Some(d), Some(c)) = (dev, ctx) else {
            return false;
        };

        // Enable multithread protection for DXGI + Media Foundation GPU pipeline
        if let Ok(mt) = d.cast::<ID3D10Multithread>() {
            unsafe {
                let _ = mt.SetMultithreadProtected(true);
            }
        }

        let mut reset_token = 0u32;
        let mut mgr: Option<IMFDXGIDeviceManager> = None;
        unsafe {
            if MFCreateDXGIDeviceManager(&mut reset_token, &mut mgr).is_ok() {
                if let Some(m) = mgr {
                    if m.ResetDevice(&d, reset_token).is_ok() {
                        self.dxgi_mgr = Some(m);
                    }
                }
            }
        }

        self.d3d_dev = Some(d);
        self.d3d_ctx = Some(c);
        true
    }

    fn init_d3d11_for_secondary_monitor(&mut self, dev_name: &str) -> bool {
        let Ok(factory) = (unsafe { CreateDXGIFactory1::<IDXGIFactory1>() }) else {
            return false;
        };

        for a_idx in 0..8u32 {
            let Ok(adapter1) = (unsafe { factory.EnumAdapters1(a_idx) }) else {
                break;
            };
            let Ok(adapter) = adapter1.cast::<IDXGIAdapter>() else {
                continue;
            };

            for o_idx in 0..8u32 {
                let Ok(output) = (unsafe { adapter.EnumOutputs(o_idx) }) else {
                    break;
                };
                let Ok(output1) = output.cast::<IDXGIOutput1>() else {
                    continue;
                };
                let Ok(desc) = (unsafe { output1.GetDesc() }) else {
                    continue;
                };
                if !desc.AttachedToDesktop.as_bool() {
                    continue;
                }
                let nul = desc
                    .DeviceName
                    .iter()
                    .position(|&c| c == 0)
                    .unwrap_or(desc.DeviceName.len());
                let name = String::from_utf16_lossy(&desc.DeviceName[..nul]);
                if !name.eq_ignore_ascii_case(dev_name) {
                    continue;
                }

                let r = desc.DesktopCoordinates;
                let dw = r.right - r.left;
                let dh = r.bottom - r.top;
                self.dup_rotation = desc.Rotation;

                if !self.init_d3d11(Some(&adapter)) {
                    continue;
                }

                if let Some(d) = &self.d3d_dev {
                    // Retry once after 100 ms in case Windows DWM is finishing a Landscape <-> Portrait mode switch
                    let mut dup_res = unsafe { output1.DuplicateOutput(d) };
                    if dup_res.is_err() {
                        std::thread::sleep(std::time::Duration::from_millis(100));
                        dup_res = unsafe { output1.DuplicateOutput(d) };
                    }
                    if let Ok(dup) = dup_res {
                        let ddesc = unsafe { dup.GetDesc() };
                        if ddesc.Rotation != DXGI_MODE_ROTATION_UNSPECIFIED {
                            self.dup_rotation = ddesc.Rotation;
                        }
                        self.dup = Some(dup);
                        self.mon_left = r.left;
                        self.mon_top = r.top;
                        if dw >= 64 && dh >= 64 {
                            self.mon_w = dw;
                            self.mon_h = dh;
                        }
                        return true;
                    }
                }

                // DuplicateOutput denied on this adapter -> release & fallback to primary GPU + GDI
                self.dup = None;
                self.gpu_rotator = None;
                self.gpu_cursor = None;
                self.dxgi_mgr = None;
                self.d3d_ctx = None;
                self.d3d_dev = None;
                return false;
            }
        }
        false
    }

    fn init_duplication(&mut self) -> bool {
        if self.monitor_index > 0 {
            return self.init_duplication_secondary_on_current_device();
        }
        self.dup = None;
        let Some(dev) = &self.d3d_dev else {
            return false;
        };
        let Ok(dxgi_dev) = dev.cast::<IDXGIDevice>() else {
            return false;
        };
        let Ok(adapter) = (unsafe { dxgi_dev.GetAdapter() }) else {
            return false;
        };
        let Ok(output) = (unsafe { adapter.EnumOutputs(0) }) else {
            return false;
        };
        let Ok(output1) = output.cast::<IDXGIOutput1>() else {
            return false;
        };

        if let Ok(desc) = unsafe { output1.GetDesc() } {
            let r = desc.DesktopCoordinates;
            self.mon_left = r.left;
            self.mon_top = r.top;
            let w = r.right - r.left;
            let h = r.bottom - r.top;
            if w >= 64 && h >= 64 {
                self.mon_w = w;
                self.mon_h = h;
            }
            self.dup_rotation = desc.Rotation;
        }

        if let Ok(dup) = unsafe { output1.DuplicateOutput(dev) } {
            let ddesc = unsafe { dup.GetDesc() };
            if ddesc.Rotation != DXGI_MODE_ROTATION_UNSPECIFIED {
                self.dup_rotation = ddesc.Rotation;
            }
            self.dup = Some(dup);
            return true;
        }
        false
    }

    fn init_duplication_secondary_on_current_device(&mut self) -> bool {
        self.dup = None;
        if self.target_dev_name.is_empty() {
            return false;
        }
        let Some(dev) = &self.d3d_dev else {
            return false;
        };
        let Ok(dxgi_dev) = dev.cast::<IDXGIDevice>() else {
            return false;
        };
        let Ok(adapter) = (unsafe { dxgi_dev.GetAdapter() }) else {
            return false;
        };

        for o_idx in 0..8u32 {
            let Ok(output) = (unsafe { adapter.EnumOutputs(o_idx) }) else {
                break;
            };
            let Ok(output1) = output.cast::<IDXGIOutput1>() else {
                continue;
            };
            let Ok(desc) = (unsafe { output1.GetDesc() }) else {
                continue;
            };
            let nul = desc
                .DeviceName
                .iter()
                .position(|&c| c == 0)
                .unwrap_or(desc.DeviceName.len());
            let name = String::from_utf16_lossy(&desc.DeviceName[..nul]);
            if !name.eq_ignore_ascii_case(&self.target_dev_name) {
                continue;
            }
            let r = desc.DesktopCoordinates;
            let dw = r.right - r.left;
            let dh = r.bottom - r.top;
            self.dup_rotation = desc.Rotation;
            if let Ok(dup) = unsafe { output1.DuplicateOutput(dev) } {
                let ddesc = unsafe { dup.GetDesc() };
                if ddesc.Rotation != DXGI_MODE_ROTATION_UNSPECIFIED {
                    self.dup_rotation = ddesc.Rotation;
                }
                self.dup = Some(dup);
                self.mon_left = r.left;
                self.mon_top = r.top;
                if dw >= 64 && dh >= 64 {
                    self.mon_w = dw;
                    self.mon_h = dh;
                }
                return true;
            }
            return false;
        }
        false
    }

    fn determine_dimensions(&mut self) {
        if !self.is_window {
            if self.mon_w < 64 || self.mon_h < 64 {
                if let Some((b, _)) = display::try_get_monitor(self.monitor_index) {
                    self.mon_left = b.left;
                    self.mon_top = b.top;
                    self.mon_w = b.width;
                    self.mon_h = b.height;
                } else if self.monitor_index == 0 {
                    let b = display::primary_monitor_bounds();
                    self.mon_left = b.left;
                    self.mon_top = b.top;
                    self.mon_w = b.width;
                    self.mon_h = b.height;
                }
            }
            if self.is_crop && self.mon_w >= 128 && self.mon_h >= 128 {
                let cw = (((self.target.crop_w * self.mon_w as f64).round() as i32) & !1)
                    .clamp(128, self.mon_w & !1);
                let ch = (((self.target.crop_h * self.mon_h as f64).round() as i32) & !1)
                    .clamp(128, self.mon_h & !1);
                let cx = (((self.target.crop_x * self.mon_w as f64).round() as i32) & !1)
                    .clamp(0, (self.mon_w - cw).max(0));
                let cy = (((self.target.crop_y * self.mon_h as f64).round() as i32) & !1)
                    .clamp(0, (self.mon_h - ch).max(0));
                self.crop_x = cx;
                self.crop_y = cy;
                self.src_w = cw;
                self.src_h = ch;
                let crop_bounds = RectI {
                    left: self.mon_left + cx,
                    top: self.mon_top + cy,
                    width: cw,
                    height: ch,
                };
                self.last_reported_bounds = crop_bounds;
                if let Some(cb) = &self.on_input_bounds {
                    cb(crop_bounds);
                }
            } else {
                self.crop_x = 0;
                self.crop_y = 0;
                self.src_w = self.mon_w;
                self.src_h = self.mon_h;
                let full_bounds = RectI {
                    left: self.mon_left,
                    top: self.mon_top,
                    width: self.mon_w,
                    height: self.mon_h,
                };
                self.last_reported_bounds = full_bounds;
                if let Some(cb) = &self.on_input_bounds {
                    cb(full_bounds);
                }
            }
        }
        let port = self.src_h > self.src_w;
        let max_w = if port {
            1080
        } else if self.src_w > 1920 && self.src_h <= 1120 {
            2400
        } else {
            1920
        };
        let max_h = if port { 1920 } else { 1080 };
        let (ow, oh) = compute_output_size(self.src_w, self.src_h, max_w, max_h);
        self.out_w = ow;
        self.out_h = oh;
    }

    fn create_capture_textures(&mut self) -> bool {
        let Some(dev) = &self.d3d_dev else {
            return false;
        };
        if let Some(rot) = &mut self.gpu_rotator {
            rot.invalidate_rtv();
        }
        if let Some(cur) = &mut self.gpu_cursor {
            cur.invalidate_targets();
        }
        self.clean_tex = None;
        self.bgra_tex = None;
        self.xvp_in_tex = None;
        self.staging_tex = None;
        self.has_valid_clean = false;
        self.has_valid_bgra = false;

        let cap_w = if self.is_window {
            self.src_w
        } else {
            self.mon_w
        } as u32;
        let cap_h = if self.is_window {
            self.src_h
        } else {
            self.mon_h
        } as u32;

        unsafe {
            if !self.is_window {
                let clean_desc = D3D11_TEXTURE2D_DESC {
                    Width: cap_w,
                    Height: cap_h,
                    MipLevels: 1,
                    ArraySize: 1,
                    Format: DXGI_FORMAT_B8G8R8A8_UNORM,
                    SampleDesc: DXGI_SAMPLE_DESC {
                        Count: 1,
                        Quality: 0,
                    },
                    Usage: D3D11_USAGE_DEFAULT,
                    BindFlags: (D3D11_BIND_RENDER_TARGET.0 | D3D11_BIND_SHADER_RESOURCE.0) as u32,
                    CPUAccessFlags: 0,
                    MiscFlags: 0,
                };
                let mut tex = None;
                if dev.CreateTexture2D(&clean_desc, None, Some(&mut tex)).is_err() || tex.is_none()
                {
                    return false;
                }
                self.clean_tex = tex;
            }

            let xvp_desc = D3D11_TEXTURE2D_DESC {
                Width: self.src_w as u32,
                Height: self.src_h as u32,
                MipLevels: 1,
                ArraySize: 1,
                Format: DXGI_FORMAT_B8G8R8A8_UNORM,
                SampleDesc: DXGI_SAMPLE_DESC {
                    Count: 1,
                    Quality: 0,
                },
                Usage: D3D11_USAGE_DEFAULT,
                BindFlags: (D3D11_BIND_RENDER_TARGET.0 | D3D11_BIND_SHADER_RESOURCE.0) as u32,
                CPUAccessFlags: 0,
                MiscFlags: 0,
            };
            let mut xvp_tex = None;
            if dev.CreateTexture2D(&xvp_desc, None, Some(&mut xvp_tex)).is_err() || xvp_tex.is_none()
            {
                return false;
            }
            self.xvp_in_tex = xvp_tex;

            let mut bgra_desc = D3D11_TEXTURE2D_DESC {
                Width: cap_w,
                Height: cap_h,
                MipLevels: 1,
                ArraySize: 1,
                Format: DXGI_FORMAT_B8G8R8A8_UNORM,
                SampleDesc: DXGI_SAMPLE_DESC {
                    Count: 1,
                    Quality: 0,
                },
                Usage: D3D11_USAGE_DEFAULT,
                BindFlags: (D3D11_BIND_RENDER_TARGET.0 | D3D11_BIND_SHADER_RESOURCE.0) as u32,
                CPUAccessFlags: 0,
                MiscFlags: D3D11_RESOURCE_MISC_GDI_COMPATIBLE.0 as u32,
            };
            let mut bgra_tex = None;
            if dev
                .CreateTexture2D(&bgra_desc, None, Some(&mut bgra_tex))
                .is_ok()
                && bgra_tex.is_some()
            {
                self.bgra_tex = bgra_tex;
                self.can_gdi_cursor = true;
                return true;
            }

            bgra_desc.MiscFlags = 0;
            bgra_tex = None;
            if dev
                .CreateTexture2D(&bgra_desc, None, Some(&mut bgra_tex))
                .is_err()
                || bgra_tex.is_none()
            {
                return false;
            }
            self.bgra_tex = bgra_tex;
            self.can_gdi_cursor = false;
            true
        }
    }

    fn ensure_staging_texture(&mut self) -> bool {
        if self.staging_tex.is_some() {
            return true;
        }
        let Some(dev) = &self.d3d_dev else {
            return false;
        };
        let desc = D3D11_TEXTURE2D_DESC {
            Width: self.src_w as u32,
            Height: self.src_h as u32,
            MipLevels: 1,
            ArraySize: 1,
            Format: DXGI_FORMAT_B8G8R8A8_UNORM,
            SampleDesc: DXGI_SAMPLE_DESC {
                Count: 1,
                Quality: 0,
            },
            Usage: D3D11_USAGE_STAGING,
            BindFlags: 0,
            CPUAccessFlags: D3D11_CPU_ACCESS_READ.0 as u32,
            MiscFlags: 0,
        };
        let mut tex = None;
        let ok = unsafe { dev.CreateTexture2D(&desc, None, Some(&mut tex)).is_ok() };
        if ok && tex.is_some() {
            self.staging_tex = tex;
            true
        } else {
            false
        }
    }

    fn try_init_hardware_pipeline(&mut self) -> bool {
        let out_info = MFT_REGISTER_TYPE_INFO {
            guidMajorType: MFMediaType_Video,
            guidSubtype: MFVideoFormat_H264,
        };

        let mut pp_act: *mut Option<IMFActivate> = std::ptr::null_mut();
        let mut count = 0u32;

        let mut hr = unsafe {
            MFTEnumEx(
                MFT_CATEGORY_VIDEO_ENCODER,
                MFT_ENUM_FLAG_HARDWARE | MFT_ENUM_FLAG_ASYNCMFT | MFT_ENUM_FLAG_SORTANDFILTER,
                None,
                Some(&out_info),
                &mut pp_act,
                &mut count,
            )
        };
        if hr.is_err() || count == 0 || pp_act.is_null() {
            if !pp_act.is_null() {
                unsafe { CoTaskMemFree(Some(pp_act as *const _)) };
                pp_act = std::ptr::null_mut();
            }
            count = 0;
            hr = unsafe {
                MFTEnumEx(
                    MFT_CATEGORY_VIDEO_ENCODER,
                    MFT_ENUM_FLAG_HARDWARE | MFT_ENUM_FLAG_SORTANDFILTER,
                    None,
                    Some(&out_info),
                    &mut pp_act,
                    &mut count,
                )
            };
        }

        if hr.is_err() || count == 0 || pp_act.is_null() {
            if !pp_act.is_null() {
                unsafe { CoTaskMemFree(Some(pp_act as *const _)) };
            }
            return false;
        }

        // Take ownership of all returned IMFActivate pointers and free the COM array
        let mut activates = Vec::with_capacity(count as usize);
        unsafe {
            for i in 0..count as usize {
                if let Some(act) = std::ptr::read(pp_act.add(i)) {
                    activates.push(act);
                }
            }
            CoTaskMemFree(Some(pp_act as *const _));
        }

        let mut initialized = false;
        for act in activates {
            let Ok(mft) = (unsafe { act.ActivateObject::<IMFTransform>() }) else {
                continue;
            };
            if self.configure_encoder_mft(mft, true, 12_000_000) {
                self.enc_activate = Some(act);
                initialized = true;
                break;
            } else {
                self.release_encoder_only();
                unsafe {
                    let _ = act.ShutdownObject();
                }
            }
        }

        if !initialized {
            return false;
        }

        if self.enc_uses_gpu_input && self.dxgi_mgr.is_some() {
            if !self.try_init_gpu_video_processor() {
                self.release_xvp_only();
                self.enc_uses_gpu_input = false;
            }
        }
        if !self.enc_uses_gpu_input && !self.ensure_staging_texture() {
            self.release_encoder_only();
            return false;
        }
        true
    }

    fn try_init_software_pipeline(&mut self) -> bool {
        self.release_encoder_only();
        self.release_xvp_only();
        let port = self.src_h > self.src_w;
        let (ow, oh) = compute_output_size(
            self.src_w,
            self.src_h,
            if port { 720 } else { 1280 },
            if port { 1280 } else { 720 },
        );
        self.out_w = ow;
        self.out_h = oh;

        let Ok(mft): windows::core::Result<IMFTransform> =
            (unsafe { CoCreateInstance(&CLSID_CMSH264_ENCODER_MFT, None, CLSCTX_INPROC_SERVER) })
        else {
            return false;
        };

        if !self.configure_encoder_mft(mft, false, 3_000_000) {
            self.release_encoder_only();
            return false;
        }
        if !self.ensure_staging_texture() {
            self.release_encoder_only();
            return false;
        }
        true
    }

    fn configure_encoder_mft(&mut self, mft: IMFTransform, is_hardware: bool, bitrate: i32) -> bool {
        self.enc_is_hardware = is_hardware;
        self.enc_is_async = false;
        self.enc_uses_gpu_input = false;
        self.enc_events = None;
        self.enc_codec_api = None;
        self.need_input_count = 0;
        self.cached_sps = None;
        self.cached_pps = None;
        self.cur_bitrate = bitrate;

        unsafe {
            // 1. Unlock Async MFT & attach D3D11 Device Manager
            if let Ok(attrs) = mft.GetAttributes() {
                if attrs.GetUINT32(&MF_TRANSFORM_ASYNC).unwrap_or(0) != 0 {
                    if attrs.SetUINT32(&MF_TRANSFORM_ASYNC_UNLOCK, 1).is_err() {
                        return false;
                    }
                    self.enc_is_async = true;
                }
                if is_hardware {
                    if let Some(mgr) = &self.dxgi_mgr {
                        if attrs.GetUINT32(&MF_SA_D3D11_AWARE).unwrap_or(0) != 0
                            && mft
                                .ProcessMessage(
                                    MFT_MESSAGE_SET_D3D_MANAGER,
                                    mgr.as_raw() as usize,
                                )
                                .is_ok()
                        {
                            self.enc_uses_gpu_input = true;
                        }
                    }
                }
            }

            if self.enc_is_async {
                let Ok(evg) = mft.cast::<IMFMediaEventGenerator>() else {
                    return false;
                };
                self.enc_events = Some(evg);
            }

            // 2. Stream IDs
            self.enc_in_id = 0;
            self.enc_out_id = 0;
            let mut in_ids = [0u32; 1];
            let mut out_ids = [0u32; 1];
            if mft.GetStreamIDs(&mut in_ids, &mut out_ids).is_ok() {
                self.enc_in_id = in_ids[0];
                self.enc_out_id = out_ids[0];
            }

            // 3. ICodecAPI (Low-Latency, 0 B-Frames, LowDelayVBR/CBR, QualityVsSpeed, GOP)
            self.enc_codec_api = mft.cast::<ICodecAPI>().ok();
            self.enc_mft = Some(mft);

            if self.enc_codec_api.is_some() {
                self.set_codec_bool(&CODECAPI_AV_LOW_LATENCY_MODE, true);
                self.set_codec_u32(&CODECAPI_AV_ENC_MPV_DEFAULT_BPICTURE_COUNT, 0);
                if !self.set_codec_u32(
                    &CODECAPI_AV_ENC_COMMON_RATE_CONTROL_MODE,
                    E_AVENC_RATE_CONTROL_LOW_DELAY_VBR,
                ) {
                    self.set_codec_u32(
                        &CODECAPI_AV_ENC_COMMON_RATE_CONTROL_MODE,
                        E_AVENC_RATE_CONTROL_CBR,
                    );
                }
                self.set_codec_u32(&CODECAPI_AV_ENC_COMMON_MEAN_BITRATE, bitrate as u32);
                self.set_codec_u32(&CODECAPI_AV_ENC_COMMON_QUALITY_VS_SPEED, 50);
                self.set_codec_u32(&CODECAPI_AV_ENC_MPV_GOP_SIZE, 300);
            }

            // 4. H.264 output type (High -> Main -> Base -> auto)
            let out_ok = self.try_set_h264_output_type(E_AVENC_H264_PROFILE_HIGH, bitrate)
                || self.try_set_h264_output_type(E_AVENC_H264_PROFILE_MAIN, bitrate)
                || self.try_set_h264_output_type(E_AVENC_H264_PROFILE_BASE, bitrate)
                || self.try_set_h264_output_type(0, bitrate);
            if !out_ok {
                return false;
            }

            // 5. NV12 input type
            if !self.try_set_nv12_input_type() {
                return false;
            }

            // 6. Re-apply ICodecAPI settings after media types are set
            if self.enc_codec_api.is_some() {
                self.set_codec_bool(&CODECAPI_AV_LOW_LATENCY_MODE, true);
                self.set_codec_u32(&CODECAPI_AV_ENC_MPV_DEFAULT_BPICTURE_COUNT, 0);
                self.set_codec_u32(&CODECAPI_AV_ENC_COMMON_MEAN_BITRATE, bitrate as u32);
                self.set_codec_u32(&CODECAPI_AV_ENC_COMMON_QUALITY_VS_SPEED, 50);
                self.set_codec_u32(&CODECAPI_AV_ENC_MPV_GOP_SIZE, 300);
            }

            // 7. Refresh output stream info & extract initial SPS/PPS
            self.refresh_encoder_output_info();
            self.extract_sequence_header_from_mft();

            // 8. Begin streaming
            if let Some(m) = &self.enc_mft {
                if let Err(e) = m.ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0) {
                    if e.code() != E_NOTIMPL {
                        return false;
                    }
                }
                if let Err(e) = m.ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0) {
                    if e.code() != E_NOTIMPL {
                        return false;
                    }
                }
            }
            true
        }
    }

    fn try_set_h264_output_type(&self, profile: u32, bitrate: i32) -> bool {
        let Some(mft) = &self.enc_mft else {
            return false;
        };
        unsafe {
            let Ok(mt) = MFCreateMediaType() else {
                return false;
            };
            let _ = mt.SetGUID(&MF_MT_MAJOR_TYPE, &MFMediaType_Video);
            let _ = mt.SetGUID(&MF_MT_SUBTYPE, &MFVideoFormat_H264);
            let _ = mt.SetUINT32(&MF_MT_AVG_BITRATE, bitrate as u32);
            let _ = mt.SetUINT32(&MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive.0 as u32);
            let _ = mt.SetUINT64(
                &MF_MT_FRAME_SIZE,
                pack_u64(self.out_w as u32, self.out_h as u32),
            );
            let _ = mt.SetUINT64(&MF_MT_FRAME_RATE, pack_u64(60, 1));
            let _ = mt.SetUINT64(&MF_MT_PIXEL_ASPECT_RATIO, pack_u64(1, 1));
            if profile != 0 {
                let _ = mt.SetUINT32(&MF_MT_MPEG2_PROFILE, profile);
            }
            mft.SetOutputType(self.enc_out_id, &mt, 0).is_ok()
        }
    }

    fn try_set_nv12_input_type(&self) -> bool {
        let Some(mft) = &self.enc_mft else {
            return false;
        };
        unsafe {
            if let Ok(mt) = MFCreateMediaType() {
                let _ = mt.SetGUID(&MF_MT_MAJOR_TYPE, &MFMediaType_Video);
                let _ = mt.SetGUID(&MF_MT_SUBTYPE, &MFVideoFormat_NV12);
                let _ = mt.SetUINT32(&MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive.0 as u32);
                let _ = mt.SetUINT64(
                    &MF_MT_FRAME_SIZE,
                    pack_u64(self.out_w as u32, self.out_h as u32),
                );
                let _ = mt.SetUINT64(&MF_MT_FRAME_RATE, pack_u64(60, 1));
                let _ = mt.SetUINT64(&MF_MT_PIXEL_ASPECT_RATIO, pack_u64(1, 1));
                let _ = mt.SetUINT32(&MF_MT_ALL_SAMPLES_INDEPENDENT, 1);
                if !self.enc_uses_gpu_input {
                    let _ = mt.SetUINT32(&MF_MT_DEFAULT_STRIDE, self.out_w as u32);
                }
                if mft.SetInputType(self.enc_in_id, &mt, 0).is_ok() {
                    return true;
                }
            }

            // Fallback: modify driver's template input available type
            for idx in 0..16u32 {
                let Ok(avail) = mft.GetInputAvailableType(self.enc_in_id, idx) else {
                    break;
                };
                if avail.GetGUID(&MF_MT_SUBTYPE).ok() == Some(MFVideoFormat_NV12) {
                    let _ = avail.SetUINT64(
                        &MF_MT_FRAME_SIZE,
                        pack_u64(self.out_w as u32, self.out_h as u32),
                    );
                    let _ = avail.SetUINT64(&MF_MT_FRAME_RATE, pack_u64(60, 1));
                    let _ = avail.SetUINT32(
                        &MF_MT_INTERLACE_MODE,
                        MFVideoInterlace_Progressive.0 as u32,
                    );
                    if mft.SetInputType(self.enc_in_id, &avail, 0).is_ok() {
                        return true;
                    }
                }
            }
            false
        }
    }

    fn try_init_gpu_video_processor(&mut self) -> bool {
        self.release_xvp_only();
        let (Some(dev), Some(mgr)) = (&self.d3d_dev, &self.dxgi_mgr) else {
            return false;
        };

        unsafe {
            let Ok(xvp): windows::core::Result<IMFTransform> =
                CoCreateInstance(&CLSID_VIDEO_PROCESSOR_MFT, None, CLSCTX_INPROC_SERVER)
            else {
                return false;
            };

            if let Ok(attrs) = xvp.GetAttributes() {
                let _ = attrs.SetUINT32(&MF_XVP_DISABLE_FRC, 1);
            }
            if xvp
                .ProcessMessage(MFT_MESSAGE_SET_D3D_MANAGER, mgr.as_raw() as usize)
                .is_err()
            {
                return false;
            }

            // RGB32 (XRGB, ignores alpha=0!) FIRST to prevent black screen on DXGI/GDI/MttVDD surfaces
            let Ok(in_mt) = MFCreateMediaType() else {
                return false;
            };
            let _ = in_mt.SetGUID(&MF_MT_MAJOR_TYPE, &MFMediaType_Video);
            let _ = in_mt.SetGUID(&MF_MT_SUBTYPE, &MFVideoFormat_RGB32);
            let _ = in_mt.SetUINT32(&MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive.0 as u32);
            let _ = in_mt.SetUINT64(
                &MF_MT_FRAME_SIZE,
                pack_u64(self.src_w as u32, self.src_h as u32),
            );
            let _ = in_mt.SetUINT64(&MF_MT_FRAME_RATE, pack_u64(60, 1));
            let _ = in_mt.SetUINT64(&MF_MT_PIXEL_ASPECT_RATIO, pack_u64(1, 1));
            let _ = in_mt.SetUINT32(&MF_MT_ALL_SAMPLES_INDEPENDENT, 1);
            if xvp.SetInputType(0, &in_mt, 0).is_err() {
                let _ = in_mt.SetGUID(&MF_MT_SUBTYPE, &MFVideoFormat_ARGB32);
                if xvp.SetInputType(0, &in_mt, 0).is_err() {
                    return false;
                }
            }

            let Ok(out_mt) = MFCreateMediaType() else {
                return false;
            };
            let _ = out_mt.SetGUID(&MF_MT_MAJOR_TYPE, &MFMediaType_Video);
            let _ = out_mt.SetGUID(&MF_MT_SUBTYPE, &MFVideoFormat_NV12);
            let _ = out_mt.SetUINT32(&MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive.0 as u32);
            let _ = out_mt.SetUINT64(
                &MF_MT_FRAME_SIZE,
                pack_u64(self.out_w as u32, self.out_h as u32),
            );
            let _ = out_mt.SetUINT64(&MF_MT_FRAME_RATE, pack_u64(60, 1));
            let _ = out_mt.SetUINT64(&MF_MT_PIXEL_ASPECT_RATIO, pack_u64(1, 1));
            let _ = out_mt.SetUINT32(&MF_MT_ALL_SAMPLES_INDEPENDENT, 1);
            if xvp.SetOutputType(0, &out_mt, 0).is_err() {
                return false;
            }

            if let Ok(osi) = xvp.GetOutputStreamInfo(0) {
                self.xvp_provides_samples = (osi.dwFlags
                    & ((MFT_OUTPUT_STREAM_PROVIDES_SAMPLES.0
                        | MFT_OUTPUT_STREAM_CAN_PROVIDE_SAMPLES.0) as u32))
                    != 0;
            } else {
                self.xvp_provides_samples = false;
            }

            if !self.xvp_provides_samples {
                let nv_desc = D3D11_TEXTURE2D_DESC {
                    Width: self.out_w as u32,
                    Height: self.out_h as u32,
                    MipLevels: 1,
                    ArraySize: 1,
                    Format: DXGI_FORMAT_NV12,
                    SampleDesc: DXGI_SAMPLE_DESC {
                        Count: 1,
                        Quality: 0,
                    },
                    Usage: D3D11_USAGE_DEFAULT,
                    BindFlags: 0,
                    CPUAccessFlags: 0,
                    MiscFlags: 0,
                };
                let mut nv_tex = None;
                if dev.CreateTexture2D(&nv_desc, None, Some(&mut nv_tex)).is_err()
                    || nv_tex.is_none()
                {
                    return false;
                }
                self.xvp_nv12_tex = nv_tex;
            }

            let _ = xvp.ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0);
            let _ = xvp.ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0);

            // Pre-create reusable input IMFSample + DXGISurfaceBuffer for xvp_in_tex
            if let Some(in_tex) = &self.xvp_in_tex {
                if let Ok(buf) = MFCreateDXGISurfaceBuffer(&ID3D11Texture2D::IID, in_tex, 0, false) {
                    if let Ok(b2d) = buf.cast::<IMF2DBuffer>() {
                        if let Ok(len) = b2d.GetContiguousLength() {
                            let _ = buf.SetCurrentLength(len);
                        }
                    }
                    if let Ok(samp) = MFCreateSample() {
                        if samp.AddBuffer(&buf).is_ok() {
                            self.xvp_in_buf = Some(buf);
                            self.xvp_in_sample = Some(samp);
                        }
                    }
                }
            }

            self.xvp_mft = Some(xvp);
            true
        }
    }

    fn refresh_encoder_output_info(&mut self) {
        if let Some(mft) = &self.enc_mft {
            if let Ok(osi) = unsafe { mft.GetOutputStreamInfo(self.enc_out_id) } {
                self.enc_provides_samples = (osi.dwFlags
                    & ((MFT_OUTPUT_STREAM_PROVIDES_SAMPLES.0
                        | MFT_OUTPUT_STREAM_CAN_PROVIDE_SAMPLES.0) as u32))
                    != 0;
                self.enc_out_buf_size = osi.cbSize.max(512 * 1024);
                return;
            }
        }
        self.enc_provides_samples = false;
        self.enc_out_buf_size = 512 * 1024;
    }

    fn extract_sequence_header_from_mft(&mut self) {
        let Some(mft) = &self.enc_mft else {
            return;
        };
        unsafe {
            let Ok(mt) = mft.GetOutputCurrentType(self.enc_out_id) else {
                return;
            };
            let Ok(sz) = mt.GetBlobSize(&MF_MT_MPEG_SEQUENCE_HEADER) else {
                return;
            };
            if sz > 4 && sz < 4096 {
                let mut blob = vec![0u8; sz as usize];
                let mut got = 0u32;
                if mt
                    .GetBlob(&MF_MT_MPEG_SEQUENCE_HEADER, &mut blob, Some(&mut got))
                    .is_ok()
                    && got > 4
                {
                    let _ = self.scan_and_cache_sps_pps(&blob[..got as usize]);
                }
            }
        }
    }

    fn set_codec_bool(&self, api: &GUID, val: bool) -> bool {
        let Some(c) = &self.enc_codec_api else {
            return false;
        };
        let v = VARIANT::from(val);
        unsafe { c.SetValue(api, &v).is_ok() }
    }

    fn set_codec_u32(&self, api: &GUID, val: u32) -> bool {
        let Some(c) = &self.enc_codec_api else {
            return false;
        };
        let v = VARIANT::from(val);
        unsafe { c.SetValue(api, &v).is_ok() }
    }

    pub fn adjust_bitrate(&mut self, rtt_ms: i64) {
        if self.enc_codec_api.is_none() || rtt_ms <= 0 {
            return;
        }
        let now = tick_ms();
        if now - self.last_bitrate_adjust_tick < 2200 {
            return;
        }
        let target = if self.enc_is_hardware {
            if rtt_ms < 22 {
                16_000_000
            } else if rtt_ms < 45 {
                11_000_000
            } else if rtt_ms < 85 {
                7_000_000
            } else {
                4_000_000
            }
        } else if rtt_ms < 25 {
            5_000_000
        } else if rtt_ms < 65 {
            3_200_000
        } else {
            2_000_000
        };
        if target == self.cur_bitrate {
            return;
        }
        self.last_bitrate_adjust_tick = now;
        if self.set_codec_u32(&CODECAPI_AV_ENC_COMMON_MEAN_BITRATE, target as u32) {
            self.cur_bitrate = target;
        }
    }

    pub fn capture_and_encode<F>(
        &mut self,
        force_idr: bool,
        wait_timeout_ms: u32,
        earliest_emit: Option<Instant>,
        mut on_frame: F,
    ) -> (bool, bool, bool)
    where
        F: FnMut(EncodedFrame),
    {
        // Returns (got_frame, fatal_encoder_error, need_rebuild)
        if self.d3d_ctx.is_none()
            || self.bgra_tex.is_none()
            || (!self.is_window && self.clean_tex.is_none())
            || self.enc_mft.is_none()
        {
            return (false, true, false);
        }

        let dirty = if self.is_window {
            self.capture_window_to_bgra_tex(force_idr)
        } else {
            self.capture_frame_to_bgra_tex(wait_timeout_ms, earliest_emit, force_idr)
        };
        if self.window_closed {
            return (false, false, false);
        }
        if self.resolution_changed {
            return (false, false, true);
        }
        if !dirty && !force_idr {
            return (false, false, false);
        }

        if self.is_window {
            if !self.has_valid_bgra {
                return (false, false, false);
            }
        } else {
            if !self.has_valid_clean {
                return (false, false, false);
            }
            if !self.has_valid_bgra {
                self.copy_clean_to_bgra_with_cursor();
            }
        }

        if force_idr {
            self.set_codec_u32(&CODECAPI_AV_ENC_VIDEO_FORCE_KEY_FRAME, 1);
        }

        match self.encode_current_bgra(force_idr, &mut on_frame) {
            Ok(emitted) => {
                if emitted > 0 {
                    self.consec_enc_errors = 0;
                }
                (emitted > 0, false, false)
            }
            Err(()) => {
                self.consec_enc_errors += 1;
                (false, self.consec_enc_errors >= 5, false)
            }
        }
    }

    fn capture_frame_to_bgra_tex(
        &mut self,
        wait_timeout_ms: u32,
        earliest_emit: Option<Instant>,
        force_idr: bool,
    ) -> bool {
        let now = tick_ms();
        if self.monitor_index > 0 && now - self.last_bounds_check_tick >= 400 {
            self.last_bounds_check_tick = now;
            match display::try_get_monitor(self.monitor_index) {
                Some((mb, dn))
                    if mb.left == self.mon_left
                        && mb.top == self.mon_top
                        && mb.width == self.mon_w
                        && mb.height == self.mon_h
                        && dn.eq_ignore_ascii_case(&self.target_dev_name) => {}
                _ => {
                    self.resolution_changed = true;
                    return false;
                }
            }
        }

        if self.dup.is_none() && !self.gpu_rotator_failed && now - self.last_dup_retry_tick >= 350 {
            self.last_dup_retry_tick = now;
            let (pw, ph) = (self.mon_w, self.mon_h);
            if self.init_duplication() && (self.mon_w != pw || self.mon_h != ph) {
                self.resolution_changed = true;
                return false;
            }
        }

        let mut desktop_changed = false;
        let mut drop_dup = false;

        if let Some(dup) = self.dup.clone() {
            let clamped_wait = wait_timeout_ms.clamp(1, 33);
            let mut loop_deadline = Instant::now() + Duration::from_millis(clamped_wait as u64);
            if let Some(min_at) = earliest_emit {
                if min_at > loop_deadline && !force_idr {
                    loop_deadline = min_at;
                }
            }

            for _iter in 0..12 {
                let now_i = Instant::now();
                let past_min_now = force_idr
                    || earliest_emit.map(|t| now_i >= t).unwrap_or(true);
                let rem_ms = if force_idr || (desktop_changed && past_min_now) {
                    0
                } else {
                    loop_deadline
                        .saturating_duration_since(now_i)
                        .as_millis()
                        .clamp(1, clamped_wait as u128) as u32
                };

                let mut info = DXGI_OUTDUPL_FRAME_INFO::default();
                let mut desktop_res = None;
                let res = unsafe { dup.AcquireNextFrame(rem_ms, &mut info, &mut desktop_res) };
                match res {
                    Ok(()) => {
                        if let Some(dres) = desktop_res {
                            let has_update =
                                info.AccumulatedFrames > 0 || info.LastPresentTime != 0;
                            if has_update {
                                if let Ok(src_tex) = dres.cast::<ID3D11Texture2D>() {
                                    let mut td = D3D11_TEXTURE2D_DESC::default();
                                    unsafe { src_tex.GetDesc(&mut td) };
                                    let tw = td.Width as i32;
                                    let th = td.Height as i32;

                                    if tw == self.mon_w
                                        && th == self.mon_h
                                        && self.dup_rotation != DXGI_MODE_ROTATION_ROTATE180
                                    {
                                        // Direct zero-overhead VRAM copy (Landscape or pre-rotated IddCx)
                                        if let (Some(ctx), Some(clean)) =
                                            (&self.d3d_ctx, &self.clean_tex)
                                        {
                                            if let (Ok(dst_r), Ok(src_r)) = (
                                                clean.cast::<ID3D11Resource>(),
                                                src_tex.cast::<ID3D11Resource>(),
                                            ) {
                                                unsafe { ctx.CopyResource(&dst_r, &src_r) };
                                                self.has_valid_clean = true;
                                                desktop_changed = true;
                                            }
                                        }
                                    } else if (tw == self.mon_h && th == self.mon_w)
                                        || (tw == self.mon_w
                                            && th == self.mon_h
                                            && self.dup_rotation == DXGI_MODE_ROTATION_ROTATE180)
                                    {
                                        // Portrait / rotated DXGI surface -> zero-copy 0.08ms D3D11 GPU shader rotation!
                                        let eff_rot = if tw == self.mon_w && th == self.mon_h {
                                            DXGI_MODE_ROTATION_ROTATE180
                                        } else if self.dup_rotation == DXGI_MODE_ROTATION_ROTATE270
                                        {
                                            DXGI_MODE_ROTATION_ROTATE270
                                        } else {
                                            DXGI_MODE_ROTATION_ROTATE90
                                        };
                                        if self.rotate_desktop_to_clean(&src_tex, eff_rot) {
                                            self.has_valid_clean = true;
                                            desktop_changed = true;
                                        } else {
                                            self.gpu_rotator_failed = true;
                                            drop_dup = true;
                                        }
                                    } else {
                                        self.resolution_changed = true;
                                    }
                                }
                            }
                        }
                        unsafe {
                            let _ = dup.ReleaseFrame();
                        }
                        if drop_dup || self.resolution_changed {
                            break;
                        }

                        // Pace 125-1000Hz hardware-cursor events & >60Hz presents cleanly to exact 60.00 Hz!
                        let now_after = Instant::now();
                        let past_min = force_idr
                            || earliest_emit.map(|t| now_after >= t).unwrap_or(true);
                        if past_min {
                            if desktop_changed || self.peek_cursor_changed() {
                                break;
                            }
                            if now_after >= loop_deadline {
                                break;
                            }
                            // Spurious pointer event with no visible change on this monitor: tiny backoff
                            self.wait_short_100ns(15_000);
                        } else if let Some(min_at) = earliest_emit {
                            let gap_us = min_at
                                .saturating_duration_since(now_after)
                                .as_micros()
                                .min(1_500) as i64;
                            if gap_us >= 200 {
                                self.wait_short_100ns(gap_us * 10);
                            }
                        }
                    }
                    Err(e) => {
                        let c = e.code();
                        if c == DXGI_ERROR_WAIT_TIMEOUT {
                            let now_after = Instant::now();
                            if desktop_changed
                                || force_idr
                                || now_after >= loop_deadline
                                || earliest_emit.map(|t| now_after >= t).unwrap_or(true)
                            {
                                break;
                            }
                            if let Some(min_at) = earliest_emit {
                                let gap_us = min_at
                                    .saturating_duration_since(now_after)
                                    .as_micros()
                                    .min(2_000) as i64;
                                if gap_us >= 200 {
                                    self.wait_short_100ns(gap_us * 10);
                                }
                            }
                        } else if c == DXGI_ERROR_ACCESS_LOST
                            || c == E_ACCESSDENIED
                            || c == DXGI_ERROR_INVALID_CALL
                        {
                            drop_dup = true;
                            break;
                        } else {
                            break;
                        }
                    }
                }
            }
        }
        if drop_dup {
            self.dup = None;
            self.last_dup_retry_tick = now;
        }
        if self.resolution_changed {
            return false;
        }

        if self.dup.is_none() || !self.has_valid_clean {
            if self.capture_gdi_to_clean_and_bgra(force_idr || !self.has_valid_clean) {
                self.has_valid_clean = true;
                self.has_valid_bgra = true;
                self.check_cursor_moved();
                return true;
            }
            return false;
        }

        let cursor_moved = self.check_cursor_moved();
        if !desktop_changed && !cursor_moved && self.has_valid_bgra {
            return false;
        }

        self.copy_clean_to_bgra_with_cursor();
        true
    }

    fn rotate_desktop_to_clean(
        &mut self,
        src_tex: &ID3D11Texture2D,
        rot: DXGI_MODE_ROTATION,
    ) -> bool {
        let (Some(dev), Some(ctx), Some(clean)) =
            (self.d3d_dev.clone(), self.d3d_ctx.clone(), self.clean_tex.clone())
        else {
            return false;
        };
        if self.gpu_rotator.is_none() {
            let Some(r) = GpuRotator::new(&dev) else {
                return false;
            };
            self.gpu_rotator = Some(r);
        }
        if let Some(rotator) = &mut self.gpu_rotator {
            rotator.rotate(
                &dev,
                &ctx,
                src_tex,
                &clean,
                self.mon_w as u32,
                self.mon_h as u32,
                rot,
            )
        } else {
            false
        }
    }

    fn copy_clean_to_bgra_with_cursor(&mut self) {
        if let (Some(ctx), Some(bgra), Some(clean)) =
            (&self.d3d_ctx, &self.bgra_tex, &self.clean_tex)
        {
            if let (Ok(dst), Ok(src)) =
                (bgra.cast::<ID3D11Resource>(), clean.cast::<ID3D11Resource>())
            {
                unsafe { ctx.CopyResource(&dst, &src) };
                self.has_valid_bgra = true;
            }
        }

        // Fast user32 check first: if cursor is hidden or on another monitor, ZERO extra GPU work!
        let mut ci = CURSORINFO {
            cbSize: std::mem::size_of::<CURSORINFO>() as u32,
            ..Default::default()
        };
        let vis = unsafe { GetCursorInfo(&mut ci).is_ok() }
            && (ci.flags.0 & CURSOR_SHOWING.0) != 0
            && !ci.hCursor.is_invalid();
        if !vis || !self.is_point_inside_monitor(ci.ptScreenPos.x, ci.ptScreenPos.y) {
            return;
        }

        // Primary path: zero-stall pure D3D11 GPU cursor overlay (0.01ms, ZERO IDXGISurface1::GetDC sync!)
        if !self.gpu_cursor_failed {
            if let (Some(dev), Some(ctx), Some(clean), Some(bgra)) = (
                self.d3d_dev.clone(),
                self.d3d_ctx.clone(),
                self.clean_tex.clone(),
                self.bgra_tex.clone(),
            ) {
                if self.gpu_cursor.is_none() {
                    if let Some(ov) = GpuCursorOverlay::new(&dev) {
                        self.gpu_cursor = Some(ov);
                    } else {
                        self.gpu_cursor_failed = true;
                    }
                }
                if let Some(ov) = &mut self.gpu_cursor {
                    let rx = ci.ptScreenPos.x - self.mon_left;
                    let ry = ci.ptScreenPos.y - self.mon_top;
                    if ov.draw(
                        &dev,
                        &ctx,
                        &clean,
                        &bgra,
                        self.mon_w,
                        self.mon_h,
                        ci.hCursor,
                        rx,
                        ry,
                    ) {
                        return;
                    }
                }
            }
        }

        // Fallback: GDI cursor draw if shader compilation unavailable
        if self.can_gdi_cursor {
            self.draw_cursor_on_bgra_tex();
        }
    }

    fn is_point_inside_monitor(&self, x: i32, y: i32) -> bool {
        let rx = x - self.mon_left;
        let ry = y - self.mon_top;
        rx >= -64 && ry >= -64 && rx < self.mon_w + 64 && ry < self.mon_h + 64
    }

    fn peek_cursor_changed(&self) -> bool {
        let mut ci = CURSORINFO {
            cbSize: std::mem::size_of::<CURSORINFO>() as u32,
            ..Default::default()
        };
        let vis = unsafe { GetCursorInfo(&mut ci).is_ok() }
            && (ci.flags.0 & CURSOR_SHOWING.0) != 0
            && !ci.hCursor.is_invalid();
        let cx = if vis { ci.ptScreenPos.x } else { i32::MIN };
        let cy = if vis { ci.ptScreenPos.y } else { i32::MIN };
        let ch = if vis { ci.hCursor.0 as isize } else { 0 };
        let in_mon = vis && self.is_point_inside_monitor(cx, cy);
        if !in_mon && !self.last_cur_in_mon {
            return false;
        }
        in_mon != self.last_cur_in_mon
            || vis != self.last_cur_vis
            || cx != self.last_cur_x
            || cy != self.last_cur_y
            || ch != self.last_cur_handle
            || (in_mon
                && self
                    .gpu_cursor
                    .as_ref()
                    .map(|g| g.animated_due(ch, tick_ms()))
                    .unwrap_or(false))
    }

    fn check_cursor_moved(&mut self) -> bool {
        let mut ci = CURSORINFO {
            cbSize: std::mem::size_of::<CURSORINFO>() as u32,
            ..Default::default()
        };
        let vis = unsafe { GetCursorInfo(&mut ci).is_ok() }
            && (ci.flags.0 & CURSOR_SHOWING.0) != 0
            && !ci.hCursor.is_invalid();
        let cx = if vis { ci.ptScreenPos.x } else { i32::MIN };
        let cy = if vis { ci.ptScreenPos.y } else { i32::MIN };
        let ch = if vis { ci.hCursor.0 as isize } else { 0 };
        let in_mon = vis && self.is_point_inside_monitor(cx, cy);

        // If cursor stays outside this monitor (e.g. moving on laptop Monitor #1 while streaming Monitor #2),
        // avoid pointless 60 FPS re-encodes!
        if !in_mon && !self.last_cur_in_mon {
            self.last_cur_vis = vis;
            self.last_cur_x = cx;
            self.last_cur_y = cy;
            self.last_cur_handle = ch;
            return false;
        }
        let ani_due = in_mon
            && self
                .gpu_cursor
                .as_ref()
                .map(|g| g.animated_due(ch, tick_ms()))
                .unwrap_or(false);
        if in_mon != self.last_cur_in_mon
            || vis != self.last_cur_vis
            || cx != self.last_cur_x
            || cy != self.last_cur_y
            || ch != self.last_cur_handle
            || ani_due
        {
            self.last_cur_in_mon = in_mon;
            self.last_cur_vis = vis;
            self.last_cur_x = cx;
            self.last_cur_y = cy;
            self.last_cur_handle = ch;
            return true;
        }
        false
    }

    fn draw_cursor_on_bgra_tex(&self) {
        // Fast user32 check BEFORE IDXGISurface1::GetDC so we skip GPU-GDI sync completely
        // whenever the cursor is hidden or on another monitor!
        let mut ci = CURSORINFO {
            cbSize: std::mem::size_of::<CURSORINFO>() as u32,
            ..Default::default()
        };
        let vis = unsafe { GetCursorInfo(&mut ci).is_ok() }
            && (ci.flags.0 & CURSOR_SHOWING.0) != 0
            && !ci.hCursor.is_invalid();
        if !vis || !self.is_point_inside_monitor(ci.ptScreenPos.x, ci.ptScreenPos.y) {
            return;
        }

        let Some(bgra) = &self.bgra_tex else {
            return;
        };
        let Ok(surf) = bgra.cast::<IDXGISurface1>() else {
            return;
        };
        unsafe {
            if let Ok(hdc) = surf.GetDC(false) {
                if !hdc.is_invalid() {
                    let _ = draw_cursor(hdc, self.mon_left, self.mon_top);
                    let _ = surf.ReleaseDC(None);
                }
            }
        }
    }

    fn capture_gdi_to_clean_and_bgra(&mut self, force_capture: bool) -> bool {
        if self.d3d_ctx.is_none() || self.bgra_tex.is_none() || self.clean_tex.is_none() {
            return false;
        }
        let now = tick_ms();
        let min_gap = if now - self.last_gdi_change_tick < 1200 {
            15
        } else {
            30
        };
        if !force_capture && self.has_valid_bgra && now - self.last_gdi_poll_tick < min_gap {
            return false;
        }
        self.last_gdi_poll_tick = now;

        unsafe {
            let scr_dc = GetDC(HWND::default());
            if scr_dc.is_invalid() {
                return false;
            }
            let ok = if self.gdi_dib.ensure(scr_dc, self.mon_w, self.mon_h) {
                BitBlt(
                    self.gdi_dib.mem_dc,
                    0,
                    0,
                    self.mon_w,
                    self.mon_h,
                    scr_dc,
                    self.mon_left,
                    self.mon_top,
                    SRCCOPY,
                )
                .is_ok()
            } else {
                false
            };
            ReleaseDC(HWND::default(), scr_dc);
            if !ok || self.gdi_dib.bits_ptr.is_null() {
                return false;
            }

            let cur_hash =
                get_cursor_hash_inside(self.mon_left, self.mon_top, self.mon_w, self.mon_h);
            let pix_hash = simd::compute_sparse_hash_rect(
                self.gdi_dib.bits_ptr,
                self.mon_w as usize,
                self.mon_h as usize,
                0,
                0,
                self.mon_w as usize,
                self.mon_h as usize,
            ) ^ cur_hash.wrapping_mul(1099511628211);

            if !force_capture && self.has_valid_bgra && pix_hash == self.last_gdi_hash {
                return false;
            }
            self.last_gdi_hash = pix_hash;
            self.last_gdi_change_tick = now;

            // Upload directly into clean_tex via UpdateSubresource (zero surf.GetDC upload stall!)
            if let (Some(ctx), Some(clean)) = (&self.d3d_ctx, &self.clean_tex) {
                if let Ok(c_res) = clean.cast::<ID3D11Resource>() {
                    ctx.UpdateSubresource(
                        &c_res,
                        0,
                        None,
                        self.gdi_dib.bits_ptr as *const c_void,
                        (self.mon_w * 4) as u32,
                        0,
                    );
                } else {
                    return false;
                }
            }
            self.copy_clean_to_bgra_with_cursor();
            true
        }
    }

    fn capture_window_to_bgra_tex(&mut self, force_idr: bool) -> bool {
        if self.d3d_ctx.is_none() || self.bgra_tex.is_none() || !self.can_gdi_cursor {
            return false;
        }
        let Some((wr, vr, is_min)) = try_get_window_capture_rects(self.target_hwnd) else {
            self.window_closed = true;
            return false;
        };
        if is_min != self.last_win_minimized {
            self.last_win_minimized = is_min;
            if let Some(cb) = &self.on_minimized {
                cb(is_min);
            }
        }
        if is_min {
            return false;
        }

        let now = tick_ms();
        if vr != self.last_reported_bounds {
            self.last_reported_bounds = vr;
            if let Some(cb) = &self.on_input_bounds {
                cb(vr);
            }
        }

        if (vr.width - self.win_vis_w).abs() >= 4 || (vr.height - self.win_vis_h).abs() >= 4 {
            if self.pending_resize_since == 0 {
                self.pending_resize_since = now;
            } else if now - self.pending_resize_since >= 320 {
                self.resolution_changed = true;
                return false;
            }
        } else {
            self.pending_resize_since = 0;
        }

        let min_gap = if now - self.last_win_change_tick < 1200 {
            15
        } else {
            35
        };
        if !force_idr && self.has_valid_bgra && now - self.last_win_poll_tick < min_gap {
            return false;
        }
        self.last_win_poll_tick = now;

        unsafe {
            let scr_dc = GetDC(HWND::default());
            if scr_dc.is_invalid() {
                return false;
            }
            let pw_ok = if self.win_dib.ensure(scr_dc, wr.width, wr.height) {
                let mut ok =
                    PrintWindow(self.target_hwnd, self.win_dib.mem_dc, PW_RENDERFULLCONTENT) != 0;
                if !ok {
                    ok = PrintWindow(self.target_hwnd, self.win_dib.mem_dc, 0) != 0;
                }
                ok
            } else {
                false
            };
            ReleaseDC(HWND::default(), scr_dc);
            if !pw_ok || self.win_dib.bits_ptr.is_null() {
                return false;
            }

            let off_x = (vr.left - wr.left).clamp(0, (wr.width - 1).max(0));
            let off_y = (vr.top - wr.top).clamp(0, (wr.height - 1).max(0));
            let copy_w = self.src_w.min(vr.width.min(wr.width - off_x));
            let copy_h = self.src_h.min(vr.height.min(wr.height - off_y));
            if copy_w < 8 || copy_h < 8 {
                return false;
            }

            let cur_hash = get_cursor_hash_inside(vr.left, vr.top, copy_w, copy_h);
            let pix_hash = simd::compute_sparse_hash_rect(
                self.win_dib.bits_ptr,
                wr.width as usize,
                wr.height as usize,
                off_x as usize,
                off_y as usize,
                copy_w as usize,
                copy_h as usize,
            ) ^ cur_hash.wrapping_mul(1099511628211);

            if !force_idr && self.has_valid_bgra && pix_hash == self.last_win_hash {
                return false;
            }
            self.last_win_hash = pix_hash;
            self.last_win_change_tick = now;

            let bgra = self.bgra_tex.as_ref().unwrap();
            if copy_w == self.src_w && copy_h == self.src_h {
                // Fast zero-GetDC GPU upload via UpdateSubresource directly from top-down DIB memory
                if let (Some(ctx), Ok(bgra_res)) = (&self.d3d_ctx, bgra.cast::<ID3D11Resource>()) {
                    let src_ptr = self
                        .win_dib
                        .bits_ptr
                        .add((off_y as usize) * (wr.width as usize) + (off_x as usize))
                        as *const c_void;
                    ctx.UpdateSubresource(
                        &bgra_res,
                        0,
                        None,
                        src_ptr,
                        (wr.width * 4) as u32,
                        0,
                    );
                    if cur_hash != 0 {
                        if let Ok(surf) = bgra.cast::<IDXGISurface1>() {
                            if let Ok(dst_dc) = surf.GetDC(false) {
                                if !dst_dc.is_invalid() {
                                    let _ = draw_cursor_if_inside(dst_dc, vr.left, vr.top, copy_w, copy_h);
                                }
                                let _ = surf.ReleaseDC(None);
                            }
                        }
                    }
                    self.has_valid_bgra = true;
                    return true;
                }
            }

            let Ok(surf) = bgra.cast::<IDXGISurface1>() else {
                return false;
            };
            let Ok(dst_dc) = surf.GetDC(true) else {
                return false;
            };
            if !dst_dc.is_invalid() {
                if copy_w < self.src_w || copy_h < self.src_h {
                    let _ = BitBlt(
                        dst_dc,
                        0,
                        0,
                        self.src_w,
                        self.src_h,
                        HDC::default(),
                        0,
                        0,
                        BLACKNESS,
                    );
                }
                let _ = BitBlt(
                    dst_dc,
                    0,
                    0,
                    copy_w,
                    copy_h,
                    self.win_dib.mem_dc,
                    off_x,
                    off_y,
                    SRCCOPY,
                );
                if cur_hash != 0 {
                    let _ = draw_cursor_if_inside(dst_dc, vr.left, vr.top, copy_w, copy_h);
                }
                let _ = surf.ReleaseDC(None);
                self.has_valid_bgra = true;
                return true;
            }
            let _ = surf.ReleaseDC(None);
            false
        }
    }

    fn copy_bgra_to_target_tex(&self, dst_tex: &ID3D11Texture2D) {
        let (Some(ctx), Some(bgra)) = (&self.d3d_ctx, &self.bgra_tex) else {
            return;
        };
        let (Ok(dst), Ok(src)) = (dst_tex.cast::<ID3D11Resource>(), bgra.cast::<ID3D11Resource>())
        else {
            return;
        };
        unsafe {
            if self.is_crop {
                let bx = D3D11_BOX {
                    left: self.crop_x as u32,
                    top: self.crop_y as u32,
                    front: 0,
                    right: (self.crop_x + self.src_w) as u32,
                    bottom: (self.crop_y + self.src_h) as u32,
                    back: 1,
                };
                ctx.CopySubresourceRegion(&dst, 0, 0, 0, 0, &src, 0, Some(&bx));
            } else {
                ctx.CopyResource(&dst, &src);
            }
        }
    }

    fn encode_current_bgra<F>(&mut self, force_idr: bool, on_frame: &mut F) -> Result<i32, ()>
    where
        F: FnMut(EncodedFrame),
    {
        if self.enc_mft.is_none() {
            return Ok(0);
        }

        let nv12_sample = if self.enc_uses_gpu_input && self.xvp_mft.is_some() {
            if let Some(s) = self.convert_bgra_to_nv12_gpu() {
                Some(s)
            } else {
                // Runtime fallback to AVX2 CPU NV12 without dropping stream
                self.release_xvp_only();
                self.enc_uses_gpu_input = false;
                if !self.ensure_staging_texture() {
                    return Ok(0);
                }
                self.convert_bgra_to_nv12_cpu()
            }
        } else {
            self.convert_bgra_to_nv12_cpu()
        };

        let Some(sample) = nv12_sample else {
            return Ok(0);
        };

        let ts = self.sample_time_100ns;
        const DUR: i64 = 166_667; // 60 FPS in 100ns units
        self.sample_time_100ns += DUR;
        unsafe {
            let _ = sample.SetSampleTime(ts);
            let _ = sample.SetSampleDuration(DUR);
        }

        if self.enc_is_async {
            self.encode_sample_async(&sample, force_idr, on_frame)
        } else {
            self.encode_sample_sync(&sample, on_frame)
        }
    }

    fn convert_bgra_to_nv12_gpu(&mut self) -> Option<IMFSample> {
        let xvp_in = self.xvp_in_tex.clone()?;
        self.copy_bgra_to_target_tex(&xvp_in);
        let xvp = self.xvp_mft.clone()?;

        unsafe {
            let in_sample = if let Some(s) = &self.xvp_in_sample {
                s.clone()
            } else {
                let buf = MFCreateDXGISurfaceBuffer(&ID3D11Texture2D::IID, &xvp_in, 0, false).ok()?;
                if let Ok(b2d) = buf.cast::<IMF2DBuffer>() {
                    if let Ok(len) = b2d.GetContiguousLength() {
                        let _ = buf.SetCurrentLength(len);
                    }
                }
                let s = MFCreateSample().ok()?;
                s.AddBuffer(&buf).ok()?;
                s
            };
            let _ = in_sample.SetSampleTime(self.sample_time_100ns);
            let _ = in_sample.SetSampleDuration(166_667);

            xvp.ProcessInput(0, &in_sample, 0).ok()?;

            let pre_sample = if !self.xvp_provides_samples {
                let nv_tex = self.xvp_nv12_tex.as_ref()?;
                let obuf =
                    MFCreateDXGISurfaceBuffer(&ID3D11Texture2D::IID, nv_tex, 0, false).ok()?;
                if let Ok(ob2d) = obuf.cast::<IMF2DBuffer>() {
                    if let Ok(len) = ob2d.GetContiguousLength() {
                        let _ = obuf.SetCurrentLength(len);
                    }
                }
                let os = MFCreateSample().ok()?;
                os.AddBuffer(&obuf).ok()?;
                Some(os)
            } else {
                None
            };

            let mut odb = [MFT_OUTPUT_DATA_BUFFER {
                dwStreamID: 0,
                pSample: ManuallyDrop::new(pre_sample.clone()),
                dwStatus: 0,
                pEvents: ManuallyDrop::new(None),
            }];
            let mut status = 0u32;
            let mut res = xvp.ProcessOutput(0, &mut odb, &mut status);
            let _ = ManuallyDrop::into_inner(std::mem::replace(
                &mut odb[0].pEvents,
                ManuallyDrop::new(None),
            ));

            if let Err(e) = &res {
                if e.code() == MF_E_TRANSFORM_STREAM_CHANGE {
                    let _ = ManuallyDrop::into_inner(std::mem::replace(
                        &mut odb[0].pSample,
                        ManuallyDrop::new(None),
                    ));
                    if let Ok(new_out) = xvp.GetOutputAvailableType(0, 0) {
                        let _ = xvp.SetOutputType(0, &new_out, 0);
                    }
                    odb[0].pSample = ManuallyDrop::new(pre_sample.clone());
                    odb[0].pEvents = ManuallyDrop::new(None);
                    res = xvp.ProcessOutput(0, &mut odb, &mut status);
                    let _ = ManuallyDrop::into_inner(std::mem::replace(
                        &mut odb[0].pEvents,
                        ManuallyDrop::new(None),
                    ));
                }
            }

            let out_sample = ManuallyDrop::into_inner(std::mem::replace(
                &mut odb[0].pSample,
                ManuallyDrop::new(None),
            ));
            if res.is_err() {
                return None;
            }
            if self.xvp_provides_samples {
                out_sample
            } else {
                pre_sample
            }
        }
    }

    fn convert_bgra_to_nv12_cpu(&mut self) -> Option<IMFSample> {
        let staging = self.staging_tex.clone()?;
        self.copy_bgra_to_target_tex(&staging);
        let ctx = self.d3d_ctx.as_ref()?;
        let res = staging.cast::<ID3D11Resource>().ok()?;

        unsafe {
            let mut mapped = D3D11_MAPPED_SUBRESOURCE::default();
            ctx.Map(&res, 0, D3D11_MAP_READ, 0, Some(&mut mapped)).ok()?;
            if mapped.pData.is_null() {
                ctx.Unmap(&res, 0);
                return None;
            }

            let nv12_size = (self.out_w as usize) * (self.out_h as usize) * 3 / 2;
            if self.nv12_cpu_buf.len() < nv12_size {
                self.nv12_cpu_buf.resize(nv12_size, 0);
            }

            let src_stride = mapped.RowPitch as usize;
            let src_total = src_stride * (self.src_h as usize);
            let src_slice = std::slice::from_raw_parts(mapped.pData as *const u8, src_total);

            simd::bgra_to_nv12(
                src_slice,
                src_stride,
                self.src_w as usize,
                self.src_h as usize,
                &mut self.nv12_cpu_buf[..nv12_size],
                self.out_w as usize,
                self.out_h as usize,
            );
            ctx.Unmap(&res, 0);

            let buf = MFCreateMemoryBuffer(nv12_size as u32).ok()?;
            let mut dst_ptr = std::ptr::null_mut();
            buf.Lock(&mut dst_ptr, None, None).ok()?;
            std::ptr::copy_nonoverlapping(self.nv12_cpu_buf.as_ptr(), dst_ptr, nv12_size);
            let _ = buf.Unlock();
            buf.SetCurrentLength(nv12_size as u32).ok()?;

            let samp = MFCreateSample().ok()?;
            samp.AddBuffer(&buf).ok()?;
            Some(samp)
        }
    }

    fn wait_short_100ns(&self, dur_100ns: i64) {
        if let Some(t) = &self.wait_timer {
            t.wait_us((dur_100ns / 10).max(1));
        } else {
            std::thread::sleep(std::time::Duration::from_millis(1));
        }
    }

    fn encode_sample_async<F>(
        &mut self,
        nv12_sample: &IMFSample,
        _force_idr: bool,
        on_frame: &mut F,
    ) -> Result<i32, ()>
    where
        F: FnMut(EncodedFrame),
    {
        let evg = self.enc_events.clone().ok_or(())?;
        let mut emitted = 0i32;
        let sw = Instant::now();

        self.drain_async_events_no_wait(&evg, on_frame, &mut emitted);

        // Tight High-Res Timer backoff (0.5ms -> 1.0ms -> 1.5ms) waiting for METransformNeedInput
        let mut in_poll = 0;
        while self.need_input_count <= 0 && sw.elapsed().as_millis() < 150 {
            match unsafe { evg.GetEvent(MF_EVENT_FLAG_NO_WAIT) } {
                Ok(ev) => {
                    self.handle_async_event(&ev, on_frame, &mut emitted);
                }
                Err(e) if e.code() == MF_E_NO_EVENTS_AVAILABLE => {
                    let step = match in_poll {
                        0 | 1 => 5_000,
                        2 => 10_000,
                        _ => 15_000,
                    };
                    self.wait_short_100ns(step);
                    in_poll += 1;
                }
                Err(_) => break,
            }
        }
        if self.need_input_count <= 0 {
            return Ok(emitted);
        }

        let hr_in = if let Some(mft) = &self.enc_mft {
            unsafe { mft.ProcessInput(self.enc_in_id, nv12_sample, 0) }
        } else {
            return Err(());
        };
        self.need_input_count = (self.need_input_count - 1).max(0);
        if hr_in.is_err() {
            return Ok(emitted);
        }

        let before = emitted;
        let wait_start = sw.elapsed().as_millis();
        let wait_budget = if self.frame_seq == 0 { 75 } else { 32 };
        let mut out_poll = 0;
        while sw.elapsed().as_millis() - wait_start < wait_budget {
            match unsafe { evg.GetEvent(MF_EVENT_FLAG_NO_WAIT) } {
                Ok(ev) => {
                    let got_out = self.handle_async_event(&ev, on_frame, &mut emitted);
                    if got_out {
                        self.drain_async_events_no_wait(&evg, on_frame, &mut emitted);
                        break;
                    }
                    if self.frame_seq > 0
                        && self.need_input_count > 0
                        && emitted == before
                        && sw.elapsed().as_millis() - wait_start >= 4
                    {
                        break;
                    }
                }
                Err(e) if e.code() == MF_E_NO_EVENTS_AVAILABLE => {
                    if emitted > before {
                        break;
                    }
                    let step = match out_poll {
                        0 | 1 => 5_000,
                        2 => 10_000,
                        _ => 15_000,
                    };
                    self.wait_short_100ns(step);
                    out_poll += 1;
                }
                Err(_) => break,
            }
        }
        Ok(emitted)
    }

    fn drain_async_events_no_wait<F>(
        &mut self,
        evg: &IMFMediaEventGenerator,
        on_frame: &mut F,
        emitted: &mut i32,
    ) where
        F: FnMut(EncodedFrame),
    {
        for _ in 0..16 {
            let Ok(ev) = (unsafe { evg.GetEvent(MF_EVENT_FLAG_NO_WAIT) }) else {
                break;
            };
            self.handle_async_event(&ev, on_frame, emitted);
        }
    }

    fn handle_async_event<F>(
        &mut self,
        ev: &IMFMediaEvent,
        on_frame: &mut F,
        emitted: &mut i32,
    ) -> bool
    where
        F: FnMut(EncodedFrame),
    {
        let Ok(met) = (unsafe { ev.GetType() }) else {
            return false;
        };
        if met == ME_TRANSFORM_NEED_INPUT {
            self.need_input_count += 1;
            return false;
        }
        if met == ME_TRANSFORM_HAVE_OUTPUT {
            if let Some(f) = self.pull_encoded_output() {
                *emitted += 1;
                on_frame(f);
                return true;
            }
            return false;
        }
        false
    }

    fn encode_sample_sync<F>(&mut self, nv12_sample: &IMFSample, on_frame: &mut F) -> Result<i32, ()>
    where
        F: FnMut(EncodedFrame),
    {
        let mut emitted = 0i32;
        let mft = self.enc_mft.clone().ok_or(())?;
        let mut res = unsafe { mft.ProcessInput(self.enc_in_id, nv12_sample, 0) };
        if let Err(e) = &res {
            if e.code() == MF_E_NOTACCEPTING {
                if let Some(f) = self.pull_encoded_output() {
                    emitted += 1;
                    on_frame(f);
                }
                res = unsafe { mft.ProcessInput(self.enc_in_id, nv12_sample, 0) };
            }
        }
        if res.is_err() {
            return Ok(emitted);
        }
        for _ in 0..4 {
            let Some(f) = self.pull_encoded_output() else {
                break;
            };
            emitted += 1;
            on_frame(f);
        }
        Ok(emitted)
    }

    fn ensure_enc_pre_sample(&mut self) -> bool {
        if self.enc_pre_sample.is_some()
            && self.enc_pre_buf.is_some()
            && self.enc_pre_cap >= self.enc_out_buf_size
        {
            if let Some(b) = &self.enc_pre_buf {
                let _ = unsafe { b.SetCurrentLength(0) };
            }
            return true;
        }
        self.enc_pre_sample = None;
        self.enc_pre_buf = None;
        self.enc_pre_cap = 0;

        unsafe {
            let Ok(buf) = MFCreateMemoryBuffer(self.enc_out_buf_size) else {
                return false;
            };
            let Ok(samp) = MFCreateSample() else {
                return false;
            };
            if samp.AddBuffer(&buf).is_err() {
                return false;
            }
            self.enc_pre_buf = Some(buf);
            self.enc_pre_sample = Some(samp);
            self.enc_pre_cap = self.enc_out_buf_size;
            true
        }
    }

    fn pull_encoded_output(&mut self) -> Option<EncodedFrame> {
        let mft = self.enc_mft.clone()?;

        for _attempt in 0..2 {
            let pre_sample = if !self.enc_provides_samples {
                if !self.ensure_enc_pre_sample() {
                    return None;
                }
                self.enc_pre_sample.clone()
            } else {
                None
            };

            let mut odb = [MFT_OUTPUT_DATA_BUFFER {
                dwStreamID: self.enc_out_id,
                pSample: ManuallyDrop::new(pre_sample),
                dwStatus: 0,
                pEvents: ManuallyDrop::new(None),
            }];
            let mut status = 0u32;
            let res = unsafe { mft.ProcessOutput(0, &mut odb, &mut status) };
            let _ = ManuallyDrop::into_inner(std::mem::replace(
                &mut odb[0].pEvents,
                ManuallyDrop::new(None),
            ));
            let out_samp = ManuallyDrop::into_inner(std::mem::replace(
                &mut odb[0].pSample,
                ManuallyDrop::new(None),
            ));

            match res {
                Ok(()) => {
                    let s = if self.enc_provides_samples {
                        out_samp?
                    } else {
                        self.enc_pre_sample.clone()?
                    };
                    return self.build_psh1_packet(&s);
                }
                Err(e) if e.code() == MF_E_TRANSFORM_STREAM_CHANGE => {
                    self.handle_encoder_stream_change();
                    if self.enc_is_async {
                        return None;
                    }
                    continue;
                }
                Err(e) if e.code() == MF_E_TRANSFORM_NEED_MORE_INPUT => return None,
                Err(_) => return None,
            }
        }
        None
    }

    fn handle_encoder_stream_change(&mut self) {
        if let Some(mft) = &self.enc_mft {
            unsafe {
                if let Ok(new_mt) = mft.GetOutputAvailableType(self.enc_out_id, 0) {
                    let _ = mft.SetOutputType(self.enc_out_id, &new_mt, 0);
                }
            }
        }
        if self.enc_codec_api.is_some() {
            self.set_codec_u32(
                &CODECAPI_AV_ENC_COMMON_MEAN_BITRATE,
                self.cur_bitrate as u32,
            );
        }
        self.refresh_encoder_output_info();
        self.extract_sequence_header_from_mft();
    }

    fn build_psh1_packet(&mut self, sample: &IMFSample) -> Option<EncodedFrame> {
        unsafe {
            let clean_point = sample.GetUINT32(&MFSampleExtension_CleanPoint).unwrap_or(0) != 0;
            let buf = sample.ConvertToContiguousBuffer().ok()?;
            let mut ptr = std::ptr::null_mut();
            let mut cur_len = 0u32;
            buf.Lock(&mut ptr, None, Some(&mut cur_len)).ok()?;
            if ptr.is_null() || cur_len == 0 {
                let _ = buf.Unlock();
                return None;
            }
            let len = cur_len as usize;
            let slice = std::slice::from_raw_parts(ptr as *const u8, len);

            let scan_len = if !clean_point
                && self.cached_sps.is_some()
                && self.cached_pps.is_some()
                && self.frame_seq >= 4
            {
                len.min(512)
            } else {
                len.min(4096)
            };

            let (has_sps, has_pps, has_idr_nal) = self.scan_and_cache_sps_pps(&slice[..scan_len]);
            let is_idr = has_idr_nal || clean_point;
            let need_prepend =
                is_idr && (!has_sps || !has_pps) && self.cached_sps.is_some() && self.cached_pps.is_some();

            let extra = if need_prepend {
                self.cached_sps.as_ref().unwrap().len() + self.cached_pps.as_ref().unwrap().len()
            } else {
                0
            };

            let total_len = 16 + extra + len;
            let mut pkt = Vec::with_capacity(total_len);
            self.frame_seq = self.frame_seq.wrapping_add(1);
            let seq = self.frame_seq;
            let flags: u8 = (if is_idr { 1 } else { 0 })
                | (if (has_sps && has_pps) || need_prepend {
                    2
                } else {
                    0
                })
                | 4; // bit 2: bytes 14..15 carry 16-bit Windows TX ms timestamp for RFC 3550 jitter
            let tx_ms_lo16 = (tick_ms() & 0xFFFF) as u16;

            pkt.extend_from_slice(b"PSH1");
            pkt.extend_from_slice(&(self.out_w as u16).to_le_bytes());
            pkt.extend_from_slice(&(self.out_h as u16).to_le_bytes());
            pkt.extend_from_slice(&seq.to_le_bytes());
            pkt.push(flags);
            pkt.push(0);
            pkt.extend_from_slice(&tx_ms_lo16.to_le_bytes());

            if need_prepend {
                pkt.extend_from_slice(self.cached_sps.as_ref().unwrap());
                pkt.extend_from_slice(self.cached_pps.as_ref().unwrap());
            }
            pkt.extend_from_slice(slice);

            let _ = buf.Unlock();

            Some(EncodedFrame {
                packet: FrameBuf::from(pkt),
                width: self.out_w,
                height: self.out_h,
                is_idr,
                seq,
            })
        }
    }

    fn scan_and_cache_sps_pps(&mut self, data: &[u8]) -> (bool, bool, bool) {
        let mut has_sps = false;
        let mut has_pps = false;
        let mut has_idr = false;
        let len = data.len();

        let mut i = 0usize;
        while i + 3 < len {
            let sc_len = if data[i] == 0 && data[i + 1] == 0 {
                if data[i + 2] == 1 {
                    3
                } else if i + 3 < len && data[i + 2] == 0 && data[i + 3] == 1 {
                    4
                } else {
                    0
                }
            } else {
                0
            };
            if sc_len == 0 {
                i += 1;
                continue;
            }

            let nal_start = i + sc_len;
            if nal_start >= len {
                break;
            }
            let nal_type = data[nal_start] & 0x1F;

            let mut next = nal_start + 1;
            while next + 2 < len {
                if data[next] == 0
                    && data[next + 1] == 0
                    && (data[next + 2] == 1
                        || (next + 3 < len && data[next + 2] == 0 && data[next + 3] == 1))
                {
                    break;
                }
                next += 1;
            }
            if next + 2 >= len {
                next = len;
            }
            let nal_len = next - nal_start;

            if nal_type == 7 && nal_len > 0 {
                has_sps = true;
                self.cached_sps = Some(make_annexb_nal(&data[nal_start..next]));
            } else if nal_type == 8 && nal_len > 0 {
                has_pps = true;
                self.cached_pps = Some(make_annexb_nal(&data[nal_start..next]));
            } else if nal_type == 5 {
                has_idr = true;
            }
            i = next;
        }

        (has_sps, has_pps, has_idr)
    }

    fn release_encoder_only(&mut self) {
        if let Some(evg) = &self.enc_events {
            for _ in 0..16 {
                if unsafe { evg.GetEvent(MF_EVENT_FLAG_NO_WAIT) }.is_err() {
                    break;
                }
            }
        }
        if let Some(mft) = &self.enc_mft {
            unsafe {
                let _ = mft.ProcessMessage(MFT_MESSAGE_COMMAND_FLUSH, 0);
                let _ = mft.ProcessMessage(MFT_MESSAGE_NOTIFY_END_OF_STREAM, 0);
                let _ = mft.ProcessMessage(MFT_MESSAGE_NOTIFY_END_STREAMING, 0);
                let _ = mft.ProcessMessage(MFT_MESSAGE_SET_D3D_MANAGER, 0);
                if let Ok(sd) = mft.cast::<IMFShutdown>() {
                    let _ = sd.Shutdown();
                }
            }
        }
        if let Some(act) = self.enc_activate.take() {
            unsafe {
                let _ = act.ShutdownObject();
            }
        }
        self.enc_pre_sample = None;
        self.enc_pre_buf = None;
        self.enc_pre_cap = 0;
        self.enc_events = None;
        self.enc_codec_api = None;
        self.enc_mft = None;
        self.enc_is_hardware = false;
        self.enc_is_async = false;
        self.enc_uses_gpu_input = false;
        self.need_input_count = 0;
    }

    fn release_xvp_only(&mut self) {
        if let Some(xvp) = &self.xvp_mft {
            unsafe {
                let _ = xvp.ProcessMessage(MFT_MESSAGE_COMMAND_FLUSH, 0);
                let _ = xvp.ProcessMessage(MFT_MESSAGE_NOTIFY_END_STREAMING, 0);
                let _ = xvp.ProcessMessage(MFT_MESSAGE_SET_D3D_MANAGER, 0);
                if let Ok(sd) = xvp.cast::<IMFShutdown>() {
                    let _ = sd.Shutdown();
                }
            }
        }
        self.xvp_mft = None;
        self.xvp_in_sample = None;
        self.xvp_in_buf = None;
        self.xvp_nv12_tex = None;
        self.xvp_provides_samples = false;
    }
}

impl Drop for H264ScreenEngine {
    fn drop(&mut self) {
        self.release_encoder_only();
        self.release_xvp_only();
        self.dup = None;
        self.gpu_rotator = None;
        self.gpu_cursor = None;
        self.staging_tex = None;
        self.xvp_in_tex = None;
        self.bgra_tex = None;
        self.clean_tex = None;
        self.dxgi_mgr = None;
        if let Some(ctx) = &self.d3d_ctx {
            unsafe {
                ctx.ClearState();
                ctx.Flush();
            }
        }
        self.d3d_ctx = None;
        self.d3d_dev = None;
        self.nv12_cpu_buf.clear();
        self.nv12_cpu_buf.shrink_to_fit();
        self.cached_sps = None;
        self.cached_pps = None;
        self.wait_timer = None;
        if self.mf_started {
            self.mf_started = false;
            unsafe {
                let _ = MFShutdown();
            }
        }
    }
}

fn compute_output_size(w: i32, h: i32, max_w: i32, max_h: i32) -> (i32, i32) {
    let scale = 1.0f64.min((max_w as f64 / w.max(1) as f64).min(max_h as f64 / h.max(1) as f64));
    let ow = (((w as f64 * scale).round() as i32) & !1).max(128);
    let oh = (((h as f64 * scale).round() as i32) & !1).max(128);
    (ow, oh)
}

fn make_annexb_nal(payload: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(4 + payload.len());
    out.extend_from_slice(&[0, 0, 0, 1]);
    out.extend_from_slice(payload);
    out
}

#[allow(dead_code)]
fn _dummy_rect_check(_: RECT) {}

#[cfg(test)]
mod tests {
    use super::*;
    use windows::Win32::Graphics::Direct3D::D3D_DRIVER_TYPE_WARP;
    use windows::Win32::Graphics::Direct3D11::D3D11_SUBRESOURCE_DATA;

    fn run_gpu_rotate_test(rot: DXGI_MODE_ROTATION, dst_w: u32, dst_h: u32) -> Vec<u32> {
        // 4x2 source pixels:
        // Row 0: 0x01, 0x02, 0x03, 0x04
        // Row 1: 0x11, 0x12, 0x13, 0x14
        let src_pixels: [u32; 8] = [
            0xFF00_0001, 0xFF00_0002, 0xFF00_0003, 0xFF00_0004,
            0xFF00_0011, 0xFF00_0012, 0xFF00_0013, 0xFF00_0014,
        ];
        let levels = [D3D_FEATURE_LEVEL_11_0, D3D_FEATURE_LEVEL_10_0];
        let mut dev = None;
        let mut ctx = None;
        unsafe {
            D3D11CreateDevice(
                None,
                D3D_DRIVER_TYPE_WARP,
                None,
                D3D11_CREATE_DEVICE_BGRA_SUPPORT,
                Some(&levels),
                D3D11_SDK_VERSION,
                Some(&mut dev),
                None,
                Some(&mut ctx),
            )
            .expect("WARP D3D11 device");
        }
        let dev = dev.unwrap();
        let ctx = ctx.unwrap();
        let mut rotator = GpuRotator::new(&dev).expect("GpuRotator::new");

        let src_desc = D3D11_TEXTURE2D_DESC {
            Width: 4,
            Height: 2,
            MipLevels: 1,
            ArraySize: 1,
            Format: DXGI_FORMAT_B8G8R8A8_UNORM,
            SampleDesc: DXGI_SAMPLE_DESC { Count: 1, Quality: 0 },
            Usage: D3D11_USAGE_DEFAULT,
            BindFlags: D3D11_BIND_SHADER_RESOURCE.0 as u32,
            CPUAccessFlags: 0,
            MiscFlags: 0,
        };
        let init_data = D3D11_SUBRESOURCE_DATA {
            pSysMem: src_pixels.as_ptr() as *const c_void,
            SysMemPitch: 4 * 4,
            SysMemSlicePitch: 0,
        };
        let mut src_tex = None;
        unsafe {
            dev.CreateTexture2D(&src_desc, Some(&init_data), Some(&mut src_tex))
                .expect("src_tex");
        }
        let src_tex = src_tex.unwrap();

        let dst_desc = D3D11_TEXTURE2D_DESC {
            Width: dst_w,
            Height: dst_h,
            MipLevels: 1,
            ArraySize: 1,
            Format: DXGI_FORMAT_B8G8R8A8_UNORM,
            SampleDesc: DXGI_SAMPLE_DESC { Count: 1, Quality: 0 },
            Usage: D3D11_USAGE_DEFAULT,
            BindFlags: (D3D11_BIND_RENDER_TARGET.0 | D3D11_BIND_SHADER_RESOURCE.0) as u32,
            CPUAccessFlags: 0,
            MiscFlags: 0,
        };
        let mut dst_tex = None;
        unsafe {
            dev.CreateTexture2D(&dst_desc, None, Some(&mut dst_tex))
                .expect("dst_tex");
        }
        let dst_tex = dst_tex.unwrap();

        assert!(rotator.rotate(&dev, &ctx, &src_tex, &dst_tex, dst_w, dst_h, rot));

        let stg_desc = D3D11_TEXTURE2D_DESC {
            Width: dst_w,
            Height: dst_h,
            MipLevels: 1,
            ArraySize: 1,
            Format: DXGI_FORMAT_B8G8R8A8_UNORM,
            SampleDesc: DXGI_SAMPLE_DESC { Count: 1, Quality: 0 },
            Usage: D3D11_USAGE_STAGING,
            BindFlags: 0,
            CPUAccessFlags: D3D11_CPU_ACCESS_READ.0 as u32,
            MiscFlags: 0,
        };
        let mut stg_tex = None;
        unsafe {
            dev.CreateTexture2D(&stg_desc, None, Some(&mut stg_tex))
                .expect("stg_tex");
            let stg_tex = stg_tex.unwrap();
            let dst_res: ID3D11Resource = dst_tex.cast().unwrap();
            let stg_res: ID3D11Resource = stg_tex.cast().unwrap();
            ctx.CopyResource(&stg_res, &dst_res);
            let mut mapped = D3D11_MAPPED_SUBRESOURCE::default();
            ctx.Map(&stg_res, 0, D3D11_MAP_READ, 0, Some(&mut mapped))
                .expect("Map");
            let mut out = Vec::with_capacity((dst_w * dst_h) as usize);
            let base = mapped.pData as *const u8;
            for y in 0..dst_h as usize {
                let row = base.add(y * mapped.RowPitch as usize) as *const u32;
                for x in 0..dst_w as usize {
                    out.push(*row.add(x));
                }
            }
            ctx.Unmap(&stg_res, 0);
            out
        }
    }

    #[test]
    fn gpu_rotator_matches_dxgi_90_180_270_bit_exact() {
        // ROTATE90 (DMDO_90): 4x2 -> 2x4 (90 deg clockwise from unrotated buffer to upright portrait)
        let r90 = run_gpu_rotate_test(DXGI_MODE_ROTATION_ROTATE90, 2, 4);
        assert_eq!(
            r90,
            vec![
                0xFF00_0011, 0xFF00_0001,
                0xFF00_0012, 0xFF00_0002,
                0xFF00_0013, 0xFF00_0003,
                0xFF00_0014, 0xFF00_0004,
            ]
        );

        // ROTATE180: 4x2 -> 4x2
        let r180 = run_gpu_rotate_test(DXGI_MODE_ROTATION_ROTATE180, 4, 2);
        assert_eq!(
            r180,
            vec![
                0xFF00_0014, 0xFF00_0013, 0xFF00_0012, 0xFF00_0011,
                0xFF00_0004, 0xFF00_0003, 0xFF00_0002, 0xFF00_0001,
            ]
        );

        // ROTATE270: 4x2 -> 2x4 (90 deg counter-clockwise)
        let r270 = run_gpu_rotate_test(DXGI_MODE_ROTATION_ROTATE270, 2, 4);
        assert_eq!(
            r270,
            vec![
                0xFF00_0004, 0xFF00_0014,
                0xFF00_0003, 0xFF00_0013,
                0xFF00_0002, 0xFF00_0012,
                0xFF00_0001, 0xFF00_0011,
            ]
        );
    }

    #[test]
    fn gpu_cursor_overlay_alpha_shadow_xor_and_clipping_exact() {
        let levels = [D3D_FEATURE_LEVEL_11_0, D3D_FEATURE_LEVEL_10_0];
        let mut dev = None;
        let mut ctx = None;
        unsafe {
            D3D11CreateDevice(
                None,
                D3D_DRIVER_TYPE_WARP,
                None,
                D3D11_CREATE_DEVICE_BGRA_SUPPORT,
                Some(&levels),
                D3D11_SDK_VERSION,
                Some(&mut dev),
                None,
                Some(&mut ctx),
            )
            .expect("WARP D3D11 device");
        }
        let dev = dev.unwrap();
        let ctx = ctx.unwrap();
        let mut ov = GpuCursorOverlay::new(&dev).expect("GpuCursorOverlay::new");

        // 4x2 clean background (BGRA little-endian: 0xAARRGGBB)
        // Row 0: (R=100,G=160,B=200), (R=80,G=120,B=40), (R=200,G=100,B=50), (R=20,G=40,B=60)
        // Row 1: same
        let bg: [u32; 8] = [
            0xFF64_A0C8, 0xFF50_7828, 0xFFC8_6432, 0xFF14_283C,
            0xFF64_A0C8, 0xFF50_7828, 0xFFC8_6432, 0xFF14_283C,
        ];
        let mk_tex = |w: u32, h: u32, bind: u32, data: Option<&[u32]>| -> ID3D11Texture2D {
            let desc = D3D11_TEXTURE2D_DESC {
                Width: w,
                Height: h,
                MipLevels: 1,
                ArraySize: 1,
                Format: DXGI_FORMAT_B8G8R8A8_UNORM,
                SampleDesc: DXGI_SAMPLE_DESC { Count: 1, Quality: 0 },
                Usage: D3D11_USAGE_DEFAULT,
                BindFlags: bind,
                CPUAccessFlags: 0,
                MiscFlags: 0,
            };
            let init = data.map(|d| D3D11_SUBRESOURCE_DATA {
                pSysMem: d.as_ptr() as *const c_void,
                SysMemPitch: w * 4,
                SysMemSlicePitch: 0,
            });
            let mut t = None;
            unsafe {
                dev.CreateTexture2D(&desc, init.as_ref().map(|x| x as *const _), Some(&mut t))
                    .expect("CreateTexture2D");
            }
            t.unwrap()
        };

        let clean_tex = mk_tex(4, 2, D3D11_BIND_SHADER_RESOURCE.0 as u32, Some(&bg));
        let bgra_tex = mk_tex(
            4,
            2,
            (D3D11_BIND_RENDER_TARGET.0 | D3D11_BIND_SHADER_RESOURCE.0) as u32,
            Some(&bg),
        );

        // 4x1 cursor sprite placed at origin_x = -1 (tests left-edge monitor crossing clip!):
        // loc.x=0 (clipped off left): opaque red
        // loc.x=1 -> dst.x=0: transparent (B=0, W=255) -> unchanged bg 0xFF64_A0C8
        // loc.x=2 -> dst.x=1: opaque green (B=0xFF00FF00, W=0xFF00FF00) -> 0xFF00FF00
        // loc.x=3 -> dst.x=2: XOR I-beam (B=0xFFFFFFFF, W=0xFF000000) -> 255 - (200,100,50) = (55,155,205)
        // dst.x=3 (outside cursor): untouched bg 0xFF14_283C
        let cur_b: [u32; 4] = [0xFFFF_0000, 0xFF00_0000, 0xFF00_FF00, 0xFFFF_FFFF];
        let cur_w: [u32; 4] = [0xFFFF_0000, 0xFFFF_FFFF, 0xFF00_FF00, 0xFF00_0000];
        let (_bt, bsrv) = GpuCursorOverlay::upload_sprite_tex(&dev, 4, 1, cur_b.as_ptr()).unwrap();
        let (_wt, wsrv) = GpuCursorOverlay::upload_sprite_tex(&dev, 4, 1, cur_w.as_ptr()).unwrap();

        assert!(ov.composite_from_srvs(&dev, &ctx, &clean_tex, &bgra_tex, 4, 2, -1, 0, 4, 1, &bsrv, &wsrv));

        // Read back row 0
        let stg_desc = D3D11_TEXTURE2D_DESC {
            Width: 4,
            Height: 2,
            MipLevels: 1,
            ArraySize: 1,
            Format: DXGI_FORMAT_B8G8R8A8_UNORM,
            SampleDesc: DXGI_SAMPLE_DESC { Count: 1, Quality: 0 },
            Usage: D3D11_USAGE_STAGING,
            BindFlags: 0,
            CPUAccessFlags: D3D11_CPU_ACCESS_READ.0 as u32,
            MiscFlags: 0,
        };
        let mut stg = None;
        unsafe {
            dev.CreateTexture2D(&stg_desc, None, Some(&mut stg)).unwrap();
            let stg = stg.unwrap();
            let src_r: ID3D11Resource = bgra_tex.cast().unwrap();
            let dst_r: ID3D11Resource = stg.cast().unwrap();
            ctx.CopyResource(&dst_r, &src_r);
            let mut mapped = D3D11_MAPPED_SUBRESOURCE::default();
            ctx.Map(&dst_r, 0, D3D11_MAP_READ, 0, Some(&mut mapped)).unwrap();
            let row0 = std::slice::from_raw_parts(mapped.pData as *const u32, 4);
            assert_eq!(row0[0], 0xFF64_A0C8); // transparent preserves bg
            assert_eq!(row0[1], 0xFF00_FF00); // opaque green replaces bg
            assert_eq!(row0[2], 0xFF37_9BCD); // XOR inverts (200,100,50) -> (55,155,205)
            assert_eq!(row0[3], 0xFF14_283C); // untouched outside viewport
            ctx.Unmap(&dst_r, 0);
        }
    }
}
