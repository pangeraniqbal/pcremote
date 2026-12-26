//! Native C SIMD `libopus` wrapper (via `audiopus_sys` when `native-opus` feature is enabled).
//! When built with `--no-default-features` for fast local `cargo check` without MSVC, compiles a clean no-op stub.

#[cfg(feature = "native-opus")]
mod imp {
    use audiopus_sys as ffi;

    pub struct OpusEnc {
        ptr: *mut ffi::OpusEncoder,
        channels: usize,
    }
    unsafe impl Send for OpusEnc {}

    impl OpusEnc {
        pub fn new_audio(sample_rate: i32, channels: i32, bitrate: i32, complexity: i32) -> Option<Self> {
            unsafe {
                let mut err = 0i32;
                let ptr = ffi::opus_encoder_create(
                    sample_rate,
                    channels,
                    ffi::OPUS_APPLICATION_AUDIO as i32,
                    &mut err,
                );
                if ptr.is_null() || err != ffi::OPUS_OK as i32 {
                    return None;
                }
                let _ = ffi::opus_encoder_ctl(ptr, ffi::OPUS_SET_BITRATE_REQUEST as i32, bitrate);
                let _ = ffi::opus_encoder_ctl(ptr, ffi::OPUS_SET_COMPLEXITY_REQUEST as i32, complexity);
                let _ = ffi::opus_encoder_ctl(ptr, ffi::OPUS_SET_VBR_REQUEST as i32, 1i32);
                Some(Self {
                    ptr,
                    channels: channels as usize,
                })
            }
        }

        pub fn encode(&mut self, pcm: &[i16], frame_size: usize, out: &mut [u8]) -> Option<usize> {
            if pcm.len() < frame_size * self.channels || out.is_empty() {
                return None;
            }
            let n = unsafe {
                ffi::opus_encode(
                    self.ptr,
                    pcm.as_ptr(),
                    frame_size as i32,
                    out.as_mut_ptr(),
                    out.len() as i32,
                )
            };
            if n > 0 {
                Some(n as usize)
            } else {
                None
            }
        }
    }

    impl Drop for OpusEnc {
        fn drop(&mut self) {
            if !self.ptr.is_null() {
                unsafe {
                    ffi::opus_encoder_destroy(self.ptr);
                }
                self.ptr = std::ptr::null_mut();
            }
        }
    }

    pub struct OpusDec {
        ptr: *mut ffi::OpusDecoder,
        channels: usize,
    }
    unsafe impl Send for OpusDec {}

    impl OpusDec {
        pub fn new(sample_rate: i32, channels: i32) -> Option<Self> {
            unsafe {
                let mut err = 0i32;
                let ptr = ffi::opus_decoder_create(sample_rate, channels, &mut err);
                if ptr.is_null() || err != ffi::OPUS_OK as i32 {
                    return None;
                }
                Some(Self {
                    ptr,
                    channels: channels as usize,
                })
            }
        }

        pub fn decode(&mut self, data: Option<&[u8]>, out: &mut [i16], frame_size: usize) -> Option<usize> {
            if out.len() < frame_size * self.channels {
                return None;
            }
            let (ptr, len) = match data {
                Some(d) if !d.is_empty() => (d.as_ptr(), d.len() as i32),
                _ => (std::ptr::null(), 0),
            };
            let n = unsafe {
                ffi::opus_decode(self.ptr, ptr, len, out.as_mut_ptr(), frame_size as i32, 0)
            };
            if n > 0 {
                Some(n as usize)
            } else {
                None
            }
        }
    }

    impl Drop for OpusDec {
        fn drop(&mut self) {
            if !self.ptr.is_null() {
                unsafe {
                    ffi::opus_decoder_destroy(self.ptr);
                }
                self.ptr = std::ptr::null_mut();
            }
        }
    }
}

#[cfg(not(feature = "native-opus"))]
mod imp {
    pub struct OpusEnc;
    impl OpusEnc {
        pub fn new_audio(_sample_rate: i32, _channels: i32, _bitrate: i32, _complexity: i32) -> Option<Self> {
            None
        }
        pub fn encode(&mut self, _pcm: &[i16], _frame_size: usize, _out: &mut [u8]) -> Option<usize> {
            None
        }
    }

    pub struct OpusDec;
    impl OpusDec {
        pub fn new(_sample_rate: i32, _channels: i32) -> Option<Self> {
            None
        }
        pub fn decode(&mut self, _data: Option<&[u8]>, _out: &mut [i16], _frame_size: usize) -> Option<usize> {
            None
        }
    }
}

pub use imp::{OpusDec, OpusEnc};

#[cfg(all(test, feature = "native-opus"))]
mod tests {
    use super::*;

    #[test]
    fn native_libopus_roundtrip_48khz_stereo_10ms() {
        let mut enc = OpusEnc::new_audio(48_000, 2, 160_000, 3).expect("OpusEnc init");
        let mut dec = OpusDec::new(48_000, 2).expect("OpusDec init");
        let mut pcm = [0i16; 480 * 2];
        for i in 0..480 {
            let v = ((i as f32 * 0.1).sin() * 12000.0) as i16;
            pcm[i * 2] = v;
            pcm[i * 2 + 1] = -v;
        }
        let mut encoded = [0u8; 512];
        let n = enc.encode(&pcm, 480, &mut encoded).expect("Opus encode");
        assert!(n > 10 && n < 512);
        let mut decoded = [0i16; 480 * 2];
        let frames = dec.decode(Some(&encoded[..n]), &mut decoded, 480).expect("Opus decode");
        assert_eq!(frames, 480);
    }
}
