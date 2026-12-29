import type { Agent, DashboardStats, Task } from '../../../types';
import type { BossMood, OfficeSummary, SupervisorMood } from '../officeModel';
import {
  employeeAppearance,
  employeeLocation,
  employeeMood,
  hostBottleneck,
  hostMetrics,
  hostState,
} from '../officeModel';
import type { OfficeFloorplan, PropKind, Rect, RoomPlacement } from '../officeFloorplan';
import type { OfficeSimulation } from '../officeSim';

export interface StudioPalette {
  isDark: boolean;
  bg: string;
  paper: string;
  floor: string;
  wood: string;
  woodAlt: string;
  woodLine: string;
  carpetBoss: string;
  carpetDept: string;
  tileLounge: string;
  tileWc: string;
  wall: string;
  wallTop: string;
  wallShadow: string;
  glass: string;
  glassBorder: string;
  deskTop: string;
  deskEdge: string;
  chair: string;
  sofa: string;
  sofaShadow: string;
  ink: string;
  muted: string;
  line: string;
  primary: string;
  cool: string;
  warm: string;
  hot: string;
  info: string;
  skin: string;
}

const HAIR_HEX = ['#382b24', '#5c3d2e', '#232326', '#6e4726', '#4a3525', '#1f2937'];
const SHIRT_LIGHT = ['#4f82ad', '#c87357', '#4e966c', '#7466a3', '#c29042'];
const SHIRT_DARK = ['#6ba3cf', '#d6866a', '#64b583', '#9587c4', '#dba858'];

export function resolvePalette(isDark: boolean, tokens: Record<string, string>): StudioPalette {
  return {
    isDark,
    bg: isDark ? '#141311' : '#f2ede4',
    paper: tokens.paper || (isDark ? '#1f1e1b' : '#faf9f5'),
    floor: isDark ? '#1b1916' : '#f7f3ec',
    wood: isDark ? '#2c251e' : '#eadbc7',
    woodAlt: isDark ? '#312921' : '#e4d3bc',
    woodLine: isDark ? 'rgba(255,235,210,0.06)' : 'rgba(110,78,44,0.12)',
    carpetBoss: isDark ? '#24201c' : '#f4ebe1',
    carpetDept: isDark ? '#201f1c' : '#f6f2eb',
    tileLounge: isDark ? '#23211e' : '#f5efe6',
    tileWc: isDark ? '#1c2224' : '#ebf1f2',
    wall: isDark ? '#3d3833' : '#c5bab0',
    wallTop: isDark ? '#524b44' : '#dfd7cc',
    wallShadow: isDark ? 'rgba(0,0,0,0.34)' : 'rgba(40,30,20,0.08)',
    glass: isDark ? 'rgba(140, 195, 208, 0.14)' : 'rgba(110, 168, 184, 0.16)',
    glassBorder: isDark ? 'rgba(168, 214, 224, 0.36)' : 'rgba(86, 142, 158, 0.42)',
    deskTop: isDark ? '#4d3e32' : '#d8b995',
    deskEdge: isDark ? '#362a21' : '#b5906a',
    chair: isDark ? '#45403b' : '#857d73',
    sofa: isDark ? '#543e36' : '#d69d87',
    sofaShadow: isDark ? '#3b2b25' : '#b77d67',
    ink: tokens.ink || (isDark ? '#faf9f5' : '#141413'),
    muted: tokens.muted || (isDark ? '#a09d96' : '#6c6a64'),
    line: tokens.line || (isDark ? '#3d3d3a' : '#e6dfd8'),
    primary: tokens.primary || '#cc785c',
    cool: tokens.cool || (isDark ? '#5db872' : '#007d48'),
    warm: tokens.warm || (isDark ? '#e8a55a' : '#c46c15'),
    hot: tokens.hot || (isDark ? '#de5b5b' : '#b82525'),
    info: tokens.info || (isDark ? '#5db8a6' : '#0761d1'),
    skin: isDark ? '#e2b58f' : '#f4cba8',
  };
}

export type CanvasHitTarget =
  | { kind: 'supervisor'; zoneKey: string; clusterId: number; x: number; y: number }
  | { kind: 'boss'; x: number; y: number }
  | { kind: 'prop'; prop: PropKind; x: number; y: number }
  | { kind: 'host'; hostId: string; x: number; y: number };

/** Hit-test live moving characters & office props in world coordinates! */
export function hitTestWorld(
  wx: number,
  wy: number,
  floorplan: OfficeFloorplan,
  sim: OfficeSimulation,
): CanvasHitTarget | null {
  // 1. Moving Supervisors (highest priority so patrolling supervisors are always easy to click!)
  for (const sup of sim.supervisors.values()) {
    if (Math.hypot(wx - sup.x, wy - (sup.y - 2)) <= 20) {
      return { kind: 'supervisor', zoneKey: sup.zoneKey, clusterId: sup.clusterId, x: sup.x, y: sup.y };
    }
  }
  // 2. Boss character
  if (Math.hypot(wx - sim.boss.x, wy - sim.boss.y) <= 20) {
    return { kind: 'boss', x: sim.boss.x, y: sim.boss.y };
  }
  // 3. Cat cushion / ginger cat
  if (Math.hypot(wx - sim.cat.x, wy - sim.cat.y) <= 22) {
    return { kind: 'prop', prop: 'cat', x: sim.cat.x, y: sim.cat.y };
  }
  // 4. Moving / Lounge / Restroom employees
  for (const emp of sim.employees.values()) {
    if (Math.hypot(wx - emp.x, wy - emp.y) <= 17) {
      return { kind: 'host', hostId: emp.hostId, x: emp.x, y: emp.y };
    }
  }
  // 5. Interactive Furniture Props
  for (const prop of floorplan.props) {
    const r = prop.rect;
    if (wx >= r.x - 4 && wx <= r.x + r.w + 4 && wy >= r.y - 4 && wy <= r.y + r.h + 4) {
      return { kind: 'prop', prop: prop.id, x: r.x + r.w / 2, y: r.y + r.h / 2 };
    }
  }
  return null;
}

export interface DrawWorldParams {
  ctx: CanvasRenderingContext2D;
  floorplan: OfficeFloorplan;
  sim: OfficeSimulation;
  palette: StudioPalette;
  animate: boolean;
  bossMood: BossMood;
  summary: OfficeSummary;
  totalHosts: number;
  stats: DashboardStats | null;
  recentTasks: Task[] | null;
  pendingApprovalsCount: number | null;
  securityUnresolved: number | null;
  activeTaskHosts: Set<string>;
  selectedHostId: string | null;
  selectedClusterId: number | null;
  bossSelected: boolean;
  hoveredKey: string | null;
  now: number;
}

function roundRect(ctx: CanvasRenderingContext2D, x: number, y: number, w: number, h: number, r: number) {
  ctx.beginPath();
  ctx.roundRect(x, y, w, h, r);
}

export function drawOfficeWorld(params: DrawWorldParams) {
  const {
    ctx,
    floorplan,
    sim,
    palette: p,
    animate,
    bossMood,
    summary,
    totalHosts,
    stats,
    recentTasks,
    pendingApprovalsCount,
    securityUnresolved,
    activeTaskHosts,
    selectedHostId,
    selectedClusterId,
    bossSelected,
    hoveredKey,
    now,
  } = params;

  const timeSec = sim.simTime;
  ctx.clearRect(0, 0, floorplan.width, floorplan.height);

  // 1. Architectural Building Foundation + 2.5D Outer Wall Bevel & Drop Shadow
  ctx.save();
  ctx.shadowColor = p.isDark ? 'rgba(0,0,0,0.52)' : 'rgba(50,35,20,0.12)';
  ctx.shadowBlur = 28;
  ctx.shadowOffsetY = 10;
  ctx.fillStyle = p.wall;
  roundRect(ctx, floorplan.building.x - 3, floorplan.building.y - 3, floorplan.building.w + 6, floorplan.building.h + 8, 20);
  ctx.fill();
  ctx.restore();

  ctx.fillStyle = p.wallTop;
  roundRect(ctx, floorplan.building.x - 2, floorplan.building.y - 2, floorplan.building.w + 4, floorplan.building.h + 4, 19);
  ctx.fill();

  ctx.fillStyle = p.floor;
  roundRect(ctx, floorplan.building.x + 2, floorplan.building.y + 2, floorplan.building.w - 4, floorplan.building.h - 4, 16);
  ctx.fill();

  // 2. Staggered Oak/Walnut Main Corridor
  drawWoodCorridor(ctx, floorplan.corridor, p);

  // 3. Top Wing Rooms: Boss Suite | Lounge & Café Pantry | Restroom (WC)
  drawBossOfficeRoom(
    ctx,
    floorplan.bossRoom,
    sim,
    p,
    timeSec,
    animate,
    bossMood,
    summary,
    totalHosts,
    stats,
    pendingApprovalsCount,
    securityUnresolved,
    bossSelected || hoveredKey === 'boss',
    hoveredKey,
  );

  drawLoungeAndPantry(
    ctx,
    floorplan.loungeRoom,
    floorplan.bulletinBoard,
    p,
    timeSec,
    animate,
    recentTasks,
    hoveredKey,
  );

  drawRestroom(
    ctx,
    floorplan.restroom,
    floorplan.restroomGuests.length,
    p,
    hoveredKey,
  );

  // 4. Bottom Wing: Department Work Zones & Open Desk Area (Floors, Cubicles & Desks)
  for (const room of floorplan.rooms) {
    drawDepartmentRoomBase(
      ctx,
      room,
      p,
      timeSec,
      animate,
      activeTaskHosts,
      selectedHostId,
      selectedClusterId,
      hoveredKey,
      now,
    );
  }

  // 5. Corridor Shared Props: Lush Plants, Analog Clock & Multi-Function Copier
  drawLushPlant(ctx, floorplan.corridor.x + 16, floorplan.corridor.y + floorplan.corridor.h / 2, 11, p);
  drawLushPlant(ctx, floorplan.corridor.x + floorplan.corridor.w - 16, floorplan.corridor.y + floorplan.corridor.h / 2, 11, p);
  if (floorplan.corridor.w >= 600) {
    drawLushPlant(ctx, floorplan.bossRoom.x + floorplan.bossRoom.w + 9, floorplan.corridor.y + 12, 9.5, p);
    drawLushPlant(ctx, floorplan.loungeRoom.x + floorplan.loungeRoom.w + 9, floorplan.corridor.y + 12, 9.5, p);
    drawCorridorPrinter(
      ctx,
      floorplan.corridor.x + floorplan.corridor.w - 78,
      floorplan.corridor.y + 6,
      hoveredKey === 'prop:printer',
      p,
    );
    drawWallClock(ctx, floorplan.corridor.x + floorplan.corridor.w / 2, floorplan.corridor.y + 10, now, p);
  }

  // 6. Y-Sorted Living Characters (Boss, All Employees at Desk/Lounge/Corridor/WC, All Supervisors!)
  const hostLookup = new Map<string, Agent>();
  for (const d of floorplan.allDesks) hostLookup.set(d.host.id, d.host);

  type DrawActor = { y: number; draw: () => void };
  const actors: DrawActor[] = [];

  // Boss actor
  actors.push({
    y: sim.boss.y,
    draw: () => {
      const b = sim.boss;
      const walking = b.waypoints.length > 0;
      const bob = walking ? Math.abs(Math.sin(b.walkPhase)) * -2 : animate && b.mood !== 'empty' ? Math.sin(timeSec * 2.2) * 0.8 : 0;
      drawArticulatedCharacter(ctx, {
        x: b.x,
        y: b.y + bob,
        facingRight: b.facingRight,
        hairStyle: 0,
        hairColor: '#2a221d',
        shirtColor: p.isDark ? '#3a3430' : '#2d2a27',
        tieColor: p.primary,
        skinColor: p.skin,
        accessory: b.mood === 'focused' ? 'glasses' : 'none',
        mood: b.mood === 'alert' ? 'overheated' : b.mood === 'focused' ? 'busy' : 'relaxed',
        isBoss: true,
        walking,
        walkPhase: b.walkPhase,
        blinking: b.blinkTimer < 0,
        highlighted: hoveredKey === 'boss' || bossSelected,
        handProp: b.mood === 'alert' ? 'phone' : b.state === 'desk' && b.mood === 'relaxed' ? 'coffee' : 'none',
        p,
      });
      if (b.bubble) drawSpeechBubble(ctx, b.x, b.y - 25, b.bubble, p);
    },
  });

  // Employee actors (whether seated at cubicle, walking in corridor, chilling in Lounge, or hiding in WC!)
  for (const emp of sim.employees.values()) {
    const host = hostLookup.get(emp.hostId);
    if (!host) continue;
    const app = employeeAppearance(emp.hostId);
    const walking = emp.waypoints.length > 0;
    const isHighlighted = selectedHostId === emp.hostId || hoveredKey === `host:${emp.hostId}`;
    const hasTask = activeTaskHosts.has(emp.hostId);

    actors.push({
      y: emp.y,
      draw: () => {
        const typing = !walking && animate && (emp.mood === 'busy' || emp.mood === 'overheated' || hasTask);
        const bounce = walking
          ? Math.abs(Math.sin(emp.walkPhase)) * -2
          : typing
            ? Math.sin(timeSec * (emp.mood === 'overheated' ? 14 : 7)) * 0.9
            : animate && emp.location === 'lounge'
              ? Math.sin(timeSec * 2 + emp.walkPhase) * 0.8
              : 0;

        ctx.save();
        if (emp.location === 'restroom' && !walking) ctx.globalAlpha = 0.86;
        drawArticulatedCharacter(ctx, {
          x: emp.x,
          y: emp.y + bounce,
          facingRight: emp.facingRight,
          hairStyle: app.hairStyle,
          hairColor: HAIR_HEX[app.hairStyle],
          shirtColor: emp.location === 'restroom' && !walking ? p.muted : (p.isDark ? SHIRT_DARK : SHIRT_LIGHT)[app.shirtVariant],
          skinColor: p.skin,
          accessory: app.accessory,
          mood: emp.mood,
          walking,
          typing,
          walkPhase: emp.walkPhase,
          blinking: emp.blinkTimer < 0 && emp.location !== 'restroom',
          highlighted: isHighlighted,
          handProp: emp.location === 'lounge' && !walking ? 'coffee' : 'none',
          p,
        });
        ctx.restore();

        if (emp.bubble) {
          drawSpeechBubble(ctx, emp.x, emp.y - 23, emp.bubble, p);
        } else if (!walking && emp.mood === 'puzzled') {
          drawSpeechBubble(ctx, emp.x + 12, emp.y - 18, '?', p);
        }
      },
    });
  }

  // Supervisor actors (autonomous patrolling, inspecting desks, grabbing coffee, or peeking at WC!)
  for (const sup of sim.supervisors.values()) {
    const isHovered = hoveredKey === `supervisor:${sup.zoneKey}` || selectedClusterId === sup.clusterId;
    actors.push({
      y: sup.y,
      draw: () => {
        const walking = !sup.pausedByHover && sup.waypoints.length > 0;
        drawSupervisorActor(ctx, sup, walking, isHovered, p);
        if (sup.bubble) drawSpeechBubble(ctx, sup.x, sup.y - 26, sup.bubble, p);
      },
    });
  }

  actors.sort((a, b) => a.y - b.y);
  for (const actor of actors) actor.draw();

  // 7. Ambient Particles (Steam, Sweat, Water Bubbles, Active Sparks & Cat Hearts!)
  drawParticles(ctx, sim.particles);
}

function drawWoodCorridor(ctx: CanvasRenderingContext2D, rect: Rect, p: StudioPalette) {
  ctx.save();
  ctx.fillStyle = p.wood;
  ctx.fillRect(rect.x, rect.y, rect.w, rect.h);

  // Alternating staggered warm wood planks
  const plankH = 11;
  const plankW = 84;
  for (let row = 0, y = rect.y; y < rect.y + rect.h; row++, y += plankH) {
    const h = Math.min(plankH, rect.y + rect.h - y);
    const offset = (row % 2) * (plankW / 2);
    for (let x = rect.x - offset; x < rect.x + rect.w; x += plankW) {
      const clampedX = Math.max(rect.x, x);
      const w = Math.min(x + plankW, rect.x + rect.w) - clampedX;
      if (w > 0 && ((Math.floor((x - rect.x) / plankW) + row) % 2 === 0)) {
        ctx.fillStyle = p.woodAlt;
        ctx.fillRect(clampedX, y, w, h);
      }
      if (x > rect.x && x < rect.x + rect.w) {
        ctx.strokeStyle = p.woodLine;
        ctx.lineWidth = 1;
        ctx.beginPath();
        ctx.moveTo(x, y);
        ctx.lineTo(x, y + h);
        ctx.stroke();
      }
    }
    ctx.strokeStyle = p.woodLine;
    ctx.beginPath();
    ctx.moveTo(rect.x, y);
    ctx.lineTo(rect.x + rect.w, y);
    ctx.stroke();
  }
  ctx.restore();
}

function drawRoomShell(
  ctx: CanvasRenderingContext2D,
  rect: Rect,
  fill: string,
  accent: string,
  doorSide: 'bottom' | 'top',
  doorX: number,
  p: StudioPalette,
  highlighted: boolean,
  tileGrid?: number,
) {
  ctx.save();
  // Room interior floor
  ctx.fillStyle = fill;
  roundRect(ctx, rect.x, rect.y, rect.w, rect.h, 12);
  ctx.fill();

  // Inner top-wall ambient shadow for 2.5D architectural depth
  const grad = ctx.createLinearGradient(0, rect.y, 0, rect.y + 18);
  grad.addColorStop(0, p.wallShadow);
  grad.addColorStop(1, 'rgba(0,0,0,0)');
  ctx.fillStyle = grad;
  roundRect(ctx, rect.x + 2, rect.y + 2, rect.w - 4, 18, 10);
  ctx.fill();

  if (tileGrid) {
    ctx.strokeStyle = p.isDark ? 'rgba(255,255,255,0.032)' : 'rgba(20,20,19,0.042)';
    ctx.lineWidth = 1;
    ctx.save();
    roundRect(ctx, rect.x, rect.y, rect.w, rect.h, 12);
    ctx.clip();
    for (let x = rect.x + tileGrid; x < rect.x + rect.w; x += tileGrid) {
      ctx.beginPath();
      ctx.moveTo(x, rect.y);
      ctx.lineTo(x, rect.y + rect.h);
      ctx.stroke();
    }
    for (let y = rect.y + tileGrid; y < rect.y + rect.h; y += tileGrid) {
      ctx.beginPath();
      ctx.moveTo(rect.x, y);
      ctx.lineTo(rect.x + rect.w, y);
      ctx.stroke();
    }
    ctx.restore();
  }

  // 2.5D Partition Wall (outer bevel + frosted glass inner line)
  ctx.strokeStyle = highlighted ? p.primary : p.wall;
  ctx.lineWidth = highlighted ? 3.5 : 3;
  roundRect(ctx, rect.x, rect.y, rect.w, rect.h, 12);
  ctx.stroke();

  ctx.strokeStyle = p.glassBorder;
  ctx.lineWidth = 1;
  roundRect(ctx, rect.x + 2, rect.y + 2, rect.w - 4, rect.h - 4, 10);
  ctx.stroke();

  // Subtle status accent strip near room sign
  ctx.fillStyle = accent;
  ctx.globalAlpha = 0.78;
  roundRect(ctx, rect.x + 16, rect.y + 1, Math.min(92, rect.w - 32), 3.5, 1.5);
  ctx.fill();
  ctx.globalAlpha = 1;

  // Open Doorway threshold into hallway
  const doorW = 50;
  const clampedDoorX = Math.max(rect.x + 28, Math.min(rect.x + rect.w - 28 - doorW, doorX - doorW / 2));
  const doorY = doorSide === 'bottom' ? rect.y + rect.h - 3 : rect.y - 3;
  ctx.fillStyle = p.wood;
  ctx.fillRect(clampedDoorX, doorY, doorW, 6);
  // Anodized door jamb pillars
  ctx.fillStyle = p.wallTop;
  roundRect(ctx, clampedDoorX - 4, doorY - 1, 5, 8, 2);
  ctx.fill();
  roundRect(ctx, clampedDoorX + doorW - 1, doorY - 1, 5, 8, 2);
  ctx.fill();

  ctx.restore();
}

function drawBossOfficeRoom(
  ctx: CanvasRenderingContext2D,
  rect: Rect,
  sim: OfficeSimulation,
  p: StudioPalette,
  timeSec: number,
  animate: boolean,
  mood: BossMood,
  summary: OfficeSummary,
  totalHosts: number,
  stats: DashboardStats | null,
  pendingApprovalsCount: number | null,
  securityUnresolved: number | null,
  highlighted: boolean,
  hoveredKey: string | null,
) {
  const accent = mood === 'alert' ? p.hot : mood === 'focused' ? p.warm : mood === 'empty' ? p.muted : p.cool;
  drawRoomShell(ctx, rect, p.carpetBoss, accent, 'bottom', rect.x + rect.w - 86, p, highlighted, 28);

  const compactRoom = rect.w < 360;

  // 1. Multi-Shelf Wooden Bookshelf with Varied Books & Trailing Ivy
  const shelfX = rect.x + (compactRoom ? 8 : 12);
  const shelfY = rect.y + (compactRoom ? 72 : 88);
  const shelfW = compactRoom ? 18 : 24;
  const shelfH = compactRoom ? 74 : 100;
  ctx.save();
  ctx.fillStyle = 'rgba(0,0,0,0.14)';
  roundRect(ctx, shelfX + 3, shelfY + 4, shelfW, shelfH, 4);
  ctx.fill();
  ctx.fillStyle = p.deskEdge;
  roundRect(ctx, shelfX, shelfY, shelfW, shelfH, 4);
  ctx.fill();
  ctx.fillStyle = p.isDark ? '#261d17' : '#9c7853';
  roundRect(ctx, shelfX + 2, shelfY + 3, shelfW - 4, shelfH - 6, 3);
  ctx.fill();
  const spineColors = [p.primary, p.info, p.cool, p.warm, '#8c6bb1', p.primary];
  for (let i = 0; i < 6; i++) {
    const by = shelfY + 7 + i * ((shelfH - 14) / 6);
    const bw = shelfW - 6 - (i % 2) * 3;
    ctx.fillStyle = spineColors[i];
    roundRect(ctx, shelfX + 3, by, bw, 8, 1.5);
    ctx.fill();
    // Shelf divider plank
    if (i % 2 === 1 && i < 5) {
      ctx.fillStyle = p.deskTop;
      ctx.fillRect(shelfX + 2, by + 10, shelfW - 4, 2);
    }
  }
  // Tiny trailing vine on top of bookcase
  ctx.fillStyle = p.cool;
  ctx.beginPath();
  ctx.arc(shelfX + shelfW / 2, shelfY + 2, 4.5, 0, Math.PI * 2);
  ctx.fill();
  if (hoveredKey === 'prop:bookshelf') {
    ctx.strokeStyle = p.primary;
    ctx.lineWidth = 2;
    roundRect(ctx, shelfX - 2, shelfY - 2, shelfW + 4, shelfH + 4, 6);
    ctx.stroke();
  }
  ctx.restore();

  // 2. Plush Bordered Executive Rug with Tassels
  ctx.save();
  const rugX = rect.x + (compactRoom ? 28 : 42);
  const rugY = rect.y + (compactRoom ? 66 : 88);
  const rugW = compactRoom ? 132 : 164;
  const rugH = compactRoom ? 90 : 112;
  ctx.fillStyle = p.isDark ? 'rgba(204,120,92,0.13)' : 'rgba(204,120,92,0.14)';
  roundRect(ctx, rugX, rugY, rugW, rugH, 9);
  ctx.fill();
  ctx.strokeStyle = p.isDark ? 'rgba(204,120,92,0.32)' : 'rgba(180,98,70,0.34)';
  ctx.lineWidth = 1.5;
  roundRect(ctx, rugX + 5, rugY + 5, rugW - 10, rugH - 10, 6);
  ctx.stroke();
  // Rug tassels on left & right edges
  ctx.strokeStyle = p.isDark ? 'rgba(235,215,195,0.22)' : 'rgba(160,120,85,0.32)';
  ctx.lineWidth = 1;
  for (let ty = rugY + 10; ty < rugY + rugH - 8; ty += 7) {
    ctx.beginPath();
    ctx.moveTo(rugX - 3, ty);
    ctx.lineTo(rugX, ty);
    ctx.moveTo(rugX + rugW, ty);
    ctx.lineTo(rugX + rugW + 3, ty);
    ctx.stroke();
  }
  ctx.restore();

  // 3. Rear Wall Panoramic Live Telemetry Screen
  const wallW = compactRoom ? 132 : 164;
  const wallH = compactRoom ? 98 : 112;
  const wallX = rect.x + rect.w - wallW - 12;
  const wallY = rect.y + (compactRoom ? 46 : 42);
  ctx.save();
  ctx.shadowColor = 'rgba(0,0,0,0.28)';
  ctx.shadowBlur = 10;
  ctx.shadowOffsetY = 4;
  ctx.fillStyle = '#181715';
  roundRect(ctx, wallX, wallY, wallW, wallH, 9);
  ctx.fill();
  ctx.restore();

  ctx.save();
  // Subtle diagonal glass reflection band
  ctx.fillStyle = 'rgba(255,255,255,0.035)';
  ctx.beginPath();
  ctx.moveTo(wallX + 18, wallY + 2);
  ctx.lineTo(wallX + 56, wallY + 2);
  ctx.lineTo(wallX + 24, wallY + wallH - 2);
  ctx.lineTo(wallX + 4, wallY + wallH - 2);
  ctx.closePath();
  ctx.fill();

  ctx.strokeStyle = hoveredKey === 'prop:wall-screen' ? '#ffffff' : p.primary;
  ctx.lineWidth = hoveredKey === 'prop:wall-screen' ? 2.4 : 1.6;
  roundRect(ctx, wallX, wallY, wallW, wallH, 9);
  ctx.stroke();

  ctx.fillStyle = 'rgba(250,249,245,0.75)';
  ctx.font = '600 8px ui-monospace, monospace';
  ctx.fillText(compactRoom ? 'HQ LIVE' : 'HQ LIVE TELEMETRY', wallX + 10, wallY + 15);

  const cx = wallX + (compactRoom ? 28 : 36);
  const cy = wallY + (compactRoom ? 50 : 56);
  const r = compactRoom ? 16 : 21;
  const pct = totalHosts > 0 ? summary.online / totalHosts : 0;
  ctx.strokeStyle = 'rgba(255,255,255,0.14)';
  ctx.lineWidth = compactRoom ? 4 : 5;
  ctx.beginPath();
  ctx.arc(cx, cy, r, 0, Math.PI * 2);
  ctx.stroke();
  ctx.strokeStyle = accent;
  ctx.beginPath();
  ctx.arc(cx, cy, r, -Math.PI / 2, -Math.PI / 2 + pct * Math.PI * 2);
  ctx.stroke();
  ctx.fillStyle = '#faf9f5';
  ctx.font = compactRoom ? '700 9px ui-monospace, monospace' : '700 11px ui-monospace, monospace';
  ctx.textAlign = 'center';
  ctx.fillText(totalHosts ? `${Math.round(pct * 100)}%` : '—', cx, cy + 3.5);
  ctx.textAlign = 'left';

  const labels = ['CPU', 'MEM', 'DSK'];
  summary.averages.forEach((avg, i) => {
    const by = wallY + (compactRoom ? 30 : 34) + i * (compactRoom ? 18 : 20);
    const bx = wallX + (compactRoom ? 54 : 70);
    const bw = compactRoom ? 68 : 82;
    ctx.fillStyle = 'rgba(250,249,245,0.70)';
    ctx.font = '600 7.5px ui-monospace, monospace';
    ctx.fillText(labels[i], bx, by);
    ctx.textAlign = 'right';
    ctx.fillText(avg === null ? '—' : `${Math.round(avg)}%`, bx + bw, by);
    ctx.textAlign = 'left';
    ctx.fillStyle = 'rgba(255,255,255,0.12)';
    roundRect(ctx, bx, by + 3, bw, 4.5, 2.2);
    ctx.fill();
    if (avg !== null) {
      ctx.fillStyle = avg >= 80 ? p.hot : avg >= 50 ? p.warm : p.cool;
      roundRect(ctx, bx, by + 3, Math.max(3, (Math.min(100, avg) / 100) * bw), 4.5, 2.2);
      ctx.fill();
    }
  });

  ctx.fillStyle = 'rgba(250,249,245,0.58)';
  ctx.font = '600 7.5px ui-monospace, monospace';
  const taskLine =
    stats?.tasksAvailable && stats.todayTasks != null
      ? `TASKS ${stats.todayTasks} · OK ${stats.todayTaskSuccessRate != null ? `${Math.round(stats.todayTaskSuccessRate)}%` : '—'}`
      : 'SYNC LIVE · 10S';
  ctx.fillText(taskLine, wallX + 10, wallY + wallH - 8);
  ctx.restore();

  // 4. Executive Leather Chair & Walnut Desk (Boss actor itself renders in Y-sorted pass!)
  const deskX = rect.x + (compactRoom ? 34 : 52);
  const deskY = rect.y + (compactRoom ? 104 : 132);
  const deskW = compactRoom ? 112 : 128;
  const deskH = compactRoom ? 38 : 44;

  // Executive armchair
  ctx.fillStyle = p.chair;
  roundRect(ctx, deskX + deskW / 2 - 17, deskY - 24, 34, 24, 9);
  ctx.fill();

  // Desk shadow + walnut body + dark leather desk pad
  ctx.fillStyle = 'rgba(0,0,0,0.16)';
  roundRect(ctx, deskX + 2, deskY + 4, deskW, deskH, 8);
  ctx.fill();
  ctx.fillStyle = p.isDark ? '#593c2d' : '#ba865c';
  roundRect(ctx, deskX, deskY, deskW, deskH, 8);
  ctx.fill();
  ctx.fillStyle = p.isDark ? '#3d271d' : '#966742';
  roundRect(ctx, deskX + 2, deskY + deskH - 6, deskW - 4, 6, 3);
  ctx.fill();
  // Leather desk blotter
  ctx.fillStyle = p.isDark ? 'rgba(20,18,16,0.55)' : 'rgba(50,40,32,0.22)';
  roundRect(ctx, deskX + 34, deskY + 6, deskW - 68, 22, 4);
  ctx.fill();

  // Dual angled widescreen monitors + warm banker's lamp glow
  drawMiniMonitor(ctx, deskX + 12, deskY + 7, 28, 14, accent, true, p);
  drawMiniMonitor(ctx, deskX + deskW - 40, deskY + 7, 28, 14, accent, true, p);

  // Warm brass desk lamp + radial light pool in dark mode!
  if (p.isDark) {
    const lampGrad = ctx.createRadialGradient(deskX + 20, deskY + 28, 2, deskX + 20, deskY + 28, 34);
    lampGrad.addColorStop(0, 'rgba(245, 195, 115, 0.24)');
    lampGrad.addColorStop(1, 'rgba(245, 195, 115, 0)');
    ctx.fillStyle = lampGrad;
    ctx.beginPath();
    ctx.arc(deskX + 20, deskY + 28, 34, 0, Math.PI * 2);
    ctx.fill();
  }
  ctx.fillStyle = '#d9a45b';
  roundRect(ctx, deskX + 14, deskY + 24, 12, 6, 3);
  ctx.fill();

  // Inbox Tray on Boss Desk
  const inboxX = deskX + (compactRoom ? 42 : 50);
  const inboxY = deskY + (compactRoom ? 18 : 20);
  ctx.save();
  ctx.fillStyle = p.isDark ? '#2b221c' : '#e8d9c7';
  roundRect(ctx, inboxX, inboxY, 26, 17, 3.5);
  ctx.fill();
  ctx.fillStyle = '#ffffff';
  ctx.fillRect(inboxX + 3, inboxY + 3, 20, 11);
  const hasInboxAlert = (pendingApprovalsCount ?? 0) > 0 || (securityUnresolved ?? 0) > 0;
  ctx.fillStyle = hasInboxAlert ? p.hot : p.muted;
  ctx.fillRect(inboxX + 5, inboxY + 5, 12, 2);
  ctx.fillRect(inboxX + 5, inboxY + 9, 9, 2);
  if (hasInboxAlert) {
    ctx.fillStyle = p.warm;
    ctx.beginPath();
    ctx.arc(inboxX + 22, inboxY + 4, 3.5, 0, Math.PI * 2);
    ctx.fill();
  }
  if (hoveredKey === 'prop:inbox') {
    ctx.strokeStyle = p.primary;
    ctx.lineWidth = 2;
    roundRect(ctx, inboxX - 2, inboxY - 2, 30, 21, 5);
    ctx.stroke();
  }
  ctx.restore();

  if (mood === 'alert') {
    const pulse = animate ? 0.5 + 0.5 * Math.sin(timeSec * 7) : 0.9;
    ctx.fillStyle = p.hot;
    ctx.globalAlpha = pulse;
    ctx.beginPath();
    ctx.arc(deskX + deskW - 18, deskY + 28, 5, 0, Math.PI * 2);
    ctx.fill();
    ctx.globalAlpha = 1;
  }

  // 5. Cozy Cat Cushion & Ginger Cat (wags tail & purrs when clicked!)
  if (!compactRoom) {
    drawOfficeCat(ctx, sim.cat.x, sim.cat.y, sim.cat.tailPhase, sim.cat.purrTimer > 0, hoveredKey === 'prop:cat', animate, p);
  }

  // Lush corner plants
  drawLushPlant(ctx, rect.x + 26, rect.y + 56, 12, p);
  if (!compactRoom) drawLushPlant(ctx, rect.x + rect.w - 24, rect.y + 194, 11, p);
}

function drawOfficeCat(
  ctx: CanvasRenderingContext2D,
  x: number,
  y: number,
  tailPhase: number,
  purring: boolean,
  hovered: boolean,
  animate: boolean,
  p: StudioPalette,
) {
  ctx.save();
  // Plush round cushion
  ctx.fillStyle = p.isDark ? '#3e3229' : '#e3d1bd';
  ctx.beginPath();
  ctx.ellipse(x, y + 2, 20, 13, 0, 0, Math.PI * 2);
  ctx.fill();
  ctx.strokeStyle = hovered ? p.primary : p.isDark ? 'rgba(255,255,255,0.10)' : 'rgba(120,90,60,0.22)';
  ctx.lineWidth = hovered ? 2 : 1;
  ctx.stroke();

  // Animated ginger tail
  const wag = animate ? Math.sin(tailPhase) * 3.5 : 0;
  ctx.strokeStyle = '#d98743';
  ctx.lineWidth = 3.2;
  ctx.lineCap = 'round';
  ctx.beginPath();
  ctx.moveTo(x - 10, y + 2);
  ctx.quadraticCurveTo(x - 18, y - 3 + wag, x - 15, y - 9 + wag);
  ctx.stroke();

  // Curled ginger body & stripes
  ctx.fillStyle = '#e39652';
  ctx.beginPath();
  ctx.ellipse(x - 2, y + 1, 11, 7.5, 0, 0, Math.PI * 2);
  ctx.fill();
  ctx.strokeStyle = '#b86d2d';
  ctx.lineWidth = 1.2;
  ctx.beginPath();
  ctx.moveTo(x - 6, y - 4);
  ctx.lineTo(x - 5, y + 3);
  ctx.moveTo(x - 2, y - 5);
  ctx.lineTo(x - 1, y + 3);
  ctx.stroke();

  // Cat head & pointy ears
  ctx.fillStyle = '#e89e5a';
  ctx.beginPath();
  ctx.arc(x + 8, y - 1, 6, 0, Math.PI * 2);
  ctx.fill();
  ctx.fillStyle = '#d98743';
  ctx.beginPath();
  ctx.moveTo(x + 4, y - 5);
  ctx.lineTo(x + 6, y - 11);
  ctx.lineTo(x + 9, y - 6);
  ctx.moveTo(x + 9, y - 6);
  ctx.lineTo(x + 12, y - 11);
  ctx.lineTo(x + 13.5, y - 4.5);
  ctx.fill();

  // Happy sleeping eyes
  ctx.strokeStyle = '#2d221b';
  ctx.lineWidth = 1.1;
  ctx.beginPath();
  ctx.arc(x + 6.5, y - 1, 1.5, 0, Math.PI);
  ctx.moveTo(x + 9.5, y - 1);
  ctx.arc(x + 11, y - 1, 1.5, 0, Math.PI);
  ctx.stroke();

  if (purring) {
    ctx.fillStyle = p.primary;
    ctx.font = '700 9px sans-serif';
    ctx.fillText('♥', x + 13, y - 9);
  }
  ctx.restore();
}

function drawLoungeAndPantry(
  ctx: CanvasRenderingContext2D,
  rect: Rect,
  bulletin: Rect,
  p: StudioPalette,
  timeSec: number,
  animate: boolean,
  recentTasks: Task[] | null,
  hoveredKey: string | null,
) {
  drawRoomShell(ctx, rect, p.tileLounge, p.cool, 'bottom', rect.x + 170, p, hoveredKey === 'lounge', 24);
  const compactLounge = rect.w < 360;

  // Soft sage woven lounge rug
  ctx.fillStyle = p.isDark ? 'rgba(93,184,114,0.08)' : 'rgba(93,184,114,0.11)';
  roundRect(ctx, rect.x + 18, rect.y + (compactLounge ? 78 : 102), compactLounge ? rect.w - 36 : 188, compactLounge ? 54 : 104, 12);
  ctx.fill();

  // 3-Seat Plush Sofa with Seat Seams, Armrests & Throw Pillows
  const sx = rect.x + (compactLounge ? 24 : 30);
  const sy = rect.y + (compactLounge ? 94 : 110);
  const sw = compactLounge ? 152 : 162;
  ctx.save();
  ctx.fillStyle = 'rgba(0,0,0,0.14)';
  roundRect(ctx, sx + 2, sy + 4, sw, 30, 9);
  ctx.fill();
  ctx.fillStyle = p.sofa;
  roundRect(ctx, sx, sy, sw, 30, 9);
  ctx.fill();
  ctx.fillStyle = p.sofaShadow;
  roundRect(ctx, sx, sy, sw, 9, 6);
  ctx.fill();
  // Armrests
  roundRect(ctx, sx, sy + 4, 10, 24, 5);
  ctx.fill();
  roundRect(ctx, sx + sw - 10, sy + 4, 10, 24, 5);
  ctx.fill();
  // Cushion divider seams
  ctx.strokeStyle = p.sofaShadow;
  ctx.lineWidth = 1.2;
  ctx.beginPath();
  ctx.moveTo(sx + sw / 3, sy + 9);
  ctx.lineTo(sx + sw / 3, sy + 28);
  ctx.moveTo(sx + (sw * 2) / 3, sy + 9);
  ctx.lineTo(sx + (sw * 2) / 3, sy + 28);
  ctx.stroke();
  // Throw pillows
  ctx.fillStyle = p.primary;
  roundRect(ctx, sx + 12, sy + 10, 13, 13, 4);
  ctx.fill();
  ctx.fillStyle = p.warm;
  roundRect(ctx, sx + sw - 25, sy + 10, 13, 13, 4);
  ctx.fill();
  ctx.restore();

  if (!compactLounge) {
    // Cozy side armchair
    ctx.fillStyle = p.sofa;
    roundRect(ctx, rect.x + 390, rect.y + 124, 34, 70, 9);
    ctx.fill();
    ctx.fillStyle = p.sofaShadow;
    roundRect(ctx, rect.x + 414, rect.y + 126, 9, 66, 4);
    ctx.fill();

    // Oval Wood Coffee Table + Mugs + Detailed Folded Newspaper
    ctx.fillStyle = 'rgba(0,0,0,0.14)';
    roundRect(ctx, rect.x + 62, rect.y + 165, 100, 28, 10);
    ctx.fill();
    ctx.fillStyle = p.deskTop;
    roundRect(ctx, rect.x + 60, rect.y + 161, 100, 28, 10);
    ctx.fill();
    ctx.strokeStyle = p.deskEdge;
    ctx.lineWidth = 1.5;
    roundRect(ctx, rect.x + 60, rect.y + 161, 100, 28, 10);
    ctx.stroke();

    drawCeramicMug(ctx, rect.x + 74, rect.y + 174, timeSec, animate, p);
    drawNewspaper(ctx, rect.x + 92, rect.y + 165, hoveredKey === 'prop:newspaper', p);
    drawCeramicMug(ctx, rect.x + 146, rect.y + 176, timeSec + 1.2, animate, p);

    // Café Espresso Bar Counter + Chrome Espresso Machine + Cookie Jar
    const barX = rect.x + 206;
    const barY = rect.y + 52;
    ctx.save();
    ctx.fillStyle = 'rgba(0,0,0,0.15)';
    roundRect(ctx, barX + 2, barY + 4, 68, 34, 6);
    ctx.fill();
    ctx.fillStyle = p.deskEdge;
    roundRect(ctx, barX, barY, 68, 34, 6);
    ctx.fill();
    ctx.fillStyle = p.isDark ? '#3a3530' : '#efe8de';
    roundRect(ctx, barX + 2, barY + 2, 64, 28, 5);
    ctx.fill();
    // Dual-group Chrome Espresso Machine
    ctx.fillStyle = p.isDark ? '#66625d' : '#494541';
    roundRect(ctx, barX + 8, barY + 5, 32, 20, 4);
    ctx.fill();
    ctx.fillStyle = '#d4d0c8';
    ctx.fillRect(barX + 11, barY + 7, 26, 4);
    // Pressure dial & ready LED
    ctx.fillStyle = '#faf9f5';
    ctx.beginPath();
    ctx.arc(barX + 20, barY + 16, 3, 0, Math.PI * 2);
    ctx.fill();
    ctx.fillStyle = p.cool;
    ctx.beginPath();
    ctx.arc(barX + 33, barY + 15, 2.2, 0, Math.PI * 2);
    ctx.fill();
    // Glass cookie jar
    ctx.fillStyle = 'rgba(232,165,90,0.35)';
    ctx.beginPath();
    ctx.arc(barX + 53, barY + 16, 7, 0, Math.PI * 2);
    ctx.fill();
    ctx.fillStyle = '#c48347';
    ctx.beginPath();
    ctx.arc(barX + 51, barY + 17, 2.2, 0, Math.PI * 2);
    ctx.arc(barX + 55, barY + 15, 2.2, 0, Math.PI * 2);
    ctx.fill();
    if (hoveredKey === 'prop:coffee-machine') {
      ctx.strokeStyle = p.primary;
      ctx.lineWidth = 2;
      roundRect(ctx, barX - 2, barY - 2, 72, 38, 7);
      ctx.stroke();
    }
    ctx.restore();

    // Detailed Water Cooler Dispenser
    const wcX = rect.x + 276;
    const wcY = rect.y + 52;
    ctx.save();
    ctx.fillStyle = p.isDark ? '#383633' : '#f2efe9';
    roundRect(ctx, wcX + 4, wcY + 4, 26, 28, 6);
    ctx.fill();
    ctx.strokeStyle = p.line;
    ctx.lineWidth = 1;
    ctx.stroke();
    // Translucent blue water bottle jug
    ctx.fillStyle = p.isDark ? 'rgba(93,184,166,0.42)' : 'rgba(7,97,209,0.26)';
    ctx.beginPath();
    ctx.arc(wcX + 17, wcY + 16, 9.5, 0, Math.PI * 2);
    ctx.fill();
    ctx.strokeStyle = p.info;
    ctx.lineWidth = 1.4;
    ctx.stroke();
    // Hot & cold taps
    ctx.fillStyle = p.hot;
    ctx.fillRect(wcX + 12, wcY + 28, 3, 3);
    ctx.fillStyle = p.info;
    ctx.fillRect(wcX + 19, wcY + 28, 3, 3);
    if (hoveredKey === 'prop:water-cooler') {
      ctx.strokeStyle = p.primary;
      ctx.lineWidth = 2;
      roundRect(ctx, wcX, wcY, 34, 34, 7);
      ctx.stroke();
    }
    ctx.restore();

    // Round Bistro Table with Two Wooden Stools
    ctx.fillStyle = p.chair;
    ctx.beginPath();
    ctx.arc(rect.x + 266, rect.y + 172, 8, 0, Math.PI * 2);
    ctx.arc(rect.x + 330, rect.y + 172, 8, 0, Math.PI * 2);
    ctx.fill();
    ctx.fillStyle = 'rgba(0,0,0,0.14)';
    ctx.beginPath();
    ctx.arc(rect.x + 299, rect.y + 175, 22, 0, Math.PI * 2);
    ctx.fill();
    ctx.fillStyle = p.deskTop;
    ctx.beginPath();
    ctx.arc(rect.x + 298, rect.y + 172, 22, 0, Math.PI * 2);
    ctx.fill();
    ctx.strokeStyle = p.deskEdge;
    ctx.lineWidth = 2;
    ctx.stroke();
  } else {
    drawNewspaper(ctx, rect.x + 202, rect.y + 96, hoveredKey === 'prop:newspaper', p);
  }

  // Framed Cork Bulletin Board with Sticky Notes & Pushpins
  const latestFailed = Boolean(recentTasks && recentTasks.length > 0 && recentTasks[0].status === 4);
  ctx.save();
  ctx.fillStyle = p.deskEdge;
  roundRect(ctx, bulletin.x, bulletin.y, bulletin.w, bulletin.h, 8);
  ctx.fill();
  ctx.fillStyle = p.isDark ? '#332920' : '#ebd9c0';
  roundRect(ctx, bulletin.x + 4, bulletin.y + 4, bulletin.w - 8, bulletin.h - 8, 5);
  ctx.fill();
  if (hoveredKey === 'prop:bulletin') {
    ctx.strokeStyle = p.primary;
    ctx.lineWidth = 2.2;
    roundRect(ctx, bulletin.x - 1, bulletin.y - 1, bulletin.w + 2, bulletin.h + 2, 9);
    ctx.stroke();
  }
  const noteColors = ['#88d49e', '#f5cb7d', '#89c4e1', '#ee9b86'];
  const noteCount = compactLounge ? 3 : 4;
  const noteStep = compactLounge ? 28 : 34;
  for (let i = 0; i < noteCount; i++) {
    const nx = bulletin.x + 12 + i * noteStep;
    const ny = bulletin.y + (compactLounge ? 23 : 27);
    ctx.save();
    ctx.translate(nx + 10, ny + 9);
    ctx.rotate((i % 2 === 0 ? -1 : 1) * 0.05);
    ctx.fillStyle = noteColors[i];
    roundRect(ctx, -10, -9, 20, 18, 2);
    ctx.fill();
    // Red pushpin
    ctx.fillStyle = p.hot;
    ctx.beginPath();
    ctx.arc(0, -6, 2, 0, Math.PI * 2);
    ctx.fill();
    ctx.restore();
  }
  if (latestFailed) {
    ctx.fillStyle = p.hot;
    ctx.beginPath();
    ctx.arc(bulletin.x + bulletin.w - 11, bulletin.y + 11, 4.5, 0, Math.PI * 2);
    ctx.fill();
  }
  ctx.restore();

  drawLushPlant(ctx, rect.x + 22, rect.y + (compactLounge ? 58 : 60), compactLounge ? 9 : 11.5, p);
  if (!compactLounge) drawLushPlant(ctx, rect.x + rect.w - 22, rect.y + 198, 11.5, p);
}

function drawRestroom(
  ctx: CanvasRenderingContext2D,
  rect: Rect,
  occupiedCount: number,
  p: StudioPalette,
  hoveredKey: string | null,
) {
  const hasOffline = occupiedCount > 0;
  drawRoomShell(ctx, rect, p.tileWc, hasOffline ? p.hot : p.info, 'bottom', rect.x + rect.w / 2, p, hoveredKey === 'prop:restroom-info', 18);

  // Mirror sheen strip along top wall
  ctx.fillStyle = p.isDark ? 'rgba(170,220,235,0.12)' : 'rgba(130,190,210,0.28)';
  roundRect(ctx, rect.x + 28, rect.y + 38, rect.w - 56, 5, 2.5);
  ctx.fill();

  // Marble Vanity Counter + Dual Undermount Sinks + Chrome Faucets
  ctx.save();
  ctx.fillStyle = p.isDark ? '#32393c' : '#dfe8ea';
  roundRect(ctx, rect.x + 22, rect.y + 45, rect.w - 44, 24, 6);
  ctx.fill();
  if (hoveredKey === 'prop:restroom-info') {
    ctx.strokeStyle = p.primary;
    ctx.lineWidth = 1.8;
    roundRect(ctx, rect.x + 21, rect.y + 44, rect.w - 42, 26, 7);
    ctx.stroke();
  }
  for (const frac of [0.32, 0.68]) {
    const sx = rect.x + rect.w * frac;
    ctx.fillStyle = p.paper;
    ctx.beginPath();
    ctx.ellipse(sx, rect.y + 58, 11, 6.5, 0, 0, Math.PI * 2);
    ctx.fill();
    ctx.strokeStyle = p.line;
    ctx.lineWidth = 1;
    ctx.stroke();
    // Chrome faucet
    ctx.fillStyle = '#9aa3a8';
    ctx.fillRect(sx - 1.5, rect.y + 48, 3, 5);
  }
  ctx.restore();

  // 3 Private Stalls with Framed Doors & Live Vacant/Occupied Locks!
  const stallCount = 3;
  const stallW = Math.floor((rect.w - 36) / stallCount);
  for (let i = 0; i < stallCount; i++) {
    const sx = rect.x + 18 + i * stallW;
    const sy = rect.y + 84;
    const occupied = i < occupiedCount;

    ctx.save();
    ctx.fillStyle = occupied
      ? p.isDark
        ? 'rgba(222,91,91,0.13)'
        : 'rgba(184,37,37,0.07)'
      : p.isDark
        ? 'rgba(255,255,255,0.03)'
        : 'rgba(255,255,255,0.62)';
    roundRect(ctx, sx + 3, sy, stallW - 6, 66, 7);
    ctx.fill();
    ctx.strokeStyle = occupied ? p.hot : p.line;
    ctx.lineWidth = occupied ? 1.6 : 1.1;
    roundRect(ctx, sx + 3, sy, stallW - 6, 66, 7);
    ctx.stroke();

    // Stall door panel along bottom of stall + green/red latch dot
    ctx.fillStyle = p.isDark ? '#2d3336' : '#cfd9dc';
    roundRect(ctx, sx + 7, sy + 58, stallW - 14, 6, 2);
    ctx.fill();
    ctx.fillStyle = occupied ? p.hot : p.cool;
    ctx.beginPath();
    ctx.arc(sx + stallW - 12, sy + 61, 2.3, 0, Math.PI * 2);
    ctx.fill();

    if (!occupied) {
      ctx.fillStyle = p.paper;
      ctx.beginPath();
      ctx.ellipse(sx + stallW / 2, sy + 24, 8.5, 10.5, 0, 0, Math.PI * 2);
      ctx.fill();
      ctx.strokeStyle = p.line;
      ctx.lineWidth = 1;
      ctx.stroke();
    }
    ctx.restore();
  }
}

function drawDepartmentRoomBase(
  ctx: CanvasRenderingContext2D,
  room: RoomPlacement,
  p: StudioPalette,
  timeSec: number,
  animate: boolean,
  activeTaskHosts: Set<string>,
  selectedHostId: string | null,
  selectedClusterId: number | null,
  hoveredKey: string | null,
  now: number,
) {
  const isCluster = room.zone.id !== null;
  const accent =
    room.summary.mood === 'alert'
      ? p.hot
      : room.summary.mood === 'busy'
        ? p.warm
        : room.summary.mood === 'nominal'
          ? p.cool
          : p.muted;
  const highlighted = (isCluster && selectedClusterId === room.zone.id) || hoveredKey === `zone:${room.zoneKey}`;

  drawRoomShell(ctx, room.rect, p.carpetDept, accent, 'top', room.doorX, p, highlighted, 32);

  // Small supervisor podium/desk on empty clusters or reception desk on Open Area
  if (isCluster && room.desks.length === 0) {
    ctx.fillStyle = p.deskTop;
    roundRect(ctx, room.supervisorDesk.x - 24, room.supervisorDesk.y + 8, 48, 20, 5);
    ctx.fill();
    drawCeramicMug(ctx, room.supervisorDesk.x + 12, room.supervisorDesk.y + 17, timeSec, animate, p);
  } else if (!isCluster) {
    ctx.fillStyle = p.deskTop;
    roundRect(ctx, room.rect.x + room.rect.w - 118, room.rect.y + 38, 92, 22, 6);
    ctx.fill();
    ctx.fillStyle = p.deskEdge;
    ctx.fillRect(room.rect.x + room.rect.w - 116, room.rect.y + 56, 88, 4);
  }

  // Lush corner plants
  drawLushPlant(ctx, room.rect.x + 18, room.rect.y + room.rect.h - 18, 10, p);
  drawLushPlant(ctx, room.rect.x + room.rect.w - 18, room.rect.y + room.rect.h - 18, 10, p);

  // Cubicle furniture (characters are drawn in the Y-sorted pass!)
  for (const desk of room.desks) {
    drawWorkstationCubicleFurniture(
      ctx,
      desk.rect,
      desk.host,
      activeTaskHosts.has(desk.host.id),
      selectedHostId === desk.host.id,
      hoveredKey === `host:${desk.host.id}`,
      p,
      timeSec,
      animate,
      now,
    );
  }
}

function drawWorkstationCubicleFurniture(
  ctx: CanvasRenderingContext2D,
  rect: Rect,
  host: Agent,
  hasActiveTask: boolean,
  selected: boolean,
  hovered: boolean,
  p: StudioPalette,
  timeSec: number,
  animate: boolean,
  now: number,
) {
  const mood = employeeMood(host, now);
  const loc = employeeLocation(host, now, hasActiveTask);
  const state = hostState(host, now);
  const bottleneck = hostBottleneck(host, now);
  const toneColor =
    mood === 'overheated'
      ? p.hot
      : mood === 'busy' || mood === 'unstable'
        ? p.warm
        : mood === 'relaxed'
          ? p.cool
          : p.muted;

  ctx.save();
  // Cubicle floor mat
  ctx.fillStyle = selected
    ? p.isDark
      ? 'rgba(204,120,92,0.14)'
      : 'rgba(204,120,92,0.10)'
    : hovered
      ? p.isDark
        ? 'rgba(255,255,255,0.055)'
        : 'rgba(20,20,19,0.035)'
      : p.isDark
        ? 'rgba(255,255,255,0.025)'
        : 'rgba(255,255,255,0.62)';
  roundRect(ctx, rect.x, rect.y, rect.w, rect.h, 11);
  ctx.fill();

  // U-shaped frosted cubicle screen + corner aluminum posts
  ctx.strokeStyle = selected ? p.primary : hovered ? toneColor : p.glassBorder;
  ctx.lineWidth = selected || hovered ? 2.2 : 1.6;
  ctx.beginPath();
  ctx.moveTo(rect.x, rect.y + rect.h - 22);
  ctx.lineTo(rect.x, rect.y + 9);
  ctx.quadraticCurveTo(rect.x, rect.y, rect.x + 9, rect.y);
  ctx.lineTo(rect.x + rect.w - 9, rect.y);
  ctx.quadraticCurveTo(rect.x + rect.w, rect.y, rect.x + rect.w, rect.y + 9);
  ctx.lineTo(rect.x + rect.w, rect.y + rect.h - 22);
  ctx.stroke();

  // Wood-grain office desk
  const dx = rect.x + 14;
  const dy = rect.y + 9;
  const dw = rect.w - 28;
  const dh = 27;
  ctx.fillStyle = 'rgba(0,0,0,0.12)';
  roundRect(ctx, dx + 1, dy + 3, dw, dh, 5);
  ctx.fill();
  ctx.fillStyle = p.deskTop;
  roundRect(ctx, dx, dy, dw, dh, 5);
  ctx.fill();
  ctx.fillStyle = p.deskEdge;
  roundRect(ctx, dx + 1, dy + dh - 4, dw - 2, 4, 2);
  ctx.fill();

  // Soft monitor screen light-spill cone onto the desk!
  const screenOn = state === 'online' || state === 'unstable';
  const screenAlpha = animate && mood === 'overheated' ? 0.65 + 0.35 * Math.sin(timeSec * 8) : 1;
  const screenTone = mood === 'puzzled' ? p.muted : toneColor;
  if (screenOn) {
    ctx.fillStyle = screenTone;
    ctx.globalAlpha = (p.isDark ? 0.14 : 0.08) * screenAlpha;
    ctx.beginPath();
    ctx.moveTo(dx + dw / 2 - 22, dy + 16);
    ctx.lineTo(dx + dw / 2 + 22, dy + 16);
    ctx.lineTo(dx + dw / 2 + 32, dy + dh - 2);
    ctx.lineTo(dx + dw / 2 - 32, dy + dh - 2);
    ctx.closePath();
    ctx.fill();
    ctx.globalAlpha = 1;
  }

  // Single or Dual (>=8C) Widescreen Monitors
  if ((host.cpuCores ?? 0) >= 8) {
    drawMiniMonitor(ctx, dx + dw / 2 - 31, dy + 3, 28, 13, screenTone, screenOn, p, screenAlpha);
    drawMiniMonitor(ctx, dx + dw / 2 + 3, dy + 3, 28, 13, screenTone, screenOn, p, screenAlpha);
  } else {
    drawMiniMonitor(ctx, dx + dw / 2 - 19, dy + 3, 38, 14, screenTone, screenOn, p, screenAlpha);
  }

  // Keyboard & tiny mouse on mousepad
  ctx.fillStyle = p.isDark ? '#23211e' : '#4a4642';
  roundRect(ctx, dx + dw / 2 - 12, dy + 19, 22, 4.5, 1.5);
  ctx.fill();
  ctx.fillStyle = p.isDark ? 'rgba(255,255,255,0.12)' : 'rgba(20,20,19,0.14)';
  roundRect(ctx, dx + dw / 2 + 13, dy + 18, 7, 6, 2);
  ctx.fill();

  // Tiny desk succulent on left corner
  ctx.fillStyle = p.primary;
  ctx.beginPath();
  ctx.arc(dx + 10, dy + 12, 3.5, 0, Math.PI * 2);
  ctx.fill();
  ctx.fillStyle = p.cool;
  ctx.beginPath();
  ctx.arc(dx + 10, dy + 11, 2.5, 0, Math.PI * 2);
  ctx.fill();

  if (loc === 'lounge') {
    drawCeramicMug(ctx, dx + dw - 14, dy + 15, timeSec, animate, p);
  } else if (loc === 'restroom') {
    ctx.fillStyle = p.paper;
    roundRect(ctx, dx + dw - 27, dy + 8, 22, 11, 2);
    ctx.fill();
    ctx.strokeStyle = p.hot;
    ctx.lineWidth = 1;
    ctx.stroke();
    ctx.fillStyle = p.hot;
    ctx.font = '700 7px ui-monospace, monospace';
    ctx.fillText('OFF', dx + dw - 24, dy + 16);
  }

  // Ergonomic Task Chair (seat + curved backrest)
  const cx = rect.x + rect.w / 2;
  const cy = rect.y + 47;
  ctx.fillStyle = 'rgba(0,0,0,0.16)';
  ctx.beginPath();
  ctx.ellipse(cx, cy + 7, 12, 5, 0, 0, Math.PI * 2);
  ctx.fill();
  ctx.fillStyle = p.chair;
  ctx.beginPath();
  ctx.arc(cx, cy + 3, 10.5, 0, Math.PI * 2);
  ctx.fill();
  ctx.strokeStyle = p.isDark ? '#5c564f' : '#6c655c';
  ctx.lineWidth = 2.5;
  ctx.beginPath();
  ctx.arc(cx, cy + 4, 11, Math.PI * 0.15, Math.PI * 0.85);
  ctx.stroke();

  // Bottleneck badge on cubicle corner when overheated
  if (mood === 'overheated' && bottleneck) {
    ctx.fillStyle = p.hot;
    roundRect(ctx, rect.x + rect.w - 36, rect.y + 5, 30, 14, 4);
    ctx.fill();
    ctx.fillStyle = '#ffffff';
    ctx.font = '700 8px ui-monospace, monospace';
    ctx.textAlign = 'center';
    ctx.fillText(bottleneck.toUpperCase(), rect.x + rect.w - 21, rect.y + 15);
    ctx.textAlign = 'left';
  }

  if (mood === 'unstable') {
    const blink = !animate || Math.sin(timeSec * 5) > -0.2;
    if (blink) {
      ctx.fillStyle = p.warm;
      ctx.fillRect(rect.x + rect.w - 24, rect.y + 11, 3, 4);
      ctx.fillRect(rect.x + rect.w - 19, rect.y + 8, 3, 7);
      ctx.fillStyle = p.line;
      ctx.fillRect(rect.x + rect.w - 14, rect.y + 5, 3, 10);
    }
  }

  if (hasActiveTask) {
    ctx.fillStyle = p.info;
    roundRect(ctx, rect.x + 6, rect.y + 5, 14, 14, 4);
    ctx.fill();
    ctx.fillStyle = '#ffffff';
    ctx.beginPath();
    ctx.moveTo(rect.x + 11, rect.y + 8.5);
    ctx.lineTo(rect.x + 11, rect.y + 15.5);
    ctx.lineTo(rect.x + 16.5, rect.y + 12);
    ctx.fill();
  }

  // Crisp 3-bar telemetry progress along bottom of cubicle
  const [cpu, mem, disk] = hostMetrics(host, now);
  const barW = Math.floor((rect.w - 30) / 3);
  [cpu, mem, disk].forEach((v, idx) => {
    const bx = rect.x + 11 + idx * (barW + 4);
    const by = rect.y + rect.h - 9;
    ctx.fillStyle = p.isDark ? 'rgba(255,255,255,0.09)' : 'rgba(20,20,19,0.09)';
    roundRect(ctx, bx, by, barW, 4, 2);
    ctx.fill();
    if (v !== null) {
      ctx.fillStyle = v >= 80 ? p.hot : v >= 50 ? p.warm : p.cool;
      roundRect(ctx, bx, by, Math.max(2, (Math.min(100, v) / 100) * barW), 4, 2);
      ctx.fill();
    }
  });

  ctx.restore();
}

function drawSupervisorActor(
  ctx: CanvasRenderingContext2D,
  sup: { x: number; y: number; facingRight: boolean; mood: SupervisorMood; state: string; walkPhase: number; blinkTimer: number },
  walking: boolean,
  highlighted: boolean,
  p: StudioPalette,
) {
  const badgeColor =
    sup.mood === 'alert' ? p.hot : sup.mood === 'busy' ? p.warm : sup.mood === 'unconfirmed' ? p.info : p.cool;

  drawArticulatedCharacter(ctx, {
    x: sup.x,
    y: sup.y,
    facingRight: sup.facingRight,
    hairStyle: 3,
    hairColor: '#2d241e',
    shirtColor: p.isDark ? '#2f434d' : '#2b4a59',
    tieColor: badgeColor,
    skinColor: p.skin,
    accessory: 'headphones',
    mood: sup.mood === 'alert' ? 'busy' : 'relaxed',
    walking,
    walkPhase: sup.walkPhase,
    blinking: sup.blinkTimer < 0,
    highlighted,
    handProp:
      sup.state === 'coffee_break' || sup.state === 'empty_idle'
        ? 'coffee'
        : sup.mood === 'alert'
          ? 'flag'
          : 'clipboard',
    p,
  });
}

function drawArticulatedCharacter(
  ctx: CanvasRenderingContext2D,
  opts: {
    x: number;
    y: number;
    facingRight: boolean;
    hairStyle: number;
    hairColor: string;
    shirtColor: string;
    tieColor?: string;
    skinColor: string;
    accessory: 'none' | 'glasses' | 'headphones' | 'cap';
    mood: string;
    isBoss?: boolean;
    walking?: boolean;
    typing?: boolean;
    walkPhase: number;
    blinking: boolean;
    highlighted: boolean;
    handProp: 'none' | 'coffee' | 'clipboard' | 'flag' | 'phone';
    p: StudioPalette;
  },
) {
  const {
    x,
    y,
    facingRight,
    hairStyle,
    hairColor,
    shirtColor,
    tieColor,
    skinColor,
    accessory,
    mood,
    isBoss,
    walking,
    typing,
    walkPhase,
    blinking,
    highlighted,
    handProp,
    p,
  } = opts;

  const r = isBoss ? 8.2 : 7.2;
  const step = walking ? Math.sin(walkPhase) : 0;

  ctx.save();
  ctx.translate(x, y);

  // Soft ground shadow
  ctx.fillStyle = 'rgba(0,0,0,0.20)';
  ctx.beginPath();
  ctx.ellipse(0, 12, r + 3, 3.8, 0, 0, Math.PI * 2);
  ctx.fill();

  // Selection / hover halo ring
  if (highlighted) {
    ctx.strokeStyle = p.primary;
    ctx.lineWidth = 2;
    ctx.beginPath();
    ctx.arc(0, -1, 17, 0, Math.PI * 2);
    ctx.stroke();
  }

  ctx.scale(facingRight ? 1 : -1, 1);

  // Legs (visible when walking!)
  if (walking) {
    ctx.fillStyle = p.isDark ? '#1d1b19' : '#2f2c29';
    roundRect(ctx, -5.5, 6 + step * 2.8, 4.2, 7.5, 2);
    ctx.fill();
    roundRect(ctx, 1.3, 6 - step * 2.8, 4.2, 7.5, 2);
    ctx.fill();
  }

  // Torso / Jacket
  ctx.fillStyle = shirtColor;
  roundRect(ctx, -r - 2, -2, (r + 2) * 2, isBoss ? 12 : 10.5, 5);
  ctx.fill();

  // Collar & Tie
  if (tieColor) {
    ctx.fillStyle = '#faf9f5';
    ctx.fillRect(-2.4, -2, 4.8, 4.5);
    ctx.fillStyle = tieColor;
    ctx.fillRect(-1, -1, 2, 7.5);
  }

  // Swinging / Typing Arms
  const armOffset = walking ? -step * 2.5 : typing ? Math.sin(walkPhase * 5) * 1.5 : 0;
  ctx.fillStyle = skinColor;
  ctx.beginPath();
  ctx.arc(-r - 1.5, 3 + armOffset, 2.4, 0, Math.PI * 2);
  ctx.arc(r + 1.5, 3 - armOffset, 2.4, 0, Math.PI * 2);
  ctx.fill();

  // Head with subtle top-left warm highlight
  ctx.fillStyle = skinColor;
  ctx.beginPath();
  ctx.arc(0, -r, r, 0, Math.PI * 2);
  ctx.fill();

  // Overheated rosy cheeks
  if (mood === 'overheated') {
    ctx.fillStyle = p.hot;
    ctx.globalAlpha = 0.45;
    ctx.beginPath();
    ctx.arc(-3.2, -r + 2.6, 2.1, 0, Math.PI * 2);
    ctx.arc(3.8, -r + 2.6, 2.1, 0, Math.PI * 2);
    ctx.fill();
    ctx.globalAlpha = 1;
  }

  // Varied Hairstyles
  ctx.fillStyle = hairColor;
  ctx.beginPath();
  ctx.arc(0, -r - 1.2, r + 0.6, Math.PI * 0.92, Math.PI * 2.08);
  ctx.fill();
  if (hairStyle === 1) {
    // Cute top bun
    ctx.beginPath();
    ctx.arc(-1, -r * 2 - 1, 3.4, 0, Math.PI * 2);
    ctx.fill();
  } else if (hairStyle === 2) {
    // Bob side locks
    roundRect(ctx, -r - 0.5, -r - 1, 3, 7, 1.5);
    ctx.fill();
  } else if (hairStyle === 4) {
    // Ponytail on back
    ctx.beginPath();
    ctx.arc(-r - 1, -r - 1, 3, 0, Math.PI * 2);
    ctx.fill();
  }

  // Accessories
  if (accessory === 'cap') {
    ctx.fillStyle = p.primary;
    roundRect(ctx, -r - 0.5, -r * 2, r * 2 + 4, 4.5, 2);
    ctx.fill();
  } else if (accessory === 'headphones') {
    ctx.strokeStyle = '#252320';
    ctx.lineWidth = 1.8;
    ctx.beginPath();
    ctx.arc(0, -r - 0.5, r + 1.3, Math.PI * 1.05, Math.PI * 1.95);
    ctx.stroke();
    ctx.fillStyle = p.info;
    roundRect(ctx, -r - 2.5, -r - 2, 3, 5.5, 1.5);
    ctx.fill();
  }

  // Eyes (with natural blinking!)
  if (accessory === 'glasses') {
    ctx.strokeStyle = '#252320';
    ctx.lineWidth = 1.2;
    ctx.strokeRect(-3.8, -r - 1, 3.8, 3);
    ctx.strokeRect(1.4, -r - 1, 3.8, 3);
    ctx.beginPath();
    ctx.moveTo(0, -r + 0.5);
    ctx.lineTo(1.4, -r + 0.5);
    ctx.stroke();
  } else if (blinking) {
    ctx.strokeStyle = '#181715';
    ctx.lineWidth = 1.2;
    ctx.beginPath();
    ctx.moveTo(-3.2, -r + 0.5);
    ctx.lineTo(-1, -r + 0.5);
    ctx.moveTo(1.8, -r + 0.5);
    ctx.lineTo(4, -r + 0.5);
    ctx.stroke();
  } else {
    ctx.fillStyle = '#181715';
    ctx.beginPath();
    ctx.arc(-2, -r + 0.3, 1.15, 0, Math.PI * 2);
    ctx.arc(3, -r + 0.3, 1.15, 0, Math.PI * 2);
    ctx.fill();
  }

  // Hand-held Props
  if (handProp === 'coffee') {
    ctx.fillStyle = '#ffffff';
    roundRect(ctx, r + 1, 0, 5.5, 6, 1.5);
    ctx.fill();
    ctx.fillStyle = '#6b4423';
    ctx.fillRect(r + 2, 1, 3.5, 2);
  } else if (handProp === 'clipboard') {
    ctx.fillStyle = p.deskTop;
    roundRect(ctx, r + 1, -2, 6.5, 8.5, 1.5);
    ctx.fill();
    ctx.fillStyle = '#faf9f5';
    ctx.fillRect(r + 2.2, -0.5, 4, 5.5);
  } else if (handProp === 'flag') {
    ctx.fillStyle = p.ink;
    ctx.fillRect(r + 2, -14, 1.5, 18);
    ctx.fillStyle = p.hot;
    roundRect(ctx, r + 3.5, -14, 8.5, 5.5, 1);
    ctx.fill();
  } else if (handProp === 'phone') {
    ctx.fillStyle = p.hot;
    roundRect(ctx, r - 1, -r - 1, 3.5, 7, 1.5);
    ctx.fill();
  }

  ctx.restore();
}

function drawSpeechBubble(ctx: CanvasRenderingContext2D, x: number, y: number, text: string, p: StudioPalette) {
  ctx.save();
  ctx.font = '600 9px -apple-system, BlinkMacSystemFont, "Noto Sans CJK SC", sans-serif';
  const tw = ctx.measureText(text).width;
  const bw = Math.max(20, tw + 12);
  const bh = 16;
  const bx = x - bw / 2;
  const by = y - bh;

  ctx.fillStyle = p.isDark ? 'rgba(37, 35, 32, 0.94)' : 'rgba(255, 255, 255, 0.95)';
  roundRect(ctx, bx, by, bw, bh, 8);
  ctx.fill();
  ctx.strokeStyle = p.primary;
  ctx.lineWidth = 1;
  roundRect(ctx, bx, by, bw, bh, 8);
  ctx.stroke();

  // Pointer triangle
  ctx.fillStyle = p.isDark ? 'rgba(37, 35, 32, 0.94)' : 'rgba(255, 255, 255, 0.95)';
  ctx.beginPath();
  ctx.moveTo(x - 3, by + bh);
  ctx.lineTo(x + 3, by + bh);
  ctx.lineTo(x, by + bh + 4);
  ctx.closePath();
  ctx.fill();

  ctx.fillStyle = p.ink;
  ctx.textAlign = 'center';
  ctx.fillText(text, x, by + 11.5);
  ctx.restore();
}

function drawParticles(ctx: CanvasRenderingContext2D, particles: OfficeSimulation['particles']) {
  for (const pt of particles) {
    const t = Math.max(0, 1 - pt.life / pt.maxLife);
    ctx.save();
    ctx.globalAlpha = t * 0.85;
    if (pt.kind === 'heart') {
      ctx.fillStyle = pt.color;
      ctx.font = '700 10px sans-serif';
      ctx.fillText('♥', pt.x, pt.y);
    } else if (pt.kind === 'sweat') {
      ctx.fillStyle = pt.color;
      ctx.beginPath();
      ctx.arc(pt.x, pt.y, 2.2, 0, Math.PI * 2);
      ctx.fill();
    } else if (pt.kind === 'bubble') {
      ctx.strokeStyle = pt.color;
      ctx.lineWidth = 1;
      ctx.beginPath();
      ctx.arc(pt.x, pt.y, 2, 0, Math.PI * 2);
      ctx.stroke();
    } else {
      ctx.fillStyle = pt.color;
      ctx.beginPath();
      ctx.arc(pt.x, pt.y, 2 + (1 - t) * 1.5, 0, Math.PI * 2);
      ctx.fill();
    }
    ctx.restore();
  }
}

function drawMiniMonitor(
  ctx: CanvasRenderingContext2D,
  x: number,
  y: number,
  w: number,
  h: number,
  tone: string,
  on: boolean,
  p: StudioPalette,
  alpha = 1,
) {
  // Stand base
  ctx.fillStyle = p.isDark ? '#141312' : '#3a3632';
  ctx.fillRect(x + w / 2 - 4, y + h, 8, 2);
  // Bezel
  ctx.fillStyle = p.isDark ? '#11100f' : '#2a2724';
  roundRect(ctx, x, y, w, h, 3);
  ctx.fill();
  if (on) {
    ctx.save();
    ctx.fillStyle = tone;
    ctx.globalAlpha = (p.isDark ? 0.36 : 0.26) * alpha;
    ctx.fillRect(x + 2, y + 2, w - 4, h - 4);
    ctx.globalAlpha = 0.88 * alpha;
    ctx.fillRect(x + 4, y + 4, w * 0.46, 2);
    ctx.fillRect(x + 4, y + 8, w * 0.68, 2);
    ctx.restore();
  } else {
    ctx.fillStyle = p.isDark ? '#1a1917' : '#3d3a36';
    ctx.fillRect(x + 2, y + 2, w - 4, h - 4);
  }
}

function drawCeramicMug(ctx: CanvasRenderingContext2D, x: number, y: number, timeSec: number, animate: boolean, p: StudioPalette) {
  ctx.save();
  // Saucer
  ctx.fillStyle = p.isDark ? 'rgba(255,255,255,0.16)' : 'rgba(20,20,19,0.12)';
  ctx.beginPath();
  ctx.arc(x, y + 0.5, 5.6, 0, Math.PI * 2);
  ctx.fill();
  // Cup
  ctx.fillStyle = '#faf9f5';
  ctx.beginPath();
  ctx.arc(x, y, 4.2, 0, Math.PI * 2);
  ctx.fill();
  ctx.fillStyle = '#6f4522';
  ctx.beginPath();
  ctx.arc(x, y, 2.7, 0, Math.PI * 2);
  ctx.fill();
  if (animate) {
    const rise = (timeSec * 5) % 6;
    ctx.strokeStyle = p.muted;
    ctx.globalAlpha = Math.max(0.08, 0.5 - rise / 11);
    ctx.lineWidth = 1;
    ctx.beginPath();
    ctx.moveTo(x - 1, y - 4 - rise);
    ctx.quadraticCurveTo(x + 2, y - 6 - rise, x, y - 8 - rise);
    ctx.stroke();
  }
  ctx.restore();
}

/** Lush multi-leaf Monstera / Fiddle-Leaf plant in shaded terracotta pot (replaces old starfish plant!). */
function drawLushPlant(ctx: CanvasRenderingContext2D, x: number, y: number, r: number, p: StudioPalette) {
  ctx.save();
  // Soft floor shadow
  ctx.fillStyle = 'rgba(0,0,0,0.16)';
  ctx.beginPath();
  ctx.ellipse(x + 1, y + 3, r * 0.85, r * 0.55, 0, 0, Math.PI * 2);
  ctx.fill();

  // Terracotta pot rim & dark soil
  ctx.fillStyle = p.primary;
  ctx.beginPath();
  ctx.arc(x, y + 1, r * 0.64, 0, Math.PI * 2);
  ctx.fill();
  ctx.fillStyle = '#3b2b20';
  ctx.beginPath();
  ctx.arc(x, y + 1, r * 0.46, 0, Math.PI * 2);
  ctx.fill();

  // Layered two-tone botanical leaves
  const leafAngles = [-2.4, -1.2, -0.2, 0.9, 2.0];
  leafAngles.forEach((ang, i) => {
    ctx.save();
    ctx.translate(x, y);
    ctx.rotate(ang);
    ctx.fillStyle = i % 2 === 0 ? p.cool : p.isDark ? '#4a9c5d' : '#2e8b57';
    ctx.beginPath();
    ctx.moveTo(0, 0);
    ctx.quadraticCurveTo(r * 0.55, -r * 0.42, r * 0.92, 0);
    ctx.quadraticCurveTo(r * 0.55, r * 0.42, 0, 0);
    ctx.fill();
    // Leaf center vein
    ctx.strokeStyle = 'rgba(255,255,255,0.25)';
    ctx.lineWidth = 0.7;
    ctx.beginPath();
    ctx.moveTo(1.5, 0);
    ctx.lineTo(r * 0.72, 0);
    ctx.stroke();
    ctx.restore();
  });
  ctx.restore();
}

function drawNewspaper(ctx: CanvasRenderingContext2D, x: number, y: number, hovered: boolean, p: StudioPalette) {
  ctx.save();
  ctx.translate(x, y);
  ctx.rotate(-0.07);
  ctx.fillStyle = 'rgba(0,0,0,0.15)';
  roundRect(ctx, 1.5, 2, 34, 21, 2.5);
  ctx.fill();
  ctx.fillStyle = p.isDark ? '#ebe4d8' : '#fffdf9';
  roundRect(ctx, 0, 0, 34, 21, 2.5);
  ctx.fill();
  ctx.strokeStyle = hovered ? p.primary : 'rgba(60,50,40,0.32)';
  ctx.lineWidth = hovered ? 2 : 1;
  roundRect(ctx, 0, 0, 34, 21, 2.5);
  ctx.stroke();
  // Masthead banner + two-column print + photo block
  ctx.fillStyle = p.primary;
  ctx.fillRect(3, 3, 28, 3);
  ctx.fillStyle = '#575049';
  ctx.fillRect(3, 8, 14, 2);
  ctx.fillRect(3, 12, 13, 1.6);
  ctx.fillRect(3, 15.5, 14, 1.6);
  ctx.fillStyle = p.info;
  ctx.globalAlpha = 0.68;
  roundRect(ctx, 19.5, 8, 11.5, 9.5, 1.5);
  ctx.fill();
  ctx.restore();
}

function drawCorridorPrinter(ctx: CanvasRenderingContext2D, x: number, y: number, hovered: boolean, p: StudioPalette) {
  ctx.save();
  ctx.fillStyle = 'rgba(0,0,0,0.16)';
  roundRect(ctx, x + 2, y + 3, 44, 29, 6);
  ctx.fill();
  ctx.fillStyle = p.isDark ? '#3e3a36' : '#dad3c8';
  roundRect(ctx, x, y, 44, 28, 6);
  ctx.fill();
  // Top scanner glass lid bevel
  ctx.fillStyle = p.isDark ? '#2c2926' : '#c4bcb0';
  roundRect(ctx, x + 3, y + 3, 28, 13, 3);
  ctx.fill();
  ctx.strokeStyle = hovered ? p.primary : p.wall;
  ctx.lineWidth = hovered ? 2.2 : 1.2;
  roundRect(ctx, x, y, 44, 28, 6);
  ctx.stroke();
  // Output paper sheet with printed lines
  ctx.fillStyle = '#ffffff';
  roundRect(ctx, x + 9, y + 18, 24, 13, 1.5);
  ctx.fill();
  ctx.fillStyle = p.muted;
  ctx.fillRect(x + 12, y + 21, 16, 1.5);
  ctx.fillRect(x + 12, y + 24.5, 12, 1.5);
  // Touch panel & ready LED
  ctx.fillStyle = p.info;
  ctx.fillRect(x + 34, y + 5, 6, 4);
  ctx.fillStyle = p.cool;
  ctx.beginPath();
  ctx.arc(x + 37, y + 13, 2.2, 0, Math.PI * 2);
  ctx.fill();
  ctx.restore();
}

function drawWallClock(ctx: CanvasRenderingContext2D, x: number, y: number, nowMs: number, p: StudioPalette) {
  ctx.save();
  ctx.fillStyle = p.paper;
  ctx.beginPath();
  ctx.arc(x, y, 8.5, 0, Math.PI * 2);
  ctx.fill();
  ctx.strokeStyle = p.primary;
  ctx.lineWidth = 1.6;
  ctx.stroke();
  const dt = new Date(nowMs);
  const minAngle = (dt.getMinutes() / 60) * Math.PI * 2 - Math.PI / 2;
  const hrAngle = (((dt.getHours() % 12) + dt.getMinutes() / 60) / 12) * Math.PI * 2 - Math.PI / 2;
  ctx.strokeStyle = p.ink;
  ctx.lineWidth = 1.3;
  ctx.beginPath();
  ctx.moveTo(x, y);
  ctx.lineTo(x + Math.cos(hrAngle) * 4.2, y + Math.sin(hrAngle) * 4.2);
  ctx.stroke();
  ctx.strokeStyle = p.primary;
  ctx.lineWidth = 1;
  ctx.beginPath();
  ctx.moveTo(x, y);
  ctx.lineTo(x + Math.cos(minAngle) * 5.8, y + Math.sin(minAngle) * 5.8);
  ctx.stroke();
  ctx.restore();
}
