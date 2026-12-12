/**
 * Pure launch VFX kinematics mirroring src/silicon/util/SatelliteLaunchVfx.java 1:1.
 * Shared between the live HTML5 Canvas simulator and node:test unit tests.
 */

export const DURATION_TICKS = 210;
export const UPLINK_PULSE_TICKS = 75;
export const MAX_ALTITUDE = 380;

export const PHASE_IGNITION_END = 0.14;
export const PHASE_LIFTOFF_START = 0.14;
export const PHASE_MAXQ_START = 0.42;
export const PHASE_BOOSTER_SEP_START = 0.44;
export const PHASE_BOOSTER_SEP_END = 0.76;
export const PHASE_STAGE2_START = 0.56;
export const PHASE_WARP_PEAK = 0.80;
export const PHASE_VEHICLE_END = 0.88;
export const PHASE_CLAMP_RESET_START = 0.76;

export const TYPE_SIGNAL = 0;
export const TYPE_ION = 2;

export const ORBIT_LEO = 0;
export const ORBIT_MEO = 1;
export const ORBIT_GEO = 2;
export const ORBIT_SSO = 3;

export function clamp01(v) {
  return Math.max(0, Math.min(1, v));
}

export function norm(animTicks) {
  if (animTicks <= 0) return 0;
  if (animTicks >= DURATION_TICKS) return 1;
  return animTicks / DURATION_TICKS;
}

export function seg(t, start, end) {
  if (end <= start) return t >= end ? 1 : 0;
  return clamp01((t - start) / (end - start));
}

export function pow2Out(a) {
  const inv = 1 - clamp01(a);
  return 1 - inv * inv;
}

export function pow3Out(a) {
  const inv = 1 - clamp01(a);
  return 1 - inv * inv * inv;
}

export function lerp(a, b, t) {
  return a + (b - a) * t;
}

export function clampRetractAt(t) {
  if (t <= 0 || t >= 1) return 0;
  if (t < 0.13) {
    const p = t / 0.13;
    return 1 - (1 - p) * (1 - p);
  }
  if (t < PHASE_CLAMP_RESET_START) return 1;
  const r = seg(t, PHASE_CLAMP_RESET_START, 0.98);
  return 1 - r * r * (3 - 2 * r);
}

export function vehicleAltitude(t) {
  if (t <= 0) return 0;
  if (t < PHASE_LIFTOFF_START) {
    const p = t / PHASE_LIFTOFF_START;
    return 2.5 * p * p;
  }
  const p = seg(t, PHASE_LIFTOFF_START, PHASE_VEHICLE_END);
  const accel = 0.28 * p * p + 0.72 * p * p * p;
  return 2.5 + MAX_ALTITUDE * accel;
}

export function vehicleScale(t) {
  if (t < PHASE_LIFTOFF_START) return 1;
  const p = seg(t, PHASE_LIFTOFF_START, PHASE_VEHICLE_END);
  if (p < 0.18) {
    return 1 + 0.18 * (p / 0.18);
  }
  const k = (p - 0.18) / 0.82;
  return 1.18 - 0.76 * k * k;
}

export function wingDeployAt(t) {
  const p = seg(t, 0.54, 0.75);
  return p * p * (3 - 2 * p);
}

export function boosterSepAt(t) {
  return seg(t, PHASE_BOOSTER_SEP_START, PHASE_BOOSTER_SEP_END);
}

export function stage2BlendAt(t) {
  return seg(t, PHASE_STAGE2_START, 0.68);
}

export function warpFlashAt(t) {
  if (t < 0.72 || t > 0.96) return 0;
  if (t <= PHASE_WARP_PEAK) {
    const p = (t - 0.72) / (PHASE_WARP_PEAK - 0.72);
    return p * p;
  }
  const q = (t - PHASE_WARP_PEAK) / (0.96 - PHASE_WARP_PEAK);
  return (1 - q) * (1 - q);
}

export function padHeatAt(t) {
  if (t <= 0 || t >= 1) return 0;
  if (t < 0.16) return seg(t, 0, 0.16);
  if (t < 0.50) return 1;
  const cool = seg(t, 0.50, 1);
  return (1 - cool) * (1 - cool);
}

export function phaseInfoAt(t) {
  if (t <= 0) return { index: 0, label: '待命就绪', detail: '四臂机械爪锁紧载荷，电容缓冲满电' };
  if (t < PHASE_IGNITION_END) return { index: 1, label: '阶段 1 · 点火蓄能与机械爪退避', detail: '四角电容电弧汇聚、冷冻液水平泄压、四臂外退' };
  if (t < PHASE_MAXQ_START) return { index: 2, label: '阶段 2 · 重型升空与马赫尾焰', detail: '四向导流槽喷焰、马赫钻石激波节、翻涌发射烟云' };
  if (t < PHASE_STAGE2_START) return { index: 3, label: '阶段 3 · Max-Q 音爆与助推器分离', detail: '跨音速椭圆音爆激波环、双侧挂助推器翻滚剥离' };
  if (t < 0.90) return { index: 4, label: '阶段 4 · 二级等离子点火与入轨星芒', detail: '轨道高能等离子尾焰、太阳翼展开、高空四角星芒跃迁' };
  return { index: 5, label: '阶段 5 · 发射井冷却与机械爪复位', detail: '发射井余热消退、残余蒸汽升腾、四臂合拢待命' };
}

export function orbitColorHex(orbit) {
  switch (orbit) {
    case ORBIT_MEO: return '#5ca8ff';
    case ORBIT_GEO: return '#ffd37f';
    case ORBIT_SSO: return '#c08bff';
    default: return '#6fd8ff';
  }
}

export function payloadAccentHex(satType) {
  return satType === TYPE_ION ? '#ff5a4a' : '#6fd8ff';
}
