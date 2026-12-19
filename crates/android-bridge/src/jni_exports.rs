//! Android JNI exports for `com.limelight.rust.RustBridge`.
//!
//! All `unsafe` raw pointer conversions are isolated here with null/zero handle checks.

use jni::JNIEnv;
use jni::objects::{JClass, JIntArray, JString};
use jni::sys::{jboolean, jbyte, jbyteArray, jfloat, jint, jlong, jshort, jstring};
use moonlight_controller_editor_core::EditorSession;
use moonlight_controller_profile::{ControllerProfile, presets};
use moonlight_virtual_controller::VirtualControllerRuntime;

use crate::events_to_json_string;

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeVideoQueueLimit(
    _env: JNIEnv,
    _class: JClass,
    fps: jint,
) -> jint {
    moonlight_streaming::latency::video_queue_limit(fps.max(0) as u32) as jint
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeVideoQueueRecoveryDue(
    _env: JNIEnv,
    _class: JClass,
    fps: jint,
    pending: jint,
    overload_ms: jlong,
    since_refresh_ms: jlong,
) -> jboolean {
    moonlight_streaming::latency::video_queue_recovery_due(
        fps.max(0) as u32,
        pending.max(0) as u32,
        overload_ms.max(0) as u64,
        since_refresh_ms.max(0) as u64,
    ) as jboolean
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeIdrCooldownReady(
    _env: JNIEnv,
    _class: JClass,
    since_last_idr_ms: jlong,
    degraded: jboolean,
) -> jboolean {
    moonlight_streaming::latency::idr_cooldown_ready(since_last_idr_ms.max(0) as u64, degraded != 0)
        as jboolean
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeVideoQueueLimitForStream(
    _env: JNIEnv,
    _class: JClass,
    fps: jint,
    width: jint,
    height: jint,
    bitrate_kbps: jint,
    unstable: jboolean,
) -> jint {
    moonlight_streaming::latency::video_queue_limit_for_stream(
        fps.max(0) as u32,
        width.max(0) as u32,
        height.max(0) as u32,
        bitrate_kbps.max(0) as u32,
        unstable != 0,
    ) as jint
}

#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeVideoQueueRecoveryDueForStream(
    _env: JNIEnv,
    _class: JClass,
    fps: jint,
    pending: jint,
    overload_ms: jlong,
    since_refresh_ms: jlong,
    width: jint,
    height: jint,
    bitrate_kbps: jint,
    unstable: jboolean,
) -> jboolean {
    moonlight_streaming::latency::video_queue_recovery_due_for_stream(
        fps.max(0) as u32,
        pending.max(0) as u32,
        overload_ms.max(0) as u64,
        since_refresh_ms.max(0) as u64,
        width.max(0) as u32,
        height.max(0) as u32,
        bitrate_kbps.max(0) as u32,
        unstable != 0,
    ) as jboolean
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeIdrCooldownReadyForStream(
    _env: JNIEnv,
    _class: JClass,
    since_last_idr_ms: jlong,
    degraded: jboolean,
    width: jint,
    height: jint,
    bitrate_kbps: jint,
) -> jboolean {
    moonlight_streaming::latency::idr_cooldown_ready_for_stream(
        since_last_idr_ms.max(0) as u64,
        degraded != 0,
        width.max(0) as u32,
        height.max(0) as u32,
        bitrate_kbps.max(0) as u32,
    ) as jboolean
}

#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeEvaluate1080pLowBwHint(
    env: JNIEnv,
    _class: JClass,
    out_hint: JIntArray,
    width: jint,
    height: jint,
    configured_fps: jint,
    active_kbps: jint,
    rtt_ms: jint,
    jitter_ms: jint,
    poor: jboolean,
    bad_windows: jint,
    good_windows: jint,
) -> jboolean {
    if env.get_array_length(&out_hint).ok() != Some(3) {
        return 0;
    }
    let Some(hint) = moonlight_streaming::latency::evaluate_1080p_low_bw_hint(
        width.max(0) as u32,
        height.max(0) as u32,
        configured_fps.max(0) as u32,
        active_kbps.max(0) as u32,
        u32::try_from(rtt_ms).ok(),
        u32::try_from(jitter_ms).ok(),
        poor != 0,
        bad_windows.max(0) as u32,
        good_windows.max(0) as u32,
    ) else {
        return 0;
    };
    let packed = [
        hint.next_bitrate_kbps as i32,
        hint.target_fps as i32,
        i32::from(hint.suggest_720p_downscale),
    ];
    if env.set_int_array_region(&out_hint, 0, &packed).is_err() {
        return 0;
    }
    1
}

#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeEvaluateSurvivalPlan(
    env: JNIEnv,
    _class: JClass,
    out_plan: JIntArray,
    active_kbps: jint,
    rtt_ms: jint,
    jitter_ms: jint,
    poor: jboolean,
    bad_windows: jint,
    good_windows: jint,
    manual_survival: jboolean,
) -> jboolean {
    if env.get_array_length(&out_plan).ok() != Some(6) {
        return 0;
    }
    let Some(plan) = moonlight_streaming::latency::evaluate_survival_plan(
        active_kbps.max(0) as u32,
        u32::try_from(rtt_ms).ok(),
        u32::try_from(jitter_ms).ok(),
        poor != 0,
        bad_windows.max(0) as u32,
        good_windows.max(0) as u32,
        manual_survival != 0,
    ) else {
        return 0;
    };
    let packed = [
        plan.next_bitrate_kbps as i32,
        plan.target_fps as i32,
        plan.min_render_interval_ms as i32,
        i32::from(plan.pause_client_audio),
        plan.packet_size_bytes as i32,
        plan.idr_cooldown_ms as i32,
    ];
    if env.set_int_array_region(&out_plan, 0, &packed).is_err() {
        return 0;
    }
    1
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeRecommendedPacketSize(
    _env: JNIEnv,
    _class: JClass,
    width: jint,
    height: jint,
    bitrate_kbps: jint,
    is_lan: jboolean,
    survival_720p: jboolean,
) -> jint {
    moonlight_streaming::latency::recommended_packet_size(
        width.max(0) as u32,
        height.max(0) as u32,
        bitrate_kbps.max(0) as u32,
        is_lan != 0,
        survival_720p != 0,
    ) as jint
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeObserveCongestion(
    env: JNIEnv,
    _class: JClass,
    state: JIntArray,
    active_kbps: jint,
    ceiling_kbps: jint,
    rtt_ms: jint,
    poor: jboolean,
) -> jint {
    if env.get_array_length(&state).ok() != Some(4) {
        return 0;
    }
    let mut snapshot = [0; 4];
    if env.get_int_array_region(&state, 0, &mut snapshot).is_err() {
        return 0;
    }
    let mut observer = moonlight_streaming::latency::CongestionObserver::from_snapshot(snapshot);
    let recommendation = observer.observe(
        active_kbps.max(0) as u32,
        ceiling_kbps.max(0) as u32,
        u32::try_from(rtt_ms).ok(),
        poor != 0,
    );
    if env
        .set_int_array_region(&state, 0, &observer.snapshot())
        .is_err()
    {
        return 0;
    }
    recommendation.unwrap_or(0) as jint
}

#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeRecoveryObserve(
    env: JNIEnv,
    _class: JClass,
    state: JIntArray,
    dt_ms: jlong,
    rtt_ms: jint,
    jitter_ms: jint,
    frame_stall_ms: jlong,
    poor: jboolean,
) -> jint {
    if env.get_array_length(&state).ok() != Some(4) {
        return 0;
    }
    let mut snapshot = [0; 4];
    if env.get_int_array_region(&state, 0, &mut snapshot).is_err() {
        return 0;
    }
    let mut policy = moonlight_streaming::recovery::StreamRecoveryPolicy::from_snapshot(snapshot);
    let action = policy.observe_health(
        dt_ms.max(0) as u64,
        u32::try_from(rtt_ms).ok(),
        u32::try_from(jitter_ms).ok(),
        frame_stall_ms.max(0) as u64,
        poor != 0,
    );
    if env
        .set_int_array_region(&state, 0, &policy.snapshot())
        .is_err()
    {
        return 0;
    }
    match action {
        moonlight_streaming::recovery::RecoveryAction::None => 0,
        moonlight_streaming::recovery::RecoveryAction::HoldRecovering => 1,
        moonlight_streaming::recovery::RecoveryAction::FlushAndResync => 2,
        moonlight_streaming::recovery::RecoveryAction::ReconnectWithBackoff {
            delay_ms, ..
        } => delay_ms.min(i32::MAX as u64) as jint,
        moonlight_streaming::recovery::RecoveryAction::Terminate => -1,
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeRecoveryOnTerminated(
    env: JNIEnv,
    _class: JClass,
    state: JIntArray,
    error_code: jint,
) -> jint {
    if env.get_array_length(&state).ok() != Some(4) {
        return 0;
    }
    let mut snapshot = [0; 4];
    if env.get_int_array_region(&state, 0, &mut snapshot).is_err() {
        return 0;
    }
    let mut policy = moonlight_streaming::recovery::StreamRecoveryPolicy::from_snapshot(snapshot);
    let action = policy.on_connection_terminated(error_code);
    if env
        .set_int_array_region(&state, 0, &policy.snapshot())
        .is_err()
    {
        return 0;
    }
    match action {
        moonlight_streaming::recovery::RecoveryAction::ReconnectWithBackoff {
            delay_ms, ..
        } => delay_ms.min(i32::MAX as u64) as jint,
        _ => 0,
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeRecoveryOnConnected(
    env: JNIEnv,
    _class: JClass,
    state: JIntArray,
) {
    if env.get_array_length(&state).ok() != Some(4) {
        return;
    }
    let mut policy = moonlight_streaming::recovery::StreamRecoveryPolicy::default();
    policy.on_connected();
    let _ = env.set_int_array_region(&state, 0, &policy.snapshot());
}

fn to_jstring(env: &JNIEnv, s: &str) -> jstring {
    env.new_string(s)
        .map(|js| js.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeCreateController(
    mut env: JNIEnv,
    _class: JClass,
    profile_json: JString,
    width: jfloat,
    height: jfloat,
) -> jlong {
    let Ok(json) = env.get_string(&profile_json) else {
        return 0;
    };
    let Ok(profile) = ControllerProfile::from_json_str(json.to_str().unwrap_or_default()) else {
        return 0;
    };
    let rt = Box::new(VirtualControllerRuntime::new(profile, width, height));
    Box::into_raw(rt) as jlong
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeDestroyController(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if handle != 0 {
        // SAFETY: `handle` was allocated via `Box::into_raw` in `nativeCreateController`.
        drop(unsafe { Box::from_raw(handle as *mut VirtualControllerRuntime) });
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativePointerDownComponent(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    pointer_id: jint,
    component_id: JString,
    x: jfloat,
    y: jfloat,
    ref_w: jshort,
    ref_h: jshort,
) -> jstring {
    if handle == 0 {
        return to_jstring(&env, "[]");
    }
    let Ok(id_str) = env.get_string(&component_id) else {
        return to_jstring(&env, "[]");
    };
    // SAFETY: Caller guarantees `handle` is valid and used from the UI/input thread.
    let rt = unsafe { &mut *(handle as *mut VirtualControllerRuntime) };
    let events = rt.pointer_down_component(pointer_id, id_str.to_str().unwrap_or_default(), x, y);
    to_jstring(&env, &events_to_json_string(&events, ref_w, ref_h))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativePointerDown(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    pointer_id: jint,
    x: jfloat,
    y: jfloat,
    ref_w: jshort,
    ref_h: jshort,
) -> jstring {
    if handle == 0 {
        return to_jstring(&env, "[]");
    }
    // SAFETY: Caller guarantees `handle` is valid and used from the UI/input thread.
    let rt = unsafe { &mut *(handle as *mut VirtualControllerRuntime) };
    let events = rt.pointer_down(pointer_id, x, y);
    to_jstring(&env, &events_to_json_string(&events, ref_w, ref_h))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativePointerMove(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    pointer_id: jint,
    x: jfloat,
    y: jfloat,
    ref_w: jshort,
    ref_h: jshort,
) -> jstring {
    if handle == 0 {
        return to_jstring(&env, "[]");
    }
    // SAFETY: Caller guarantees `handle` is valid.
    let rt = unsafe { &mut *(handle as *mut VirtualControllerRuntime) };
    let events = rt.pointer_move(pointer_id, x, y);
    to_jstring(&env, &events_to_json_string(&events, ref_w, ref_h))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativePointerUp(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    pointer_id: jint,
    x: jfloat,
    y: jfloat,
    ref_w: jshort,
    ref_h: jshort,
) -> jstring {
    if handle == 0 {
        return to_jstring(&env, "[]");
    }
    // SAFETY: Caller guarantees `handle` is valid.
    let rt = unsafe { &mut *(handle as *mut VirtualControllerRuntime) };
    let events = rt.pointer_up(pointer_id, x, y);
    to_jstring(&env, &events_to_json_string(&events, ref_w, ref_h))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeReleaseAll(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    ref_w: jshort,
    ref_h: jshort,
) -> jstring {
    if handle == 0 {
        return to_jstring(&env, "[]");
    }
    // SAFETY: Caller guarantees `handle` is valid.
    let rt = unsafe { &mut *(handle as *mut VirtualControllerRuntime) };
    let events = rt.release_all();
    to_jstring(&env, &events_to_json_string(&events, ref_w, ref_h))
}

/// Updates the real canvas size (pixels) so stick/touchpad math matches what is drawn.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeSetViewport(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    width: jfloat,
    height: jfloat,
) {
    if handle == 0 {
        return;
    }
    // SAFETY: Caller guarantees handle is valid and used from the UI/input thread.
    let rt = unsafe { &mut *(handle as *mut VirtualControllerRuntime) };
    rt.set_viewport(width, height);
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativePresetProfileJson(
    mut env: JNIEnv,
    _class: JClass,
    preset_id: JString,
) -> jstring {
    let Ok(id) = env.get_string(&preset_id) else {
        return to_jstring(&env, "");
    };
    let profile = match id.to_str().unwrap_or_default() {
        "xbox" => presets::xbox_standard(),
        "switch" => presets::nintendo_switch_layout(),
        "mmorpg" => presets::mmorpg_sample(),
        "remote_desktop" => presets::remote_desktop_default(),
        _ => return to_jstring(&env, ""),
    };
    let json = profile.to_json_pretty().unwrap_or_default();
    to_jstring(&env, &json)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeCreateEditor(
    mut env: JNIEnv,
    _class: JClass,
    profile_json: JString,
) -> jlong {
    let Ok(json) = env.get_string(&profile_json) else {
        return 0;
    };
    let Ok(profile) = ControllerProfile::from_json_str(json.to_str().unwrap_or_default()) else {
        return 0;
    };
    Box::into_raw(Box::new(EditorSession::new(profile))) as jlong
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeDestroyEditor(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if handle != 0 {
        // SAFETY: `handle` was allocated via `Box::into_raw` in `nativeCreateEditor`.
        drop(unsafe { Box::from_raw(handle as *mut EditorSession) });
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeEditorMove(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    component_id: JString,
    x: jfloat,
    y: jfloat,
) -> jstring {
    if handle == 0 {
        return to_jstring(&env, "");
    }
    let Ok(id) = env.get_string(&component_id) else {
        return to_jstring(&env, "");
    };
    // SAFETY: Caller guarantees `handle` is valid.
    let editor = unsafe { &mut *(handle as *mut EditorSession) };
    if editor
        .move_component(id.to_str().unwrap_or_default(), x, y)
        .is_err()
    {
        return to_jstring(&env, "");
    }
    let json = editor.export_json().unwrap_or_default();
    to_jstring(&env, &json)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeEditorUndo(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jstring {
    if handle == 0 {
        return std::ptr::null_mut();
    }
    // SAFETY: Caller guarantees `handle` is valid.
    let editor = unsafe { &mut *(handle as *mut EditorSession) };
    if !editor.undo() {
        return std::ptr::null_mut();
    }
    let json = editor.export_json().unwrap_or_default();
    to_jstring(&env, &json)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeEditorRedo(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jstring {
    if handle == 0 {
        return std::ptr::null_mut();
    }
    // SAFETY: Caller guarantees `handle` is valid.
    let editor = unsafe { &mut *(handle as *mut EditorSession) };
    if !editor.redo() {
        return std::ptr::null_mut();
    }
    let json = editor.export_json().unwrap_or_default();
    to_jstring(&env, &json)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeSendWol(
    mut env: JNIEnv,
    _class: JClass,
    mac: JString,
    broadcast_ip: JString,
) -> jint {
    let Ok(mac_s) = env.get_string(&mac) else {
        return -1;
    };
    let Ok(ip_s) = env.get_string(&broadcast_ip) else {
        return -1;
    };
    match moonlight_transport::send_wol_packet(
        mac_s.to_str().unwrap_or_default(),
        ip_s.to_str().unwrap_or("255.255.255.255"),
    ) {
        Ok(()) => 0,
        Err(_) => -1,
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeParseAppListXml(
    mut env: JNIEnv,
    _class: JClass,
    xml: JString,
) -> jstring {
    let Ok(xml_s) = env.get_string(&xml) else {
        return to_jstring(&env, "[]");
    };
    match moonlight_protocol::nvhttp::parse_app_list(xml_s.to_str().unwrap_or_default()) {
        Ok(apps) => {
            let json = serde_json::to_string(&apps).unwrap_or_else(|_| "[]".to_string());
            to_jstring(&env, &json)
        }
        Err(_) => to_jstring(&env, "[]"),
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeFetchServerInfoHttp(
    mut env: JNIEnv,
    _class: JClass,
    host: JString,
    port: jint,
) -> jstring {
    let Ok(host_s) = env.get_string(&host) else {
        return to_jstring(&env, "");
    };
    let port_u16 = u16::try_from(port).unwrap_or(47989);
    match moonlight_transport::fetch_server_info_http(
        host_s.to_str().unwrap_or_default(),
        port_u16,
        std::time::Duration::from_secs(3),
    ) {
        Ok(info) => {
            let json = serde_json::to_string(&info).unwrap_or_default();
            to_jstring(&env, &json)
        }
        Err(_) => to_jstring(&env, ""),
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeDiscoverMdnsHosts(
    env: JNIEnv,
    _class: JClass,
    timeout_ms: jint,
) -> jstring {
    let clamped_ms = timeout_ms.clamp(250, 5_000) as u64;
    match moonlight_transport::discover_gamestream_hosts(std::time::Duration::from_millis(
        clamped_ms,
    )) {
        Ok(hosts) => {
            let json = serde_json::to_string(&hosts).unwrap_or_else(|_| "[]".to_string());
            to_jstring(&env, &json)
        }
        Err(_) => to_jstring(&env, "[]"),
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeProbeHost(
    mut env: JNIEnv,
    _class: JClass,
    address: JString,
    timeout_ms: jint,
) -> jstring {
    let Ok(addr_s) = env.get_string(&address) else {
        return to_jstring(&env, "");
    };
    let clamped_ms = timeout_ms.clamp(500, 10_000) as u64;
    match moonlight_transport::probe_host(
        addr_s.to_str().unwrap_or_default(),
        std::time::Duration::from_millis(clamped_ms),
    ) {
        Ok(result) => {
            let json = serde_json::to_string(&result).unwrap_or_default();
            to_jstring(&env, &json)
        }
        Err(_) => to_jstring(&env, ""),
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeGeneratePairPin(
    env: JNIEnv,
    _class: JClass,
) -> jstring {
    let pin = moonlight_transport::generate_pin();
    to_jstring(&env, &pin)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeLoadHostsJson(
    mut env: JNIEnv,
    _class: JClass,
    store_path: JString,
) -> jstring {
    let Ok(path_s) = env.get_string(&store_path) else {
        return to_jstring(&env, "[]");
    };
    let path = std::path::Path::new(path_s.to_str().unwrap_or_default());
    match moonlight_transport::HostStore::load_or_default(path) {
        Ok(store) => {
            let json = serde_json::to_string(&store.hosts).unwrap_or_else(|_| "[]".to_string());
            to_jstring(&env, &json)
        }
        Err(_) => to_jstring(&env, "[]"),
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeUpsertHostFromProbe(
    mut env: JNIEnv,
    _class: JClass,
    store_path: JString,
    probe_json: JString,
) -> jint {
    let Ok(path_s) = env.get_string(&store_path) else {
        return -1;
    };
    let Ok(probe_s) = env.get_string(&probe_json) else {
        return -1;
    };
    let path = std::path::Path::new(path_s.to_str().unwrap_or_default());
    let Ok(probe) = serde_json::from_str::<moonlight_transport::HostProbeResult>(
        probe_s.to_str().unwrap_or_default(),
    ) else {
        return -2;
    };
    let Ok(mut store) = moonlight_transport::HostStore::load_or_default(path) else {
        return -3;
    };
    store.upsert_from_probe(&probe);
    if store.save(path).is_ok() { 0 } else { -4 }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeRemoveHost(
    mut env: JNIEnv,
    _class: JClass,
    store_path: JString,
    uuid: JString,
) -> jint {
    let Ok(path_s) = env.get_string(&store_path) else {
        return -1;
    };
    let Ok(uuid_s) = env.get_string(&uuid) else {
        return -1;
    };
    let path = std::path::Path::new(path_s.to_str().unwrap_or_default());
    let Ok(mut store) = moonlight_transport::HostStore::load_or_default(path) else {
        return -2;
    };
    store.remove_by_uuid(uuid_s.to_str().unwrap_or_default());
    if store.save(path).is_ok() { 0 } else { -3 }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeUpdateHostEndpoints(
    mut env: JNIEnv,
    _class: JClass,
    store_path: JString,
    uuid: JString,
    local_address: JString,
    external_address: JString,
) -> jint {
    let (Ok(path_s), Ok(uuid_s), Ok(local_s), Ok(ext_s)) = (
        env.get_string(&store_path),
        env.get_string(&uuid),
        env.get_string(&local_address),
        env.get_string(&external_address),
    ) else {
        return -1;
    };
    let path = std::path::Path::new(path_s.to_str().unwrap_or_default());
    let Ok(mut store) = moonlight_transport::HostStore::load_or_default(path) else {
        return -2;
    };
    let local_opt = Some(local_s.to_str().unwrap_or_default().to_string());
    let ext_opt = Some(ext_s.to_str().unwrap_or_default().to_string());
    if !store.update_endpoints(uuid_s.to_str().unwrap_or_default(), local_opt, ext_opt) {
        return -4;
    }
    if store.save(path).is_ok() { 0 } else { -3 }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeResolveBestHostEndpoint(
    mut env: JNIEnv,
    _class: JClass,
    local_address: JString,
    external_address: JString,
    fallback_address: JString,
    http_port: jint,
    timeout_ms: jint,
) -> jstring {
    let (Ok(local_s), Ok(ext_s), Ok(fallback_s)) = (
        env.get_string(&local_address),
        env.get_string(&external_address),
        env.get_string(&fallback_address),
    ) else {
        return to_jstring(&env, "");
    };
    let local = local_s.to_str().unwrap_or_default().trim();
    let ext = ext_s.to_str().unwrap_or_default().trim();
    let fallback = fallback_s.to_str().unwrap_or_default().trim();
    let port = u16::try_from(http_port).unwrap_or(moonlight_transport::DEFAULT_HTTP_PORT);
    let timeout = std::time::Duration::from_millis(timeout_ms.clamp(100, 3_000) as u64);
    let chosen = moonlight_transport::resolve_best_endpoint(
        (!local.is_empty()).then_some(local),
        (!ext.is_empty()).then_some(ext),
        fallback,
        port,
        timeout,
    );
    to_jstring(&env, &chosen)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeTestHostConnectivity(
    mut env: JNIEnv,
    _class: JClass,
    host: JString,
    http_port: jint,
    https_port: jint,
) -> jstring {
    let Ok(host_s) = env.get_string(&host) else {
        return to_jstring(&env, "");
    };
    let report = moonlight_transport::test_host_connectivity(
        host_s.to_str().unwrap_or_default(),
        u16::try_from(http_port).unwrap_or(47989),
        u16::try_from(https_port).unwrap_or(47984),
        std::time::Duration::from_secs(2),
    );
    let json = serde_json::to_string(&report).unwrap_or_default();
    to_jstring(&env, &json)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeRtspHandshake(
    mut env: JNIEnv,
    _class: JClass,
    host: JString,
    rtsp_port: jint,
) -> jstring {
    let Ok(host_s) = env.get_string(&host) else {
        return to_jstring(&env, "");
    };
    let port_u16 = u16::try_from(rtsp_port).unwrap_or(moonlight_transport::DEFAULT_RTSP_PORT);
    match moonlight_transport::perform_rtsp_handshake(
        host_s.to_str().unwrap_or_default(),
        port_u16,
        std::time::Duration::from_secs(4),
    ) {
        Ok(session) => {
            let json = serde_json::to_string(&session).unwrap_or_default();
            to_jstring(&env, &json)
        }
        Err(_) => to_jstring(&env, ""),
    }
}

#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeEncodeMultiControllerPacket(
    env: JNIEnv,
    _class: JClass,
    controller_number: jshort,
    active_gamepad_mask: jshort,
    button_flags: jint,
    left_trigger: jbyte,
    right_trigger: jbyte,
    left_stick_x: jshort,
    left_stick_y: jshort,
    right_stick_x: jshort,
    right_stick_y: jshort,
) -> jbyteArray {
    let packet = moonlight_protocol::GameStreamInputPacket::MultiController {
        controller_number,
        active_gamepad_mask,
        button_flags,
        left_trigger: left_trigger as u8,
        right_trigger: right_trigger as u8,
        left_stick_x,
        left_stick_y,
        right_stick_x,
        right_stick_y,
    };
    let encoded = moonlight_protocol::wire::encode_gamestream_input(&packet);
    env.byte_array_from_slice(&encoded)
        .map(|arr| arr.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeInitIdentity(
    mut env: JNIEnv,
    _class: JClass,
    identity_dir: JString,
) -> jstring {
    let Ok(dir_s) = env.get_string(&identity_dir) else {
        return to_jstring(&env, "");
    };
    let dir = std::path::Path::new(dir_s.to_str().unwrap_or_default());
    match moonlight_transport::ClientIdentity::load_or_generate(dir) {
        Ok(id) => to_jstring(&env, &id.unique_id),
        Err(_) => to_jstring(&env, ""),
    }
}

#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativePairHostMtls(
    mut env: JNIEnv,
    _class: JClass,
    identity_dir: JString,
    host: JString,
    http_port: jint,
    https_port: jint,
    pin: JString,
) -> jstring {
    let (Ok(dir_s), Ok(host_s), Ok(pin_s)) = (
        env.get_string(&identity_dir),
        env.get_string(&host),
        env.get_string(&pin),
    ) else {
        return to_jstring(&env, "ERR:invalid JNI arguments");
    };
    let dir = std::path::Path::new(dir_s.to_str().unwrap_or_default());
    let Ok(identity) = moonlight_transport::ClientIdentity::load_or_generate(dir) else {
        return to_jstring(&env, "ERR:failed to load client identity");
    };
    match moonlight_transport::pair_with_host(
        &identity,
        host_s.to_str().unwrap_or_default(),
        u16::try_from(http_port).unwrap_or(47989),
        u16::try_from(https_port).unwrap_or(47984),
        pin_s.to_str().unwrap_or_default(),
        std::time::Duration::from_secs(30),
    ) {
        Ok(cert_pem) => to_jstring(&env, &format!("OK:{cert_pem}")),
        Err(e) => to_jstring(&env, &format!("ERR:{e}")),
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeFetchAppListMtls(
    mut env: JNIEnv,
    _class: JClass,
    identity_dir: JString,
    host: JString,
    https_port: jint,
) -> jstring {
    let (Ok(dir_s), Ok(host_s)) = (env.get_string(&identity_dir), env.get_string(&host)) else {
        return to_jstring(&env, "[]");
    };
    let dir = std::path::Path::new(dir_s.to_str().unwrap_or_default());
    let Ok(identity) = moonlight_transport::ClientIdentity::load_or_generate(dir) else {
        return to_jstring(&env, "[]");
    };
    match moonlight_transport::fetch_applist_mtls(
        &identity,
        host_s.to_str().unwrap_or_default(),
        u16::try_from(https_port).unwrap_or(47984),
        std::time::Duration::from_secs(5),
    ) {
        Ok(apps) => {
            let json = serde_json::to_string(&apps).unwrap_or_else(|_| "[]".to_string());
            to_jstring(&env, &json)
        }
        Err(_) => to_jstring(&env, "[]"),
    }
}

#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeLaunchAppMtls(
    mut env: JNIEnv,
    _class: JClass,
    identity_dir: JString,
    host: JString,
    https_port: jint,
    app_id: jint,
    width: jint,
    height: jint,
    fps: jint,
    ri_key_hex: JString,
    ri_key_id: jint,
    local_audio: jint,
    resume: jint,
) -> jstring {
    let (Ok(dir_s), Ok(host_s), Ok(ri_s)) = (
        env.get_string(&identity_dir),
        env.get_string(&host),
        env.get_string(&ri_key_hex),
    ) else {
        return to_jstring(&env, "");
    };
    let dir = std::path::Path::new(dir_s.to_str().unwrap_or_default());
    let Ok(identity) = moonlight_transport::ClientIdentity::load_or_generate(dir) else {
        return to_jstring(&env, "");
    };
    match moonlight_transport::launch_app_mtls(
        &identity,
        host_s.to_str().unwrap_or_default(),
        u16::try_from(https_port).unwrap_or(47984),
        app_id.max(0) as u32,
        width.max(640) as u32,
        height.max(360) as u32,
        fps.max(15) as u32,
        ri_s.to_str().unwrap_or_default(),
        ri_key_id as u32,
        local_audio != 0,
        resume != 0,
        std::time::Duration::from_secs(10),
    ) {
        Ok(res) => to_jstring(&env, &res.rtsp_session_url),
        Err(_) => to_jstring(&env, ""),
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeCancelAppMtls(
    mut env: JNIEnv,
    _class: JClass,
    identity_dir: JString,
    host: JString,
    https_port: jint,
) -> jint {
    let (Ok(dir_s), Ok(host_s)) = (env.get_string(&identity_dir), env.get_string(&host)) else {
        return -1;
    };
    let dir = std::path::Path::new(dir_s.to_str().unwrap_or_default());
    let Ok(identity) = moonlight_transport::ClientIdentity::load_or_generate(dir) else {
        return -2;
    };
    match moonlight_transport::cancel_app_mtls(
        &identity,
        host_s.to_str().unwrap_or_default(),
        u16::try_from(https_port).unwrap_or(47984),
        std::time::Duration::from_secs(5),
    ) {
        Ok(true) => 0,
        Ok(false) => 1,
        Err(_) => -3,
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeUnpairHostMtls(
    mut env: JNIEnv,
    _class: JClass,
    identity_dir: JString,
    host: JString,
    http_port: jint,
) -> jint {
    let (Ok(dir_s), Ok(host_s)) = (env.get_string(&identity_dir), env.get_string(&host)) else {
        return -1;
    };
    let dir = std::path::Path::new(dir_s.to_str().unwrap_or_default());
    let Ok(identity) = moonlight_transport::ClientIdentity::load_or_generate(dir) else {
        return -2;
    };
    match moonlight_transport::unpair_host_mtls(
        &identity,
        host_s.to_str().unwrap_or_default(),
        u16::try_from(http_port).unwrap_or(47989),
        std::time::Duration::from_secs(5),
    ) {
        Ok(true) => 0,
        Ok(false) => 1,
        Err(_) => -3,
    }
}

// --- Genuine Controller-Only Mode (ChaCha20-Poly1305 encrypted UDP, no video/audio) ---

struct ControllerOnlyHandle {
    session: moonlight_transport::ControllerOnlySession,
}

fn mouse_button_from_protocol_id(id: u8) -> moonlight_core::MouseButton {
    match id {
        1 => moonlight_core::MouseButton::Left,
        2 => moonlight_core::MouseButton::Middle,
        3 => moonlight_core::MouseButton::Right,
        4 => moonlight_core::MouseButton::X1,
        _ => moonlight_core::MouseButton::X2,
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeControllerOnlyConnect(
    mut env: JNIEnv,
    _class: JClass,
    host: JString,
    port: jint,
    secret: JString,
) -> jlong {
    let (Ok(host_s), Ok(secret_s)) = (env.get_string(&host), env.get_string(&secret)) else {
        return 0;
    };
    let secret_str = secret_s.to_str().unwrap_or_default();
    if secret_str.len() < 8 {
        return 0;
    }
    let port_u16 = u16::try_from(port).unwrap_or(48099);
    let target = format!("{}:{}", host_s.to_str().unwrap_or_default(), port_u16);
    let Ok(mut addrs) = std::net::ToSocketAddrs::to_socket_addrs(&target) else {
        return 0;
    };
    let Some(remote) = addrs.next() else {
        return 0;
    };
    let session_id = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_nanos() as u64)
        .unwrap_or(1)
        .max(1);
    let Ok(session) =
        moonlight_transport::ControllerOnlySession::connect(remote, secret_str, session_id)
    else {
        return 0;
    };
    Box::into_raw(Box::new(ControllerOnlyHandle { session })) as jlong
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeControllerOnlyDisconnect(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if handle != 0 {
        // SAFETY: `handle` was created via `Box::into_raw` in `nativeControllerOnlyConnect`.
        // Dropping `ControllerOnlyHandle` signals the Rust worker thread, joins it cleanly,
        // and sends `ReleaseAll` before releasing memory.
        drop(unsafe { Box::from_raw(handle as *mut ControllerOnlyHandle) });
    }
}

fn with_co_session(
    handle: jlong,
    f: impl FnOnce(&moonlight_transport::ControllerOnlySession) -> bool,
) -> jint {
    if handle == 0 {
        return -1;
    }
    // SAFETY: Caller guarantees `handle` is valid until `nativeControllerOnlyDisconnect`.
    let holder = unsafe { &*(handle as *const ControllerOnlyHandle) };
    if f(&holder.session) { 0 } else { -2 }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeControllerOnlyHeartbeat(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jint {
    with_co_session(handle, |s| s.request_heartbeat())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeControllerOnlyReleaseAll(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jint {
    with_co_session(handle, |s| s.request_release_all())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeControllerOnlySendKey(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    vk: jint,
    down: jni::sys::jboolean,
    modifiers: jint,
) -> jint {
    with_co_session(handle, |s| {
        s.enqueue(moonlight_protocol::ControllerOnlyPayload::Key {
            vk: (vk & 0x7FFF) as u16,
            down: down != 0,
            modifiers: moonlight_core::ModifierFlags::from_bits_truncate(modifiers as u8),
        })
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeControllerOnlySendMouseMove(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    dx: jshort,
    dy: jshort,
) -> jint {
    with_co_session(handle, |s| {
        s.enqueue(moonlight_protocol::ControllerOnlyPayload::MouseMove { dx, dy })
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeControllerOnlySendMouseButton(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    button: jbyte,
    down: jni::sys::jboolean,
) -> jint {
    with_co_session(handle, |s| {
        s.enqueue(moonlight_protocol::ControllerOnlyPayload::MouseButton {
            button: mouse_button_from_protocol_id(button as u8),
            down: down != 0,
        })
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeControllerOnlySendScroll(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    dx: jshort,
    dy: jshort,
) -> jint {
    with_co_session(handle, |s| {
        s.enqueue(moonlight_protocol::ControllerOnlyPayload::Scroll { dx, dy })
    })
}

#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_com_limelight_rust_RustBridge_nativeControllerOnlySendGamepad(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    buttons: jint,
    left_trigger: jbyte,
    right_trigger: jbyte,
    left_stick_x: jshort,
    left_stick_y: jshort,
    right_stick_x: jshort,
    right_stick_y: jshort,
) -> jint {
    with_co_session(handle, |s| {
        s.enqueue(moonlight_protocol::ControllerOnlyPayload::Gamepad {
            buttons: buttons as u32,
            left_trigger: left_trigger as u8,
            right_trigger: right_trigger as u8,
            left_stick_x,
            left_stick_y,
            right_stick_x,
            right_stick_y,
        })
    })
}
