// AllDeckVCam.cpp — Native Windows 11 Media Foundation Virtual Camera Source + Host H.264/JPEG Bridge (v26.3)
//
// Zero external dependencies (pure Win32 + Windows 11 SDK + static CRT /MT):
// 1. COM Virtual Camera Source loaded in-process by Windows Camera Frame Server (svchost.exe / LOCAL SERVICE):
//    - Implements IMFActivate, IMFMediaSourceEx, IMFMediaStream2, IMFGetService, IKsControl, IMFSampleAllocatorControl.
//    - Exposes 1920x1080 & 1280x720 @ 30 FPS (NV12 primary + RGB32 fallback), MF_DEVICESTREAM_FRAMESERVER_SHARED = 1.
//    - Reads frames lock-free & read-only from double-buffered %ProgramData%\AllDeck\vcam_shm.bin.
// 2. Host C-ABI exports invoked by AllDeck.exe (User Session):
//    - AllDeckVCam_Start: creates MFVirtualCameraLifetime_Session + MFVirtualCameraAccess_CurrentUser camera
//      (no UAC at runtime, vanishes cleanly on Stop/Exit — NEVER appears when idle!).
//    - AllDeckVCam_PushH264: decodes Annex-B H.264 via CLSID_CMSH264DecoderMFT (low-latency + aperture-aware NV12).
//    - AllDeckVCam_PushJpeg: decodes JPEG via native WIC fallback.
//    - AllDeckVCam_Stop: calls IMFVirtualCamera::Remove(), tears down decoders, unmaps & deletes SHM file (0 MB idle).

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif

#include <windows.h>
#include <initguid.h>
#include <mfapi.h>
#include <mfidl.h>
#include <mftransform.h>
#include <mfvirtualcamera.h>
#include <mferror.h>
#include <mfcaptureengine.h>
#include <ks.h>
#include <ksproxy.h>
#include <ksmedia.h>
#include <codecapi.h>
#include <wmcodecdsp.h>
#include <wincodec.h>

#include <cstddef>
#include <cstdint>
#include <cstring>
#include <cstdio>
#include <algorithm>
#include <vector>

// Unique CLSID for AllDeck Pro Webcam: {B8A4E210-7C41-4F92-9A55-D31E8B740C62}
static const GUID CLSID_AllDeckVCam = {
    0xB8A4E210, 0x7C41, 0x4F92, { 0x9A, 0x55, 0xD3, 0x1E, 0x8B, 0x74, 0x0C, 0x62 }
};
static const wchar_t* CLSID_ALLDECK_VCAM_STR = L"{B8A4E210-7C41-4F92-9A55-D31E8B740C62}";

static HMODULE g_hModule = nullptr;
static volatile LONG g_moduleLock = 0;

// -----------------------------------------------------------------------------
// Shared-Memory Frame Ring (Lock-Free Double-Buffered NV12, Session 1 -> Session 0)
// -----------------------------------------------------------------------------
static constexpr uint32_t VCAM_SHM_MAGIC = 0x43564441u; // "ADVC"
static constexpr uint32_t VCAM_SHM_VERSION = 1u;
static constexpr uint32_t VCAM_MAX_W = 1920u;
static constexpr uint32_t VCAM_MAX_H = 1080u;
static constexpr uint32_t VCAM_SLOT_BYTES = (VCAM_MAX_W * VCAM_MAX_H * 3u) / 2u; // 3,110,400 B

#pragma pack(push, 8)
struct VcamShmLayout
{
    uint32_t magic;
    uint32_t version;
    volatile LONG seq;           // active slot = seq & 1
    volatile LONG active;        // 1 while host is live
    volatile LONGLONG heartbeatMs;
    uint32_t slotW[2];
    uint32_t slotH[2];
    uint32_t slotStride[2];      // tightly packed NV12: Y = w*h, UV = w*(h/2)
    uint32_t reserved[6];
    uint8_t slots[2][VCAM_SLOT_BYTES];
};
#pragma pack(pop)

static bool GetShmFilePath(wchar_t* outPath, size_t cap)
{
    wchar_t base[MAX_PATH] = {};
    DWORD n = ExpandEnvironmentStringsW(L"%ProgramData%", base, MAX_PATH);
    if (n == 0 || n >= MAX_PATH)
    {
        wcscpy_s(base, L"C:\\ProgramData");
    }
    int r = _snwprintf_s(outPath, cap, _TRUNCATE, L"%s\\AllDeck\\vcam_shm.bin", base);
    return r > 0;
}

static bool EnsureShmDirectory()
{
    wchar_t base[MAX_PATH] = {};
    DWORD n = ExpandEnvironmentStringsW(L"%ProgramData%", base, MAX_PATH);
    if (n == 0 || n >= MAX_PATH) wcscpy_s(base, L"C:\\ProgramData");
    wchar_t dir[MAX_PATH] = {};
    if (_snwprintf_s(dir, MAX_PATH, _TRUNCATE, L"%s\\AllDeck", base) <= 0) return false;
    CreateDirectoryW(dir, nullptr);
    return true;
}

// -----------------------------------------------------------------------------
// Helper RAII Lock & COM Smart Pointer
// -----------------------------------------------------------------------------
struct SrwLockGuard
{
    SRWLOCK* lk;
    explicit SrwLockGuard(SRWLOCK* l) : lk(l) { AcquireSRWLockExclusive(lk); }
    ~SrwLockGuard() { ReleaseSRWLockExclusive(lk); }
    SrwLockGuard(const SrwLockGuard&) = delete;
    SrwLockGuard& operator=(const SrwLockGuard&) = delete;
};

template <typename T>
static void SafeRelease(T*& p)
{
    if (p)
    {
        p->Release();
        p = nullptr;
    }
}

static inline uint8_t ClampByte(int v)
{
    return (uint8_t)(v < 0 ? 0 : (v > 255 ? 255 : v));
}

// -----------------------------------------------------------------------------
// Fast NV12 Helpers (Standby, Copy/Scale, NV12->RGB32, Rotate/Mirror/AspectFit)
// -----------------------------------------------------------------------------
static void FillStandbyNv12(uint8_t* dst, LONG pitch, uint32_t w, uint32_t h)
{
    for (uint32_t y = 0; y < h; ++y)
        std::memset(dst + (size_t)y * pitch, 18, w);
    uint8_t* uv = dst + (size_t)h * pitch;
    for (uint32_t y = 0; y < h / 2; ++y)
        std::memset(uv + (size_t)y * pitch, 128, w);
}

static void FillStandbyRgb32(uint8_t* dst, LONG pitch, uint32_t w, uint32_t h)
{
    for (uint32_t y = 0; y < h; ++y)
    {
        uint32_t* row = reinterpret_cast<uint32_t*>(dst + (size_t)y * pitch);
        for (uint32_t x = 0; x < w; ++x) row[x] = 0xFF141416u;
    }
}

static void BlitNv12ToNv12(
    const uint8_t* srcY, const uint8_t* srcUV, uint32_t srcW, uint32_t srcH, uint32_t srcStride,
    uint8_t* dst, LONG dstPitch, uint32_t dstW, uint32_t dstH)
{
    uint8_t* dstUV = dst + (size_t)dstH * dstPitch;
    if (srcW == dstW && srcH == dstH)
    {
        for (uint32_t y = 0; y < dstH; ++y)
            std::memcpy(dst + (size_t)y * dstPitch, srcY + (size_t)y * srcStride, dstW);
        for (uint32_t y = 0; y < dstH / 2; ++y)
            std::memcpy(dstUV + (size_t)y * dstPitch, srcUV + (size_t)y * srcStride, dstW);
        return;
    }

    const uint32_t stepX = (srcW << 16) / dstW;
    const uint32_t stepY = (srcH << 16) / dstH;
    for (uint32_t y = 0; y < dstH; ++y)
    {
        uint32_t sy = (y * stepY) >> 16;
        if (sy >= srcH) sy = srcH - 1;
        const uint8_t* sRow = srcY + (size_t)sy * srcStride;
        uint8_t* dRow = dst + (size_t)y * dstPitch;
        uint32_t accX = 0;
        for (uint32_t x = 0; x < dstW; ++x)
        {
            uint32_t sx = accX >> 16;
            if (sx >= srcW) sx = srcW - 1;
            dRow[x] = sRow[sx];
            accX += stepX;
        }
    }

    const uint32_t srcUvW = srcW / 2;
    const uint32_t srcUvH = srcH / 2;
    const uint32_t dstUvW = dstW / 2;
    const uint32_t dstUvH = dstH / 2;
    for (uint32_t y = 0; y < dstUvH; ++y)
    {
        uint32_t sy = (y * stepY) >> 16;
        if (sy >= srcUvH) sy = srcUvH - 1;
        const uint8_t* sRow = srcUV + (size_t)sy * srcStride;
        uint8_t* dRow = dstUV + (size_t)y * dstPitch;
        uint32_t accX = 0;
        for (uint32_t x = 0; x < dstUvW; ++x)
        {
            uint32_t sx = accX >> 16;
            if (sx >= srcUvW) sx = srcUvW - 1;
            dRow[x * 2] = sRow[sx * 2];
            dRow[x * 2 + 1] = sRow[sx * 2 + 1];
            accX += stepX;
        }
    }
}

static void BlitNv12ToRgb32(
    const uint8_t* srcY, const uint8_t* srcUV, uint32_t srcW, uint32_t srcH, uint32_t srcStride,
    uint8_t* dst, LONG dstPitch, uint32_t dstW, uint32_t dstH)
{
    if (srcW == dstW && srcH == dstH && (dstW & 1u) == 0u)
    {
        for (uint32_t y = 0; y < dstH; ++y)
        {
            const uint8_t* sRowY = srcY + (size_t)y * srcStride;
            const uint8_t* sRowUV = srcUV + (size_t)(y >> 1) * srcStride;
            uint32_t* dRow = reinterpret_cast<uint32_t*>(dst + (size_t)y * dstPitch);
            for (uint32_t x = 0; x < dstW; x += 2u)
            {
                int d = (int)sRowUV[x] - 128;
                int e = (int)sRowUV[x + 1u] - 128;
                int rv = 409 * e + 128;
                int gv = -100 * d - 208 * e + 128;
                int bv = 516 * d + 128;

                int c0 = (int)sRowY[x] - 16;
                int c0_298 = 298 * (c0 < 0 ? 0 : c0);
                uint32_t b0 = ClampByte((c0_298 + bv) >> 8);
                uint32_t g0 = ClampByte((c0_298 + gv) >> 8);
                uint32_t r0 = ClampByte((c0_298 + rv) >> 8);
                dRow[x] = 0xFF000000u | (r0 << 16) | (g0 << 8) | b0;

                int c1 = (int)sRowY[x + 1u] - 16;
                int c1_298 = 298 * (c1 < 0 ? 0 : c1);
                uint32_t b1 = ClampByte((c1_298 + bv) >> 8);
                uint32_t g1 = ClampByte((c1_298 + gv) >> 8);
                uint32_t r1 = ClampByte((c1_298 + rv) >> 8);
                dRow[x + 1u] = 0xFF000000u | (r1 << 16) | (g1 << 8) | b1;
            }
        }
        return;
    }

    const uint32_t stepX = (srcW << 16) / dstW;
    const uint32_t stepY = (srcH << 16) / dstH;
    const uint32_t srcUvH = srcH / 2;
    const uint32_t srcUvW = srcW / 2;

    for (uint32_t y = 0; y < dstH; ++y)
    {
        uint32_t sy = (y * stepY) >> 16;
        if (sy >= srcH) sy = srcH - 1;
        uint32_t syUv = sy >> 1;
        if (syUv >= srcUvH) syUv = srcUvH - 1;
        const uint8_t* sRowY = srcY + (size_t)sy * srcStride;
        const uint8_t* sRowUV = srcUV + (size_t)syUv * srcStride;
        uint8_t* dRow = dst + (size_t)y * dstPitch;

        uint32_t accX = 0;
        for (uint32_t x = 0; x < dstW; ++x)
        {
            uint32_t sx = accX >> 16;
            if (sx >= srcW) sx = srcW - 1;
            uint32_t sxUv = sx >> 1;
            if (sxUv >= srcUvW) sxUv = srcUvW - 1;

            int c = (int)sRowY[sx] - 16;
            int d = (int)sRowUV[sxUv * 2] - 128;
            int e = (int)sRowUV[sxUv * 2 + 1] - 128;
            int c298 = 298 * (c < 0 ? 0 : c);

            int r = (c298 + 409 * e + 128) >> 8;
            int g = (c298 - 100 * d - 208 * e + 128) >> 8;
            int b = (c298 + 516 * d + 128) >> 8;

            uint8_t* px = dRow + (size_t)x * 4;
            px[0] = ClampByte(b);
            px[1] = ClampByte(g);
            px[2] = ClampByte(r);
            px[3] = 255;
            accX += stepX;
        }
    }
}

// Writes decoded NV12 (srcW x srcH, UV at srcUV) into target 16:9 NV12 slot with rotation (0/90/180/270),
// optional horizontal mirror, and aspect-preserving fit (never stretched or sideways).
static void TransformNv12IntoSlot(
    const uint8_t* srcY, const uint8_t* srcUV, uint32_t srcW, uint32_t srcH, uint32_t srcStride,
    int rotDeg, int mirror,
    uint8_t* dstSlot, uint32_t& outW, uint32_t& outH)
{
    rotDeg = ((rotDeg % 360) + 360) % 360;
    if (rotDeg != 0 && rotDeg != 90 && rotDeg != 180 && rotDeg != 270) rotDeg = 0;

    const uint32_t rotW = (rotDeg == 90 || rotDeg == 270) ? srcH : srcW;
    const uint32_t rotH = (rotDeg == 90 || rotDeg == 270) ? srcW : srcH;

    // Choose crisp standard 16:9 target resolution
    if (std::max(srcW, srcH) >= 1600u)
    {
        outW = 1920u;
        outH = 1080u;
    }
    else
    {
        outW = 1280u;
        outH = 720u;
    }

    uint8_t* dstY = dstSlot;
    uint8_t* dstUV = dstSlot + (size_t)outW * outH;

    // Ultra-fast direct paths: landscape 16:9 matching output resolution (0 / 180, with or without mirror)
    if (srcW == outW && srcH == outH && (rotDeg == 0 || rotDeg == 180))
    {
        const bool flipY = (rotDeg == 180);
        const bool flipX = (rotDeg == 0) ? (mirror != 0) : (mirror == 0);
        const uint32_t uvH = outH / 2u;
        const uint32_t uvW = outW / 2u;
        if (!flipX)
        {
            for (uint32_t y = 0; y < outH; ++y)
            {
                uint32_t sy = flipY ? (outH - 1u - y) : y;
                std::memcpy(dstY + (size_t)y * outW, srcY + (size_t)sy * srcStride, outW);
            }
            for (uint32_t y = 0; y < uvH; ++y)
            {
                uint32_t sy = flipY ? (uvH - 1u - y) : y;
                std::memcpy(dstUV + (size_t)y * outW, srcUV + (size_t)sy * srcStride, outW);
            }
            return;
        }
        for (uint32_t y = 0; y < outH; ++y)
        {
            uint32_t sy = flipY ? (outH - 1u - y) : y;
            const uint8_t* sRow = srcY + (size_t)sy * srcStride;
            uint8_t* dRow = dstY + (size_t)y * outW;
            for (uint32_t x = 0; x < outW; ++x)
                dRow[x] = sRow[outW - 1u - x];
        }
        for (uint32_t y = 0; y < uvH; ++y)
        {
            uint32_t sy = flipY ? (uvH - 1u - y) : y;
            const uint8_t* sRow = srcUV + (size_t)sy * srcStride;
            uint8_t* dRow = dstUV + (size_t)y * outW;
            for (uint32_t x = 0; x < uvW; ++x)
            {
                uint32_t sx = (uvW - 1u - x) * 2u;
                uint32_t dx = x * 2u;
                dRow[dx] = sRow[sx];
                dRow[dx + 1u] = sRow[sx + 1u];
            }
        }
        return;
    }

    // Compute aspect-preserving centered fit box with even alignment for NV12 chroma
    uint32_t drawW = outW;
    uint32_t drawH = outH;
    if ((uint64_t)rotW * outH > (uint64_t)outW * rotH)
    {
        drawW = outW;
        drawH = (uint32_t)(((uint64_t)outW * rotH) / rotW);
    }
    else
    {
        drawH = outH;
        drawW = (uint32_t)(((uint64_t)outH * rotW) / rotH);
    }
    drawW &= ~1u;
    drawH &= ~1u;
    if (drawW < 2u) drawW = 2u;
    if (drawH < 2u) drawH = 2u;
    if (drawW > outW) drawW = outW;
    if (drawH > outH) drawH = outH;

    const uint32_t offX = ((outW - drawW) / 2u) & ~1u;
    const uint32_t offY = ((outH - drawH) / 2u) & ~1u;

    if (drawW < outW || drawH < outH)
    {
        std::memset(dstY, 16, (size_t)outW * outH);
        std::memset(dstUV, 128, (size_t)outW * (outH / 2));
    }

    const uint32_t stepX = (rotW << 16) / drawW;
    const uint32_t stepY = (rotH << 16) / drawH;

    auto mapToSrc = [&](uint32_t rx, uint32_t ry, uint32_t& sx, uint32_t& sy)
    {
        if (mirror) rx = (rotW - 1u) - rx;
        switch (rotDeg)
        {
        case 90:
            sx = ry;
            sy = (srcH - 1u) - rx;
            break;
        case 180:
            sx = (srcW - 1u) - rx;
            sy = (srcH - 1u) - ry;
            break;
        case 270:
            sx = (srcW - 1u) - ry;
            sy = rx;
            break;
        default:
            sx = rx;
            sy = ry;
            break;
        }
        if (sx >= srcW) sx = srcW - 1u;
        if (sy >= srcH) sy = srcH - 1u;
    };

    // Y plane
    for (uint32_t dy = 0; dy < drawH; ++dy)
    {
        uint32_t ry = (dy * stepY) >> 16;
        if (ry >= rotH) ry = rotH - 1u;
        uint8_t* dRow = dstY + (size_t)(offY + dy) * outW + offX;
        uint32_t accX = 0;
        for (uint32_t dx = 0; dx < drawW; ++dx)
        {
            uint32_t rx = accX >> 16;
            if (rx >= rotW) rx = rotW - 1u;
            uint32_t sx, sy;
            mapToSrc(rx, ry, sx, sy);
            dRow[dx] = srcY[(size_t)sy * srcStride + sx];
            accX += stepX;
        }
    }

    // UV plane (2x2 subsampled)
    const uint32_t uvOffX = offX;
    const uint32_t uvOffY = offY / 2u;
    const uint32_t uvDrawW = drawW / 2u;
    const uint32_t uvDrawH = drawH / 2u;
    const uint32_t srcUvW = srcW / 2u;
    const uint32_t srcUvH = srcH / 2u;
    for (uint32_t dy = 0; dy < uvDrawH; ++dy)
    {
        uint32_t ry = ((dy * 2u) * stepY) >> 16;
        if (ry >= rotH) ry = rotH - 1u;
        uint8_t* dRow = dstUV + (size_t)(uvOffY + dy) * outW + uvOffX;
        uint32_t accX = 0;
        for (uint32_t dx = 0; dx < uvDrawW; ++dx)
        {
            uint32_t rx = (accX >> 16);
            if (rx >= rotW) rx = rotW - 1u;
            uint32_t sx, sy;
            mapToSrc(rx, ry, sx, sy);
            uint32_t sux = sx >> 1;
            uint32_t suy = sy >> 1;
            if (sux >= srcUvW) sux = srcUvW - 1u;
            if (suy >= srcUvH) suy = srcUvH - 1u;
            const uint8_t* sp = srcUV + (size_t)suy * srcStride + (size_t)sux * 2u;
            dRow[(size_t)dx * 2u] = sp[0];
            dRow[(size_t)dx * 2u + 1u] = sp[1];
            accX += stepX * 2u;
        }
    }
}

// -----------------------------------------------------------------------------
// Reusable IMFAttributes Delegation Mixin (Zero External Dependencies)
// -----------------------------------------------------------------------------
template <typename BaseInterface>
class CAttributesMixin : public BaseInterface
{
protected:
    IMFAttributes* m_attrs = nullptr;

    HRESULT InitAttributes(UINT32 initialSize = 8)
    {
        if (m_attrs) return S_OK;
        return MFCreateAttributes(&m_attrs, initialSize);
    }

    virtual ~CAttributesMixin()
    {
        SafeRelease(m_attrs);
    }

public:
    STDMETHODIMP GetItem(REFGUID k, PROPVARIANT* v) override { return m_attrs ? m_attrs->GetItem(k, v) : E_UNEXPECTED; }
    STDMETHODIMP GetItemType(REFGUID k, MF_ATTRIBUTE_TYPE* t) override { return m_attrs ? m_attrs->GetItemType(k, t) : E_UNEXPECTED; }
    STDMETHODIMP CompareItem(REFGUID k, REFPROPVARIANT v, BOOL* r) override { return m_attrs ? m_attrs->CompareItem(k, v, r) : E_UNEXPECTED; }
    STDMETHODIMP Compare(IMFAttributes* a, MF_ATTRIBUTES_MATCH_TYPE t, BOOL* r) override { return m_attrs ? m_attrs->Compare(a, t, r) : E_UNEXPECTED; }
    STDMETHODIMP GetUINT32(REFGUID k, UINT32* v) override { return m_attrs ? m_attrs->GetUINT32(k, v) : E_UNEXPECTED; }
    STDMETHODIMP GetUINT64(REFGUID k, UINT64* v) override { return m_attrs ? m_attrs->GetUINT64(k, v) : E_UNEXPECTED; }
    STDMETHODIMP GetDouble(REFGUID k, double* v) override { return m_attrs ? m_attrs->GetDouble(k, v) : E_UNEXPECTED; }
    STDMETHODIMP GetGUID(REFGUID k, GUID* v) override { return m_attrs ? m_attrs->GetGUID(k, v) : E_UNEXPECTED; }
    STDMETHODIMP GetStringLength(REFGUID k, UINT32* l) override { return m_attrs ? m_attrs->GetStringLength(k, l) : E_UNEXPECTED; }
    STDMETHODIMP GetString(REFGUID k, LPWSTR s, UINT32 c, UINT32* l) override { return m_attrs ? m_attrs->GetString(k, s, c, l) : E_UNEXPECTED; }
    STDMETHODIMP GetAllocatedString(REFGUID k, LPWSTR* s, UINT32* l) override { return m_attrs ? m_attrs->GetAllocatedString(k, s, l) : E_UNEXPECTED; }
    STDMETHODIMP GetBlobSize(REFGUID k, UINT32* s) override { return m_attrs ? m_attrs->GetBlobSize(k, s) : E_UNEXPECTED; }
    STDMETHODIMP GetBlob(REFGUID k, UINT8* b, UINT32 c, UINT32* s) override { return m_attrs ? m_attrs->GetBlob(k, b, c, s) : E_UNEXPECTED; }
    STDMETHODIMP GetAllocatedBlob(REFGUID k, UINT8** b, UINT32* s) override { return m_attrs ? m_attrs->GetAllocatedBlob(k, b, s) : E_UNEXPECTED; }
    STDMETHODIMP GetUnknown(REFGUID k, REFIID riid, LPVOID* p) override { return m_attrs ? m_attrs->GetUnknown(k, riid, p) : E_UNEXPECTED; }
    STDMETHODIMP SetItem(REFGUID k, REFPROPVARIANT v) override { return m_attrs ? m_attrs->SetItem(k, v) : E_UNEXPECTED; }
    STDMETHODIMP DeleteItem(REFGUID k) override { return m_attrs ? m_attrs->DeleteItem(k) : E_UNEXPECTED; }
    STDMETHODIMP DeleteAllItems() override { return m_attrs ? m_attrs->DeleteAllItems() : E_UNEXPECTED; }
    STDMETHODIMP SetUINT32(REFGUID k, UINT32 v) override { return m_attrs ? m_attrs->SetUINT32(k, v) : E_UNEXPECTED; }
    STDMETHODIMP SetUINT64(REFGUID k, UINT64 v) override { return m_attrs ? m_attrs->SetUINT64(k, v) : E_UNEXPECTED; }
    STDMETHODIMP SetDouble(REFGUID k, double v) override { return m_attrs ? m_attrs->SetDouble(k, v) : E_UNEXPECTED; }
    STDMETHODIMP SetGUID(REFGUID k, REFGUID v) override { return m_attrs ? m_attrs->SetGUID(k, v) : E_UNEXPECTED; }
    STDMETHODIMP SetString(REFGUID k, LPCWSTR v) override { return m_attrs ? m_attrs->SetString(k, v) : E_UNEXPECTED; }
    STDMETHODIMP SetBlob(REFGUID k, const UINT8* b, UINT32 c) override { return m_attrs ? m_attrs->SetBlob(k, b, c) : E_UNEXPECTED; }
    STDMETHODIMP SetUnknown(REFGUID k, IUnknown* u) override { return m_attrs ? m_attrs->SetUnknown(k, u) : E_UNEXPECTED; }
    STDMETHODIMP LockStore() override { return m_attrs ? m_attrs->LockStore() : E_UNEXPECTED; }
    STDMETHODIMP UnlockStore() override { return m_attrs ? m_attrs->UnlockStore() : E_UNEXPECTED; }
    STDMETHODIMP GetCount(UINT32* c) override { return m_attrs ? m_attrs->GetCount(c) : E_UNEXPECTED; }
    STDMETHODIMP GetItemByIndex(UINT32 i, GUID* k, PROPVARIANT* v) override { return m_attrs ? m_attrs->GetItemByIndex(i, k, v) : E_UNEXPECTED; }
    STDMETHODIMP CopyAllItems(IMFAttributes* d) override { return m_attrs ? m_attrs->CopyAllItems(d) : E_UNEXPECTED; }
};

// -----------------------------------------------------------------------------
// AllDeckMediaStream (IMFMediaStream2 + IMFAttributes + IKsControl)
// -----------------------------------------------------------------------------
class AllDeckMediaStream final
    : public CAttributesMixin<IMFAttributes>
    , public IMFMediaStream2
    , public IKsControl
{
    volatile LONG m_ref = 1;
    SRWLOCK m_lock = SRWLOCK_INIT;
    DWORD m_index = 0;
    MF_STREAM_STATE m_state = MF_STREAM_STATE_STOPPED;
    GUID m_format = MFVideoFormat_NV12;
    uint32_t m_outW = 1920;
    uint32_t m_outH = 1080;

    IMFMediaSource* m_source = nullptr; // weak ref broken on Shutdown to avoid cycle
    IMFStreamDescriptor* m_descriptor = nullptr;
    IMFMediaEventQueue* m_queue = nullptr;
    IMFVideoSampleAllocatorEx* m_allocator = nullptr;

    // Read-only SHM reader (Frame Server / LOCAL SERVICE -> reads %ProgramData%\AllDeck\vcam_shm.bin)
    HANDLE m_shmFile = INVALID_HANDLE_VALUE;
    HANDLE m_shmMap = nullptr;
    const VcamShmLayout* m_shm = nullptr;
    LONG m_lastDeliveredSeq = -1;
    LONGLONG m_qpcFreq = 0;
    LONGLONG m_nextFrameQpc = 0;
    LONGLONG m_lastOpenTryMs = 0;

    static HRESULT MakeVideoMediaType(REFGUID subtype, uint32_t w, uint32_t h, uint32_t fps, IMFMediaType** ppType)
    {
        IMFMediaType* mt = nullptr;
        HRESULT hr = MFCreateMediaType(&mt);
        if (FAILED(hr)) return hr;
        bool isNv12 = (subtype == MFVideoFormat_NV12);
        uint32_t stride = isNv12 ? w : (w * 4u);
        uint32_t sampleSize = isNv12 ? ((w * h * 3u) / 2u) : (w * h * 4u);
        uint32_t bitrate = sampleSize * 8u * fps;

        mt->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video);
        mt->SetGUID(MF_MT_SUBTYPE, subtype);
        MFSetAttributeSize(mt, MF_MT_FRAME_SIZE, w, h);
        mt->SetUINT32(MF_MT_DEFAULT_STRIDE, stride);
        mt->SetUINT32(MF_MT_SAMPLE_SIZE, sampleSize);
        mt->SetUINT32(MF_MT_FIXED_SIZE_SAMPLES, TRUE);
        mt->SetUINT32(MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive);
        mt->SetUINT32(MF_MT_ALL_SAMPLES_INDEPENDENT, TRUE);
        MFSetAttributeRatio(mt, MF_MT_FRAME_RATE, fps, 1);
        MFSetAttributeRatio(mt, MF_MT_FRAME_RATE_RANGE_MIN, 15, 1);
        MFSetAttributeRatio(mt, MF_MT_FRAME_RATE_RANGE_MAX, fps, 1);
        mt->SetUINT32(MF_MT_AVG_BITRATE, bitrate);
        MFSetAttributeRatio(mt, MF_MT_PIXEL_ASPECT_RATIO, 1, 1);
        *ppType = mt;
        return S_OK;
    }

    void CloseShmReader()
    {
        if (m_shm) { UnmapViewOfFile(m_shm); m_shm = nullptr; }
        if (m_shmMap) { CloseHandle(m_shmMap); m_shmMap = nullptr; }
        if (m_shmFile != INVALID_HANDLE_VALUE) { CloseHandle(m_shmFile); m_shmFile = INVALID_HANDLE_VALUE; }
    }

    void TryOpenShmReader()
    {
        if (m_shm) return;
        LONGLONG now = (LONGLONG)GetTickCount64();
        if (now - m_lastOpenTryMs < 250) return;
        m_lastOpenTryMs = now;

        wchar_t path[MAX_PATH] = {};
        if (!GetShmFilePath(path, MAX_PATH)) return;

        HANDLE hf = CreateFileW(
            path,
            GENERIC_READ,
            FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
            nullptr,
            OPEN_EXISTING,
            FILE_ATTRIBUTE_NORMAL,
            nullptr);
        if (hf == INVALID_HANDLE_VALUE) return;

        LARGE_INTEGER sz{};
        if (!GetFileSizeEx(hf, &sz) || (size_t)sz.QuadPart < sizeof(VcamShmLayout))
        {
            CloseHandle(hf);
            return;
        }
        HANDLE hm = CreateFileMappingW(hf, nullptr, PAGE_READONLY, 0, 0, nullptr);
        if (!hm)
        {
            CloseHandle(hf);
            return;
        }
        const void* view = MapViewOfFile(hm, FILE_MAP_READ, 0, 0, sizeof(VcamShmLayout));
        if (!view)
        {
            CloseHandle(hm);
            CloseHandle(hf);
            return;
        }
        m_shmFile = hf;
        m_shmMap = hm;
        m_shm = static_cast<const VcamShmLayout*>(view);
    }

    void FillVideoBuffer(uint8_t* dst, LONG pitch, uint32_t outW, uint32_t outH, REFGUID fmt)
    {
        TryOpenShmReader();
        bool drew = false;
        if (m_shm && m_shm->magic == VCAM_SHM_MAGIC && m_shm->version == VCAM_SHM_VERSION && m_shm->active != 0)
        {
            LONGLONG hb = m_shm->heartbeatMs;
            LONGLONG now = (LONGLONG)GetTickCount64();
            if (now - hb < 3000)
            {
                for (int attempt = 0; attempt < 2; ++attempt)
                {
                    LONG seq1 = m_shm->seq;
                    MemoryBarrier();
                    if (seq1 <= 0) break;
                    uint32_t idx = (uint32_t)(seq1 & 1);
                    uint32_t sw = m_shm->slotW[idx];
                    uint32_t sh = m_shm->slotH[idx];
                    uint32_t sStride = m_shm->slotStride[idx];
                    if (sw >= 64 && sw <= VCAM_MAX_W && sh >= 64 && sh <= VCAM_MAX_H &&
                        sStride >= sw && (size_t)sStride * sh * 3 / 2 <= VCAM_SLOT_BYTES)
                    {
                        const uint8_t* srcY = m_shm->slots[idx];
                        const uint8_t* srcUV = srcY + (size_t)sStride * sh;
                        if (fmt == MFVideoFormat_NV12)
                            BlitNv12ToNv12(srcY, srcUV, sw, sh, sStride, dst, pitch, outW, outH);
                        else
                            BlitNv12ToRgb32(srcY, srcUV, sw, sh, sStride, dst, pitch, outW, outH);

                        MemoryBarrier();
                        LONG seq2 = m_shm->seq;
                        m_lastDeliveredSeq = seq1;
                        drew = true;
                        if (seq2 - seq1 <= 1) break; // clean snapshot (no writer wrap-around overwrite)
                    }
                    else
                    {
                        break;
                    }
                }
            }
            else if (now - hb > 5000)
            {
                // Host may have recreated the file -> reopen cleanly on next frame
                CloseShmReader();
            }
        }

        if (!drew)
        {
            if (fmt == MFVideoFormat_NV12) FillStandbyNv12(dst, pitch, outW, outH);
            else FillStandbyRgb32(dst, pitch, outW, outH);
        }
    }

    ~AllDeckMediaStream() override
    {
        CloseShmReader();
        SafeRelease(m_allocator);
        SafeRelease(m_queue);
        SafeRelease(m_descriptor);
        InterlockedDecrement(&g_moduleLock);
    }

public:
    AllDeckMediaStream()
    {
        InterlockedIncrement(&g_moduleLock);
        LARGE_INTEGER f{};
        QueryPerformanceFrequency(&f);
        m_qpcFreq = f.QuadPart > 0 ? f.QuadPart : 10000000LL;
    }

    HRESULT Initialize(IMFMediaSource* source, DWORD index)
    {
        if (!source) return E_POINTER;
        HRESULT hr = InitAttributes(16);
        if (FAILED(hr)) return hr;

        m_source = source;
        m_index = index;

        SetGUID(MF_DEVICESTREAM_STREAM_CATEGORY, PINNAME_VIDEO_CAPTURE);
        SetUINT32(MF_DEVICESTREAM_STREAM_ID, index);
        SetUINT32(MF_DEVICESTREAM_FRAMESERVER_SHARED, 1);
        SetUINT32(MF_DEVICESTREAM_ATTRIBUTE_FRAMESOURCE_TYPES, MFFrameSourceTypes_Color);

        hr = MFCreateEventQueue(&m_queue);
        if (FAILED(hr)) return hr;

        IMFMediaType* types[4] = {};
        hr = MakeVideoMediaType(MFVideoFormat_NV12, 1920, 1080, 30, &types[0]);
        if (SUCCEEDED(hr)) hr = MakeVideoMediaType(MFVideoFormat_NV12, 1280, 720, 30, &types[1]);
        if (SUCCEEDED(hr)) hr = MakeVideoMediaType(MFVideoFormat_RGB32, 1920, 1080, 30, &types[2]);
        if (SUCCEEDED(hr)) hr = MakeVideoMediaType(MFVideoFormat_RGB32, 1280, 720, 30, &types[3]);
        if (FAILED(hr))
        {
            for (auto*& t : types) SafeRelease(t);
            return hr;
        }

        hr = MFCreateStreamDescriptor(m_index, 4, types, &m_descriptor);
        if (SUCCEEDED(hr))
        {
            IMFMediaTypeHandler* handler = nullptr;
            hr = m_descriptor->GetMediaTypeHandler(&handler);
            if (SUCCEEDED(hr) && handler)
            {
                hr = handler->SetCurrentMediaType(types[0]);
                handler->Release();
            }
        }
        for (auto*& t : types) SafeRelease(t);
        return hr;
    }

    HRESULT SetAllocator(IUnknown* alloc)
    {
        if (!alloc) return E_POINTER;
        SrwLockGuard g(&m_lock);
        SafeRelease(m_allocator);
        return alloc->QueryInterface(IID_PPV_ARGS(&m_allocator));
    }

    MFSampleAllocatorUsage GetAllocatorUsage() const
    {
        return MFSampleAllocatorUsage_UsesProvidedAllocator;
    }

    HRESULT Start(IMFMediaType* type)
    {
        SrwLockGuard g(&m_lock);
        if (!m_queue || !m_allocator) return MF_E_SHUTDOWN;

        IMFMediaType* useType = type;
        IMFMediaType* ownedType = nullptr;
        if (!useType && m_descriptor)
        {
            IMFMediaTypeHandler* h = nullptr;
            if (SUCCEEDED(m_descriptor->GetMediaTypeHandler(&h)) && h)
            {
                h->GetCurrentMediaType(&ownedType);
                h->Release();
                useType = ownedType;
            }
        }
        if (useType)
        {
            GUID sub = MFVideoFormat_NV12;
            if (SUCCEEDED(useType->GetGUID(MF_MT_SUBTYPE, &sub))) m_format = sub;
            UINT32 w = 1920, h = 1080;
            if (SUCCEEDED(MFGetAttributeSize(useType, MF_MT_FRAME_SIZE, &w, &h)) && w >= 64 && h >= 64)
            {
                m_outW = w;
                m_outH = h;
            }
        }

        HRESULT hr = m_allocator->InitializeSampleAllocator(8, useType);
        SafeRelease(ownedType);
        if (FAILED(hr)) return hr;

        m_nextFrameQpc = 0;
        m_lastDeliveredSeq = -1;
        TryOpenShmReader();

        hr = m_queue->QueueEventParamVar(MEStreamStarted, GUID_NULL, S_OK, nullptr);
        if (FAILED(hr)) return hr;
        m_state = MF_STREAM_STATE_RUNNING;
        return S_OK;
    }

    HRESULT Stop()
    {
        SrwLockGuard g(&m_lock);
        if (!m_queue) return MF_E_SHUTDOWN;
        if (m_allocator) m_allocator->UninitializeSampleAllocator();
        CloseShmReader();
        m_state = MF_STREAM_STATE_STOPPED;
        return m_queue->QueueEventParamVar(MEStreamStopped, GUID_NULL, S_OK, nullptr);
    }

    void Shutdown()
    {
        SrwLockGuard g(&m_lock);
        CloseShmReader();
        if (m_allocator) { m_allocator->UninitializeSampleAllocator(); SafeRelease(m_allocator); }
        if (m_queue) { m_queue->Shutdown(); SafeRelease(m_queue); }
        SafeRelease(m_descriptor);
        m_source = nullptr;
        m_state = MF_STREAM_STATE_STOPPED;
    }

    // IUnknown
    STDMETHODIMP QueryInterface(REFIID riid, void** ppv) override
    {
        if (!ppv) return E_POINTER;
        *ppv = nullptr;
        if (riid == IID_IUnknown || riid == __uuidof(IMFMediaStream2) || riid == __uuidof(IMFMediaStream) || riid == __uuidof(IMFMediaEventGenerator))
            *ppv = static_cast<IMFMediaStream2*>(this);
        else if (riid == __uuidof(IMFAttributes))
            *ppv = static_cast<IMFAttributes*>(this);
        else if (riid == __uuidof(IKsControl))
            *ppv = static_cast<IKsControl*>(this);
        else
            return E_NOINTERFACE;
        AddRef();
        return S_OK;
    }

    STDMETHODIMP_(ULONG) AddRef() override { return (ULONG)InterlockedIncrement(&m_ref); }
    STDMETHODIMP_(ULONG) Release() override
    {
        ULONG c = (ULONG)InterlockedDecrement(&m_ref);
        if (c == 0) delete this;
        return c;
    }

    // IMFMediaEventGenerator
    STDMETHODIMP BeginGetEvent(IMFAsyncCallback* cb, IUnknown* st) override
    {
        SrwLockGuard g(&m_lock);
        return m_queue ? m_queue->BeginGetEvent(cb, st) : MF_E_SHUTDOWN;
    }
    STDMETHODIMP EndGetEvent(IMFAsyncResult* res, IMFMediaEvent** ev) override
    {
        if (!ev) return E_POINTER;
        *ev = nullptr;
        SrwLockGuard g(&m_lock);
        return m_queue ? m_queue->EndGetEvent(res, ev) : MF_E_SHUTDOWN;
    }
    STDMETHODIMP GetEvent(DWORD flags, IMFMediaEvent** ev) override
    {
        if (!ev) return E_POINTER;
        *ev = nullptr;
        SrwLockGuard g(&m_lock);
        return m_queue ? m_queue->GetEvent(flags, ev) : MF_E_SHUTDOWN;
    }
    STDMETHODIMP QueueEvent(MediaEventType met, REFGUID ext, HRESULT hrStatus, const PROPVARIANT* pv) override
    {
        SrwLockGuard g(&m_lock);
        return m_queue ? m_queue->QueueEventParamVar(met, ext, hrStatus, pv) : MF_E_SHUTDOWN;
    }

    // IMFMediaStream
    STDMETHODIMP GetMediaSource(IMFMediaSource** ppSrc) override
    {
        if (!ppSrc) return E_POINTER;
        *ppSrc = nullptr;
        SrwLockGuard g(&m_lock);
        if (!m_source) return MF_E_SHUTDOWN;
        m_source->AddRef();
        *ppSrc = m_source;
        return S_OK;
    }

    STDMETHODIMP GetStreamDescriptor(IMFStreamDescriptor** ppDesc) override
    {
        if (!ppDesc) return E_POINTER;
        *ppDesc = nullptr;
        SrwLockGuard g(&m_lock);
        if (!m_descriptor) return MF_E_SHUTDOWN;
        m_descriptor->AddRef();
        *ppDesc = m_descriptor;
        return S_OK;
    }

    STDMETHODIMP RequestSample(IUnknown* pToken) override
    {
        // Smart 30 FPS pacing OUTSIDE m_lock so Stop()/Shutdown() never stall!
        LARGE_INTEGER nowQpc{};
        QueryPerformanceCounter(&nowQpc);
        const LONGLONG frameTicks = m_qpcFreq / 30LL;
        if (m_nextFrameQpc > 0 && nowQpc.QuadPart < m_nextFrameQpc)
        {
            LONGLONG remMs = ((m_nextFrameQpc - nowQpc.QuadPart) * 1000LL) / m_qpcFreq;
            if (remMs > 1 && remMs < 50)
            {
                // Wake early (max 35 ms wait) if a fresh frame arrives from phone!
                LONGLONG waited = 0;
                while (waited < remMs)
                {
                    if (m_state != MF_STREAM_STATE_RUNNING) break;
                    if (m_shm && m_shm->magic == VCAM_SHM_MAGIC && m_shm->seq != m_lastDeliveredSeq && waited >= 8)
                        break;
                    DWORD sl = (DWORD)std::min<LONGLONG>(4, remMs - waited);
                    Sleep(sl);
                    waited += sl;
                }
            }
        }
        QueryPerformanceCounter(&nowQpc);
        m_nextFrameQpc = nowQpc.QuadPart + frameTicks;

        SrwLockGuard g(&m_lock);
        if (!m_allocator || !m_queue) return MF_E_SHUTDOWN;
        if (m_state != MF_STREAM_STATE_RUNNING) return MF_E_INVALIDREQUEST;

        IMFSample* sample = nullptr;
        HRESULT hr = m_allocator->AllocateSample(&sample);
        if (FAILED(hr) || !sample) return FAILED(hr) ? hr : E_OUTOFMEMORY;

        sample->SetSampleTime(MFGetSystemTime());
        sample->SetSampleDuration(333333);

        IMFMediaBuffer* buf = nullptr;
        hr = sample->GetBufferByIndex(0, &buf);
        if (SUCCEEDED(hr) && buf)
        {
            IMF2DBuffer2* buf2d = nullptr;
            if (SUCCEEDED(buf->QueryInterface(IID_PPV_ARGS(&buf2d))) && buf2d)
            {
                BYTE* scan = nullptr;
                LONG pitch = 0;
                BYTE* start = nullptr;
                DWORD len = 0;
                hr = buf2d->Lock2DSize(MF2DBuffer_LockFlags_Write, &scan, &pitch, &start, &len);
                if (SUCCEEDED(hr) && scan && pitch > 0)
                {
                    FillVideoBuffer(scan, pitch, m_outW, m_outH, m_format);
                    buf2d->Unlock2D();
                    DWORD actual = (m_format == MFVideoFormat_NV12)
                        ? (((DWORD)pitch * m_outH * 3u) / 2u)
                        : ((DWORD)pitch * m_outH);
                    if (actual <= len) buf->SetCurrentLength(actual);
                    else if (len > 0) buf->SetCurrentLength(len);
                }
                buf2d->Release();
            }
            else
            {
                BYTE* ptr = nullptr;
                DWORD maxLen = 0;
                hr = buf->Lock(&ptr, &maxLen, nullptr);
                if (SUCCEEDED(hr) && ptr)
                {
                    LONG pitch = (m_format == MFVideoFormat_NV12) ? (LONG)m_outW : (LONG)(m_outW * 4u);
                    DWORD need = (m_format == MFVideoFormat_NV12) ? ((m_outW * m_outH * 3u) / 2u) : (m_outW * m_outH * 4u);
                    if (maxLen >= need)
                    {
                        FillVideoBuffer(ptr, pitch, m_outW, m_outH, m_format);
                        buf->SetCurrentLength(need);
                    }
                    buf->Unlock();
                }
            }
            buf->Release();
        }

        if (SUCCEEDED(hr))
        {
            if (pToken) sample->SetUnknown(MFSampleExtension_Token, pToken);
            hr = m_queue->QueueEventParamUnk(MEMediaSample, GUID_NULL, S_OK, sample);
        }
        sample->Release();
        return hr;
    }

    // IMFMediaStream2
    STDMETHODIMP SetStreamState(MF_STREAM_STATE value) override
    {
        if (m_state == value) return S_OK;
        switch (value)
        {
        case MF_STREAM_STATE_PAUSED:
            if (m_state != MF_STREAM_STATE_RUNNING) return MF_E_INVALID_STATE_TRANSITION;
            m_state = value;
            return S_OK;
        case MF_STREAM_STATE_RUNNING:
            return Start(nullptr);
        case MF_STREAM_STATE_STOPPED:
            return Stop();
        default:
            return MF_E_INVALID_STATE_TRANSITION;
        }
    }

    STDMETHODIMP GetStreamState(MF_STREAM_STATE* value) override
    {
        if (!value) return E_POINTER;
        *value = m_state;
        return S_OK;
    }

    // IKsControl
    STDMETHODIMP KsProperty(PKSPROPERTY prop, ULONG, LPVOID, ULONG, ULONG* bytesRet) override
    {
        if (!prop || !bytesRet) return E_POINTER;
        *bytesRet = 0;
        return HRESULT_FROM_WIN32(ERROR_SET_NOT_FOUND);
    }
    STDMETHODIMP KsMethod(PKSMETHOD meth, ULONG, LPVOID, ULONG, ULONG* bytesRet) override
    {
        if (!meth || !bytesRet) return E_POINTER;
        *bytesRet = 0;
        return HRESULT_FROM_WIN32(ERROR_SET_NOT_FOUND);
    }
    STDMETHODIMP KsEvent(PKSEVENT, ULONG, LPVOID, ULONG, ULONG* bytesRet) override
    {
        if (!bytesRet) return E_POINTER;
        *bytesRet = 0;
        return HRESULT_FROM_WIN32(ERROR_SET_NOT_FOUND);
    }
};

// -----------------------------------------------------------------------------
// AllDeckMediaSource (IMFMediaSourceEx + IMFAttributes + IMFGetService + IKsControl + IMFSampleAllocatorControl)
// -----------------------------------------------------------------------------
class AllDeckMediaSource final
    : public CAttributesMixin<IMFAttributes>
    , public IMFMediaSourceEx
    , public IMFGetService
    , public IKsControl
    , public IMFSampleAllocatorControl
{
    volatile LONG m_ref = 1;
    SRWLOCK m_lock = SRWLOCK_INIT;
    AllDeckMediaStream* m_stream = nullptr;
    IMFMediaEventQueue* m_queue = nullptr;
    IMFPresentationDescriptor* m_descriptor = nullptr;

    ~AllDeckMediaSource() override
    {
        if (m_stream) { m_stream->Shutdown(); SafeRelease(m_stream); }
        SafeRelease(m_queue);
        SafeRelease(m_descriptor);
        InterlockedDecrement(&g_moduleLock);
    }

public:
    AllDeckMediaSource() { InterlockedIncrement(&g_moduleLock); }

    HRESULT Initialize(IMFAttributes* attrs)
    {
        HRESULT hr = InitAttributes(16);
        if (FAILED(hr)) return hr;
        if (attrs)
        {
            hr = attrs->CopyAllItems(static_cast<IMFAttributes*>(this));
            if (FAILED(hr)) return hr;
        }

        // Register sensor profiles (Legacy <=30fps & HighFrameRate) required by Windows 11 Frame Server
        // Resolved dynamically from mfsensorgroup.dll so the DLL loads cleanly even on Windows 10.
        HMODULE hSg = GetModuleHandleW(L"mfsensorgroup.dll");
        if (!hSg) hSg = LoadLibraryW(L"mfsensorgroup.dll");
        if (hSg)
        {
            typedef HRESULT (STDAPICALLTYPE* PFN_CreateCol)(IMFSensorProfileCollection**);
            typedef HRESULT (STDAPICALLTYPE* PFN_CreateProf)(REFGUID, UINT32, LPCWSTR, IMFSensorProfile**);
            auto pfnCol = reinterpret_cast<PFN_CreateCol>(GetProcAddress(hSg, "MFCreateSensorProfileCollection"));
            auto pfnProf = reinterpret_cast<PFN_CreateProf>(GetProcAddress(hSg, "MFCreateSensorProfile"));
            IMFSensorProfileCollection* col = nullptr;
            if (pfnCol && pfnProf && SUCCEEDED(pfnCol(&col)) && col)
            {
                IMFSensorProfile* p1 = nullptr;
                if (SUCCEEDED(pfnProf(KSCAMERAPROFILE_Legacy, 0, nullptr, &p1)) && p1)
                {
                    p1->AddProfileFilter(0, L"((RES==;FRT<=30,1;SUT==))");
                    col->AddProfile(p1);
                    p1->Release();
                }
                IMFSensorProfile* p2 = nullptr;
                if (SUCCEEDED(pfnProf(KSCAMERAPROFILE_HighFrameRate, 0, nullptr, &p2)) && p2)
                {
                    p2->AddProfileFilter(0, L"((RES==;FRT>=30,1;SUT==))");
                    col->AddProfile(p2);
                    p2->Release();
                }
                SetUnknown(MF_DEVICEMFT_SENSORPROFILE_COLLECTION, col);
                col->Release();
            }
        }

        m_stream = new (std::nothrow) AllDeckMediaStream();
        if (!m_stream) return E_OUTOFMEMORY;
        hr = m_stream->Initialize(static_cast<IMFMediaSource*>(this), 0);
        if (FAILED(hr)) return hr;

        IMFStreamDescriptor* sd = nullptr;
        hr = m_stream->GetStreamDescriptor(&sd);
        if (FAILED(hr)) return hr;

        hr = MFCreatePresentationDescriptor(1, &sd, &m_descriptor);
        sd->Release();
        if (FAILED(hr)) return hr;

        return MFCreateEventQueue(&m_queue);
    }

    // IUnknown
    STDMETHODIMP QueryInterface(REFIID riid, void** ppv) override
    {
        if (!ppv) return E_POINTER;
        *ppv = nullptr;
        if (riid == IID_IUnknown || riid == __uuidof(IMFMediaSourceEx) || riid == __uuidof(IMFMediaSource) || riid == __uuidof(IMFMediaEventGenerator))
            *ppv = static_cast<IMFMediaSourceEx*>(this);
        else if (riid == __uuidof(IMFAttributes))
            *ppv = static_cast<IMFAttributes*>(this);
        else if (riid == __uuidof(IMFGetService))
            *ppv = static_cast<IMFGetService*>(this);
        else if (riid == __uuidof(IKsControl))
            *ppv = static_cast<IKsControl*>(this);
        else if (riid == __uuidof(IMFSampleAllocatorControl))
            *ppv = static_cast<IMFSampleAllocatorControl*>(this);
        else
            return E_NOINTERFACE;
        AddRef();
        return S_OK;
    }

    STDMETHODIMP_(ULONG) AddRef() override { return (ULONG)InterlockedIncrement(&m_ref); }
    STDMETHODIMP_(ULONG) Release() override
    {
        ULONG c = (ULONG)InterlockedDecrement(&m_ref);
        if (c == 0) delete this;
        return c;
    }

    // IMFMediaEventGenerator
    STDMETHODIMP BeginGetEvent(IMFAsyncCallback* cb, IUnknown* st) override
    {
        SrwLockGuard g(&m_lock);
        return m_queue ? m_queue->BeginGetEvent(cb, st) : MF_E_SHUTDOWN;
    }
    STDMETHODIMP EndGetEvent(IMFAsyncResult* res, IMFMediaEvent** ev) override
    {
        if (!ev) return E_POINTER;
        *ev = nullptr;
        SrwLockGuard g(&m_lock);
        return m_queue ? m_queue->EndGetEvent(res, ev) : MF_E_SHUTDOWN;
    }
    STDMETHODIMP GetEvent(DWORD flags, IMFMediaEvent** ev) override
    {
        if (!ev) return E_POINTER;
        *ev = nullptr;
        SrwLockGuard g(&m_lock);
        return m_queue ? m_queue->GetEvent(flags, ev) : MF_E_SHUTDOWN;
    }
    STDMETHODIMP QueueEvent(MediaEventType met, REFGUID ext, HRESULT hrStatus, const PROPVARIANT* pv) override
    {
        SrwLockGuard g(&m_lock);
        return m_queue ? m_queue->QueueEventParamVar(met, ext, hrStatus, pv) : MF_E_SHUTDOWN;
    }

    // IMFMediaSource
    STDMETHODIMP CreatePresentationDescriptor(IMFPresentationDescriptor** ppPD) override
    {
        if (!ppPD) return E_POINTER;
        *ppPD = nullptr;
        SrwLockGuard g(&m_lock);
        return m_descriptor ? m_descriptor->Clone(ppPD) : MF_E_SHUTDOWN;
    }

    STDMETHODIMP GetCharacteristics(DWORD* pdw) override
    {
        if (!pdw) return E_POINTER;
        *pdw = MFMEDIASOURCE_IS_LIVE;
        return S_OK;
    }

    STDMETHODIMP Pause() override { return MF_E_INVALID_STATE_TRANSITION; }

    STDMETHODIMP Shutdown() override
    {
        SrwLockGuard g(&m_lock);
        if (!m_queue) return MF_E_SHUTDOWN;
        m_queue->Shutdown();
        SafeRelease(m_queue);
        if (m_stream) m_stream->Shutdown();
        SafeRelease(m_descriptor);
        return S_OK;
    }

    STDMETHODIMP Start(IMFPresentationDescriptor* pd, const GUID* timeFmt, const PROPVARIANT* startPos) override
    {
        if (!pd || !startPos) return E_POINTER;
        if (timeFmt && *timeFmt != GUID_NULL) return E_INVALIDARG;
        SrwLockGuard g(&m_lock);
        if (!m_queue || !m_descriptor || !m_stream) return MF_E_SHUTDOWN;

        DWORD count = 0;
        HRESULT hr = pd->GetStreamDescriptorCount(&count);
        if (FAILED(hr) || count != 1) return FAILED(hr) ? hr : E_INVALIDARG;

        IMFStreamDescriptor* desc = nullptr;
        BOOL selected = FALSE;
        hr = pd->GetStreamDescriptorByIndex(0, &selected, &desc);
        if (FAILED(hr)) return hr;

        DWORD sid = 0;
        hr = desc->GetStreamIdentifier(&sid);
        if (FAILED(hr) || sid != 0) { desc->Release(); return E_FAIL; }

        BOOL thisSelected = FALSE;
        IMFStreamDescriptor* ownDesc = nullptr;
        hr = m_descriptor->GetStreamDescriptorByIndex(0, &thisSelected, &ownDesc);
        SafeRelease(ownDesc);
        if (FAILED(hr)) { desc->Release(); return hr; }

        MF_STREAM_STATE st = MF_STREAM_STATE_STOPPED;
        m_stream->GetStreamState(&st);
        if (thisSelected && st == MF_STREAM_STATE_STOPPED) thisSelected = FALSE;
        else if (!thisSelected && st != MF_STREAM_STATE_STOPPED) thisSelected = TRUE;

        if (selected != thisSelected)
        {
            if (selected)
            {
                m_descriptor->SelectStream(0);
                hr = m_queue->QueueEventParamUnk(MENewStream, GUID_NULL, S_OK, static_cast<IMFMediaStream2*>(m_stream));
                if (SUCCEEDED(hr))
                {
                    IMFMediaTypeHandler* handler = nullptr;
                    IMFMediaType* curType = nullptr;
                    if (SUCCEEDED(desc->GetMediaTypeHandler(&handler)) && handler)
                    {
                        handler->GetCurrentMediaType(&curType);
                        handler->Release();
                    }
                    hr = m_stream->Start(curType);
                    SafeRelease(curType);
                }
            }
            else
            {
                m_descriptor->DeselectStream(0);
                hr = m_stream->Stop();
            }
        }
        desc->Release();
        if (FAILED(hr)) return hr;

        PROPVARIANT tv;
        PropVariantInit(&tv);
        tv.vt = VT_I8;
        tv.hVal.QuadPart = MFGetSystemTime();
        hr = m_queue->QueueEventParamVar(MESourceStarted, GUID_NULL, S_OK, &tv);
        PropVariantClear(&tv);
        return hr;
    }

    STDMETHODIMP Stop() override
    {
        SrwLockGuard g(&m_lock);
        if (!m_queue || !m_descriptor || !m_stream) return MF_E_SHUTDOWN;
        m_stream->Stop();
        m_descriptor->DeselectStream(0);

        PROPVARIANT tv;
        PropVariantInit(&tv);
        tv.vt = VT_I8;
        tv.hVal.QuadPart = MFGetSystemTime();
        HRESULT hr = m_queue->QueueEventParamVar(MESourceStopped, GUID_NULL, S_OK, &tv);
        PropVariantClear(&tv);
        return hr;
    }

    // IMFMediaSourceEx
    STDMETHODIMP GetSourceAttributes(IMFAttributes** ppAttrs) override
    {
        if (!ppAttrs) return E_POINTER;
        SrwLockGuard g(&m_lock);
        return QueryInterface(IID_PPV_ARGS(ppAttrs));
    }

    STDMETHODIMP GetStreamAttributes(DWORD id, IMFAttributes** ppAttrs) override
    {
        if (!ppAttrs) return E_POINTER;
        *ppAttrs = nullptr;
        SrwLockGuard g(&m_lock);
        if (id != 0 || !m_stream) return E_FAIL;
        return m_stream->QueryInterface(IID_PPV_ARGS(ppAttrs));
    }

    STDMETHODIMP SetD3DManager(IUnknown* pManager) override
    {
        if (!pManager) return E_POINTER;
        // Intentionally stay on CPU 2D allocator so Frame Server consumes NV12 system-memory samples cleanly on all GPUs.
        return S_OK;
    }

    // IMFGetService
    STDMETHODIMP GetService(REFGUID, REFIID, LPVOID* ppv) override
    {
        if (ppv) *ppv = nullptr;
        return MF_E_UNSUPPORTED_SERVICE;
    }

    // IMFSampleAllocatorControl
    STDMETHODIMP SetDefaultAllocator(DWORD id, IUnknown* pAlloc) override
    {
        if (!pAlloc) return E_POINTER;
        SrwLockGuard g(&m_lock);
        if (id != 0 || !m_stream) return E_FAIL;
        return m_stream->SetAllocator(pAlloc);
    }

    STDMETHODIMP GetAllocatorUsage(DWORD id, DWORD* pdwIn, MFSampleAllocatorUsage* peUsage) override
    {
        if (!pdwIn || !peUsage) return E_POINTER;
        SrwLockGuard g(&m_lock);
        if (id != 0 || !m_stream) return E_FAIL;
        *pdwIn = 0;
        *peUsage = m_stream->GetAllocatorUsage();
        return S_OK;
    }

    // IKsControl
    STDMETHODIMP KsProperty(PKSPROPERTY prop, ULONG, LPVOID, ULONG, ULONG* bytesRet) override
    {
        if (!prop || !bytesRet) return E_POINTER;
        *bytesRet = 0;
        return HRESULT_FROM_WIN32(ERROR_SET_NOT_FOUND);
    }
    STDMETHODIMP KsMethod(PKSMETHOD meth, ULONG, LPVOID, ULONG, ULONG* bytesRet) override
    {
        if (!meth || !bytesRet) return E_POINTER;
        *bytesRet = 0;
        return HRESULT_FROM_WIN32(ERROR_SET_NOT_FOUND);
    }
    STDMETHODIMP KsEvent(PKSEVENT, ULONG, LPVOID, ULONG, ULONG* bytesRet) override
    {
        if (!bytesRet) return E_POINTER;
        *bytesRet = 0;
        return HRESULT_FROM_WIN32(ERROR_SET_NOT_FOUND);
    }
};

// -----------------------------------------------------------------------------
// AllDeckActivator (IMFActivate)
// -----------------------------------------------------------------------------
class AllDeckActivator final : public CAttributesMixin<IMFActivate>
{
    volatile LONG m_ref = 1;
    AllDeckMediaSource* m_source = nullptr;

    ~AllDeckActivator() override
    {
        SafeRelease(m_source);
        InterlockedDecrement(&g_moduleLock);
    }

public:
    AllDeckActivator() { InterlockedIncrement(&g_moduleLock); }

    HRESULT Initialize()
    {
        HRESULT hr = InitAttributes(8);
        if (FAILED(hr)) return hr;

        SetUINT32(MF_VIRTUALCAMERA_PROVIDE_ASSOCIATED_CAMERA_SOURCES, 1);
        SetGUID(MFT_TRANSFORM_CLSID_Attribute, CLSID_AllDeckVCam);

        m_source = new (std::nothrow) AllDeckMediaSource();
        if (!m_source) return E_OUTOFMEMORY;
        return m_source->Initialize(static_cast<IMFAttributes*>(this));
    }

    STDMETHODIMP QueryInterface(REFIID riid, void** ppv) override
    {
        if (!ppv) return E_POINTER;
        *ppv = nullptr;
        if (riid == IID_IUnknown || riid == __uuidof(IMFActivate) || riid == __uuidof(IMFAttributes))
            *ppv = static_cast<IMFActivate*>(this);
        else
            return E_NOINTERFACE;
        AddRef();
        return S_OK;
    }

    STDMETHODIMP_(ULONG) AddRef() override { return (ULONG)InterlockedIncrement(&m_ref); }
    STDMETHODIMP_(ULONG) Release() override
    {
        ULONG c = (ULONG)InterlockedDecrement(&m_ref);
        if (c == 0) delete this;
        return c;
    }

    STDMETHODIMP ActivateObject(REFIID riid, void** ppv) override
    {
        if (!ppv) return E_POINTER;
        *ppv = nullptr;
        if (!m_source) return E_UNEXPECTED;
        return m_source->QueryInterface(riid, ppv);
    }

    STDMETHODIMP ShutdownObject() override { return S_OK; }

    STDMETHODIMP DetachObject() override
    {
        SafeRelease(m_source);
        return S_OK;
    }
};

// -----------------------------------------------------------------------------
// COM Class Factory & Standard Exports
// -----------------------------------------------------------------------------
class AllDeckClassFactory final : public IClassFactory
{
    volatile LONG m_ref = 1;
    ~AllDeckClassFactory() { InterlockedDecrement(&g_moduleLock); }

public:
    AllDeckClassFactory() { InterlockedIncrement(&g_moduleLock); }

    STDMETHODIMP QueryInterface(REFIID riid, void** ppv) override
    {
        if (!ppv) return E_POINTER;
        *ppv = nullptr;
        if (riid == IID_IUnknown || riid == IID_IClassFactory)
            *ppv = static_cast<IClassFactory*>(this);
        else
            return E_NOINTERFACE;
        AddRef();
        return S_OK;
    }

    STDMETHODIMP_(ULONG) AddRef() override { return (ULONG)InterlockedIncrement(&m_ref); }
    STDMETHODIMP_(ULONG) Release() override
    {
        ULONG c = (ULONG)InterlockedDecrement(&m_ref);
        if (c == 0) delete this;
        return c;
    }

    STDMETHODIMP CreateInstance(IUnknown* outer, REFIID riid, void** ppv) override
    {
        if (!ppv) return E_POINTER;
        *ppv = nullptr;
        if (outer) return CLASS_E_NOAGGREGATION;

        auto* act = new (std::nothrow) AllDeckActivator();
        if (!act) return E_OUTOFMEMORY;
        HRESULT hr = act->Initialize();
        if (SUCCEEDED(hr)) hr = act->QueryInterface(riid, ppv);
        act->Release();
        return hr;
    }

    STDMETHODIMP LockServer(BOOL fLock) override
    {
        if (fLock) InterlockedIncrement(&g_moduleLock);
        else InterlockedDecrement(&g_moduleLock);
        return S_OK;
    }
};

STDAPI DllCanUnloadNow()
{
    return g_moduleLock == 0 ? S_OK : S_FALSE;
}

STDAPI DllGetClassObject(REFCLSID rclsid, REFIID riid, LPVOID* ppv)
{
    if (!ppv) return E_POINTER;
    *ppv = nullptr;
    if (rclsid != CLSID_AllDeckVCam) return CLASS_E_CLASSNOTAVAILABLE;

    auto* f = new (std::nothrow) AllDeckClassFactory();
    if (!f) return E_OUTOFMEMORY;
    HRESULT hr = f->QueryInterface(riid, ppv);
    f->Release();
    return hr;
}

STDAPI DllRegisterServer()
{
    wchar_t dllPath[MAX_PATH] = {};
    DWORD len = GetModuleFileNameW(g_hModule, dllPath, MAX_PATH);
    if (len == 0 || len >= MAX_PATH) return E_FAIL;

    wchar_t subKey[256] = {};
    _snwprintf_s(subKey, _countof(subKey), _TRUNCATE, L"Software\\Classes\\CLSID\\%s\\InprocServer32", CLSID_ALLDECK_VCAM_STR);

    HKEY hKey = nullptr;
    LSTATUS st = RegCreateKeyExW(HKEY_LOCAL_MACHINE, subKey, 0, nullptr, 0, KEY_WRITE, nullptr, &hKey, nullptr);
    if (st != ERROR_SUCCESS) return HRESULT_FROM_WIN32(st);

    st = RegSetValueExW(hKey, nullptr, 0, REG_SZ, reinterpret_cast<const BYTE*>(dllPath), (DWORD)((wcslen(dllPath) + 1) * sizeof(wchar_t)));
    if (st == ERROR_SUCCESS)
    {
        const wchar_t* model = L"Both";
        st = RegSetValueExW(hKey, L"ThreadingModel", 0, REG_SZ, reinterpret_cast<const BYTE*>(model), (DWORD)((wcslen(model) + 1) * sizeof(wchar_t)));
    }
    RegCloseKey(hKey);
    return HRESULT_FROM_WIN32(st);
}

STDAPI DllUnregisterServer()
{
    wchar_t subKey[256] = {};
    _snwprintf_s(subKey, _countof(subKey), _TRUNCATE, L"Software\\Classes\\CLSID\\%s", CLSID_ALLDECK_VCAM_STR);
    LSTATUS st = RegDeleteTreeW(HKEY_LOCAL_MACHINE, subKey);
    if (st == ERROR_FILE_NOT_FOUND || st == ERROR_PATH_NOT_FOUND) return S_OK;
    return HRESULT_FROM_WIN32(st);
}

// =============================================================================
// HOST BRIDGE (Loaded in-process by AllDeck.exe — User Session)
// =============================================================================
typedef HRESULT (STDAPICALLTYPE* PFN_MFCreateVirtualCamera)(
    MFVirtualCameraType,
    MFVirtualCameraLifetime,
    MFVirtualCameraAccess,
    LPCWSTR,
    LPCWSTR,
    const GUID*,
    ULONG,
    IMFVirtualCamera**);

static SRWLOCK g_hostLock = SRWLOCK_INIT;
static bool g_hostMfStarted = false;
static HMODULE g_mfSensorMod = nullptr;
static IMFVirtualCamera* g_vcam = nullptr;

static HANDLE g_hostShmFile = INVALID_HANDLE_VALUE;
static HANDLE g_hostShmMap = nullptr;
static VcamShmLayout* g_hostShm = nullptr;
static wchar_t g_hostShmPath[MAX_PATH] = {};

// H.264 Decoder MFT state (reused across frames, zero per-frame allocations)
static IMFTransform* g_h264Dec = nullptr;
static IMFSample* g_decInSample = nullptr;
static DWORD g_decInCap = 0;
static IMFSample* g_decOutSample = nullptr;
static DWORD g_decOutCap = 0;
static uint32_t g_decCodedW = 0;
static uint32_t g_decCodedH = 0;
static uint32_t g_decDispW = 0;
static uint32_t g_decDispH = 0;
static uint32_t g_decStride = 0;
static uint32_t g_decOutSize = 0;
static uint32_t g_decHintW = 0;
static uint32_t g_decHintH = 0;
static bool g_decProvidesSamples = false;

// WIC JPEG Fallback state
static IWICImagingFactory* g_wicFactory = nullptr;
static std::vector<uint8_t> g_bgraTmp;
static std::vector<uint8_t> g_nv12Tmp;

static wchar_t g_lastErr[256] = {};

static void SetHostError(const wchar_t* msg, HRESULT hr = S_OK)
{
    if (FAILED(hr))
        _snwprintf_s(g_lastErr, _countof(g_lastErr), _TRUNCATE, L"%s (0x%08X)", msg, (unsigned)hr);
    else
        _snwprintf_s(g_lastErr, _countof(g_lastErr), _TRUNCATE, L"%s", msg);
}

static PFN_MFCreateVirtualCamera ResolveCreateVirtualCamera()
{
    if (!g_mfSensorMod) g_mfSensorMod = LoadLibraryW(L"mfsensorgroup.dll");
    if (!g_mfSensorMod) return nullptr;
    return reinterpret_cast<PFN_MFCreateVirtualCamera>(GetProcAddress(g_mfSensorMod, "MFCreateVirtualCamera"));
}

static bool IsComClsidRegistered()
{
    wchar_t subKey[256] = {};
    _snwprintf_s(subKey, _countof(subKey), _TRUNCATE, L"Software\\Classes\\CLSID\\%s\\InprocServer32", CLSID_ALLDECK_VCAM_STR);
    HKEY hKey = nullptr;
    if (RegOpenKeyExW(HKEY_LOCAL_MACHINE, subKey, 0, KEY_READ, &hKey) != ERROR_SUCCESS)
        return false;
    wchar_t val[MAX_PATH] = {};
    DWORD cb = sizeof(val);
    DWORD type = 0;
    bool ok = (RegQueryValueExW(hKey, nullptr, nullptr, &type, reinterpret_cast<BYTE*>(val), &cb) == ERROR_SUCCESS &&
               type == REG_SZ && val[0] != 0 && GetFileAttributesW(val) != INVALID_FILE_ATTRIBUTES);
    RegCloseKey(hKey);
    return ok;
}

static void CloseHostShmLocked()
{
    if (g_hostShm)
    {
        g_hostShm->active = 0;
        MemoryBarrier();
        UnmapViewOfFile(g_hostShm);
        g_hostShm = nullptr;
    }
    if (g_hostShmMap) { CloseHandle(g_hostShmMap); g_hostShmMap = nullptr; }
    if (g_hostShmFile != INVALID_HANDLE_VALUE) { CloseHandle(g_hostShmFile); g_hostShmFile = INVALID_HANDLE_VALUE; }
    if (g_hostShmPath[0] != 0)
    {
        DeleteFileW(g_hostShmPath);
        g_hostShmPath[0] = 0;
    }
}

static bool OpenHostShmLocked()
{
    CloseHostShmLocked();
    EnsureShmDirectory();
    if (!GetShmFilePath(g_hostShmPath, MAX_PATH)) return false;

    HANDLE hf = CreateFileW(
        g_hostShmPath,
        GENERIC_READ | GENERIC_WRITE,
        FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
        nullptr,
        CREATE_ALWAYS,
        FILE_ATTRIBUTE_TEMPORARY,
        nullptr);
    if (hf == INVALID_HANDLE_VALUE)
    {
        SetHostError(L"Cannot create Pro Webcam shared buffer", HRESULT_FROM_WIN32(GetLastError()));
        g_hostShmPath[0] = 0;
        return false;
    }

    LARGE_INTEGER sz{};
    sz.QuadPart = (LONGLONG)sizeof(VcamShmLayout);
    if (!SetFilePointerEx(hf, sz, nullptr, FILE_BEGIN) || !SetEndOfFile(hf))
    {
        SetHostError(L"Cannot size Pro Webcam shared buffer", HRESULT_FROM_WIN32(GetLastError()));
        CloseHandle(hf);
        DeleteFileW(g_hostShmPath);
        g_hostShmPath[0] = 0;
        return false;
    }

    HANDLE hm = CreateFileMappingW(hf, nullptr, PAGE_READWRITE, 0, (DWORD)sizeof(VcamShmLayout), nullptr);
    if (!hm)
    {
        SetHostError(L"Cannot map Pro Webcam shared buffer", HRESULT_FROM_WIN32(GetLastError()));
        CloseHandle(hf);
        DeleteFileW(g_hostShmPath);
        g_hostShmPath[0] = 0;
        return false;
    }

    void* view = MapViewOfFile(hm, FILE_MAP_ALL_ACCESS, 0, 0, sizeof(VcamShmLayout));
    if (!view)
    {
        SetHostError(L"Cannot map Pro Webcam view", HRESULT_FROM_WIN32(GetLastError()));
        CloseHandle(hm);
        CloseHandle(hf);
        DeleteFileW(g_hostShmPath);
        g_hostShmPath[0] = 0;
        return false;
    }

    g_hostShmFile = hf;
    g_hostShmMap = hm;
    g_hostShm = static_cast<VcamShmLayout*>(view);
    std::memset(g_hostShm, 0, offsetof(VcamShmLayout, slots));
    g_hostShm->magic = VCAM_SHM_MAGIC;
    g_hostShm->version = VCAM_SHM_VERSION;
    g_hostShm->seq = 0;
    g_hostShm->heartbeatMs = (LONGLONG)GetTickCount64();
    MemoryBarrier();
    g_hostShm->active = 1;
    return true;
}

static void PublishNv12ToHostShmLocked(
    const uint8_t* srcY, const uint8_t* srcUV, uint32_t srcW, uint32_t srcH, uint32_t srcStride,
    int rotDeg, int mirror)
{
    if (!g_hostShm || g_hostShm->active == 0) return;
    if (srcW < 64 || srcH < 64 || srcW > VCAM_MAX_W || srcH > VCAM_MAX_H) return;

    LONG nextSeq = g_hostShm->seq + 1;
    uint32_t slotIdx = (uint32_t)(nextSeq & 1);
    uint32_t outW = 1920, outH = 1080;
    TransformNv12IntoSlot(srcY, srcUV, srcW, srcH, srcStride, rotDeg, mirror, g_hostShm->slots[slotIdx], outW, outH);

    g_hostShm->slotW[slotIdx] = outW;
    g_hostShm->slotH[slotIdx] = outH;
    g_hostShm->slotStride[slotIdx] = outW;
    g_hostShm->heartbeatMs = (LONGLONG)GetTickCount64();
    MemoryBarrier();
    g_hostShm->seq = nextSeq;
}

static void DestroyH264DecoderLocked()
{
    if (g_h264Dec)
    {
        g_h264Dec->ProcessMessage(MFT_MESSAGE_NOTIFY_END_OF_STREAM, 0);
        g_h264Dec->ProcessMessage(MFT_MESSAGE_COMMAND_FLUSH, 0);
        SafeRelease(g_h264Dec);
    }
    SafeRelease(g_decInSample);
    g_decInCap = 0;
    SafeRelease(g_decOutSample);
    g_decOutCap = 0;
    g_decCodedW = g_decCodedH = g_decDispW = g_decDispH = g_decStride = g_decOutSize = 0;
    g_decHintW = g_decHintH = 0;
    g_decProvidesSamples = false;
}

static bool ConfigureH264OutputLocked()
{
    if (!g_h264Dec) return false;
    for (DWORD i = 0; i < 16; ++i)
    {
        IMFMediaType* ot = nullptr;
        HRESULT hr = g_h264Dec->GetOutputAvailableType(0, i, &ot);
        if (FAILED(hr) || !ot) break;
        GUID sub = GUID_NULL;
        ot->GetGUID(MF_MT_SUBTYPE, &sub);
        if (sub == MFVideoFormat_NV12)
        {
            hr = g_h264Dec->SetOutputType(0, ot, 0);
            if (SUCCEEDED(hr))
            {
                UINT32 cw = 0, ch = 0;
                MFGetAttributeSize(ot, MF_MT_FRAME_SIZE, &cw, &ch);
                g_decCodedW = cw > 0 ? cw : (g_decHintW > 0 ? g_decHintW : 1920);
                g_decCodedH = ch > 0 ? ch : (g_decHintH > 0 ? g_decHintH : 1080);

                // Respect MF_MT_MINIMUM_DISPLAY_APERTURE so 1088-coded 1080p has zero bottom green bar!
                MFVideoArea area{};
                UINT32 blobSz = 0;
                if (SUCCEEDED(ot->GetBlob(MF_MT_MINIMUM_DISPLAY_APERTURE, reinterpret_cast<UINT8*>(&area), sizeof(area), &blobSz)) &&
                    area.Area.cx > 0 && area.Area.cy > 0)
                {
                    g_decDispW = std::min<uint32_t>((uint32_t)area.Area.cx, g_decCodedW);
                    g_decDispH = std::min<uint32_t>((uint32_t)area.Area.cy, g_decCodedH);
                }
                else
                {
                    g_decDispW = g_decCodedW;
                    g_decDispH = g_decCodedH;
                }
                if (g_decDispH == 1088 && g_decHintH == 1080) g_decDispH = 1080;
                g_decDispW &= ~1u;
                g_decDispH &= ~1u;

                UINT32 st = 0;
                if (SUCCEEDED(ot->GetUINT32(MF_MT_DEFAULT_STRIDE, &st)) && st >= g_decCodedW)
                    g_decStride = st;
                else
                    g_decStride = g_decCodedW;

                MFT_OUTPUT_STREAM_INFO osi{};
                if (SUCCEEDED(g_h264Dec->GetOutputStreamInfo(0, &osi)))
                {
                    g_decProvidesSamples = (osi.dwFlags & (MFT_OUTPUT_STREAM_PROVIDES_SAMPLES | MFT_OUTPUT_STREAM_CAN_PROVIDE_SAMPLES)) != 0;
                    uint32_t calc = (g_decStride * g_decCodedH * 3u) / 2u;
                    g_decOutSize = std::max<uint32_t>(osi.cbSize, calc);
                }
                else
                {
                    g_decProvidesSamples = false;
                    g_decOutSize = (g_decStride * g_decCodedH * 3u) / 2u;
                }

                ot->Release();
                return true;
            }
        }
        ot->Release();
    }
    return false;
}

static bool EnsureH264DecoderLocked(uint32_t hintW, uint32_t hintH)
{
    if (g_h264Dec && hintW == g_decHintW && hintH == g_decHintH) return true;
    DestroyH264DecoderLocked();

    HRESULT hr = CoCreateInstance(CLSID_CMSH264DecoderMFT, nullptr, CLSCTX_INPROC_SERVER, IID_PPV_ARGS(&g_h264Dec));
    if (FAILED(hr) || !g_h264Dec)
    {
        SetHostError(L"Cannot create Windows H.264 decoder MFT", hr);
        return false;
    }

    IMFAttributes* decAttrs = nullptr;
    if (SUCCEEDED(g_h264Dec->GetAttributes(&decAttrs)) && decAttrs)
    {
        static const GUID kAVLowLatencyMode = { 0x9c27891a, 0xed7a, 0x40e1, { 0x88, 0xe8, 0xb2, 0x27, 0x27, 0xa0, 0x24, 0xee } };
        decAttrs->SetUINT32(kAVLowLatencyMode, TRUE);
        decAttrs->SetUINT32(MF_LOW_LATENCY, TRUE);
        decAttrs->Release();
    }

    IMFMediaType* inType = nullptr;
    hr = MFCreateMediaType(&inType);
    if (FAILED(hr)) { DestroyH264DecoderLocked(); return false; }
    inType->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video);
    inType->SetGUID(MF_MT_SUBTYPE, MFVideoFormat_H264);
    inType->SetUINT32(MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive);
    uint32_t w = (hintW >= 64 && hintW <= VCAM_MAX_W) ? hintW : 1920u;
    uint32_t h = (hintH >= 64 && hintH <= VCAM_MAX_H) ? hintH : 1080u;
    MFSetAttributeSize(inType, MF_MT_FRAME_SIZE, w, h);
    MFSetAttributeRatio(inType, MF_MT_FRAME_RATE, 30, 1);

    hr = g_h264Dec->SetInputType(0, inType, 0);
    inType->Release();
    if (FAILED(hr))
    {
        SetHostError(L"H.264 decoder SetInputType failed", hr);
        DestroyH264DecoderLocked();
        return false;
    }

    g_decHintW = w;
    g_decHintH = h;
    if (!ConfigureH264OutputLocked())
    {
        SetHostError(L"H.264 decoder SetOutputType NV12 failed");
        DestroyH264DecoderLocked();
        return false;
    }

    g_h264Dec->ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0);
    g_h264Dec->ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0);
    return true;
}

static void BgraToNv12(const uint8_t* bgra, uint32_t w, uint32_t h, uint8_t* outNv12)
{
    uint8_t* dstY = outNv12;
    uint8_t* dstUV = outNv12 + (size_t)w * h;
    for (uint32_t y = 0; y < h; ++y)
    {
        const uint8_t* row = bgra + (size_t)y * w * 4u;
        uint8_t* yRow = dstY + (size_t)y * w;
        for (uint32_t x = 0; x < w; ++x)
        {
            int b = row[x * 4u + 0];
            int g = row[x * 4u + 1];
            int r = row[x * 4u + 2];
            yRow[x] = ClampByte(((66 * r + 129 * g + 25 * b + 128) >> 8) + 16);
        }
    }
    for (uint32_t y = 0; y < h; y += 2)
    {
        const uint8_t* row0 = bgra + (size_t)y * w * 4u;
        const uint8_t* row1 = bgra + (size_t)(y + 1) * w * 4u;
        uint8_t* uvRow = dstUV + (size_t)(y / 2) * w;
        for (uint32_t x = 0; x < w; x += 2)
        {
            int b = (row0[x * 4u + 0] + row0[(x + 1) * 4u + 0] + row1[x * 4u + 0] + row1[(x + 1) * 4u + 0]) >> 2;
            int g = (row0[x * 4u + 1] + row0[(x + 1) * 4u + 1] + row1[x * 4u + 1] + row1[(x + 1) * 4u + 1]) >> 2;
            int r = (row0[x * 4u + 2] + row0[(x + 1) * 4u + 2] + row1[x * 4u + 2] + row1[(x + 1) * 4u + 2]) >> 2;
            uvRow[x + 0] = ClampByte(((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128);
            uvRow[x + 1] = ClampByte(((112 * r - 94 * g - 18 * b + 128) >> 8) + 128);
        }
    }
}

extern "C" int __stdcall AllDeckVCam_IsAvailable()
{
    if (!ResolveCreateVirtualCamera()) return 0;
    return IsComClsidRegistered() ? 1 : 0;
}

extern "C" int __stdcall AllDeckVCam_Start(const wchar_t* friendlyName)
{
    SrwLockGuard g(&g_hostLock);
    g_lastErr[0] = 0;

    auto pfnCreate = ResolveCreateVirtualCamera();
    if (!pfnCreate)
    {
        SetHostError(L"Pro Webcam requires Windows 11 (Build 22000+)");
        return 0;
    }
    if (!IsComClsidRegistered())
    {
        SetHostError(L"Virtual Camera component not registered. Click Extra Drivers in AllDeck on Windows.");
        return 0;
    }

    if (g_vcam && g_hostShm)
    {
        g_hostShm->heartbeatMs = (LONGLONG)GetTickCount64();
        return 1;
    }

    CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    if (!g_hostMfStarted)
    {
        if (SUCCEEDED(MFStartup(MF_VERSION))) g_hostMfStarted = true;
    }

    if (!OpenHostShmLocked()) return 0;

    const wchar_t* name = (friendlyName && friendlyName[0]) ? friendlyName : L"AllDeck Pro Webcam";
    IMFVirtualCamera* cam = nullptr;
    HRESULT hr = pfnCreate(
        MFVirtualCameraType_SoftwareCameraSource,
        MFVirtualCameraLifetime_Session,
        MFVirtualCameraAccess_CurrentUser,
        name,
        CLSID_ALLDECK_VCAM_STR,
        nullptr,
        0,
        &cam);
    if (FAILED(hr) || !cam)
    {
        SetHostError(L"MFCreateVirtualCamera failed", hr);
        CloseHostShmLocked();
        return 0;
    }

    hr = cam->Start(nullptr);
    if (FAILED(hr))
    {
        SetHostError(L"Virtual Camera Start failed (check Windows Camera privacy or re-register Extra Drivers)", hr);
        cam->Remove();
        cam->Release();
        CloseHostShmLocked();
        return 0;
    }

    g_vcam = cam;
    return 1;
}

extern "C" int __stdcall AllDeckVCam_PushH264(
    const uint8_t* data, int len, int hintW, int hintH, int rotDeg, int mirror, int64_t ptsUs)
{
    if (!data || len <= 0) return 0;
    SrwLockGuard g(&g_hostLock);
    if (!g_hostShm || g_hostShm->active == 0) return 0;

    if (!EnsureH264DecoderLocked((uint32_t)hintW, (uint32_t)hintH)) return 0;

    IMFSample* inSample = nullptr;
    IMFMediaBuffer* inBuf = nullptr;
    bool ownTempIn = false;
    if (g_decInSample)
    {
        g_decInSample->AddRef();
        if (g_decInSample->Release() == 1)
        {
            if (g_decInCap < (DWORD)len)
            {
                SafeRelease(g_decInSample);
                g_decInCap = 0;
            }
            else if (SUCCEEDED(g_decInSample->GetBufferByIndex(0, &inBuf)) && inBuf)
            {
                inBuf->AddRef();
                if (inBuf->Release() == 2)
                {
                    inSample = g_decInSample;
                }
                else
                {
                    SafeRelease(inBuf);
                }
            }
        }
    }
    if (!inSample)
    {
        DWORD cap = std::max<DWORD>((DWORD)len, 131072u);
        IMFSample* s = nullptr;
        IMFMediaBuffer* b = nullptr;
        if (FAILED(MFCreateSample(&s)) || !s) return 0;
        if (FAILED(MFCreateMemoryBuffer(cap, &b)) || !b) { s->Release(); return 0; }
        s->AddBuffer(b);
        inBuf = b; // keep ref until unlocked below
        if (!g_decInSample)
        {
            g_decInSample = s;
            g_decInCap = cap;
            inSample = g_decInSample;
        }
        else
        {
            inSample = s;
            ownTempIn = true;
        }
    }

    BYTE* dst = nullptr;
    if (SUCCEEDED(inBuf->Lock(&dst, nullptr, nullptr)) && dst)
    {
        std::memcpy(dst, data, (size_t)len);
        inBuf->Unlock();
        inBuf->SetCurrentLength((DWORD)len);
    }
    inBuf->Release();
    inSample->SetSampleTime(ptsUs > 0 ? ptsUs * 10LL : MFGetSystemTime());
    inSample->SetSampleDuration(333333);

    HRESULT hr = g_h264Dec->ProcessInput(0, inSample, 0);
    if (ownTempIn) inSample->Release();
    if (FAILED(hr) && hr != MF_E_NOTACCEPTING) return 0;

    int produced = 0;
    for (int iter = 0; iter < 6; ++iter)
    {
        MFT_OUTPUT_DATA_BUFFER odb{};
        odb.dwStreamID = 0;
        IMFSample* allocSample = nullptr;
        if (!g_decProvidesSamples)
        {
            DWORD needOut = std::max<DWORD>(g_decOutSize, 1920u * 1088u * 3u / 2u);
            if (g_decOutSample)
            {
                g_decOutSample->AddRef();
                if (g_decOutSample->Release() == 1)
                {
                    if (g_decOutCap < needOut)
                    {
                        SafeRelease(g_decOutSample);
                        g_decOutCap = 0;
                    }
                    else
                    {
                        IMFMediaBuffer* ob = nullptr;
                        if (SUCCEEDED(g_decOutSample->GetBufferByIndex(0, &ob)) && ob)
                        {
                            ob->SetCurrentLength(0);
                            ob->Release();
                            odb.pSample = g_decOutSample;
                        }
                    }
                }
            }
            if (!odb.pSample)
            {
                IMFSample* s = nullptr;
                IMFMediaBuffer* ob = nullptr;
                if (SUCCEEDED(MFCreateSample(&s)) && s)
                {
                    if (SUCCEEDED(MFCreateMemoryBuffer(needOut, &ob)) && ob)
                    {
                        s->AddBuffer(ob);
                        ob->Release();
                        if (!g_decOutSample)
                        {
                            g_decOutSample = s;
                            g_decOutCap = needOut;
                            odb.pSample = g_decOutSample;
                        }
                        else
                        {
                            allocSample = s;
                            odb.pSample = allocSample;
                        }
                    }
                    else
                    {
                        s->Release();
                    }
                }
            }
        }

        DWORD status = 0;
        hr = g_h264Dec->ProcessOutput(0, 1, &odb, &status);
        if (hr == MF_E_TRANSFORM_STREAM_CHANGE)
        {
            SafeRelease(odb.pEvents);
            SafeRelease(allocSample);
            if (!ConfigureH264OutputLocked()) break;
            continue;
        }
        if (hr == MF_E_TRANSFORM_NEED_MORE_INPUT || FAILED(hr))
        {
            SafeRelease(odb.pEvents);
            SafeRelease(allocSample);
            break;
        }

        IMFSample* outS = odb.pSample;
        if (outS)
        {
            IMFMediaBuffer* mb = nullptr;
            if (SUCCEEDED(outS->ConvertToContiguousBuffer(&mb)) && mb)
            {
                BYTE* ptr = nullptr;
                DWORD curLen = 0;
                if (SUCCEEDED(mb->Lock(&ptr, nullptr, &curLen)) && ptr)
                {
                    uint32_t stride = g_decStride > 0 ? g_decStride : g_decCodedW;
                    uint32_t codedH = g_decCodedH > 0 ? g_decCodedH : g_decDispH;
                    uint32_t dispW = g_decDispW > 0 ? g_decDispW : g_decCodedW;
                    uint32_t dispH = g_decDispH > 0 ? g_decDispH : codedH;
                    size_t need = (size_t)stride * codedH + (size_t)stride * (dispH / 2u);
                    if (curLen >= need)
                    {
                        const uint8_t* yPlane = ptr;
                        const uint8_t* uvPlane = ptr + (size_t)stride * codedH;
                        PublishNv12ToHostShmLocked(yPlane, uvPlane, dispW, dispH, stride, rotDeg, mirror);
                        produced++;
                    }
                    mb->Unlock();
                }
                mb->Release();
            }
            if (g_decProvidesSamples) outS->Release();
        }
        SafeRelease(odb.pEvents);
        SafeRelease(allocSample);
    }

    return produced > 0 ? 1 : 0;
}

extern "C" int __stdcall AllDeckVCam_PushJpeg(const uint8_t* data, int len, int rotDeg, int mirror)
{
    if (!data || len <= 0) return 0;
    SrwLockGuard g(&g_hostLock);
    if (!g_hostShm || g_hostShm->active == 0) return 0;

    if (!g_wicFactory)
    {
        CoInitializeEx(nullptr, COINIT_MULTITHREADED);
        if (FAILED(CoCreateInstance(CLSID_WICImagingFactory, nullptr, CLSCTX_INPROC_SERVER, IID_PPV_ARGS(&g_wicFactory))))
            return 0;
    }

    IWICStream* stream = nullptr;
    IWICBitmapDecoder* dec = nullptr;
    IWICBitmapFrameDecode* frame = nullptr;
    IWICFormatConverter* conv = nullptr;
    int ok = 0;

    if (SUCCEEDED(g_wicFactory->CreateStream(&stream)) && stream &&
        SUCCEEDED(stream->InitializeFromMemory(const_cast<BYTE*>(data), (DWORD)len)) &&
        SUCCEEDED(g_wicFactory->CreateDecoderFromStream(stream, nullptr, WICDecodeMetadataCacheOnDemand, &dec)) && dec &&
        SUCCEEDED(dec->GetFrame(0, &frame)) && frame)
    {
        UINT w = 0, h = 0;
        if (SUCCEEDED(frame->GetSize(&w, &h)) && w >= 64 && h >= 64 && w <= VCAM_MAX_W && h <= VCAM_MAX_H)
        {
            uint32_t ew = w & ~1u;
            uint32_t eh = h & ~1u;
            if (SUCCEEDED(g_wicFactory->CreateFormatConverter(&conv)) && conv &&
                SUCCEEDED(conv->Initialize(frame, GUID_WICPixelFormat32bppBGRA, WICBitmapDitherTypeNone, nullptr, 0.0, WICBitmapPaletteTypeCustom)))
            {
                WICRect rc = { 0, 0, (INT)ew, (INT)eh };
                size_t bgraBytes = (size_t)ew * eh * 4u;
                size_t nv12Bytes = (size_t)ew * eh * 3u / 2u;
                if (g_bgraTmp.size() < bgraBytes) g_bgraTmp.resize(bgraBytes);
                if (g_nv12Tmp.size() < nv12Bytes) g_nv12Tmp.resize(nv12Bytes);
                if (SUCCEEDED(conv->CopyPixels(&rc, ew * 4u, (UINT)bgraBytes, g_bgraTmp.data())))
                {
                    BgraToNv12(g_bgraTmp.data(), ew, eh, g_nv12Tmp.data());
                    PublishNv12ToHostShmLocked(g_nv12Tmp.data(), g_nv12Tmp.data() + (size_t)ew * eh, ew, eh, ew, rotDeg, mirror);
                    ok = 1;
                }
            }
        }
    }

    SafeRelease(conv);
    SafeRelease(frame);
    SafeRelease(dec);
    SafeRelease(stream);
    return ok;
}

extern "C" void __stdcall AllDeckVCam_Heartbeat()
{
    SrwLockGuard g(&g_hostLock);
    if (g_hostShm && g_hostShm->active != 0)
        g_hostShm->heartbeatMs = (LONGLONG)GetTickCount64();
}

extern "C" void __stdcall AllDeckVCam_Stop()
{
    SrwLockGuard g(&g_hostLock);
    if (g_vcam)
    {
        // Note: calling Remove() directly (without double Shutdown) cleanly unregisters session camera from Windows!
        g_vcam->Remove();
        SafeRelease(g_vcam);
    }
    DestroyH264DecoderLocked();
    SafeRelease(g_wicFactory);
    g_bgraTmp.clear();
    g_bgraTmp.shrink_to_fit();
    g_nv12Tmp.clear();
    g_nv12Tmp.shrink_to_fit();
    CloseHostShmLocked();
}

extern "C" void __stdcall AllDeckVCam_GetLastError(wchar_t* outBuf, int cap)
{
    if (!outBuf || cap <= 0) return;
    SrwLockGuard g(&g_hostLock);
    _snwprintf_s(outBuf, (size_t)cap, _TRUNCATE, L"%s", g_lastErr);
}

BOOL APIENTRY DllMain(HMODULE hModule, DWORD reason, LPVOID)
{
    if (reason == DLL_PROCESS_ATTACH)
    {
        g_hModule = hModule;
        DisableThreadLibraryCalls(hModule);
    }
    return TRUE;
}
