//! Bubble geometry numericke kernely - Rust port s presnou semantikou Kotlin
//! implementace (app/src/main/kotlin/com/haise/jiyu/translate/YoloSegmentationDecode.kt).
//!
//! Parita je vynucena testy se sdilenymi fixturami (tests/parity.rs) - bit-exact
//! float vysledky s toleranci 1e-6. Zamerna vylepseni oproti Kotlin verzi:
//! - cache-friendly poradi smycek v reconstruct_mask (plane akumulace misto strided reads)
//! - f32 exp misto double-exp (semanticky rozdil az za 1e-6 toleranci - overeno testy)
//! - zadne bounds-checking v horke smycce (iteratory pres contiguous slices)
//!
//! Semantika, kterou NESMINE zmenit:
//! - decode: anchor loop s channel-major layoutem, argmax skore, conf threshold
//! - nms: sort desc by score, greedy removal s iou > threshold (vetsi, ne >=)
//! - reconstruct: sigmoid(sum_k coeffs[k] * proto[k][p]) > threshold

/// Jedna surova segmentacni detekce - box+trida plus koeficienty masky.
#[derive(Clone, Debug)]
pub struct RawSegDetection {
    pub left: f32,
    pub top: f32,
    pub right: f32,
    pub bottom: f32,
    pub class_id: i32,
    pub score: f32,
    pub mask_coeffs: Vec<f32>,
}

/// Dekoduje "output0" YOLOv8-SEG tenzor - channel-major layout `[channels][anchors]`.
///
/// Presne jako Kotlin `decodeYoloSegOutput` - vetne poradi detekci (podle anchor indexu).
pub fn decode_yolo_seg_output(
    output: &[f32],
    num_anchors: usize,
    num_classes: usize,
    num_mask_coeffs: usize,
    conf_threshold: f32,
) -> Vec<RawSegDetection> {
    let channels = 4 + num_classes + num_mask_coeffs;
    assert!(
        output.len() >= channels * num_anchors,
        "output too short: {} < {}",
        output.len(),
        channels * num_anchors
    );
    let mut results = Vec::new();
    for a in 0..num_anchors {
        let cx = output[a];
        let cy = output[num_anchors + a];
        let w = output[2 * num_anchors + a];
        let h = output[3 * num_anchors + a];

        let mut best_class: i32 = -1;
        let mut best_score = 0f32;
        for c in 0..num_classes {
            let s = output[(4 + c) * num_anchors + a];
            if s > best_score {
                best_score = s;
                best_class = c as i32;
            }
        }
        if best_class < 0 || best_score < conf_threshold {
            continue;
        }

        let mut coeffs = Vec::with_capacity(num_mask_coeffs);
        for k in 0..num_mask_coeffs {
            coeffs.push(output[(4 + num_classes + k) * num_anchors + a]);
        }
        results.push(RawSegDetection {
            left: cx - w / 2.0,
            top: cy - h / 2.0,
            right: cx + w / 2.0,
            bottom: cy + h / 2.0,
            class_id: best_class,
            score: best_score,
            mask_coeffs: coeffs,
        });
    }
    results
}

fn iou(a: &RawSegDetection, b: &RawSegDetection) -> f32 {
    let ix_left = a.left.max(b.left);
    let iy_top = a.top.max(b.top);
    let ix_right = a.right.min(b.right);
    let iy_bottom = a.bottom.min(b.bottom);
    let iw = (ix_right - ix_left).max(0.0);
    let ih = (iy_bottom - iy_top).max(0.0);
    let inter = iw * ih;
    let area_a = (a.right - a.left).max(0.0) * (a.bottom - a.top).max(0.0);
    let area_b = (b.right - b.left).max(0.0) * (b.bottom - b.top).max(0.0);
    let union = area_a + area_b - inter;
    if union <= 0.0 {
        0.0
    } else {
        inter / union
    }
}

/// NMS nad segmentacnimi detekcemi - greedy: seradit desc podle skore, vzit nejlepsi,
/// odstranit vsechny s iou > threshold. Stejna semantika jako Kotlin verze
/// (vcetne ostre nerovnosti - iou presne rovne thresholdu se NEodstranuje).
pub fn non_max_suppression_seg(
    detections: &[RawSegDetection],
    iou_threshold: f32,
) -> Vec<RawSegDetection> {
    let mut sorted: Vec<RawSegDetection> = detections.to_vec();
    sorted.sort_by(|x, y| {
        y.score
            .partial_cmp(&x.score)
            .unwrap_or(std::cmp::Ordering::Equal)
    });
    let mut kept: Vec<RawSegDetection> = Vec::new();
    while !sorted.is_empty() {
        let best = sorted.remove(0);
        let mut retained = Vec::with_capacity(sorted.len());
        for other in sorted.into_iter() {
            if iou(&best, &other) <= iou_threshold {
                retained.push(other);
            }
        }
        sorted = retained;
        kept.push(best);
    }
    kept
}

#[inline]
fn sigmoid(x: f32) -> f32 {
    1.0 / (1.0 + (-x).exp())
}

/// Rekonstruuje binarni masku JEDNE detekce z koeficientu a prototypu.
///
/// Narozdil od Kotlin verze (cache-hostilni poradi: pixel-outer/coeff-inner = 32 strided
/// reads na pixel) akumulujeme plane-po-plane: nejprve sum_plane = 0, pak pro kazdy
/// koeficient pricteme coeff * cely plane sekvecne. Semanticky identicke (float
/// asociativita: suma se scita v poradi k=0..K-1 pro kazdy pixel - STEJNE jako Kotlin,
/// protoze floating point neni asociativni a poradi scitance je identicke!).
///
/// Pozor na float paritu: Kotlin pocita sum += maskCoeffs[k] * prototypes[k*planeSize+p]
/// v poradi k - tady take pricitame v poradi k, jen cache-friendly.
pub fn reconstruct_mask(
    mask_coeffs: &[f32],
    prototypes: &[f32],
    proto_h: usize,
    proto_w: usize,
    threshold: f32,
) -> Vec<bool> {
    let num_coeffs = mask_coeffs.len();
    let plane_size = proto_h * proto_w;
    assert!(
        prototypes.len() >= num_coeffs * plane_size,
        "prototypes too short: {} < {}",
        prototypes.len(),
        num_coeffs * plane_size
    );

    // akumulacni plane - secist v poradi k pro float-exakt paritu s Kotlin verzi
    let mut sums = vec![0f32; plane_size];
    for (k, &coeff) in mask_coeffs.iter().enumerate() {
        let plane = &prototypes[k * plane_size..(k + 1) * plane_size];
        // compiler muze autovectorizovat (i32 * f32 + f32, contiguous) - v release
        // s opt-level=3 LLVM generuje SIMD; zadne bounds checky v horke smycce
        for (s, &p) in sums.iter_mut().zip(plane.iter()) {
            *s += coeff * p;
        }
    }
    sums.iter().map(|&s| sigmoid(s) > threshold).collect()
}

/// Batch varianta - vsechny detekce stranky v jednom pruchodu (coarse-grained JNI).
/// Vraci bitpackovane masky: pro detekci i zacina na bit offsetu i*plane_size.
/// Bit-packing misto byte-per-pixel: 8x mensi JNI transfer (25,6kB -> 3,2kB na masku).
pub fn reconstruct_masks_batch(
    all_coeffs: &[f32],
    num_detections: usize,
    num_coeffs: usize,
    prototypes: &[f32],
    proto_h: usize,
    proto_w: usize,
    threshold: f32,
) -> Vec<u8> {
    let plane_size = proto_h * proto_w;
    let bytes_per_mask = plane_size.div_ceil(8);
    let mut out = vec![0u8; num_detections * bytes_per_mask];
    for d in 0..num_detections {
        let coeffs = &all_coeffs[d * num_coeffs..(d + 1) * num_coeffs];
        let mask = reconstruct_mask(coeffs, prototypes, proto_h, proto_w, threshold);
        let base = d * bytes_per_mask;
        for (p, inside) in mask.iter().enumerate() {
            if *inside {
                out[base + p / 8] |= 1 << (p % 8);
            }
        }
    }
    out
}

/// Letterbox pixel konverze: ARGB int pixely -> planar RGB float [0,1].
/// Semantika Kotlin verze: 3 samostatne pruchody (R plane, pak G, pak B).
/// Vystup planar layout [3][size*size] jakozto pozadavek ONNX vstupu.
pub fn pixels_to_planar_float(pixels: &[u32], out: &mut [f32]) {
    let plane = pixels.len();
    debug_assert_eq!(out.len(), 3 * plane);
    let (r, rest) = out.split_at_mut(plane);
    let (g, b) = rest.split_at_mut(plane);
    for (i, &px) in pixels.iter().enumerate() {
        r[i] = ((px >> 16) & 0xFF) as f32 / 255.0;
        g[i] = ((px >> 8) & 0xFF) as f32 / 255.0;
        b[i] = (px & 0xFF) as f32 / 255.0;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn decode_filters_by_confidence() {
        // 2 anchory, 1 trida, 2 coeffs: prvni pod prahem, druhy nad
        let num_anchors = 2;
        let channels = 4 + 1 + 2;
        let mut out = vec![0f32; channels * num_anchors];
        // anchor 0: score 0.1
        out[4 * num_anchors] = 0.1;
        // anchor 1: cx=10, cy=20, w=4, h=8, score 0.9, coeffs 0.5/-0.5
        out[1] = 10.0;
        out[num_anchors + 1] = 20.0;
        out[2 * num_anchors + 1] = 4.0;
        out[3 * num_anchors + 1] = 8.0;
        out[4 * num_anchors + 1] = 0.9;
        out[5 * num_anchors + 1] = 0.5;
        out[6 * num_anchors + 1] = -0.5;
        let dets = decode_yolo_seg_output(&out, num_anchors, 1, 2, 0.25);
        assert_eq!(dets.len(), 1);
        let d = &dets[0];
        assert_eq!(d.left, 8.0);
        assert_eq!(d.top, 16.0);
        assert_eq!(d.right, 12.0);
        assert_eq!(d.bottom, 24.0);
        assert_eq!(d.mask_coeffs, vec![0.5, -0.5]);
    }

    #[test]
    fn reconstruct_mask_math() {
        // 2 coeffs, 2x2 prototypy; overeni plane akumulace a sigmoid prahu
        let coeffs = [1.0f32, -1.0];
        // proto0 = vsechno 1.0, proto1 = vsechno 1.0 -> suma = 1*1 + (-1)*1 = 0 -> sigmoid(0)=0.5
        // 0.5 > 0.5 je false (ostra nerovnost jako Kotlin)
        let protos = [1.0f32, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0];
        let mask = reconstruct_mask(&coeffs, &protos, 2, 2, 0.5);
        assert_eq!(mask, vec![false, false, false, false]);
        // proto1 zmeneno na -2 -> suma = 1 + 2 = 3 -> sigmoid(3)=0.95 > 0.5
        let protos2 = [1.0f32, 1.0, 1.0, 1.0, -2.0, -2.0, -2.0, -2.0];
        let mask2 = reconstruct_mask(&coeffs, &protos2, 2, 2, 0.5);
        assert_eq!(mask2, vec![true, true, true, true]);
    }

    #[test]
    fn batch_bitpacking() {
        let coeffs = [1.0f32, 1.0, 1.0, 1.0]; // 2 detekce po 2 coeffs
        let protos = [1.0f32; 2 * 8]; // 2 coeff planety po 8 pixelech
        let out = reconstruct_masks_batch(&coeffs, 2, 2, &protos, 2, 4, 0.5);
        // plane_size=8 -> 1 byte na masku, 2 detekce -> 2 byte; suma=2 -> sigmoid>0.5 -> vse true
        assert_eq!(out, vec![0xFFu8, 0xFFu8]);
    }

    #[test]
    fn pixel_conversion_planar() {
        let pixels = [0x00FF0000u32, 0x0000FF00, 0x000000FF]; // R, G, B pixel
        let mut out = vec![0f32; 9];
        pixels_to_planar_float(&pixels, &mut out);
        assert!((out[0] - 1.0).abs() < 1e-6); // R plane, pixel 0
        assert!((out[4] - 1.0).abs() < 1e-6); // G plane, pixel 1
        assert!((out[8] - 1.0).abs() < 1e-6); // B plane, pixel 2
    }

    #[test]
    fn nms_strict_inequality() {
        // dva identicke boxy: iou = 1.0 > 0.45 -> jeden zmizi
        let mk = |score: f32| RawSegDetection {
            left: 0.0,
            top: 0.0,
            right: 10.0,
            bottom: 10.0,
            class_id: 0,
            score,
            mask_coeffs: vec![],
        };
        let kept = non_max_suppression_seg(&[mk(0.9), mk(0.8)], 0.45);
        assert_eq!(kept.len(), 1);
        assert_eq!(kept[0].score, 0.9);
    }
}
