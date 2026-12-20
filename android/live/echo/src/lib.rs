//! One WebRTC AEC3 instance and near-end voice detector per Live recorder.
//! Live sends 20 ms of mono PCM per call. Sonora consumes two 10 ms blocks.

use sonora::config::{EchoCanceller, EchoCanceller3Config, NoiseSuppression};
use sonora::{AudioProcessing, Config, StreamConfig};
use std::panic::{AssertUnwindSafe, catch_unwind};

const RATE: u32 = 24_000;
const BLOCK: usize = RATE as usize / 100;
type Frame = [i16; 2 * BLOCK];

pub struct Echo {
    apm: AudioProcessing,
    voice: earshot::Detector,
    vad_frame: [i16; 256],
    buffered: usize,
}

impl Echo {
    fn new() -> Self {
        let mono = StreamConfig::new(RATE, 1);
        // Enter AEC3's transparent near-end state sooner, so an interruption
        // survives suppression during the reply. Tuned on Pixel speaker recordings:
        // quiet speech over a reply is detected sooner, with no added echo.
        let mut aec3 = EchoCanceller3Config::default();
        let nearend = &mut aec3.suppressor.dominant_nearend_detection;
        nearend.snr_threshold = 10.0;
        nearend.trigger_threshold = 6;
        let apm = AudioProcessing::builder()
            .capture_config(mono)
            .render_config(mono)
            .echo_canceller3_config(aec3)
            .config(Config {
                echo_canceller: Some(EchoCanceller::default()),
                noise_suppression: Some(NoiseSuppression::default()),
                ..Config::default()
            })
            .build();
        Self {
            apm,
            voice: earshot::Detector::default(),
            vad_frame: [0; 256],
            buffered: 0,
        }
    }

    fn process(&mut self, render: &Frame, mic: &Frame, clean: &mut Frame) -> Option<f32> {
        let mut scratch = [0; BLOCK];
        for start in [0, BLOCK] {
            let range = start..start + BLOCK;
            self.apm
                .process_render_i16(&render[range.clone()], &mut scratch)
                .ok()?;
            self.apm
                .process_capture_i16(&mic[range.clone()], &mut clean[range])
                .ok()?;
        }
        // Earshot expects contiguous 16 ms frames at 16 kHz. Average each
        // 1.5-sample interval for VAD only. Live keeps the clean 24 kHz signal.
        let mut score = 0.0_f32;
        for triple in clean.chunks_exact(3) {
            let mid = i32::from(triple[1]);
            self.vad_frame[self.buffered] = ((2 * i32::from(triple[0]) + mid) / 3) as i16;
            self.vad_frame[self.buffered + 1] = ((mid + 2 * i32::from(triple[2])) / 3) as i16;
            self.buffered += 2;
            if self.buffered == self.vad_frame.len() {
                score = score.max(self.voice.predict(self.vad_frame).as_f32());
                self.buffered = 0;
            }
        }
        Some(score)
    }
}

#[unsafe(no_mangle)]
pub extern "C" fn prism_echo_create() -> *mut Echo {
    catch_unwind(|| Box::into_raw(Box::new(Echo::new()))).unwrap_or(std::ptr::null_mut())
}

/// # Safety
/// The recorder owns a live, exclusive handle and passes three distinct
/// arrays of `samples` signed 16-bit samples. A negative result retires the handle.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn prism_echo_process(
    echo: &mut Echo,
    render: *const Frame,
    mic: *const Frame,
    clean: *mut Frame,
    samples: i32,
) -> f32 {
    if samples != 2 * BLOCK as i32 {
        return -1.0;
    }
    catch_unwind(AssertUnwindSafe(|| unsafe {
        // JNA passes little-endian PCM byte arrays, which may be unaligned.
        let mut output = [0; 2 * BLOCK];
        let score = echo.process(&render.read_unaligned(), &mic.read_unaligned(), &mut output)?;
        clean.write_unaligned(output);
        Some(score)
    }))
    .ok()
    .flatten()
    .unwrap_or(-1.0)
}

/// # Safety
/// The recorder owns a live handle and passes room for three floats:
/// echo return loss and its enhancement in dB, then the delay in ms. NaN when unknown.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn prism_echo_stats(echo: &Echo, out: *mut [f32; 3]) {
    let stats = echo.apm.statistics();
    let db = |value: Option<f64>| value.map_or(f32::NAN, |value| value as f32);
    let delay = stats.delay_ms.map_or(f32::NAN, |ms| ms as f32);
    unsafe {
        out.write_unaligned([
            db(stats.echo_return_loss),
            db(stats.echo_return_loss_enhancement),
            delay,
        ])
    };
}

/// # Safety
/// Called once with the recorder's handle after its last processing call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn prism_echo_destroy(echo: *mut Echo) {
    drop(unsafe { Box::from_raw(echo) });
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn suppresses_delayed_playback_and_retains_independent_audio() {
        let mut processor = Echo::new();
        let mut seed = 1234_u32;
        let mut noise = || {
            seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
            (seed as i32 >> 18) as i16
        };
        let mut delayed = [0; 2 * BLOCK];
        let mut remaining = [0.0; 2];
        let mut raw = [0.0; 2];
        for i in 0..400 {
            let render = std::array::from_fn(|_| noise());
            let mic = delayed.map(|sample| sample / 3 + if i >= 300 { noise() } else { 0 });
            let mut clean = [0; 2 * BLOCK];
            processor.process(&render, &mic, &mut clean).unwrap();
            if i >= 200 {
                let part = usize::from(i >= 300);
                remaining[part] += clean.iter().map(|&s| f64::from(s).powi(2)).sum::<f64>();
                raw[part] += mic.iter().map(|&s| f64::from(s).powi(2)).sum::<f64>();
            }
            delayed = render;
        }
        assert!(remaining[0] < raw[0] * 0.02, "{remaining:?} / {raw:?}");
        assert!(remaining[1] > raw[1] * 0.01, "{remaining:?} / {raw:?}");
    }
}
