//! High-speed SIMD pixel kernels (AVX2 runtime-dispatched with bit-exact scalar fallback):
//! - BGRA -> NV12 (BT.601 studio range) for CPU fallback H.264 encoding
//! - 16x16 FNV-1a sparse hash for zero-allocation idle/Window-Peek change detection
//! - 2x2 anti-aliased box downscale & general scaler directly to packed RGB24 for JPEG fallback

#![allow(dead_code)]

const FNV_OFFSET: u64 = 14695981039346656037;
const FNV_PRIME: u64 = 1099511628211;

/// Fast 16x16 sparse FNV-1a hash (~0.004 ms, 0 allocations) over a 32-bit BGRA DIB surface.
///
/// # Safety
/// `bits` must point to at least `stride_px * total_h` readable `u32` pixels.
pub unsafe fn compute_sparse_hash_rect(
    bits: *const u32,
    stride_px: usize,
    total_h: usize,
    off_x: usize,
    off_y: usize,
    w: usize,
    h: usize,
) -> u64 {
    if bits.is_null() || w == 0 || h == 0 || stride_px == 0 || total_h == 0 {
        return 0;
    }
    let mut hash = FNV_OFFSET;
    let step_x = (w / 16).max(1);
    let step_y = (h / 16).max(1);
    let max_y = total_h.min(off_y.saturating_add(h));
    let max_x = stride_px.min(off_x.saturating_add(w));

    let mut y = off_y + step_y / 2;
    while y < max_y {
        let row = bits.add(y * stride_px);
        let mut x = off_x + step_x / 2;
        while x < max_x {
            let px = (*row.add(x)) & 0x00FF_FFFF;
            hash = (hash ^ (px as u64)).wrapping_mul(FNV_PRIME);
            x += step_x;
        }
        y += step_y;
    }
    hash
}

/// Converts BGRA32 (`src_stride` bytes per row) into tightly-packed NV12 (`out_w * out_h * 3 / 2` bytes).
/// Uses AVX2 on x86_64 when `src_w == out_w && src_h == out_h`, with bit-exact scalar fallback.
pub fn bgra_to_nv12(
    src: &[u8],
    src_stride: usize,
    src_w: usize,
    src_h: usize,
    dst: &mut [u8],
    out_w: usize,
    out_h: usize,
) {
    let y_len = out_w * out_h;
    let total = y_len + y_len / 2;
    if dst.len() < total || src_w == 0 || src_h == 0 || out_w < 2 || out_h < 2 {
        return;
    }

    if src_w == out_w && src_h == out_h {
        #[cfg(target_arch = "x86_64")]
        {
            if std::arch::is_x86_feature_detected!("avx2") {
                unsafe {
                    bgra_to_nv12_same_avx2(src, src_stride, dst, out_w, out_h);
                }
                return;
            }
        }
        bgra_to_nv12_same_scalar(src, src_stride, dst, out_w, out_h);
    } else {
        bgra_to_nv12_scaled_scalar(src, src_stride, src_w, src_h, dst, out_w, out_h);
    }
}

pub fn bgra_to_nv12_same_scalar(
    src: &[u8],
    src_stride: usize,
    dst: &mut [u8],
    w: usize,
    h: usize,
) {
    let (y_plane, uv_plane) = dst.split_at_mut(w * h);
    for y in 0..h {
        let srow = &src[y * src_stride..];
        let yrow = &mut y_plane[y * w..y * w + w];
        let write_uv = (y & 1) == 0;
        let uv_off = (y >> 1) * w;

        for x in 0..w {
            let off = x << 2;
            let b = srow[off] as i32;
            let g = srow[off + 1] as i32;
            let r = srow[off + 2] as i32;
            let yv = ((66 * r + 129 * g + 25 * b + 128) >> 8) + 16;
            yrow[x] = yv.clamp(16, 235) as u8;

            if write_uv && (x & 1) == 0 {
                let u = ((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128;
                let v = ((112 * r - 94 * g - 18 * b + 128) >> 8) + 128;
                uv_plane[uv_off + x] = u.clamp(16, 240) as u8;
                uv_plane[uv_off + x + 1] = v.clamp(16, 240) as u8;
            }
        }
    }
}

#[cfg(target_arch = "x86_64")]
#[target_feature(enable = "avx2")]
pub unsafe fn bgra_to_nv12_same_avx2(
    src: &[u8],
    src_stride: usize,
    dst: &mut [u8],
    w: usize,
    h: usize,
) {
    use std::arch::x86_64::*;

    let (y_plane, uv_plane) = dst.split_at_mut(w * h);

    let c_yr = _mm256_set1_epi32(66);
    let c_yg = _mm256_set1_epi32(129);
    let c_yb = _mm256_set1_epi32(25);
    let c_128 = _mm256_set1_epi32(128);
    let c_16 = _mm256_set1_epi32(16);
    let c_235 = _mm256_set1_epi32(235);
    let c_mask = _mm256_set1_epi32(0xFF);

    let c_ur = _mm_set1_epi32(-38);
    let c_ug = _mm_set1_epi32(-74);
    let c_ub = _mm_set1_epi32(112);
    let c_vr = _mm_set1_epi32(112);
    let c_vg = _mm_set1_epi32(-94);
    let c_vb = _mm_set1_epi32(-18);
    let c_128_128 = _mm_set1_epi32(128);
    let c_16_128 = _mm_set1_epi32(16);
    let c_240_128 = _mm_set1_epi32(240);
    let c_mask_128 = _mm_set1_epi32(0xFF);

    let chunks8 = w & !7;
    let mut y_tmp = [0i32; 8];
    let mut u_tmp = [0i32; 4];
    let mut v_tmp = [0i32; 4];

    for y in 0..h {
        let srow_ptr = src.as_ptr().add(y * src_stride);
        let yrow_ptr = y_plane.as_mut_ptr().add(y * w);
        let write_uv = (y & 1) == 0;
        let uv_ptr = if write_uv {
            uv_plane.as_mut_ptr().add((y >> 1) * w)
        } else {
            std::ptr::null_mut()
        };

        let mut x = 0usize;
        while x < chunks8 {
            // Load 8 BGRA pixels (32 bytes)
            let px = _mm256_loadu_si256(srow_ptr.add(x << 2) as *const __m256i);
            let b = _mm256_and_si256(px, c_mask);
            let g = _mm256_and_si256(_mm256_srli_epi32(px, 8), c_mask);
            let r = _mm256_and_si256(_mm256_srli_epi32(px, 16), c_mask);

            // Y = clamp(((66*r + 129*g + 25*b + 128) >> 8) + 16, 16, 235)
            let mut yv = _mm256_add_epi32(
                _mm256_mullo_epi32(r, c_yr),
                _mm256_mullo_epi32(g, c_yg),
            );
            yv = _mm256_add_epi32(yv, _mm256_mullo_epi32(b, c_yb));
            yv = _mm256_add_epi32(yv, c_128);
            yv = _mm256_add_epi32(_mm256_srai_epi32(yv, 8), c_16);
            yv = _mm256_min_epi32(_mm256_max_epi32(yv, c_16), c_235);

            _mm256_storeu_si256(y_tmp.as_mut_ptr() as *mut __m256i, yv);
            for k in 0..8 {
                *yrow_ptr.add(x + k) = y_tmp[k] as u8;
            }

            if write_uv {
                // Gather even pixels: indices 0, 2, 4, 6 from the 8 pixels
                let lo = _mm256_castsi256_si128(px); // px0, px1, px2, px3
                let hi = _mm256_extracti128_si256(px, 1); // px4, px5, px6, px7
                // Shuffle even lanes: [px0, px2, px4, px6]
                let even = _mm_castps_si128(_mm_shuffle_ps(
                    _mm_castsi128_ps(lo),
                    _mm_castsi128_ps(hi),
                    0x88, // (0, 2, 0, 2)
                ));
                let eb = _mm_and_si128(even, c_mask_128);
                let eg = _mm_and_si128(_mm_srli_epi32(even, 8), c_mask_128);
                let er = _mm_and_si128(_mm_srli_epi32(even, 16), c_mask_128);

                let mut uv = _mm_add_epi32(_mm_mullo_epi32(er, c_ur), _mm_mullo_epi32(eg, c_ug));
                uv = _mm_add_epi32(uv, _mm_mullo_epi32(eb, c_ub));
                uv = _mm_add_epi32(uv, c_128_128);
                uv = _mm_add_epi32(_mm_srai_epi32(uv, 8), c_128_128);
                uv = _mm_min_epi32(_mm_max_epi32(uv, c_16_128), c_240_128);

                let mut vv = _mm_add_epi32(_mm_mullo_epi32(er, c_vr), _mm_mullo_epi32(eg, c_vg));
                vv = _mm_add_epi32(vv, _mm_mullo_epi32(eb, c_vb));
                vv = _mm_add_epi32(vv, c_128_128);
                vv = _mm_add_epi32(_mm_srai_epi32(vv, 8), c_128_128);
                vv = _mm_min_epi32(_mm_max_epi32(vv, c_16_128), c_240_128);

                _mm_storeu_si128(u_tmp.as_mut_ptr() as *mut __m128i, uv);
                _mm_storeu_si128(v_tmp.as_mut_ptr() as *mut __m128i, vv);
                for k in 0..4 {
                    *uv_ptr.add(x + k * 2) = u_tmp[k] as u8;
                    *uv_ptr.add(x + k * 2 + 1) = v_tmp[k] as u8;
                }
            }

            x += 8;
        }

        // Scalar tail
        while x < w {
            let off = x << 2;
            let b = *srow_ptr.add(off) as i32;
            let g = *srow_ptr.add(off + 1) as i32;
            let r = *srow_ptr.add(off + 2) as i32;
            let yv = ((66 * r + 129 * g + 25 * b + 128) >> 8) + 16;
            *yrow_ptr.add(x) = yv.clamp(16, 235) as u8;

            if write_uv && (x & 1) == 0 {
                let u = ((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128;
                let v = ((112 * r - 94 * g - 18 * b + 128) >> 8) + 128;
                *uv_ptr.add(x) = u.clamp(16, 240) as u8;
                *uv_ptr.add(x + 1) = v.clamp(16, 240) as u8;
            }
            x += 1;
        }
    }
}

fn bgra_to_nv12_scaled_scalar(
    src: &[u8],
    src_stride: usize,
    src_w: usize,
    src_h: usize,
    dst: &mut [u8],
    out_w: usize,
    out_h: usize,
) {
    let (y_plane, uv_plane) = dst.split_at_mut(out_w * out_h);
    let sx_lut: Vec<usize> = (0..out_w).map(|x| ((x * src_w) / out_w) << 2).collect();

    for y in 0..out_h {
        let sy = (y * src_h) / out_h;
        let srow = &src[sy * src_stride..];
        let yrow = &mut y_plane[y * out_w..y * out_w + out_w];
        let write_uv = (y & 1) == 0;
        let uv_off = (y >> 1) * out_w;

        for (x, &off) in sx_lut.iter().enumerate() {
            let b = srow[off] as i32;
            let g = srow[off + 1] as i32;
            let r = srow[off + 2] as i32;
            let yv = ((66 * r + 129 * g + 25 * b + 128) >> 8) + 16;
            yrow[x] = yv.clamp(16, 235) as u8;

            if write_uv && (x & 1) == 0 {
                let u = ((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128;
                let v = ((112 * r - 94 * g - 18 * b + 128) >> 8) + 128;
                uv_plane[uv_off + x] = u.clamp(16, 240) as u8;
                uv_plane[uv_off + x + 1] = v.clamp(16, 240) as u8;
            }
        }
    }
}

#[inline(always)]
fn avg2(a: u32, b: u32) -> u32 {
    ((a & b) & 0x00FF_FFFF) + (((a ^ b) & 0x00FE_FEFE) >> 1)
}

/// 2x2 anti-aliased box downscale from 32-bit BGRA directly into packed RGB24 (`out_w * out_h * 3`)
/// while simultaneously computing the 16x20 FNV-1a change hash.
pub fn downscale_2x_box_rgb_and_hash(
    src: &[u32],
    src_w: usize,
    dst_rgb: &mut [u8],
    out_w: usize,
    out_h: usize,
) -> u64 {
    let mut hash = FNV_OFFSET;
    let row_step = (out_h / 16).max(1);
    let col_step = (out_w / 20).max(1);

    for y in 0..out_h {
        let sy0 = (y << 1) * src_w;
        let sy1 = sy0 + src_w;
        let d_row = y * out_w * 3;
        let sample_row = (y % row_step) == (row_step >> 1);

        for x in 0..out_w {
            let sx = x << 1;
            let p00 = src[sy0 + sx];
            let p01 = src[sy0 + sx + 1];
            let p10 = src[sy1 + sx];
            let p11 = src[sy1 + sx + 1];
            let avg = avg2(avg2(p00, p01), avg2(p10, p11));
            let d = d_row + x * 3;
            dst_rgb[d] = ((avg >> 16) & 0xFF) as u8;
            dst_rgb[d + 1] = ((avg >> 8) & 0xFF) as u8;
            dst_rgb[d + 2] = (avg & 0xFF) as u8;

            if sample_row && (x % col_step) == (col_step >> 1) {
                hash = (hash ^ (avg as u64)).wrapping_mul(FNV_PRIME);
            }
        }
    }
    hash
}

/// General nearest-neighbor scaler from 32-bit BGRA directly into packed RGB24 + FNV-1a hash.
pub fn scale_general_rgb_and_hash(
    src: &[u32],
    src_w: usize,
    src_h: usize,
    dst_rgb: &mut [u8],
    out_w: usize,
    out_h: usize,
) -> u64 {
    let mut hash = FNV_OFFSET;
    let row_step = (out_h / 16).max(1);
    let col_step = (out_w / 20).max(1);

    if src_w == out_w && src_h == out_h {
        for y in 0..out_h {
            let s_row = y * src_w;
            let d_row = y * out_w * 3;
            let sample_row = (y % row_step) == (row_step >> 1);
            for x in 0..out_w {
                let px = src[s_row + x] & 0x00FF_FFFF;
                let d = d_row + x * 3;
                dst_rgb[d] = ((px >> 16) & 0xFF) as u8;
                dst_rgb[d + 1] = ((px >> 8) & 0xFF) as u8;
                dst_rgb[d + 2] = (px & 0xFF) as u8;
                if sample_row && (x % col_step) == (col_step >> 1) {
                    hash = (hash ^ (px as u64)).wrapping_mul(FNV_PRIME);
                }
            }
        }
        return hash;
    }

    let step_x = (src_w << 16) / out_w;
    let step_y = (src_h << 16) / out_h;
    for y in 0..out_h {
        let sy = ((y * step_y) >> 16).min(src_h - 1);
        let s_row = sy * src_w;
        let d_row = y * out_w * 3;
        let sample_row = (y % row_step) == (row_step >> 1);
        let mut acc_x = 0usize;
        for x in 0..out_w {
            let sx = (acc_x >> 16).min(src_w - 1);
            acc_x += step_x;
            let px = src[s_row + sx] & 0x00FF_FFFF;
            let d = d_row + x * 3;
            dst_rgb[d] = ((px >> 16) & 0xFF) as u8;
            dst_rgb[d + 1] = ((px >> 8) & 0xFF) as u8;
            dst_rgb[d + 2] = (px & 0xFF) as u8;
            if sample_row && (x % col_step) == (col_step >> 1) {
                hash = (hash ^ (px as u64)).wrapping_mul(FNV_PRIME);
            }
        }
    }
    hash
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn avx2_and_scalar_nv12_are_bit_exact() {
        for &(w, h) in &[(2usize, 2usize), (16, 8), (18, 10), (30, 14), (128, 64)] {
            let stride = w * 4 + 16; // test non-tight RowPitch like D3D11 staging textures
            let mut src = vec![0u8; stride * h];
            for y in 0..h {
                for x in 0..w {
                    let off = y * stride + x * 4;
                    src[off] = ((x * 17 + y * 31) & 0xFF) as u8; // B
                    src[off + 1] = ((x * 53 + y * 13) & 0xFF) as u8; // G
                    src[off + 2] = ((x * 29 + y * 47) & 0xFF) as u8; // R
                    src[off + 3] = 255;
                }
            }
            let nv12_len = w * h * 3 / 2;
            let mut dst_scalar = vec![0u8; nv12_len];
            let mut dst_fast = vec![0u8; nv12_len];

            bgra_to_nv12_same_scalar(&src, stride, &mut dst_scalar, w, h);
            bgra_to_nv12(&src, stride, w, h, &mut dst_fast, w, h);
            assert_eq!(dst_scalar, dst_fast, "mismatch at {}x{}", w, h);
        }
    }

    #[test]
    fn downscale_2x_box_and_sparse_hash_work() {
        let src_w = 32;
        let src_h = 32;
        let src = vec![0xFF_40_80_C0u32; src_w * src_h];
        let mut rgb = vec![0u8; 16 * 16 * 3];
        let h1 = downscale_2x_box_rgb_and_hash(&src, src_w, &mut rgb, 16, 16);
        assert_ne!(h1, 0);
        assert_eq!(&rgb[0..3], &[0x40, 0x80, 0xC0]);

        let sh1 = unsafe { compute_sparse_hash_rect(src.as_ptr(), src_w, src_h, 0, 0, src_w, src_h) };
        let mut src2 = src.clone();
        src2[src_w * 5 + 5] = 0xFF_FF_00_00;
        let sh2 = unsafe { compute_sparse_hash_rect(src2.as_ptr(), src_w, src_h, 0, 0, src_w, src_h) };
        assert_ne!(sh1, sh2);
    }
}
