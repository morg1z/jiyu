//! jiyu-core - nativni jadro Jiyu. JNI exponaty jsou tenke adaptery nad cistymi
//! kernel moduly (segmentation). Bezpecnostni pravidla:
//! - zadna panika neunikne pres FFI - vsechny exporty bali catch_unwind,
//!   chyba se mapuje na prazdny/null vystup a Kotlin strana pada zpet na Kotlin
//!   implementaci (fail-closed = explicitni fallback, nikdy tiche zmeny vysledku)
//! - zadne unsafe nad ramec jni crate; zadne ukazatele mimo zivotnost JNI callu
//! - alokace bounded: vstupy validuji delky pred jakymkoliv indexovanim

pub mod segmentation;

use jni::objects::{JClass, JFloatArray};
use jni::sys::{jboolean, jbyteArray, jfloat, jfloatArray, jint, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use std::panic::{catch_unwind, AssertUnwindSafe};

use segmentation::{
    decode_yolo_seg_output, non_max_suppression_seg, pixels_to_planar_float,
    reconstruct_masks_batch,
};

/// Spusti `f` pod catch_unwind; panika = null/0 - Kotlin pozna, ze ma pouzit fallback.
macro_rules! ffi_guard {
    ($body:expr) => {
        match catch_unwind(AssertUnwindSafe(|| $body)) {
            Ok(v) => v,
            Err(_) => std::ptr::null_mut(),
        }
    };
}

fn read_float_array(env: &mut JNIEnv, arr: &JFloatArray) -> Option<Vec<f32>> {
    let len = env.get_array_length(arr).ok()? as usize;
    // bounded: 512MB float limit - cokoliv vetsiho je chyba/stat na zdrojem dat
    if len > 128 * 1024 * 1024 {
        return None;
    }
    let mut buf = vec![0f32; len];
    env.get_float_array_region(arr, 0, &mut buf[..]).ok()?;
    Some(buf)
}

/// # Safety
/// JNI entry - vola JVM se zarukou validnich referenci. Vsechny raw ukazatele se
/// validuji delkami pred indexovanim a zadny neunikne za zivotnost volani.
///
/// JNI: batch rekonstrukce masek pro vsechny detekce stranky v jednom volani.
///
/// Kotlin podpis (BubbleGeometryNative):
///   reconstructMasksBatch(coeffs: FloatArray, numDetections: Int, numCoeffs: Int,
///     prototypes: FloatArray, protoH: Int, protoW: Int, threshold: Float): ByteArray?
///
/// Vystup: bitpackovane masky (viz segmentation::reconstruct_masks_batch) nebo null.
#[no_mangle]
pub unsafe extern "system" fn Java_com_haise_jiyu_nativecore_BubbleGeometryNative_reconstructMasksBatch(
    mut env: JNIEnv,
    _class: JClass,
    coeffs: jfloatArray,
    num_detections: jint,
    num_coeffs: jint,
    prototypes: jfloatArray,
    proto_h: jint,
    proto_w: jint,
    threshold: jfloat,
) -> jbyteArray {
    ffi_guard!({
        let coeffs_arr = unsafe { JFloatArray::from_raw(coeffs) };
        let protos_arr = unsafe { JFloatArray::from_raw(prototypes) };
        let coeffs = match read_float_array(&mut env, &coeffs_arr) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let protos = match read_float_array(&mut env, &protos_arr) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        if num_detections < 0 || num_coeffs <= 0 || proto_h <= 0 || proto_w <= 0 {
            return std::ptr::null_mut();
        }
        let (nd, nc, ph, pw) = (
            num_detections as usize,
            num_coeffs as usize,
            proto_h as usize,
            proto_w as usize,
        );
        if nd == 0 {
            match env.new_byte_array(0) {
                Ok(arr) => return arr.into_raw(),
                Err(_) => return std::ptr::null_mut(),
            }
        }
        // validace delek pred indexovanim - malformed vstupy z modelu nesmi panic-novat
        if coeffs.len() < nd * nc || protos.len() < nc * ph * pw {
            return std::ptr::null_mut();
        }
        let packed = reconstruct_masks_batch(&coeffs, nd, nc, &protos, ph, pw, threshold);
        let bytes: Vec<i8> = packed.iter().map(|&b| b as i8).collect();
        match env.new_byte_array(bytes.len() as i32) {
            Ok(arr) => {
                if env.set_byte_array_region(&arr, 0, &bytes).is_err() {
                    return std::ptr::null_mut();
                }
                arr.into_raw()
            }
            Err(_) => std::ptr::null_mut(),
        }
    })
}

/// # Safety
/// JNI entry - vola JVM; vstupni pole se kopiruje do Rust ownership pred zpracovanim.
///
/// JNI: decode + NMS v jednom coarse volani.
///   decodeAndNms(output: FloatArray, numAnchors: Int, numClasses: Int, numMaskCoeffs: Int,
///     confThreshold: Float, iouThreshold: Float): FloatArray?
///
/// Vystup flat pole per detekce: [left,top,right,bottom,classId,score,coeff0..coeffK-1]
/// pocet detekci = len / (6+numMaskCoeffs). Null = chyba/fallback.
#[no_mangle]
pub unsafe extern "system" fn Java_com_haise_jiyu_nativecore_BubbleGeometryNative_decodeAndNms(
    mut env: JNIEnv,
    _class: JClass,
    output: jfloatArray,
    num_anchors: jint,
    num_classes: jint,
    num_mask_coeffs: jint,
    conf_threshold: jfloat,
    iou_threshold: jfloat,
) -> jfloatArray {
    ffi_guard!({
        let output_arr = unsafe { JFloatArray::from_raw(output) };
        let data = match read_float_array(&mut env, &output_arr) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        if num_anchors <= 0 || num_classes < 0 || num_mask_coeffs < 0 {
            return std::ptr::null_mut();
        }
        let dets = decode_yolo_seg_output(
            &data,
            num_anchors as usize,
            num_classes as usize,
            num_mask_coeffs as usize,
            conf_threshold,
        );
        let kept = non_max_suppression_seg(&dets, iou_threshold);
        let nc = num_mask_coeffs as usize;
        let row = 6 + nc;
        let mut flat = Vec::with_capacity(kept.len() * row);
        for d in &kept {
            flat.push(d.left);
            flat.push(d.top);
            flat.push(d.right);
            flat.push(d.bottom);
            flat.push(d.class_id as f32);
            flat.push(d.score);
            flat.extend_from_slice(&d.mask_coeffs);
        }
        match env.new_float_array(flat.len() as i32) {
            Ok(arr) => {
                if env.set_float_array_region(&arr, 0, &flat).is_err() {
                    return std::ptr::null_mut();
                }
                arr.into_raw()
            }
            Err(_) => std::ptr::null_mut(),
        }
    })
}

/// # Safety
/// JNI entry - vola JVM s DIRECT ByteBufferem; kapacita se overuje v bytech pred zapisem
/// a ukazatel neunikne za zivotnost volani.
///
/// JNI: ARGB pixely -> planar float [0,1] primo do predalokovaneho Kotlin bufferu.
///   pixelsToPlanarFloat(pixels: IntArray, outBuffer: java.nio.FloatBuffer,
///     outCapacityFloats: Int): Boolean
///
/// outBuffer musi byt DIRECT buffer; outCapacityFloats je jeho kapacita ve float tech
/// (JNI-reported kapacita view bufferu neni mezi JVM prenositelna). True = uspech.
#[no_mangle]
pub unsafe extern "system" fn Java_com_haise_jiyu_nativecore_BubbleGeometryNative_pixelsToPlanarFloat(
    env: JNIEnv,
    _class: JClass,
    pixels: jni::sys::jintArray,
    out_buffer: jni::sys::jobject,
    out_capacity_floats: jint,
) -> jboolean {
    let result = catch_unwind(AssertUnwindSafe(|| -> jboolean {
        let pixels_arr = unsafe { jni::objects::JIntArray::from_raw(pixels) };
        let len = match env.get_array_length(&pixels_arr) {
            Ok(l) => l as usize,
            Err(_) => return JNI_FALSE,
        };
        if len == 0 || len > 128 * 1024 * 1024 {
            return JNI_FALSE;
        }
        let mut ints = vec![0i32; len];
        if env
            .get_int_array_region(&pixels_arr, 0, &mut ints[..])
            .is_err()
        {
            return JNI_FALSE;
        }
        // direct buffer adresu ziskame pres GetDirectBufferAddress
        let buf_obj = unsafe { jni::objects::JByteBuffer::from_raw(out_buffer) };
        let ptr = match env.get_direct_buffer_address(&buf_obj) {
            Ok(p) => p,
            Err(_) => return JNI_FALSE,
        };
        // Kapacitu predava Kotlin explicitne v FLOATech - GetDirectBufferCapacity se
        // u view bufferu lisi mezi JVM implementacemi (elementy vs byte nedokumentovane),
        // proto se na ni nespolename. Kotlin strana je duveryhodna (buffer alokuje sama).
        if out_capacity_floats < 0 || (out_capacity_floats as usize) < 3 * len {
            return JNI_FALSE;
        }
        let uints: Vec<u32> = ints.iter().map(|&v| v as u32).collect();
        // SAFETY: ptr je validni direct buffer z JVM s byte-kapacitou overenou vyse;
        // zapisujeme maximalne 3*len floatu, coz presne odpovida zkontrolovane kapacite.
        let out_slice = unsafe { std::slice::from_raw_parts_mut(ptr as *mut f32, 3 * len) };
        pixels_to_planar_float(&uints, out_slice);
        JNI_TRUE
    }));
    match result {
        Ok(v) => v,
        Err(_) => JNI_FALSE,
    }
}
