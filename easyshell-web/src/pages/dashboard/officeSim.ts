import type { Agent } from '../../types';
import type { BossMood, EmployeeLocation, EmployeeMood, SupervisorMood } from './officeModel';
import { employeeLocation, employeeMood, hostHeat } from './officeModel';
import type { OfficeFloorplan, Point, RoomPlacement } from './officeFloorplan';
import type { OfficeKey } from './officeKeys';

export interface SupervisorSim {
  zoneKey: string;
  clusterId: number;
  x: number;
  y: number;
  facingRight: boolean;
  mood: SupervisorMood;
  state: 'empty_idle' | 'walking' | 'inspecting' | 'coffee_break' | 'wc_check';
  waypoints: Point[];
  waitTimer: number;
  inspectHostId: string | null;
  lastVisitedIdx: number;
  tripsSinceBreak: number;
  bubble: string | null;
  bubbleTimer: number;
  walkPhase: number;
  blinkTimer: number;
  pausedByHover: boolean;
}

export interface EmployeeSim {
  hostId: string;
  x: number;
  y: number;
  facingRight: boolean;
  location: EmployeeLocation;
  mood: EmployeeMood;
  waypoints: Point[];
  walkPhase: number;
  blinkTimer: number;
  wanderTimer: number;
  loungeSpotIdx: number;
  bubble: string | null;
  bubbleTimer: number;
}

export interface BossSim {
  x: number;
  y: number;
  facingRight: boolean;
  mood: BossMood;
  state: 'desk' | 'wall_screen' | 'bookshelf' | 'pet_cat';
  waypoints: Point[];
  waitTimer: number;
  walkPhase: number;
  blinkTimer: number;
  bubble: string | null;
  bubbleTimer: number;
}

export interface SimParticle {
  kind: 'steam' | 'sweat' | 'heart' | 'spark' | 'bubble';
  x: number;
  y: number;
  vx: number;
  vy: number;
  life: number;
  maxLife: number;
  color: string;
}

export interface CatSim {
  x: number;
  y: number;
  tailPhase: number;
  purrTimer: number;
}

/** Deterministic PRNG helper seeded from string so initial offsets look organic without flicker. */
function seedFrom(key: string): number {
  let h = 2166136261;
  for (let i = 0; i < key.length; i++) {
    h ^= key.charCodeAt(i);
    h = Math.imul(h, 16777619);
  }
  return ((h >>> 0) % 1000) / 1000;
}

function moveToward(
  entity: { x: number; y: number; facingRight: boolean; walkPhase: number },
  waypoints: Point[],
  speed: number,
  dt: number,
): boolean {
  if (waypoints.length === 0) return true;
  const target = waypoints[0];
  const dx = target.x - entity.x;
  const dy = target.y - entity.y;
  const dist = Math.hypot(dx, dy);
  if (Math.abs(dx) > 1.5) entity.facingRight = dx >= 0;
  const step = speed * dt;
  if (dist <= step) {
    entity.x = target.x;
    entity.y = target.y;
    waypoints.shift();
    return waypoints.length === 0;
  }
  entity.x += (dx / dist) * step;
  entity.y += (dy / dist) * step;
  entity.walkPhase += dt * (speed / 7.5);
  return false;
}

/** Builds a clean doorway-respecting 2D corridor path between any two points in the office building. */
function buildCorridorPath(
  from: Point,
  fromDoorX: number | null,
  to: Point,
  toDoorX: number | null,
  corridorY: number,
): Point[] {
  const pts: Point[] = [];
  if (fromDoorX !== null) {
    pts.push({ x: fromDoorX, y: from.y });
    pts.push({ x: fromDoorX, y: corridorY });
  } else {
    pts.push({ x: from.x, y: corridorY });
  }
  if (toDoorX !== null) {
    pts.push({ x: toDoorX, y: corridorY });
    pts.push({ x: toDoorX, y: to.y });
  } else {
    pts.push({ x: to.x, y: corridorY });
  }
  pts.push({ x: to.x, y: to.y });
  return pts;
}

/**
 * Persistent autonomous simulation for the 2D Office Floorplan.
 * Lives inside a React ref so hovering, clicking, popups, camera moves, and 10s telemetry polls
 * NEVER reset supervisor patrol positions or character animations!
 */
export class OfficeSimulation {
  private text: (key: OfficeKey, options?: Record<string, unknown>) => string;

  constructor(text?: (key: OfficeKey, options?: Record<string, unknown>) => string) {
    this.text = text ?? ((key) => key);
  }

  /** Language changes keep the running simulation but refresh its ambient bubble copy. */
  public setText(text: (key: OfficeKey, options?: Record<string, unknown>) => string): void {
    this.text = text;
  }

  public simTime = 0;
  public supervisors = new Map<string, SupervisorSim>();
  public employees = new Map<string, EmployeeSim>();
  public boss: BossSim = {
    x: 138,
    y: 146,
    facingRight: true,
    mood: 'relaxed',
    state: 'desk',
    waypoints: [],
    waitTimer: 6,
    walkPhase: 0,
    blinkTimer: 2.5,
    bubble: null,
    bubbleTimer: 0,
  };
  public cat: CatSim = { x: 260, y: 208, tailPhase: 0, purrTimer: 0 };
  public particles: SimParticle[] = [];

  private lastCompact: boolean | null = null;
  private particleAccum = -0.3;

  /** Reconcile latest floorplan & telemetry without resetting ongoing walks/positions! */
  public sync(
    floorplan: OfficeFloorplan,
    bossMood: BossMood,
    activeTaskHosts: Set<string>,
    now: number,
    compact: boolean,
  ): void {
    const layoutSwitched = this.lastCompact !== null && this.lastCompact !== compact;
    this.lastCompact = compact;

    // 1. Boss & Cat coordinates (only snap on initial mount or desktop<->mobile switch)
    const bossDeskSeat = {
      x: floorplan.bossRoom.x + (compact ? 83 : 114),
      y: floorplan.bossRoom.y + (compact ? 94 : 122),
    };
    if (this.simTime === 0 || layoutSwitched) {
      this.boss.x = bossDeskSeat.x;
      this.boss.y = bossDeskSeat.y;
      this.boss.state = 'desk';
      this.boss.waypoints = [];
    }
    this.boss.mood = bossMood;
    this.cat.x = floorplan.bossRoom.x + (compact ? 176 : 236);
    this.cat.y = floorplan.bossRoom.y + (compact ? 148 : 184);

    // 2. Supervisors (preserve exact position & progress across re-renders & polls!)
    const activeZoneKeys = new Set<string>();
    for (const room of floorplan.rooms) {
      if (room.zone.id === null) continue;
      activeZoneKeys.add(room.zoneKey);
      const existing = this.supervisors.get(room.zoneKey);
      if (!existing || layoutSwitched) {
        const s = seedFrom(room.zoneKey);
        const startX = room.desks.length > 0
          ? room.rect.x + 56 + s * Math.max(20, room.rect.w - 112)
          : room.supervisorDesk.x;
        const startY = room.desks.length > 0 ? room.rect.y + 54 : room.supervisorDesk.y;
        this.supervisors.set(room.zoneKey, {
          zoneKey: room.zoneKey,
          clusterId: room.zone.id,
          x: startX,
          y: startY,
          facingRight: s > 0.5,
          mood: room.summary.mood,
          state: room.desks.length === 0 ? 'empty_idle' : 'walking',
          waypoints: [],
          waitTimer: 0.6 + s * 1.4,
          inspectHostId: null,
          lastVisitedIdx: -1,
          tripsSinceBreak: 0,
          bubble: null,
          bubbleTimer: 0,
          walkPhase: s * 6,
          blinkTimer: 1.5 + s * 3,
          pausedByHover: false,
        });
      } else {
        existing.mood = room.summary.mood;
        if (room.desks.length === 0 && existing.state !== 'empty_idle') {
          existing.state = 'empty_idle';
          existing.waypoints = [room.supervisorDesk];
        } else if (room.desks.length > 0 && existing.state === 'empty_idle') {
          existing.state = 'walking';
          existing.waitTimer = 0.3;
        }
      }
    }
    for (const key of this.supervisors.keys()) {
      if (!activeZoneKeys.has(key)) this.supervisors.delete(key);
    }

    // 3. Employees (smoothly walk when real state shifts between Desk / Lounge / Restroom!)
    const activeHostIds = new Set<string>();
    const corridorY = floorplan.corridor.y + floorplan.corridor.h / 2;
    const loungeDoorX = floorplan.loungeRoom.x + (compact ? floorplan.loungeRoom.w / 2 : 170);
    const wcDoorX = floorplan.restroom.x + floorplan.restroom.w / 2;
    const loungeMap = new Map(floorplan.loungeGuests.map((g, idx) => [g.host.id, { pos: g.pos, idx }]));
    const wcMap = new Map(floorplan.restroomGuests.map(g => [g.host.id, g.pos]));
    const roomByKey = new Map(floorplan.rooms.map(r => [r.zoneKey, r]));

    for (const desk of floorplan.allDesks) {
      const host = desk.host;
      activeHostIds.add(host.id);
      const loc = employeeLocation(host, now, activeTaskHosts.has(host.id));
      const mood = employeeMood(host, now);
      const room = roomByKey.get(desk.zoneKey);
      const targetPos =
        loc === 'lounge'
          ? loungeMap.get(host.id)?.pos ?? { x: desk.rect.x + desk.rect.w / 2, y: desk.rect.y + 47 }
          : loc === 'restroom'
            ? wcMap.get(host.id) ?? { x: desk.rect.x + desk.rect.w / 2, y: desk.rect.y + 47 }
            : { x: desk.rect.x + desk.rect.w / 2, y: desk.rect.y + 47 };

      const existing = this.employees.get(host.id);
      if (!existing || layoutSwitched) {
        const s = seedFrom(host.id);
        this.employees.set(host.id, {
          hostId: host.id,
          x: targetPos.x,
          y: targetPos.y,
          facingRight: s > 0.5,
          location: loc,
          mood,
          waypoints: [],
          walkPhase: s * 4,
          blinkTimer: 1 + s * 4,
          wanderTimer: 5 + s * 9,
          loungeSpotIdx: loungeMap.get(host.id)?.idx ?? 0,
          bubble: null,
          bubbleTimer: 0,
        });
      } else {
        const prevLoc = existing.location;
        existing.mood = mood;
        if (prevLoc !== loc) {
          existing.location = loc;
          // Real transition! Walk smoothly via doors & corridor instead of teleporting!
          const fromDoor =
            prevLoc === 'lounge' ? loungeDoorX : prevLoc === 'restroom' ? wcDoorX : room?.doorX ?? null;
          const toDoor =
            loc === 'lounge' ? loungeDoorX : loc === 'restroom' ? wcDoorX : room?.doorX ?? null;
          existing.waypoints = compact
            ? [targetPos]
            : buildCorridorPath({ x: existing.x, y: existing.y }, fromDoor, targetPos, toDoor, corridorY);
          existing.bubble = loc === 'lounge' ? this.text('bubbleLounge')
            : loc === 'restroom' ? this.text('bubbleRestroom')
              : loc === 'desk_hot' ? this.text('bubbleHot') : this.text('bubbleWork');
          existing.bubbleTimer = 2.6;
        }
      }
    }
    for (const id of this.employees.keys()) {
      if (!activeHostIds.has(id)) this.employees.delete(id);
    }
  }

  /** Trigger adorable heart burst & purr when user pets the Boss Office cat! */
  public petCat(primaryColor: string): void {
    this.cat.purrTimer = 2.8;
    for (let i = 0; i < 4; i++) {
      this.particles.push({
        kind: 'heart',
        x: this.cat.x - 6 + i * 5,
        y: this.cat.y - 10,
        vx: (i - 1.5) * 6,
        vy: -18 - i * 4,
        life: 0,
        maxLife: 1.4 + i * 0.15,
        color: primaryColor,
      });
    }
  }

  /** Advance the entire office simulation by dt seconds (smooth, monotonic, zero resets). */
  public step(
    dtRaw: number,
    floorplan: OfficeFloorplan,
    hoveredKey: string | null,
    activeTaskHosts: Set<string>,
    now: number,
    compact: boolean,
    colors: { hot: string; info: string; muted: string; cool: string; primary: string },
  ): void {
    const dt = Math.min(0.05, Math.max(0, dtRaw));
    this.simTime += dt;

    // 1. Update Cat
    this.cat.tailPhase += dt * (this.cat.purrTimer > 0 ? 7.5 : 2.2);
    if (this.cat.purrTimer > 0) this.cat.purrTimer = Math.max(0, this.cat.purrTimer - dt);

    // 2. Update Boss AI (moves naturally between Desk, Wall Screen, Bookshelf & Cat!)
    this.stepBoss(dt, floorplan, hoveredKey === 'boss', compact);

    // 3. Update Department Supervisors (autonomous inspection, coffee break, WC peek!)
    const roomMap = new Map(floorplan.rooms.map(r => [r.zoneKey, r]));
    for (const sup of this.supervisors.values()) {
      const room = roomMap.get(sup.zoneKey);
      if (!room) continue;
      this.stepSupervisor(sup, room, floorplan, hoveredKey === `supervisor:${sup.zoneKey}`, activeTaskHosts, now, compact, dt);
    }

    // 4. Update Employees (corridor transitions + cozy lounge wandering + blinking)
    const loungeSlots = getLoungeWanderSpots(floorplan, compact);
    for (const emp of this.employees.values()) {
      emp.blinkTimer -= dt;
      if (emp.blinkTimer <= -0.14) emp.blinkTimer = 2.4 + seedFrom(`${emp.hostId}-${Math.floor(this.simTime)}`) * 3.8;
      if (emp.bubbleTimer > 0) {
        emp.bubbleTimer -= dt;
        if (emp.bubbleTimer <= 0) emp.bubble = null;
      }

      if (emp.waypoints.length > 0) {
        moveToward(emp, emp.waypoints, 68, dt);
      } else if (emp.location === 'lounge' && !compact && loungeSlots.length > 1) {
        emp.wanderTimer -= dt;
        if (emp.wanderTimer <= 0) {
          emp.wanderTimer = 7 + seedFrom(`${emp.hostId}-w-${Math.floor(this.simTime)}`) * 8;
          const nextIdx = (emp.loungeSpotIdx + 1 + Math.floor(seedFrom(`${emp.hostId}-${Math.floor(this.simTime)}`) * 3)) % loungeSlots.length;
          emp.loungeSpotIdx = nextIdx;
          emp.waypoints = [loungeSlots[nextIdx]];
        }
      }
    }

    // 5. Spawn subtle ambient particles (coffee steam, overheated sweat/steam, water cooler bubble, active task spark)
    this.particleAccum += dt;
    if (this.particleAccum >= 0.38) {
      this.particleAccum = 0;
      this.spawnAmbientParticles(floorplan, activeTaskHosts, now, colors);
    }
    for (let i = this.particles.length - 1; i >= 0; i--) {
      const pt = this.particles[i];
      pt.life += dt;
      pt.x += pt.vx * dt;
      pt.y += pt.vy * dt;
      if (pt.life >= pt.maxLife) this.particles.splice(i, 1);
    }
  }

  private stepBoss(dt: number, floorplan: OfficeFloorplan, hovered: boolean, compact: boolean) {
    const b = this.boss;
    b.blinkTimer -= dt;
    if (b.blinkTimer <= -0.14) b.blinkTimer = 3.2;
    if (b.bubbleTimer > 0) {
      b.bubbleTimer -= dt;
      if (b.bubbleTimer <= 0) b.bubble = null;
    }
    if (hovered || compact) return;

    if (b.waypoints.length > 0) {
      moveToward(b, b.waypoints, 36, dt);
      return;
    }
    b.waitTimer -= dt;
    if (b.waitTimer > 0) return;

    const r = floorplan.bossRoom;
    const deskPos = { x: r.x + 114, y: r.y + 122 };
    const screenPos = { x: r.x + 258, y: r.y + 162 };
    const shelfPos = { x: r.x + 48, y: r.y + 132 };
    const catPos = { x: r.x + 214, y: r.y + 186 };

    if (b.state !== 'desk') {
      b.state = 'desk';
      b.waypoints = [deskPos];
      b.waitTimer = 6.5;
      return;
    }

    // Choose next natural Boss activity grounded in real studio mood
    const roll = seedFrom(`boss-${Math.floor(this.simTime / 4)}`);
    if (b.mood === 'alert' || b.mood === 'focused') {
      b.state = 'wall_screen';
      b.waypoints = [screenPos];
      b.waitTimer = 4.2;
      b.bubble = b.mood === 'alert' ? this.text('bubbleBossWatch') : this.text('bubbleBossCheck');
      b.bubbleTimer = 3.2;
    } else if (roll < 0.4) {
      b.state = 'pet_cat';
      b.waypoints = [catPos];
      b.waitTimer = 3.6;
      b.bubble = this.text('bubbleBossCat');
      b.bubbleTimer = 2.8;
    } else if (roll < 0.72) {
      b.state = 'wall_screen';
      b.waypoints = [screenPos];
      b.waitTimer = 3.6;
      b.bubble = this.text('bubbleBossStable');
      b.bubbleTimer = 2.6;
    } else {
      b.state = 'bookshelf';
      b.waypoints = [shelfPos];
      b.waitTimer = 3.4;
      b.bubble = this.text('bubbleBossScripts');
      b.bubbleTimer = 2.5;
    }
  }

  private stepSupervisor(
    sup: SupervisorSim,
    room: RoomPlacement,
    floorplan: OfficeFloorplan,
    hovered: boolean,
    activeTaskHosts: Set<string>,
    now: number,
    compact: boolean,
    dt: number,
  ) {
    sup.pausedByHover = hovered;
    sup.blinkTimer -= dt;
    if (sup.blinkTimer <= -0.14) sup.blinkTimer = 2.8 + seedFrom(sup.zoneKey) * 2.5;
    if (sup.bubbleTimer > 0) {
      sup.bubbleTimer -= dt;
      if (sup.bubbleTimer <= 0) sup.bubble = null;
    }
    if (hovered) return;

    // Empty cluster: stays calmly near supervisor desk sipping tea.
    if (sup.state === 'empty_idle' || room.desks.length === 0) {
      if (sup.waypoints.length > 0) moveToward(sup, sup.waypoints, 34, dt);
      return;
    }

    // Currently walking along waypoints
    if (sup.waypoints.length > 0) {
      const speed = sup.mood === 'alert' ? 54 : 40;
      const arrived = moveToward(sup, sup.waypoints, speed, dt);
      if (arrived) {
        if (sup.state === 'coffee_break') {
          sup.waitTimer = 2.8;
          sup.bubble = this.text('bubbleSupervisorCoffee');
          sup.bubbleTimer = 2.6;
        } else if (sup.state === 'wc_check') {
          sup.waitTimer = 2.4;
          sup.bubble = this.text('bubbleSupervisorCatch');
          sup.bubbleTimer = 2.3;
        } else {
          sup.state = 'inspecting';
          sup.waitTimer = 2.6 + seedFrom(`${sup.zoneKey}-${Math.floor(this.simTime)}`) * 1.8;
          const inspected = room.desks.find(d => d.host.id === sup.inspectHostId);
          if (inspected) {
            sup.bubble = supervisorInspectLine(inspected.host, now, activeTaskHosts.has(inspected.host.id), this.text);
            sup.bubbleTimer = sup.waitTimer - 0.3;
          }
        }
      }
      return;
    }

    // Waiting / inspecting before picking next destination
    sup.waitTimer -= dt;
    if (sup.waitTimer > 0) return;

    const corridorY = floorplan.corridor.y + floorplan.corridor.h / 2;

    // Return to department room after a coffee break or WC peek
    if (sup.state === 'coffee_break' || sup.state === 'wc_check') {
      const wasCoffee = sup.state === 'coffee_break';
      sup.state = 'walking';
      const returnPt = { x: room.doorX, y: room.rect.y + 54 };
      const fromDoor = wasCoffee ? floorplan.loungeRoom.x + 170 : null;
      sup.waypoints = buildCorridorPath({ x: sup.x, y: sup.y }, fromDoor, returnPt, room.doorX, corridorY);
      return;
    }

    // Decide whether to visit Coffee Bar or peek at WC (desktop only, organic company life!)
    sup.tripsSinceBreak += 1;
    const hasOfflineMember = room.desks.some(d => employeeLocation(d.host, now, activeTaskHosts.has(d.host.id)) === 'restroom');
    if (!compact && sup.tripsSinceBreak >= 3) {
      sup.tripsSinceBreak = 0;
      if (hasOfflineMember) {
        sup.state = 'wc_check';
        const wcDoorSpot = { x: floorplan.restroom.x + floorplan.restroom.w / 2, y: corridorY };
        sup.waypoints = buildCorridorPath({ x: sup.x, y: sup.y }, room.doorX, wcDoorSpot, null, corridorY);
        sup.bubble = this.text('bubbleSupervisorWc');
        sup.bubbleTimer = 2.0;
        return;
      }
      if (sup.mood === 'nominal') {
        sup.state = 'coffee_break';
        const coffeeSpot = { x: floorplan.loungeRoom.x + 236, y: floorplan.loungeRoom.y + 98 };
        sup.waypoints = buildCorridorPath(
          { x: sup.x, y: sup.y },
          room.doorX,
          coffeeSpot,
          floorplan.loungeRoom.x + 170,
          corridorY,
        );
        sup.bubble = this.text('bubbleSupervisorCoffeeTrip');
        sup.bubbleTimer = 2.0;
        return;
      }
    }

    // Pick next desk to inspect inside this department (prioritize alert/hot/unstable desks!)
    const desks = room.desks;
    const alertIndices = desks
      .map((d, idx) => ({ d, idx }))
      .filter(({ d }) => {
        const m = employeeMood(d.host, now);
        return m === 'overheated' || m === 'unstable' || m === 'puzzled';
      });

    let nextIdx: number;
    if (alertIndices.length > 0 && sup.tripsSinceBreak % 2 === 1) {
      const pick = alertIndices.find(item => item.idx !== sup.lastVisitedIdx) ?? alertIndices[0];
      nextIdx = pick.idx;
    } else {
      nextIdx = (sup.lastVisitedIdx + 1) % desks.length;
    }
    sup.lastVisitedIdx = nextIdx;
    const targetDesk = desks[nextIdx];
    sup.inspectHostId = targetDesk.host.id;
    sup.state = 'walking';

    // Walk along the aisle cleanly to stand right in front of that desk!
    const standX = targetDesk.rect.x + targetDesk.rect.w / 2;
    const standY = Math.max(room.rect.y + 52, targetDesk.rect.y - 10);
    const aisleY = room.rect.y + 54;
    if (Math.abs(sup.y - standY) > 22) {
      sup.waypoints = [
        { x: sup.x, y: aisleY },
        { x: standX, y: aisleY },
        { x: standX, y: standY },
      ];
    } else {
      sup.waypoints = [{ x: standX, y: standY }];
    }
  }

  private spawnAmbientParticles(
    floorplan: OfficeFloorplan,
    activeTaskHosts: Set<string>,
    now: number,
    colors: { hot: string; info: string; muted: string; cool: string; primary: string },
  ) {
    if (this.particles.length > 48) return;

    const tick = Math.floor(this.simTime * 3);
    // Coffee machine gentle steam
    if (floorplan.loungeRoom.w >= 360) {
      const r1 = seedFrom(`steam-${tick}`);
      const r2 = seedFrom(`steam-vx-${tick}`);
      this.particles.push({
        kind: 'steam',
        x: floorplan.loungeRoom.x + 230 + (r1 - 0.5) * 6,
        y: floorplan.loungeRoom.y + 56,
        vx: (r2 - 0.5) * 3,
        vy: -10,
        life: 0,
        maxLife: 1.5,
        color: colors.muted,
      });
      // Water cooler tiny bubble occasionally
      const rb = seedFrom(`cooler-${tick}`);
      if (rb < 0.35) {
        this.particles.push({
          kind: 'bubble',
          x: floorplan.loungeRoom.x + 290 + (rb - 0.17) * 14,
          y: floorplan.loungeRoom.y + 72,
          vx: 0,
          vy: -6,
          life: 0,
          maxLife: 1.2,
          color: colors.info,
        });
      }
    }

    // Overheated desks emit steam/sweat; active task desks emit cyan data sparks
    for (const desk of floorplan.allDesks) {
      const m = employeeMood(desk.host, now);
      const rs = seedFrom(`${desk.host.id}-pt-${tick}`);
      if (m === 'overheated') {
        this.particles.push({
          kind: rs < 0.35 ? 'sweat' : 'steam',
          x: desk.rect.x + desk.rect.w / 2 + (rs - 0.5) * 18,
          y: desk.rect.y + 34,
          vx: (rs - 0.5) * 5,
          vy: -15,
          life: 0,
          maxLife: 1.1,
          color: rs < 0.35 ? colors.info : colors.hot,
        });
      } else if (activeTaskHosts.has(desk.host.id)) {
        this.particles.push({
          kind: 'spark',
          x: desk.rect.x + desk.rect.w / 2 + (rs - 0.5) * 20,
          y: desk.rect.y + 18,
          vx: (rs - 0.5) * 4,
          vy: -12,
          life: 0,
          maxLife: 1.0,
          color: colors.info,
        });
      }
    }
  }
}

function supervisorInspectLine(
  host: Agent,
  now: number,
  hasActiveTask: boolean,
  text: (key: OfficeKey, options?: Record<string, unknown>) => string,
): string {
  const loc = employeeLocation(host, now, hasActiveTask);
  const heat = hostHeat(host, now);
  if (loc === 'desk_hot') {
    return heat !== null
      ? text('bubbleInspectHot', { heat: Math.round(heat) })
      : text('bubbleInspectHotUnknown');
  }
  if (loc === 'desk_task') return text('bubbleInspectTask');
  if (loc === 'desk_unstable') return text('bubbleInspectUnstable');
  if (loc === 'desk_puzzled') return text('bubbleInspectPuzzled');
  if (loc === 'restroom') return text('bubbleInspectRestroom');
  if (loc === 'lounge') return text('bubbleInspectLounge');
  return text('bubbleInspectStable');
}

function getLoungeWanderSpots(floorplan: OfficeFloorplan, compact: boolean): Point[] {
  if (compact) return [];
  const r = floorplan.loungeRoom;
  return [
    { x: r.x + 76, y: r.y + 144 },
    { x: r.x + 138, y: r.y + 144 },
    { x: r.x + 236, y: r.y + 104 },
    { x: r.x + 286, y: r.y + 104 },
    { x: r.x + 266, y: r.y + 172 },
    { x: r.x + 332, y: r.y + 172 },
    { x: r.x + 412, y: r.y + 158 },
  ];
}
