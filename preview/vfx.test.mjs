import test from 'node:test';
import assert from 'node:assert/strict';
import {
  DURATION_TICKS,
  MAX_ALTITUDE,
  PHASE_VEHICLE_END,
  PHASE_WARP_PEAK,
  clampRetractAt,
  vehicleAltitude,
  wingDeployAt,
  boosterSepAt,
  stage2BlendAt,
  warpFlashAt,
  padHeatAt,
  phaseInfoAt,
} from './vfx.js';

test('clamp retraction opens during liftoff and resets at completion', () => {
  assert.equal(clampRetractAt(0), 0);
  assert.equal(clampRetractAt(0.5), 1);
  assert.equal(clampRetractAt(1), 0);
  assert.ok(clampRetractAt(0.065) > 0.5);
});

test('vehicle altitude is monotonically increasing and reaches MAX_ALTITUDE', () => {
  let prev = -1;
  for (let i = 0; i <= DURATION_TICKS; i++) {
    const alt = vehicleAltitude(i / DURATION_TICKS);
    assert.ok(Number.isFinite(alt) && alt >= prev);
    prev = alt;
  }
  assert.ok(Math.abs(vehicleAltitude(PHASE_VEHICLE_END) - (2.5 + MAX_ALTITUDE)) < 1e-3);
});

test('booster separation, wing deployment, stage 2 plasma, and warp flash follow schedule', () => {
  assert.equal(boosterSepAt(0.4), 0);
  assert.ok(boosterSepAt(0.6) > 0.4);
  assert.equal(boosterSepAt(0.8), 1);

  assert.equal(wingDeployAt(0.5), 0);
  assert.ok(wingDeployAt(0.645) > 0.4 && wingDeployAt(0.645) < 0.6);
  assert.equal(wingDeployAt(0.8), 1);

  assert.equal(stage2BlendAt(0.55), 0);
  assert.equal(stage2BlendAt(0.7), 1);

  assert.equal(warpFlashAt(0.5), 0);
  assert.ok(Math.abs(warpFlashAt(PHASE_WARP_PEAK) - 1) < 1e-4);
  assert.equal(warpFlashAt(0.99), 0);

  assert.equal(padHeatAt(0), 0);
  assert.equal(padHeatAt(0.3), 1);
  assert.equal(padHeatAt(1), 0);
});

test('phaseInfoAt maps timeline to 5 distinct launch stages', () => {
  assert.equal(phaseInfoAt(0).index, 0);
  assert.equal(phaseInfoAt(0.08).index, 1);
  assert.equal(phaseInfoAt(0.25).index, 2);
  assert.equal(phaseInfoAt(0.48).index, 3);
  assert.equal(phaseInfoAt(0.75).index, 4);
  assert.equal(phaseInfoAt(0.95).index, 5);
});
