import type { Agent } from '../../types';
import type { OfficeZone, ZoneSummary } from './officeModel';
import { employeeLocation } from './officeModel';

export interface Rect {
  x: number;
  y: number;
  w: number;
  h: number;
}

export interface Point {
  x: number;
  y: number;
}

export interface DeskPlacement {
  host: Agent;
  zoneKey: string;
  zoneLabel: string;
  rect: Rect;
  seat: Point;
  isAtDesk: boolean;
}

export interface LoungePlacement {
  host: Agent;
  spot: 'sofa' | 'coffee' | 'table';
  pos: Point;
  facing: 'left' | 'right' | 'down';
}

export interface RestroomPlacement {
  host: Agent;
  stallIndex: number;
  pos: Point;
}

export interface RoomPlacement {
  zoneKey: string;
  zone: OfficeZone;
  summary: ZoneSummary;
  deptCode: string;
  rect: Rect;
  doorX: number;
  supervisorDesk: Point;
  patrolPath: Point[];
  attentionSpots: Point[];
  desks: DeskPlacement[];
}

export type PropKind =
  | 'wall-screen'
  | 'bookshelf'
  | 'inbox'
  | 'cat'
  | 'newspaper'
  | 'coffee-machine'
  | 'bulletin'
  | 'water-cooler'
  | 'printer'
  | 'restroom-info';

export interface PropPlacement {
  id: PropKind;
  rect: Rect;
}

export interface OfficeFloorplan {
  width: number;
  height: number;
  building: Rect;
  corridor: Rect;
  bossRoom: Rect;
  loungeRoom: Rect;
  restroom: Rect;
  bulletinBoard: Rect;
  props: PropPlacement[];
  rooms: RoomPlacement[];
  loungeGuests: LoungePlacement[];
  restroomGuests: RestroomPlacement[];
  allDesks: DeskPlacement[];
}

const PAD = 24;
const TOP_WING_Y = 24;
const TOP_WING_H = 228;
const CORRIDOR_H = 44;
const ROOM_GAP = 18;
const DESK_W = 196;
const DESK_H = 110;
const DESK_GAP_X = 16;
const DESK_GAP_Y = 18;
const ROOM_PAD_X = 22;
const ROOM_HEADER_H = 74;
const ROOM_PAD_BOTTOM = 22;

/**
 * Pure architectural floorplan generator.
 * Produces a continuous, connected 2D office building containing:
 * - Boss's Corner Office (top-left)
 * - Lounge & Pantry with Bulletin Whiteboard (top-center)
 * - Restroom / WC for offline hosts (top-right)
 * - Main wood corridor connecting to Department Work Zones & Open Desk Area below
 */
export function buildFloorplan(
  zones: Array<{ zone: OfficeZone; summary: ZoneSummary; visibleHosts: Agent[] }>,
  allHosts: Agent[],
  activeTaskHosts: Set<string>,
  now: number,
  ungroupedLabel: string,
  compact = false,
): OfficeFloorplan {
  if (compact) {
    return buildCompactFloorplan(zones, allHosts, activeTaskHosts, now, ungroupedLabel);
  }
  const minWidth = 1220;

  // Partition lounge guests (low-load online) & restroom guests (offline) from all visible/known hosts.
  const loungeHosts: Agent[] = [];
  const restroomHosts: Agent[] = [];
  for (const host of allHosts) {
    const loc = employeeLocation(host, now, activeTaskHosts.has(host.id));
    if (loc === 'lounge') loungeHosts.push(host);
    else if (loc === 'restroom') restroomHosts.push(host);
  }

  // Decide bottom wing room geometry cleanly (2-column masonry-like rows or full-width for large clusters).
  const usableWidth = minWidth - PAD * 2;
  const startY = TOP_WING_Y + TOP_WING_H + CORRIDOR_H;
  const rooms: RoomPlacement[] = [];
  const allDesks: DeskPlacement[] = [];

  let cursorY = startY;
  let rowIndex = 0;
  let deptNo = 0;

  const computeRoomSize = (hostCount: number, maxCols: number) => {
    const cols = Math.max(1, Math.min(maxCols, hostCount || 1));
    const rows = hostCount === 0 ? 1 : Math.ceil(hostCount / cols);
    const neededW = ROOM_PAD_X * 2 + cols * DESK_W + Math.max(0, cols - 1) * DESK_GAP_X;
    const neededH =
      hostCount === 0
        ? 148
        : ROOM_HEADER_H + rows * DESK_H + Math.max(0, rows - 1) * DESK_GAP_Y + ROOM_PAD_BOTTOM;
    return { cols, rows, neededW, neededH };
  };

  while (rowIndex < zones.length) {
    const current = zones[rowIndex];
    const next = zones[rowIndex + 1];

    // Pair two compact rooms (<= 4 visible hosts each) side-by-side; larger rooms take full width.
    const canPair =
      Boolean(next) &&
      current.visibleHosts.length <= 4 &&
      next.visibleHosts.length <= 4;

    if (canPair && next) {
      const halfW = Math.floor((usableWidth - ROOM_GAP) / 2);
      const maxCols = Math.max(1, Math.floor((halfW - ROOM_PAD_X * 2 + DESK_GAP_X) / (DESK_W + DESK_GAP_X)));
      const leftSize = computeRoomSize(current.visibleHosts.length, maxCols);
      const rightSize = computeRoomSize(next.visibleHosts.length, maxCols);
      const rowH = Math.max(leftSize.neededH, rightSize.neededH);

      const pair: Array<{ item: typeof current; x: number; w: number; cols: number }> = [
        { item: current, x: PAD, w: halfW, cols: leftSize.cols },
        { item: next, x: PAD + halfW + ROOM_GAP, w: usableWidth - halfW - ROOM_GAP, cols: rightSize.cols },
      ];

      for (const entry of pair) {
        const isCluster = entry.item.zone.id !== null;
        const deptCode = isCluster ? `DEPT ${String(++deptNo).padStart(2, '0')}` : 'OPEN';
        const placement = layoutSingleRoom(
          entry.item.zone,
          entry.item.summary,
          entry.item.visibleHosts,
          deptCode,
          { x: entry.x, y: cursorY, w: entry.w, h: rowH },
          entry.cols,
          activeTaskHosts,
          now,
          ungroupedLabel,
        );
        rooms.push(placement);
        allDesks.push(...placement.desks);
      }
      cursorY += rowH + ROOM_GAP;
      rowIndex += 2;
    } else {
      const maxCols = Math.max(1, Math.floor((usableWidth - ROOM_PAD_X * 2 + DESK_GAP_X) / (DESK_W + DESK_GAP_X)));
      const size = computeRoomSize(current.visibleHosts.length, maxCols);
      const isCluster = current.zone.id !== null;
      const deptCode = isCluster ? `DEPT ${String(++deptNo).padStart(2, '0')}` : 'OPEN';
      const placement = layoutSingleRoom(
        current.zone,
        current.summary,
        current.visibleHosts,
        deptCode,
        { x: PAD, y: cursorY, w: usableWidth, h: size.neededH },
        size.cols,
        activeTaskHosts,
        now,
        ungroupedLabel,
      );
      rooms.push(placement);
      allDesks.push(...placement.desks);
      cursorY += size.neededH + ROOM_GAP;
      rowIndex += 1;
    }
  }

  const totalHeight = Math.max(660, cursorY + PAD - (rooms.length ? ROOM_GAP : 0));
  const totalWidth = minWidth;

  // Top Wing Rooms: Boss Office | Lounge & Pantry | Restroom (WC)
  const bossRoom: Rect = { x: PAD, y: TOP_WING_Y, w: 396, h: TOP_WING_H };
  const loungeRoom: Rect = { x: bossRoom.x + bossRoom.w + ROOM_GAP, y: TOP_WING_Y, w: 492, h: TOP_WING_H };
  const restroom: Rect = {
    x: loungeRoom.x + loungeRoom.w + ROOM_GAP,
    y: TOP_WING_Y,
    w: totalWidth - PAD - (loungeRoom.x + loungeRoom.w + ROOM_GAP),
    h: TOP_WING_H,
  };
  const bulletinBoard: Rect = {
    x: loungeRoom.x + loungeRoom.w - 172,
    y: loungeRoom.y + 18,
    w: 154,
    h: 74,
  };
  const corridor: Rect = {
    x: PAD,
    y: TOP_WING_Y + TOP_WING_H,
    w: usableWidth,
    h: CORRIDOR_H,
  };

  // Place low-load hosts into cozy Lounge & Pantry spots (sofas, coffee counter, round tables).
  const loungeSpots: Array<{ spot: LoungePlacement['spot']; dx: number; dy: number; facing: LoungePlacement['facing'] }> = [
    { spot: 'sofa', dx: 64, dy: 144, facing: 'right' },
    { spot: 'sofa', dx: 112, dy: 144, facing: 'right' },
    { spot: 'sofa', dx: 160, dy: 144, facing: 'left' },
    { spot: 'coffee', dx: 248, dy: 102, facing: 'down' },
    { spot: 'coffee', dx: 292, dy: 102, facing: 'down' },
    { spot: 'table', dx: 266, dy: 172, facing: 'right' },
    { spot: 'table', dx: 332, dy: 172, facing: 'left' },
    { spot: 'sofa', dx: 416, dy: 148, facing: 'left' },
    { spot: 'table', dx: 416, dy: 188, facing: 'left' },
    { spot: 'coffee', dx: 196, dy: 96, facing: 'down' },
  ];
  const loungeGuests: LoungePlacement[] = loungeHosts.slice(0, loungeSpots.length).map((host, i) => ({
    host,
    spot: loungeSpots[i].spot,
    pos: { x: loungeRoom.x + loungeSpots[i].dx, y: loungeRoom.y + loungeSpots[i].dy },
    facing: loungeSpots[i].facing,
  }));

  // Place offline hosts into Restroom stalls (3 visible stalls, extra offline hosts queue cleanly).
  const stallCount = 3;
  const stallSpacing = Math.floor((restroom.w - 36) / stallCount);
  const restroomGuests: RestroomPlacement[] = restroomHosts.slice(0, 6).map((host, i) => {
    const col = i % stallCount;
    const row = Math.floor(i / stallCount);
    return {
      host,
      stallIndex: i,
      pos: {
        x: restroom.x + 18 + col * stallSpacing + stallSpacing / 2,
        y: restroom.y + (row === 0 ? 116 : 178),
      },
    };
  });

  const props: PropPlacement[] = [
    { id: 'wall-screen', rect: { x: bossRoom.x + 216, y: bossRoom.y + 42, w: 164, h: 112 } },
    { id: 'bookshelf', rect: { x: bossRoom.x + 12, y: bossRoom.y + 92, w: 24, h: 96 } },
    { id: 'inbox', rect: { x: bossRoom.x + 92, y: bossRoom.y + 150, w: 30, h: 24 } },
    { id: 'cat', rect: { x: bossRoom.x + 216, y: bossRoom.y + 168, w: 44, h: 32 } },
    { id: 'newspaper', rect: { x: loungeRoom.x + 86, y: loungeRoom.y + 162, w: 44, h: 26 } },
    { id: 'coffee-machine', rect: { x: loungeRoom.x + 206, y: loungeRoom.y + 52, w: 66, h: 34 } },
    { id: 'water-cooler', rect: { x: loungeRoom.x + 274, y: loungeRoom.y + 52, w: 34, h: 34 } },
    { id: 'bulletin', rect: bulletinBoard },
    { id: 'printer', rect: { x: corridor.x + corridor.w - 78, y: corridor.y + 6, w: 46, h: 32 } },
    { id: 'restroom-info', rect: { x: restroom.x + 22, y: restroom.y + 42, w: restroom.w - 44, h: 28 } },
  ];

  return {
    width: totalWidth,
    height: totalHeight,
    building: { x: 10, y: 10, w: totalWidth - 20, h: totalHeight - 20 },
    corridor,
    bossRoom,
    loungeRoom,
    restroom,
    bulletinBoard,
    props,
    rooms,
    loungeGuests,
    restroomGuests,
    allDesks,
  };
}

function layoutSingleRoom(
  zone: OfficeZone,
  summary: ZoneSummary,
  visibleHosts: Agent[],
  deptCode: string,
  rect: Rect,
  cols: number,
  activeTaskHosts: Set<string>,
  now: number,
  ungroupedLabel: string,
): RoomPlacement {
  const zoneKey = zone.id === null ? 'ungrouped' : String(zone.id);
  const zoneLabel = zone.id === null ? ungroupedLabel : zone.name;
  const desks: DeskPlacement[] = [];
  const attentionSpots: Point[] = [];

  const gridW = cols * DESK_W + Math.max(0, cols - 1) * DESK_GAP_X;
  const offsetX = rect.x + Math.max(ROOM_PAD_X, Math.floor((rect.w - gridW) / 2));

  visibleHosts.forEach((host, idx) => {
    const col = idx % cols;
    const row = Math.floor(idx / cols);
    const dx = offsetX + col * (DESK_W + DESK_GAP_X);
    const dy = rect.y + ROOM_HEADER_H + row * (DESK_H + DESK_GAP_Y);
    const loc = employeeLocation(host, now, activeTaskHosts.has(host.id));
    const isAtDesk = loc !== 'lounge' && loc !== 'restroom';
    const placement: DeskPlacement = {
      host,
      zoneKey,
      zoneLabel,
      rect: { x: dx, y: dy, w: DESK_W, h: DESK_H },
      seat: { x: dx + 42, y: dy + 42 },
      isAtDesk,
    };
    desks.push(placement);
    if (loc === 'desk_hot' || loc === 'desk_unstable' || loc === 'restroom') {
      attentionSpots.push({ x: dx + DESK_W / 2, y: Math.max(rect.y + 52, dy - 8) });
    }
  });

  // Supervisor desk sits on the top-left of the room; patrol corridor walks cleanly across the aisle.
  const supervisorDesk: Point = { x: rect.x + 60, y: rect.y + 50 };
  const aisleY = rect.y + 54;
  const leftX = rect.x + 56;
  const rightX = rect.x + rect.w - 56;
  const patrolPath: Point[] =
    visibleHosts.length > 0
      ? [
          { x: leftX, y: aisleY },
          { x: rightX, y: aisleY },
          ...(visibleHosts.length > cols
            ? [
                { x: rightX, y: rect.y + ROOM_HEADER_H + DESK_H + DESK_GAP_Y / 2 },
                { x: leftX, y: rect.y + ROOM_HEADER_H + DESK_H + DESK_GAP_Y / 2 },
              ]
            : []),
        ]
      : [supervisorDesk];

  return {
    zoneKey,
    zone,
    summary,
    deptCode,
    rect,
    doorX: rect.x + Math.min(rect.w / 2, 130),
    supervisorDesk,
    patrolPath,
    attentionSpots,
    desks,
  };
}

/** Mobile / narrow-viewport vertical architectural floorplan (fits 360px cleanly at 1:1 scale). */
function buildCompactFloorplan(
  zones: Array<{ zone: OfficeZone; summary: ZoneSummary; visibleHosts: Agent[] }>,
  allHosts: Agent[],
  activeTaskHosts: Set<string>,
  now: number,
  ungroupedLabel: string,
): OfficeFloorplan {
  const totalWidth = 336;
  const pad = 12;
  const usableW = totalWidth - pad * 2;
  const bossRoom: Rect = { x: pad, y: 14, w: usableW, h: 168 };
  const loungeRoom: Rect = { x: pad, y: bossRoom.y + bossRoom.h + 12, w: usableW, h: 142 };
  const restroom: Rect = { x: pad, y: loungeRoom.y + loungeRoom.h + 12, w: usableW, h: 120 };
  const bulletinBoard: Rect = { x: loungeRoom.x + loungeRoom.w - 118, y: loungeRoom.y + 16, w: 106, h: 52 };
  const corridor: Rect = { x: pad, y: restroom.y + restroom.h, w: usableW, h: 28 };

  const loungeHosts: Agent[] = [];
  const restroomHosts: Agent[] = [];
  for (const host of allHosts) {
    const loc = employeeLocation(host, now, activeTaskHosts.has(host.id));
    if (loc === 'lounge') loungeHosts.push(host);
    else if (loc === 'restroom') restroomHosts.push(host);
  }

  const rooms: RoomPlacement[] = [];
  const allDesks: DeskPlacement[] = [];
  let cursorY = corridor.y + corridor.h;
  let deptNo = 0;

  for (const item of zones) {
    const isCluster = item.zone.id !== null;
    const deptCode = isCluster ? `DEPT ${String(++deptNo).padStart(2, '0')}` : 'OPEN';
    const zoneKey = item.zone.id === null ? 'ungrouped' : String(item.zone.id);
    const zoneLabel = isCluster ? item.zone.name : ungroupedLabel;
    const deskW = usableW - 24;
    const deskH = 110;
    const roomH = item.visibleHosts.length === 0 ? 116 : 68 + item.visibleHosts.length * (deskH + 12) + 14;
    const rect: Rect = { x: pad, y: cursorY, w: usableW, h: roomH };
    const desks: DeskPlacement[] = item.visibleHosts.map((host, i) => {
      const loc = employeeLocation(host, now, activeTaskHosts.has(host.id));
      const dRect = { x: rect.x + 12, y: rect.y + 68 + i * (deskH + 12), w: deskW, h: deskH };
      return {
        host,
        zoneKey,
        zoneLabel,
        rect: dRect,
        seat: { x: dRect.x + deskW / 2, y: dRect.y + 44 },
        isAtDesk: loc !== 'lounge' && loc !== 'restroom',
      };
    });
    const placement: RoomPlacement = {
      zoneKey,
      zone: item.zone,
      summary: item.summary,
      deptCode,
      rect,
      doorX: rect.x + usableW / 2,
      supervisorDesk: { x: rect.x + 42, y: rect.y + 46 },
      patrolPath:
        desks.length > 0
          ? [
              { x: rect.x + 42, y: rect.y + 48 },
              { x: rect.x + usableW - 42, y: rect.y + 48 },
            ]
          : [{ x: rect.x + 42, y: rect.y + 46 }],
      attentionSpots: [],
      desks,
    };
    rooms.push(placement);
    allDesks.push(...desks);
    cursorY += roomH + 12;
  }

  const loungeGuests: LoungePlacement[] = loungeHosts.slice(0, 4).map((host, i) => ({
    host,
    spot: i < 2 ? 'sofa' : 'coffee',
    pos: { x: loungeRoom.x + 56 + i * 64, y: loungeRoom.y + 106 },
    facing: 'down',
  }));

  const restroomGuests: RestroomPlacement[] = restroomHosts.slice(0, 3).map((host, i) => ({
    host,
    stallIndex: i,
    pos: { x: restroom.x + 56 + i * 96, y: restroom.y + 84 },
  }));

  const compactProps: PropPlacement[] = [
    { id: 'wall-screen', rect: { x: bossRoom.x + bossRoom.w - 144, y: bossRoom.y + 46, w: 132, h: 98 } },
    { id: 'bookshelf', rect: { x: bossRoom.x + 8, y: bossRoom.y + 72, w: 18, h: 72 } },
    { id: 'newspaper', rect: { x: loungeRoom.x + 196, y: loungeRoom.y + 92, w: 42, h: 24 } },
    { id: 'bulletin', rect: bulletinBoard },
    { id: 'restroom-info', rect: { x: restroom.x + 20, y: restroom.y + 42, w: restroom.w - 40, h: 24 } },
  ];

  const totalHeight = Math.max(540, cursorY + 20);
  return {
    width: totalWidth,
    height: totalHeight,
    building: { x: 4, y: 4, w: totalWidth - 8, h: totalHeight - 8 },
    corridor,
    bossRoom,
    loungeRoom,
    restroom,
    bulletinBoard,
    props: compactProps,
    rooms,
    loungeGuests,
    restroomGuests,
    allDesks,
  };
}
