import {
  DURATION_TICKS,
  UPLINK_PULSE_TICKS,
  PHASE_MAXQ_START,
  PHASE_BOOSTER_SEP_START,
  PHASE_WARP_PEAK,
  PHASE_VEHICLE_END,
  TYPE_SIGNAL,
  TYPE_ION,
  ORBIT_LEO,
  ORBIT_MEO,
  ORBIT_GEO,
  ORBIT_SSO,
  clamp01,
  norm,
  seg,
  pow2Out,
  pow3Out,
  lerp,
  clampRetractAt,
  vehicleAltitude,
  vehicleScale,
  wingDeployAt,
  boosterSepAt,
  stage2BlendAt,
  warpFlashAt,
  padHeatAt,
  phaseInfoAt,
  orbitColorHex,
  payloadAccentHex,
} from './vfx.js';

const ORBIT_META = {
  [ORBIT_LEO]: 'LEO · 1000 石油',
  [ORBIT_MEO]: 'MEO · 2500 石油',
  [ORBIT_GEO]: 'GEO · 5000 石油',
  [ORBIT_SSO]: 'SSO · 8000 石油',
};

const state = {
  satType: TYPE_SIGNAL,
  orbit: ORBIT_LEO,
  siloMode: 'ready', // 'idle' | 'producing' | 'ready'
  speed: 1,
  paused: false,
  launchAnim: -1,
  uplinkPulse: -1,
  timeTicks: 0,
  prodProgress: 0.42,
  shakeTicks: 0,
  spriteZoom: 2,
  showGrid: false,
};

const canvas = document.getElementById('simCanvas');
const ctx = canvas.getContext('2d');

const scrubber = document.getElementById('timelineScrubber');
const timeReadout = document.getElementById('timeReadout');
const phaseName = document.getElementById('phaseName');
const phaseDesc = document.getElementById('phaseDesc');
const altValue = document.getElementById('altValue');
const clampValue = document.getElementById('clampValue');
const heatValue = document.getElementById('heatValue');
const pauseBtn = document.getElementById('pauseBtn');
const payloadMeta = document.getElementById('payloadMeta');
const orbitMeta = document.getElementById('orbitMeta');
const siloStateMeta = document.getElementById('siloStateMeta');
const speedMeta = document.getElementById('speedMeta');

// Load real mod block sprites
const sprites = {
  console: new Image(),
  launcher: new Image(),
  launcherBase: new Image(),
};
sprites.console.src = '/sprites/blocks/satellite-console.png';
sprites.launcher.src = '/sprites/blocks/satellite-launcher.png';
sprites.launcherBase.src = '/sprites/blocks/satellite-launcher-base.png';

function hexToRgb(hex) {
  const n = parseInt(hex.replace('#', ''), 16);
  return [(n >> 16) & 255, (n >> 8) & 255, n & 255];
}

function rgba(hex, a) {
  const [r, g, b] = hexToRgb(hex);
  return `rgba(${r},${g},${b},${clamp01(a).toFixed(3)})`;
}

function lerpColorHex(hexA, hexB, t) {
  const k = clamp01(t);
  const a = hexToRgb(hexA);
  const b = hexToRgb(hexB);
  const r = Math.round(lerp(a[0], b[0], k));
  const g = Math.round(lerp(a[1], b[1], k));
  const bl = Math.round(lerp(a[2], b[2], k));
  return `#${((1 << 24) + (r << 16) + (g << 8) + bl).toString(16).slice(1)}`;
}

// World-to-canvas coordinate transform:
// 1 Mindustry world pixel = WORLD_SCALE canvas pixels (1 tile = 8 world px = 32 sprite px)
const WORLD_SCALE = 1.15;
// Draw blocks enlarged slightly for clear inspection while keeping vertical 380 world px fully visible!
const BLOCK_DRAW_PX = 96; // 1:1 sprite size = 24 world px * 4? Let's keep cohesive scale:
// In Mindustry: 3x3 block = 24 world px = 96 sprite px -> 1 world px = 4 sprite px!
// In our preview canvas (960 x 540), let's place blocks at crisp 1.15x visual scale:
// 1 world px = 1.25 canvas px for high altitude (380 * 1.15 = 437px fits cleanly inside 540px!),
// and draw the 3x3 blocks at 96x96 px (4x world ratio for block clarity, matching Mindustry zoom!).
// To align clamps & silo details with the 96x96 drawn block, block-local coordinates use BLOCK_WORLD_RATIO = 4.0!
const BLOCK_WORLD_RATIO = 4.0;
const ALT_WORLD_RATIO = 1.12;

function getBlockPositions(w, h) {
  const baseY = h - 86;
  return {
    consoleX: Math.round(w * 0.28),
    consoleY: baseY,
    launcherX: Math.round(w * 0.62),
    launcherY: baseY,
  };
}

function drawTri(x, y, width, length, angleDeg, fillStyle) {
  // Mindustry Drawf.tri: base at (x,y), tip at angleDeg (0=right, 90=up on screen -> -y in canvas!)
  const rad = (-angleDeg * Math.PI) / 180;
  const tx = x + Math.cos(rad) * length;
  const ty = y + Math.sin(rad) * length;
  const px = -Math.sin(rad) * (width * 0.5);
  const py = Math.cos(rad) * (width * 0.5);
  ctx.fillStyle = fillStyle;
  ctx.beginPath();
  ctx.moveTo(x + px, y + py);
  ctx.lineTo(x - px, y - py);
  ctx.lineTo(tx, ty);
  ctx.closePath();
  ctx.fill();
}

function drawCircle(x, y, r, fillStyle) {
  if (r <= 0.1) return;
  ctx.fillStyle = fillStyle;
  ctx.beginPath();
  ctx.arc(x, y, r, 0, Math.PI * 2);
  ctx.fill();
}

function strokeCircle(x, y, r, strokeStyle, lineWidth) {
  if (r <= 0.1) return;
  ctx.strokeStyle = strokeStyle;
  ctx.lineWidth = lineWidth;
  ctx.beginPath();
  ctx.arc(x, y, r, 0, Math.PI * 2);
  ctx.stroke();
}

function strokeEllipse(x, y, rx, ry, strokeStyle, lineWidth) {
  if (rx <= 0.1 || ry <= 0.1) return;
  ctx.strokeStyle = strokeStyle;
  ctx.lineWidth = lineWidth;
  ctx.beginPath();
  ctx.ellipse(x, y, rx, ry, 0, 0, Math.PI * 2);
  ctx.stroke();
}

function fillQuad(x1, y1, x2, y2, x3, y3, x4, y4, fillStyle) {
  ctx.fillStyle = fillStyle;
  ctx.beginPath();
  ctx.moveTo(x1, y1);
  ctx.lineTo(x2, y2);
  ctx.lineTo(x3, y3);
  ctx.lineTo(x4, y4);
  ctx.closePath();
  ctx.fill();
}

function drawRotatedRect(x, y, w, h, rotDeg, fillStyle) {
  ctx.save();
  ctx.translate(x, y);
  ctx.rotate((-rotDeg * Math.PI) / 180);
  ctx.fillStyle = fillStyle;
  ctx.fillRect(-w / 2, -h / 2, w, h);
  ctx.restore();
}

function drawArcLightning(x1, y1, x2, y2, colorHex, alpha, seed) {
  const segs = 4;
  const dx = x2 - x1;
  const dy = y2 - y1;
  const len = Math.hypot(dx, dy);
  if (len < 0.01) return;
  const nx = -dy / len;
  const ny = dx / len;

  const pts = [{ x: x1, y: y1 }];
  for (let i = 1; i <= segs; i++) {
    const f = i / segs;
    const off = i === segs ? 0 : Math.sin(seed * 2.17 + i * 3.91) * 7.5;
    pts.push({ x: x1 + dx * f + nx * off, y: y1 + dy * f + ny * off });
  }

  ctx.beginPath();
  ctx.moveTo(pts[0].x, pts[0].y);
  for (let i = 1; i < pts.length; i++) ctx.lineTo(pts[i].x, pts[i].y);
  ctx.strokeStyle = rgba(colorHex, alpha * 0.55);
  ctx.lineWidth = 4.2;
  ctx.stroke();

  ctx.strokeStyle = rgba('#ffffff', alpha * 0.88);
  ctx.lineWidth = 1.8;
  ctx.stroke();
}

function drawSerpuloBackground(w, h) {
  ctx.fillStyle = '#1d2029';
  ctx.fillRect(0, 0, w, h);

  // Subtle Serpulo tile grid (32px = 1 Mindustry tile at 1:1 sprite scale)
  const tile = 32;
  for (let y = 0; y < h; y += tile) {
    for (let x = 0; x < w; x += tile) {
      const parity = ((x / tile) + (y / tile)) % 2 === 0;
      ctx.fillStyle = parity ? '#232732' : '#1f232d';
      ctx.fillRect(x, y, tile, tile);
    }
  }

  // Subtle upper sky atmosphere fade toward deep orbital space at top of viewport
  const grad = ctx.createLinearGradient(0, 0, 0, h * 0.65);
  grad.addColorStop(0, 'rgba(7, 11, 20, 0.88)');
  grad.addColorStop(0.55, 'rgba(11, 16, 28, 0.35)');
  grad.addColorStop(1, 'rgba(11, 16, 28, 0)');
  ctx.fillStyle = grad;
  ctx.fillRect(0, 0, w, h * 0.65);

  // Subtle altitude calibration ticks along right margin
  ctx.fillStyle = 'rgba(148, 163, 184, 0.25)';
  ctx.font = '11px "IBM Plex Mono", monospace';
  ctx.textAlign = 'right';
  const { launcherY } = getBlockPositions(w, h);
  for (const alt of [100, 200, 300, 380]) {
    const yy = launcherY - alt * ALT_WORLD_RATIO;
    if (yy < 18) continue;
    ctx.strokeStyle = 'rgba(148, 163, 184, 0.08)';
    ctx.lineWidth = 1;
    ctx.beginPath();
    ctx.moveTo(0, yy);
    ctx.lineTo(w - 58, yy);
    ctx.stroke();
    ctx.fillText(`${alt}px`, w - 12, yy + 4);
  }
}

function drawSignalLink(cx, cy, lx, ly, pulseActive) {
  ctx.save();
  ctx.setLineDash([6, 6]);
  ctx.lineDashOffset = -state.timeTicks * 0.45;
  ctx.strokeStyle = pulseActive ? 'rgba(111, 216, 255, 0.65)' : 'rgba(111, 216, 255, 0.22)';
  ctx.lineWidth = pulseActive ? 2 : 1.25;
  ctx.beginPath();
  ctx.moveTo(cx + 50, cy);
  ctx.lineTo(lx - 50, ly);
  ctx.stroke();
  ctx.restore();
}

function drawSeatedSatellite(x, y, satType, alpha, holoMix) {
  const s = BLOCK_WORLD_RATIO;
  const isIon = satType === TYPE_ION;
  ctx.save();
  ctx.globalAlpha = clamp01(alpha);

  // Folded solar pods
  ctx.fillStyle = isIon ? '#4a4e5e' : '#4b76c9';
  ctx.fillRect(x - 3.1 * s - 1.05 * s, y - 1.6 * s, 2.1 * s, 3.2 * s);
  ctx.fillRect(x + 3.1 * s - 1.05 * s, y - 1.6 * s, 2.1 * s, 3.2 * s);

  ctx.fillStyle = isIon ? '#ffb35c' : '#8bb8ff';
  for (const side of [-1, 1]) {
    const sx = x + side * 3.1 * s;
    ctx.fillRect(sx - 0.75 * s, y - 1.1 * s, 1.5 * s, 0.55 * s);
    ctx.fillRect(sx - 0.75 * s, y + 0.55 * s, 1.5 * s, 0.55 * s);
  }

  drawCircle(x, y, 2.65 * s, '#4a4e5e');
  drawCircle(x, y, 2.2 * s, isIon ? '#8e94a6' : '#c9cfde');
  strokeCircle(x, y, 1.5 * s, isIon ? '#ff5a4a' : '#d99a6c', 0.55 * s);

  const core = isIon ? '#ff5a4a' : '#6fd8ff';
  drawCircle(x, y, 1.1 * s, core);
  drawCircle(x - 0.2 * s, y - 0.2 * s, 0.5 * s, isIon ? '#ffb35c' : '#d8f8ff');

  if (holoMix > 0.05) {
    ctx.globalCompositeOperation = 'lighter';
    strokeCircle(x, y, 2.9 * s, rgba(core, holoMix * 0.45), 0.7 * s);
  }
  ctx.restore();
}

function drawGantryClamps(x, y, retract, lockGlow, accentHex) {
  const s = BLOCK_WORLD_RATIO;
  const outerR = 5.4 * s;
  const innerR = lerp(2.45, 4.95, retract) * s;

  for (let i = 0; i < 4; i++) {
    const ang = ((45 + i * 90) * Math.PI) / 180;
    const ox = x + Math.cos(ang) * outerR;
    const oy = y - Math.sin(ang) * outerR;
    const ix = x + Math.cos(ang) * innerR;
    const iy = y - Math.sin(ang) * innerR;

    ctx.lineCap = 'round';
    ctx.strokeStyle = '#4a4e5e';
    ctx.lineWidth = 1.55 * s;
    ctx.beginPath();
    ctx.moveTo(ox, oy);
    ctx.lineTo(ix, iy);
    ctx.stroke();

    ctx.strokeStyle = i === 1 ? '#c9cfde' : '#8e94a6';
    ctx.lineWidth = 0.85 * s;
    ctx.beginPath();
    ctx.moveTo(ox, oy);
    ctx.lineTo(ix, iy);
    ctx.stroke();

    drawCircle(ix, iy, 0.55 * s, '#ffd37f');

    if (lockGlow > 0.05) {
      ctx.save();
      ctx.globalCompositeOperation = 'lighter';
      drawCircle(ix, iy, (0.8 + lockGlow * 1.1) * s, rgba(accentHex, lockGlow * 0.75));
      ctx.restore();
    }
  }
}

function drawConsoleBlock(cx, cy) {
  // Drop shadow like vanilla Mindustry
  ctx.fillStyle = 'rgba(0, 0, 0, 0.38)';
  ctx.fillRect(cx - 46, cy - 42, 96, 96);

  ctx.imageSmoothingEnabled = false;
  if (sprites.console.complete && sprites.console.naturalWidth > 0) {
    ctx.drawImage(sprites.console, cx - 48, cy - 48, 96, 96);
  }

  // Live radar sweep + ready/producing glow + uplink pulse (exact sprite pixel alignment!)
  const scrX = cx;
  const scrY = cy - 13; // sprite y=35 -> 48-35 = +13px up
  const antX = cx;
  const antY = cy - 41; // sprite y=7 -> 48-7 = +41px up
  const btnX = cx + 18; // sprite x=66 -> +18px right
  const btnY = cy + 21; // sprite y=69 -> +21px down

  ctx.save();
  ctx.globalCompositeOperation = 'lighter';
  const sweepDeg = -(state.timeTicks * 2.1) % 360;
  const rad = (-sweepDeg * Math.PI) / 180;
  ctx.strokeStyle = rgba('#6fd8ff', 0.55);
  ctx.lineWidth = 2.2;
  ctx.beginPath();
  ctx.moveTo(scrX, scrY);
  ctx.lineTo(scrX + Math.cos(rad) * 13.5, scrY + Math.sin(rad) * 13.5);
  ctx.stroke();

  for (let k = 1; k <= 3; k++) {
    const tr = (-(sweepDeg + k * 9) * Math.PI) / 180;
    ctx.strokeStyle = rgba('#6fd8ff', 0.3 - k * 0.075);
    ctx.beginPath();
    ctx.moveTo(scrX, scrY);
    ctx.lineTo(scrX + Math.cos(tr) * 12.5, scrY + Math.sin(tr) * 12.5);
    ctx.stroke();
  }

  const pulse = Math.abs(Math.sin(state.timeTicks / 16));
  drawCircle(scrX, scrY, 3.6 + pulse * 1.1, rgba('#d8f8ff', 0.35 + 0.35 * pulse));
  ctx.fillStyle = rgba('#6fd8ff', 0.32 + 0.3 * pulse);
  ctx.fillRect(antX - 5.5, antY - 1.8, 11, 3.6);

  if (state.siloMode === 'ready' && state.launchAnim < 0) {
    const rp = Math.abs(Math.sin(state.timeTicks / 10));
    ctx.fillStyle = rgba('#ffd37f', 0.25 + 0.32 * rp);
    ctx.fillRect(btnX - 11, btnY - 4.5, 22, 9);
    drawCircle(cx - 0.5, cy + 24, 2.4, rgba('#66e38f', 0.65 + 0.35 * rp));
  } else if (state.siloMode === 'producing' && state.launchAnim < 0) {
    const pp = Math.abs(Math.sin(state.timeTicks / 14));
    ctx.fillStyle = rgba('#6fd8ff', 0.2 + 0.26 * pp);
    ctx.fillRect(btnX - 11, btnY - 4.5, 22, 9);
  }

  // Uplink wave pulse during launch
  if (state.uplinkPulse >= 0 && state.uplinkPulse < UPLINK_PULSE_TICKS) {
    const p = state.uplinkPulse / UPLINK_PULSE_TICKS;
    for (let w = 0; w < 3; w++) {
      const wp = seg(p, w * 0.14, 1 - (2 - w) * 0.1);
      if (wp <= 0 || wp >= 1) continue;
      const fade = 1 - wp;
      strokeCircle(antX, antY, 6 + pow2Out(wp) * 78, rgba(w === 0 ? '#d8f8ff' : '#6fd8ff', 0.85 * fade), 1.4 + 3.2 * fade);
    }
    if (p < 0.45) {
      const bf = 1 - p / 0.45;
      fillQuad(
        antX - 3.5 * bf, antY,
        antX + 3.5 * bf, antY,
        antX + 0.8 * bf, antY - 220,
        antX - 0.8 * bf, antY - 220,
        rgba('#6fd8ff', 0.68 * bf)
      );
    }
  }
  ctx.restore();
}

function drawLauncherBlock(lx, ly) {
  // Drop shadow
  ctx.fillStyle = 'rgba(0, 0, 0, 0.38)';
  ctx.fillRect(lx - 46, ly - 42, 96, 96);

  ctx.imageSmoothingEnabled = false;
  if (sprites.launcherBase.complete && sprites.launcherBase.naturalWidth > 0) {
    ctx.drawImage(sprites.launcherBase, lx - 48, ly - 48, 96, 96);
  }

  const launching = state.launchAnim >= 0;
  const t = launching ? norm(state.launchAnim) : 0;
  const retract = launching ? clampRetractAt(t) : 0;
  const accentHex = payloadAccentHex(state.satType);
  const s = BLOCK_WORLD_RATIO;

  // Capacitor charge coils glow
  const batFrac = launching ? clamp01(1 - t * 3.5) : (state.siloMode === 'idle' ? 0.45 : 1);
  if (batFrac > 0.02) {
    const pulse = batFrac >= 0.99 ? 0.72 + 0.28 * Math.abs(Math.sin(state.timeTicks / 8)) : 0.65;
    ctx.save();
    ctx.globalCompositeOperation = 'lighter';
    for (const side of [-1, 1]) {
      const cx = lx + side * 10.2 * s;
      for (let i = 0; i < 3; i++) {
        const lit = clamp01((batFrac - i / 3) * 3);
        if (lit <= 0.01) continue;
        const cy = ly + (1 - i) * 2.5 * s;
        ctx.fillStyle = rgba(batFrac >= (i + 1) / 3 ? '#ffd37f' : '#d99a6c', 0.4 * lit * pulse);
        ctx.fillRect(cx - 1.1 * s, cy - 0.7 * s, 2.2 * s, 1.4 * s);
      }
    }
    ctx.restore();
  }

  if (!launching) {
    if (state.siloMode === 'ready') {
      drawSeatedSatellite(lx, ly, state.satType, 1, 0);
      const bp = Math.abs(Math.sin(state.timeTicks / 14));
      ctx.save();
      ctx.globalCompositeOperation = 'lighter';
      strokeCircle(lx, ly, (4.4 + bp * 0.6) * s, rgba(accentHex, 0.24 + 0.24 * bp), 0.8 * s);
      for (let a = 0; a < 4; a++) {
        const ang = ((45 + a * 90) * Math.PI) / 180;
        drawCircle(lx + Math.cos(ang) * 6.3 * s, ly - Math.sin(ang) * 6.3 * s, 0.7 * s, rgba('#66e38f', 0.45 + 0.45 * bp));
      }
      ctx.restore();
    } else if (state.siloMode === 'producing') {
      const pf = state.prodProgress;
      drawSeatedSatellite(lx, ly, state.satType, 0.25 + 0.75 * pf, 1 - pf);
      ctx.save();
      ctx.globalCompositeOperation = 'lighter';
      const scanAng = (state.timeTicks * 2.6 * Math.PI) / 180;
      const tx = lx + Math.cos(scanAng) * 2.6 * (1 - 0.4 * pf) * s;
      const ty = ly - Math.sin(scanAng) * 2.6 * (1 - 0.4 * pf) * s;
      ctx.strokeStyle = rgba(accentHex, 0.4);
      ctx.lineWidth = 0.85 * s;
      for (let a = 0; a < 4; a++) {
        const ang = ((45 + a * 90) * Math.PI) / 180;
        ctx.beginPath();
        ctx.moveTo(lx + Math.cos(ang) * 5.4 * s, ly - Math.sin(ang) * 5.4 * s);
        ctx.lineTo(tx, ty);
        ctx.stroke();
      }
      drawCircle(tx, ty, (1 + 0.45 * Math.abs(Math.sin(state.timeTicks / 3))) * s, rgba('#ffffff', 0.75));
      ctx.strokeStyle = rgba(accentHex, 0.6);
      ctx.lineWidth = 0.9 * s;
      ctx.beginPath();
      ctx.arc(lx, ly, 5.2 * s, -Math.PI / 2, -Math.PI / 2 + Math.PI * 2 * pf);
      ctx.stroke();
      ctx.restore();
    } else {
      const idle = Math.abs(Math.sin(state.timeTicks / 26));
      ctx.save();
      ctx.globalCompositeOperation = 'lighter';
      strokeCircle(lx, ly, (1.3 + idle * 0.4) * s, rgba('#6fd8ff', 0.14 + 0.12 * idle), 0.6 * s);
      ctx.restore();
    }
  }

  drawGantryClamps(lx, ly, retract, launching && t < 0.22 ? 1 - t / 0.22 : 0, accentHex);
}

function drawLaunchVehicle(x, y, s, alpha, satType, boostersAttached, wingDeploy) {
  const isIon = satType === TYPE_ION;
  const accent = payloadAccentHex(satType);
  const k = s * 2.25;

  ctx.save();
  ctx.globalAlpha = clamp01(alpha);

  // Solar wings unfolding
  if (wingDeploy > 0.02) {
    const span = (2.6 + 6.8 * wingDeploy) * k;
    const wingW = (1.6 + 4.8 * wingDeploy) * k;
    const wingH = 2.6 * k;
    ctx.fillStyle = '#4a4e5e';
    ctx.fillRect(x - span - 0.6 * k, y - 0.4 * k - 0.35 * k, span * 2 + 1.2 * k, 0.7 * k);
    for (const side of [-1, 1]) {
      const wx = x + side * (2.6 * k + wingW * 0.5);
      ctx.fillStyle = isIon ? '#4a4e5e' : '#4b76c9';
      ctx.fillRect(wx - wingW / 2, y - 0.4 * k - wingH / 2, wingW, wingH);
      ctx.fillStyle = isIon ? '#ffb35c' : '#8bb8ff';
      ctx.fillRect(wx - wingW * 0.39, y - 0.4 * k - wingH * 0.16, wingW * 0.78, wingH * 0.32);
    }
  }

  // Side boosters
  if (boostersAttached) {
    for (const side of [-1, 1]) {
      const bx = x + side * 3.1 * k;
      ctx.fillStyle = '#8e94a6';
      ctx.fillRect(bx - 0.85 * k, y + 1.2 * k - 2.7 * k, 1.7 * k, 5.4 * k);
      drawTri(bx, y - 1.5 * k, 1.7 * k, 2.2 * k, 90, '#d99a6c');
      ctx.fillStyle = '#4a4e5e';
      ctx.fillRect(bx - 0.95 * k, y + 3.9 * k - 0.4 * k, 1.9 * k, 0.8 * k);
    }
  }

  // Main fuselage
  ctx.fillStyle = '#4a4e5e';
  ctx.fillRect(x - 2.2 * k, y + 0.4 * k - 3.8 * k, 4.4 * k, 7.6 * k);
  ctx.fillStyle = '#c9cfde';
  ctx.fillRect(x - 1.7 * k, y + 0.2 * k - 3.5 * k, 3.4 * k, 7.0 * k);
  ctx.fillStyle = isIon ? '#ff5a4a' : '#d99a6c';
  ctx.fillRect(x - 1.9 * k, y + 1.5 * k - 0.55 * k, 3.8 * k, 1.1 * k);
  drawTri(x, y - 3.3 * k, 3.6 * k, 4.6 * k, 90, '#c9cfde');

  ctx.globalCompositeOperation = 'lighter';
  ctx.fillStyle = rgba(accent, 0.9);
  ctx.fillRect(x - 0.8 * k, y - 1.2 * k - 1.2 * k, 1.6 * k, 2.4 * k);
  drawCircle(x, y - 2.0 * k, 0.75 * k, rgba('#ffffff', 0.82));
  ctx.restore();
}

function drawLaunchSequence(x, y, animTicks, satType, orbit) {
  const t = norm(animTicks);
  if (t >= 1) return;

  const satCol = payloadAccentHex(satType);
  const orbCol = orbitColorHex(orbit);
  const alt = vehicleAltitude(t) * ALT_WORLD_RATIO;
  const heat = padHeatAt(t);
  const bs = BLOCK_WORLD_RATIO;

  // A1. Silo pit thermal afterglow
  if (heat > 0.01) {
    ctx.save();
    ctx.globalCompositeOperation = 'lighter';
    const heatCol = lerpColorHex('#ff6b2b', '#ffb35c', clamp01(heat * 1.2));
    drawCircle(x, y, (4.8 + 1.4 * heat) * bs, rgba(heatCol, 0.62 * heat));
    drawCircle(x, y, (2.5 + 1.2 * heat) * bs, rgba('#fff4d4', 0.82 * heat * heat));
    ctx.restore();
  }

  // A2. Phase 1: Capacitor lightning arcs & cryo venting mist
  if (t < 0.22) {
    const p1 = seg(t, 0, 0.16);
    const fade1 = 1 - seg(t, 0.13, 0.22);
    ctx.save();
    ctx.globalCompositeOperation = 'lighter';
    for (let c = 0; c < 4; c++) {
      const ang = ((45 + c * 90) * Math.PI) / 180;
      const sx = x + Math.cos(ang) * 9.2 * bs;
      const sy = y - Math.sin(ang) * 9.2 * bs;
      drawArcLightning(sx, sy, x, y, satCol, 0.85 * fade1, c * 17 + Math.floor(animTicks * 0.7));
    }
    if (p1 < 1) {
      strokeCircle(x, y, lerp(58, 12, pow2Out(p1)), rgba(satCol, 0.75 * p1), 1.4 + 2.8 * p1);
    }
    ctx.restore();

    const ventP = seg(t, 0.01, 0.2);
    const ventA = ventP < 0.25 ? ventP / 0.25 : 1 - (ventP - 0.25) / 0.75;
    for (let d = 0; d < 4; d++) {
      const ang = (d * 90 * Math.PI) / 180;
      for (let k = 0; k < 3; k++) {
        const dist = 26 + ventP * (36 + k * 14);
        const sway = Math.sin(animTicks * 0.25 + d * 2 + k) * 4.2;
        const vx = x + Math.cos(ang) * dist - Math.sin(ang) * sway;
        const vy = y - Math.sin(ang) * dist - Math.cos(ang) * sway;
        drawCircle(vx, vy, 5 + ventP * (9 + k * 2.5), rgba('#b5f0ff', 0.34 * ventA * (1 - k * 0.22)));
      }
    }
  }

  // A3. Phase 2: 4-way blast-deflector flame jets
  if (t > 0.12 && t < 0.56) {
    const jIn = seg(t, 0.12, 0.18);
    const jOut = 1 - seg(t, 0.36, 0.56);
    const jet = jIn * jOut;
    ctx.save();
    ctx.globalCompositeOperation = 'lighter';
    for (let d = 0; d < 4; d++) {
      const deg = d * 90;
      const rad = (-deg * Math.PI) / 180;
      const flicker = 0.85 + 0.15 * Math.sin(animTicks * 0.9 + d * 1.7);
      const len = (26 + 44 * jet) * flicker;
      const bx = x + Math.cos(rad) * 24;
      const by = y + Math.sin(rad) * 24;
      drawTri(bx, by, 14 * jet, len, deg, rgba('#ff6b2b', 0.65 * jet));
      drawTri(bx, by, 6.5 * jet, len * 0.62, deg, rgba('#fff4d4', 0.82 * jet));
    }
    ctx.restore();
  }

  // B1. Ignition flash + dual shockwave rings
  if (t > 0.12 && t < 0.44) {
    const sp = seg(t, 0.12, 0.44);
    const spOut = 1 - sp;
    ctx.save();
    ctx.globalCompositeOperation = 'lighter';
    if (sp < 0.35) {
      const fl = 1 - sp / 0.35;
      drawCircle(x, y, 12 + (1 - fl) * 48, rgba('#ffffff', 0.88 * fl * fl));
      drawTri(x, y, 8 * fl, 86 * fl, 0, rgba('#fff4d4', 0.65 * fl));
      drawTri(x, y, 8 * fl, 86 * fl, 180, rgba('#fff4d4', 0.65 * fl));
      drawTri(x, y, 6 * fl, 64 * fl, 90, rgba('#fff4d4', 0.65 * fl));
      drawTri(x, y, 6 * fl, 64 * fl, 270, rgba('#fff4d4', 0.65 * fl));
    }
    strokeCircle(x, y, 18 + pow3Out(sp) * 140, rgba('#ffb35c', 0.82 * spOut), 1.4 + 5.2 * spOut);
    strokeCircle(x, y, 24 + pow2Out(sp) * 185, rgba(orbCol, 0.65 * spOut), 1.0 + 3.0 * spOut);
    ctx.restore();
  }

  // B2. Rolling volumetric smoke clouds (18 seeded puffs)
  if (t > 0.13 && t < 0.86) {
    const sm = seg(t, 0.13, 0.86);
    for (let i = 0; i < 18; i++) {
      const ang = ((i * 20 + Math.sin(i * 3.1) * 8) * Math.PI) / 180;
      const phase = (i % 3) * 0.06;
      const lp = seg(sm, phase, 1);
      if (lp <= 0) continue;
      const dist = 16 + pow2Out(lp) * (46 + (i % 4) * 20);
      const sx = x + Math.cos(ang) * dist;
      const sy = y - Math.sin(ang) * dist * 0.75 - lp * 14;
      const rad = (7 + (i % 3) * 3) + pow2Out(lp) * 19;
      const alpha = (lp < 0.15 ? lp / 0.15 : 1 - (lp - 0.15) / 0.85);
      const warm = clamp01((1 - lp * 1.45) * heat);
      const smokeCol = lerpColorHex('#8d92a0', '#d89d76', warm);
      drawCircle(sx, sy, rad, rgba(smokeCol, 0.38 * alpha));
    }
  }

  // B3. Phase 5 residual steam wisps
  if (t > 0.65) {
    const cp = seg(t, 0.65, 1);
    const ca = cp < 0.2 ? cp / 0.2 : 1 - (cp - 0.2) / 0.8;
    for (let d = 0; d < 8; d++) {
      const ang = (d * 45 * Math.PI) / 180;
      const sx = x + Math.cos(ang) * 22 + Math.sin(animTicks * 0.08 + d) * 6;
      const sy = y - Math.sin(ang) * 22 - cp * (28 + (d % 3) * 10);
      drawCircle(sx, sy, 4 + cp * 10, rgba('#ffffff', 0.2 * ca));
    }
  }

  // C. Vehicle & high-altitude effects
  const vy = y - alt;
  const scale = vehicleScale(t);
  const jitterAmp = t > 0.13 && t < 0.4 ? (1 - seg(t, 0.13, 0.4)) * 2.0 : 0;
  const vx = x + Math.sin(animTicks * 2.7) * jitterAmp;

  // C1. Vertical Mach-diamond plume & spiraling sparks
  if (t > 0.13 && t < PHASE_VEHICLE_END) {
    const pAsc = seg(t, 0.13, PHASE_VEHICLE_END);
    const stage2 = stage2BlendAt(t);
    const fadeOut = 1 - seg(t, 0.74, PHASE_VEHICLE_END);

    const tailBaseY = y - Math.max(0, alt - lerp(145, 220, stage2));
    const nozzleY = vy + 9 * scale;
    const plumeLen = Math.max(8, tailBaseY - nozzleY);
    const halfW = lerp(13, 5.2, pAsc) * (1 + 0.08 * Math.sin(animTicks * 1.4));
    const outerCol = lerpColorHex('#ff6b2b', satCol, stage2);

    ctx.save();
    ctx.globalCompositeOperation = 'lighter';
    fillQuad(
      vx - halfW * 1.5, tailBaseY,
      vx + halfW * 1.5, tailBaseY,
      vx + halfW * 0.72, nozzleY,
      vx - halfW * 0.72, nozzleY,
      rgba(outerCol, 0.26 * fadeOut)
    );
    fillQuad(
      vx - halfW * 0.56, tailBaseY,
      vx + halfW * 0.56, tailBaseY,
      vx + halfW * 0.36, nozzleY,
      vx - halfW * 0.36, nozzleY,
      rgba(stage2 > 0.5 ? satCol : '#ffb35c', 0.72 * fadeOut)
    );
    fillQuad(
      vx - halfW * 0.18, tailBaseY - plumeLen * 0.14,
      vx + halfW * 0.18, tailBaseY - plumeLen * 0.14,
      vx + halfW * 0.16, nozzleY,
      vx - halfW * 0.16, nozzleY,
      rgba(stage2 > 0.5 ? '#d8f8ff' : '#fff4d4', 0.88 * fadeOut)
    );

    // 5 pulsating Mach shock diamonds
    for (let d = 0; d < 5; d++) {
      const frac = (d + 0.5) / 5;
      const dy = nozzleY + frac * Math.min(plumeLen * 0.75, 92 * scale);
      if (dy > y) continue;
      const pulse = 0.82 + 0.18 * Math.sin(animTicks * 1.8 - d * 1.1);
      const dw = (5.4 - d * 0.72) * scale * pulse;
      const dh = (9.5 - d * 1.1) * scale * pulse;
      const col = rgba(stage2 > 0.5 ? '#d8f8ff' : '#ffffff', (0.85 - d * 0.14) * fadeOut);
      drawTri(vx, dy, dw, dh, 90, col);
      drawTri(vx, dy, dw, dh, 270, col);
    }

    // 26 deterministic spiraling hot embers
    for (let i = 0; i < 26; i++) {
      const pt = (pAsc * 2.4 + i * 0.193) % 1;
      const py = lerp(Math.min(y, tailBaseY), nozzleY, pt);
      const swirl = (3.8 + (1 - pt) * 15) * (1 - 0.4 * stage2);
      const px = vx + Math.sin((pt * 8.5 + i * 1.73) * Math.PI) * swirl;
      const pr = (1.3 + (1 - pt) * 3.6) * fadeOut;
      const pa = (pt < 0.12 ? pt / 0.12 : 1) * (1 - pt) * fadeOut;
      const sparkHex = i % 4 === 0 ? '#ffffff' : (stage2 > 0.45 ? satCol : (i % 2 === 0 ? '#ffd37f' : '#ff6b2b'));
      drawCircle(px, py, pr, rgba(sparkHex, pa * 0.88));
    }
    ctx.restore();
  }

  // C2. Phase 3: Max-Q transonic vapor cone & elliptical shockwave ring
  if (t > PHASE_MAXQ_START && t < 0.62) {
    const mq = seg(t, PHASE_MAXQ_START, 0.62);
    const mqOut = 1 - mq;
    const ringY = y - vehicleAltitude(PHASE_MAXQ_START) * ALT_WORLD_RATIO - mq * 28;
    const rx = 18 + pow3Out(mq) * 86;
    const ry = rx * 0.34;
    ctx.save();
    ctx.globalCompositeOperation = 'lighter';
    strokeEllipse(x, ringY, rx, ry, rgba('#d8f8ff', 0.88 * mqOut), 1.4 + 3.6 * mqOut);
    strokeEllipse(x, ringY + 5, rx * 1.28, ry * 1.28, rgba(satCol, 0.58 * mqOut), 1.0 + 2.2 * mqOut);
    if (mq < 0.45) {
      const cf = 1 - mq / 0.45;
      drawTri(vx, vy - 7 * scale, 36 * scale * (1 - cf * 0.4), 30 * scale, 270, rgba('#ffffff', 0.52 * cf));
    }
    ctx.restore();
  }

  // C3. Phase 3: Twin side booster separation
  const sep = boosterSepAt(t);
  if (sep > 0.001 && sep < 0.999) {
    const sepY0 = y - vehicleAltitude(PHASE_BOOSTER_SEP_START) * ALT_WORLD_RATIO;
    const fade = 1 - seg(sep, 0.6, 1);
    for (const side of [-1, 1]) {
      const bx = x + side * (10 + pow2Out(sep) * 64);
      const by = sepY0 - sep * 42 + sep * sep * 72;
      const rot = side * (-14 - sep * 135);
      for (let k = 1; k <= 4; k++) {
        const kp = Math.max(0, sep - k * 0.045);
        const tx = x + side * (10 + pow2Out(kp) * 64);
        const ty = sepY0 - kp * 42 + kp * kp * 72;
        drawCircle(tx, ty, 3 + k * 1.5, rgba('#8d92a0', 0.32 * fade * (1 - k * 0.18)));
      }
      drawRotatedRect(bx, by, 4.2, 12, rot, rgba('#c9cfde', fade));
      drawRotatedRect(bx, by, 4.2, 3.2, rot, rgba('#d99a6c', fade));
      if (sep < 0.35) {
        const pf = 1 - sep / 0.35;
        ctx.save();
        ctx.globalCompositeOperation = 'lighter';
        drawCircle(bx - side * 2.5, by - 3.2, 3.6 * pf, rgba('#ffb35c', 0.88 * pf));
        ctx.restore();
      }
    }
  }

  // C4. Rising launch vehicle
  if (t > 0.02 && t < PHASE_VEHICLE_END) {
    const alpha = (t < 0.06 ? seg(t, 0.02, 0.06) : 1) * (1 - seg(t, 0.78, PHASE_VEHICLE_END));
    const boostersAttached = t < PHASE_BOOSTER_SEP_START;
    const wingDeploy = wingDeployAt(t);
    drawLaunchVehicle(vx, vy, scale, alpha, satType, boostersAttached, wingDeploy);
  }

  // C5. Phase 4: Stratospheric 4-point warp star flare & orbital insertion ring
  const warp = warpFlashAt(t);
  if (warp > 0.005) {
    const wy = y - vehicleAltitude(PHASE_WARP_PEAK) * ALT_WORLD_RATIO;
    const wp = seg(t, 0.72, 0.96);
    ctx.save();
    ctx.globalCompositeOperation = 'lighter';
    drawCircle(x, wy, 7 + warp * 18, rgba('#ffffff', 0.95 * warp));
    drawTri(x, wy, 9.5 * warp, 118 * warp, 0, rgba(orbCol, 0.9 * warp));
    drawTri(x, wy, 9.5 * warp, 118 * warp, 180, rgba(orbCol, 0.9 * warp));
    drawTri(x, wy, 7.5 * warp, 92 * warp, 90, rgba(orbCol, 0.9 * warp));
    drawTri(x, wy, 7.5 * warp, 92 * warp, 270, rgba(orbCol, 0.9 * warp));
    for (let a = 0; a < 4; a++) {
      drawTri(x, wy, 4.2 * warp, 52 * warp, 45 + a * 90, rgba('#ffffff', 0.78 * warp));
    }
    const ringFade = 1 - wp;
    strokeCircle(x, wy, 12 + pow3Out(wp) * 96, rgba(orbCol, 0.85 * ringFade), 1.4 + 4.4 * ringFade);
    const rx = 20 + pow2Out(wp) * 138;
    strokeEllipse(x, wy, rx, rx * 0.36, rgba(satCol, 0.65 * ringFade), 1.0 + 2.4 * ringFade);
    ctx.restore();
  }
}

function updateTelemetryUI() {
  const anim = state.launchAnim >= 0 ? state.launchAnim : 0;
  const t = state.launchAnim >= 0 ? norm(anim) : 0;
  const info = phaseInfoAt(t);

  document.body.dataset.state = state.launchAnim >= 0 ? `launching-phase-${info.index}` : state.siloMode;
  phaseName.textContent = info.label;
  phaseDesc.textContent = info.detail;
  timeReadout.textContent = `T+${(anim / 60).toFixed(2)} s / 3.50 s`;
  scrubber.value = String(Math.round(anim));

  altValue.textContent = `${vehicleAltitude(t).toFixed(1)} px`;
  clampValue.textContent = `${Math.round(clampRetractAt(t) * 100)}%`;
  heatValue.textContent = `${Math.round(padHeatAt(t) * 100)}%`;

  document.querySelectorAll('.timeline-row').forEach((row) => {
    row.classList.toggle('active-row', Number(row.dataset.rowStage) === info.index);
  });
  document.querySelectorAll('.jump-btn').forEach((btn) => {
    const jt = Number(btn.dataset.jump) / DURATION_TICKS;
    btn.setAttribute('aria-current', phaseInfoAt(jt).index === info.index ? 'step' : 'false');
  });
}

function renderFrame() {
  const rect = canvas.getBoundingClientRect();
  const dpr = Math.min(window.devicePixelRatio || 1, 2);
  const w = Math.max(320, Math.round(rect.width));
  const h = Math.max(360, Math.round(rect.height));
  if (canvas.width !== Math.round(w * dpr) || canvas.height !== Math.round(h * dpr)) {
    canvas.width = Math.round(w * dpr);
    canvas.height = Math.round(h * dpr);
  }
  ctx.save();
  ctx.scale(dpr, dpr);

  // Subtle camera shake during ignition & early liftoff
  if (state.shakeTicks > 0 && !state.paused) {
    const mag = (state.shakeTicks / 45) * 4.5;
    ctx.translate((Math.sin(state.timeTicks * 3.1) * mag), (Math.cos(state.timeTicks * 4.3) * mag));
  }

  drawSerpuloBackground(w, h);
  const { consoleX, consoleY, launcherX, launcherY } = getBlockPositions(w, h);
  drawSignalLink(consoleX, consoleY, launcherX, launcherY, state.uplinkPulse >= 0);
  drawConsoleBlock(consoleX, consoleY);
  drawLauncherBlock(launcherX, launcherY);
  if (state.launchAnim >= 0) {
    drawLaunchSequence(launcherX, launcherY, state.launchAnim, state.satType, state.orbit);
  }

  ctx.restore();
}

function triggerLaunch() {
  state.paused = false;
  pauseBtn.textContent = '暂停';
  state.launchAnim = 0;
  state.uplinkPulse = 0;
  state.shakeTicks = 45;
  updateTelemetryUI();
}

function jumpToTick(tick) {
  state.launchAnim = Math.max(0, Math.min(DURATION_TICKS - 1, tick));
  state.uplinkPulse = tick < UPLINK_PULSE_TICKS ? tick : -1;
  state.paused = true;
  pauseBtn.textContent = '继续';
  updateTelemetryUI();
}

// Wire controls
document.getElementById('launchBtn').addEventListener('click', triggerLaunch);
document.getElementById('topLaunchBtn').addEventListener('click', () => {
  document.getElementById('simulator').scrollIntoView({ behavior: 'smooth' });
  triggerLaunch();
});

pauseBtn.addEventListener('click', () => {
  state.paused = !state.paused;
  pauseBtn.textContent = state.paused ? '继续' : '暂停';
});

scrubber.addEventListener('input', (e) => {
  const val = Number(e.target.value);
  if (val <= 0) {
    state.launchAnim = -1;
    state.uplinkPulse = -1;
  } else {
    state.launchAnim = val;
    state.uplinkPulse = val < UPLINK_PULSE_TICKS ? val : -1;
  }
  state.paused = true;
  pauseBtn.textContent = '继续';
  updateTelemetryUI();
});

document.querySelectorAll('[data-payload]').forEach((btn) => {
  btn.addEventListener('click', () => {
    state.satType = Number(btn.dataset.payload);
    document.querySelectorAll('[data-payload]').forEach((b) =>
      b.setAttribute('aria-pressed', String(b === btn))
    );
    payloadMeta.textContent = state.satType === TYPE_ION ? 'LOIC 离子炮' : '信号卫星';
  });
});

document.querySelectorAll('[data-orbit]').forEach((btn) => {
  btn.addEventListener('click', () => {
    state.orbit = Number(btn.dataset.orbit);
    document.querySelectorAll('[data-orbit]').forEach((b) =>
      b.setAttribute('aria-pressed', String(b === btn))
    );
    orbitMeta.textContent = ORBIT_META[state.orbit];
  });
});

document.querySelectorAll('[data-silo]').forEach((btn) => {
  btn.addEventListener('click', () => {
    state.siloMode = btn.dataset.silo;
    state.launchAnim = -1;
    state.uplinkPulse = -1;
    document.querySelectorAll('[data-silo]').forEach((b) =>
      b.setAttribute('aria-pressed', String(b === btn))
    );
    const labels = { idle: '待机', producing: '制造中', ready: '已就绪' };
    siloStateMeta.textContent = labels[state.siloMode];
    updateTelemetryUI();
  });
});

document.querySelectorAll('[data-speed]').forEach((btn) => {
  btn.addEventListener('click', () => {
    state.speed = Number(btn.dataset.speed);
    document.querySelectorAll('[data-speed]').forEach((b) =>
      b.setAttribute('aria-pressed', String(b === btn))
    );
    speedMeta.textContent = `${state.speed.toFixed(2)}×`;
  });
});

document.querySelectorAll('[data-jump]').forEach((btn) => {
  btn.addEventListener('click', () => jumpToTick(Number(btn.dataset.jump)));
});

document.querySelectorAll('[data-row-jump]').forEach((row) => {
  row.addEventListener('click', () => {
    document.getElementById('simulator').scrollIntoView({ behavior: 'smooth' });
    jumpToTick(Number(row.dataset.rowJump));
  });
});

// Sprite gallery zoom & pixel grid
function applySpriteZoom() {
  document.querySelectorAll('.sprite-img').forEach((img) => {
    img.style.transform = `scale(${state.spriteZoom})`;
  });
}

document.querySelectorAll('[data-zoom]').forEach((btn) => {
  btn.addEventListener('click', () => {
    state.spriteZoom = Number(btn.dataset.zoom);
    document.querySelectorAll('[data-zoom]').forEach((b) =>
      b.setAttribute('aria-pressed', String(b === btn))
    );
    applySpriteZoom();
  });
});

const gridToggleBtn = document.getElementById('gridToggleBtn');
gridToggleBtn.addEventListener('click', () => {
  state.showGrid = !state.showGrid;
  gridToggleBtn.setAttribute('aria-pressed', String(state.showGrid));
  gridToggleBtn.textContent = state.showGrid ? '隐藏地格线' : '显示地格线';
  document.querySelectorAll('[data-sprite-stage]').forEach((el) => {
    el.classList.toggle('show-grid', state.showGrid);
  });
});

applySpriteZoom();

// Main 60fps loop
let lastTs = performance.now();
function loop(now) {
  const dtTicks = Math.min(3, ((now - lastTs) / 1000) * 60);
  lastTs = now;

  if (!state.paused) {
    state.timeTicks += dtTicks;
    if (state.siloMode === 'producing') {
      state.prodProgress = (state.prodProgress + dtTicks * 0.0025) % 1;
    }
    if (state.shakeTicks > 0) {
      state.shakeTicks = Math.max(0, state.shakeTicks - dtTicks);
    }
    if (state.uplinkPulse >= 0) {
      state.uplinkPulse += dtTicks * state.speed;
      if (state.uplinkPulse >= UPLINK_PULSE_TICKS) state.uplinkPulse = -1;
    }
    if (state.launchAnim >= 0) {
      state.launchAnim += dtTicks * state.speed;
      if (state.launchAnim >= DURATION_TICKS) {
        state.launchAnim = -1;
      }
      updateTelemetryUI();
    }
  }

  renderFrame();
  requestAnimationFrame(loop);
}

updateTelemetryUI();
requestAnimationFrame(loop);
