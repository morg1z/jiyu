//! Criterion benchmarky numerickych kernelu - DESKTOP x86_64 host, NENI zarizeni.
//! Srovnatelne workloady s Kotlin baseline (docs/native-core/00_BASELINE_AUDIT.md):
//! seed 42, 8400 anchoru, 160x160x32 prototypy, 640x640 pixel konverze.

use criterion::{black_box, criterion_group, criterion_main, Criterion};
use jiyu_core::segmentation::{
    decode_yolo_seg_output, non_max_suppression_seg, pixels_to_planar_float, reconstruct_mask,
    reconstruct_masks_batch,
};

// deterministicke pseudo-nahodne hodnoty (xorshift) - stejne pro vsechny behy
struct XorShift(u64);
impl XorShift {
    fn next_f32(&mut self) -> f32 {
        self.0 ^= self.0 << 13;
        self.0 ^= self.0 >> 7;
        self.0 ^= self.0 << 17;
        (self.0 % 1000) as f32 / 1000.0
    }
}

fn det_output_fixture() -> Vec<f32> {
    let num_anchors = 8400usize;
    let num_classes = 1usize;
    let num_coeffs = 32usize;
    let channels = 4 + num_classes + num_coeffs;
    let mut rng = XorShift(42);
    let mut out = vec![0f32; channels * num_anchors];
    for v in out.iter_mut() {
        *v = rng.next_f32() * 0.3;
    }
    for a in 0..20 {
        out[a] = 100.0 + a as f32 * 20.0;
        out[num_anchors + a] = 100.0 + a as f32 * 15.0;
        out[2 * num_anchors + a] = 80.0;
        out[3 * num_anchors + a] = 100.0;
        out[4 * num_anchors + a] = 0.9;
    }
    out
}

fn bench_kernels(c: &mut Criterion) {
    let num_anchors = 8400usize;
    let num_classes = 1usize;
    let num_coeffs = 32usize;
    let out = det_output_fixture();

    c.bench_function("decode_yolo_seg_output(8400 anchors)", |b| {
        b.iter(|| {
            let d =
                decode_yolo_seg_output(black_box(&out), num_anchors, num_classes, num_coeffs, 0.25);
            black_box(d)
        })
    });

    let dets = decode_yolo_seg_output(&out, num_anchors, num_classes, num_coeffs, 0.25);
    c.bench_function("nms_seg(realistic dets)", |b| {
        b.iter(|| black_box(non_max_suppression_seg(black_box(&dets), 0.45)))
    });

    let proto_h = 160usize;
    let proto_w = 160usize;
    let plane = proto_h * proto_w;
    let mut rng = XorShift(1234);
    let protos: Vec<f32> = (0..num_coeffs * plane)
        .map(|_| rng.next_f32() * 2.0 - 1.0)
        .collect();
    let coeffs: Vec<f32> = (0..num_coeffs)
        .map(|_| rng.next_f32() * 2.0 - 1.0)
        .collect();

    c.bench_function("reconstruct_mask(160x160x32) x1", |b| {
        b.iter(|| {
            black_box(reconstruct_mask(
                black_box(&coeffs),
                black_box(&protos),
                proto_h,
                proto_w,
                0.5,
            ))
        })
    });

    let all_coeffs: Vec<f32> = (0..10 * num_coeffs)
        .map(|_| rng.next_f32() * 2.0 - 1.0)
        .collect();
    c.bench_function("reconstruct_masks_batch x10 (typicka stranka)", |b| {
        b.iter(|| {
            black_box(reconstruct_masks_batch(
                black_box(&all_coeffs),
                10,
                num_coeffs,
                black_box(&protos),
                proto_h,
                proto_w,
                0.5,
            ))
        })
    });

    let size = 640usize;
    let pixels: Vec<u32> = (0..size * size).map(|_| rng.next_f32().to_bits()).collect();
    let mut planar = vec![0f32; 3 * size * size];
    c.bench_function("pixels_to_planar_float 640x640", |b| {
        b.iter(|| {
            pixels_to_planar_float(black_box(&pixels), black_box(&mut planar));
        })
    });
}

criterion_group!(benches, bench_kernels);
criterion_main!(benches);
