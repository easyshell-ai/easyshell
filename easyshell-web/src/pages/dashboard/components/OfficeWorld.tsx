import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import type {
  CSSProperties,
  MouseEvent as ReactMouseEvent,
  PointerEvent as ReactPointerEvent,
  WheelEvent as ReactWheelEvent,
} from 'react';
import { Tag } from 'antd';
import { ArrowRightOutlined, MessageOutlined } from '@ant-design/icons';
import type { Agent, ClusterVO, DashboardStats, Task } from '../../../types';
import type { BossMood, OfficeSummary, OfficeZone, ZoneSummary } from '../officeModel';
import { employeeLocation, employeeMood, hostHeat, hostMetrics, hostState, hostTone } from '../officeModel';
import { buildFloorplan } from '../officeFloorplan';
import type { OfficeFloorplan, PropKind } from '../officeFloorplan';
import type { OfficeKey } from '../officeKeys';
import { OfficeSimulation } from '../officeSim';
import { drawOfficeWorld, hitTestWorld, resolvePalette } from './officeCanvasDraw';
import type { StudioPalette } from './officeCanvasDraw';

const PROP_LABEL_KEYS: Record<PropKind, OfficeKey> = {
  'wall-screen': 'propWallScreen',
  bookshelf: 'propBookshelf',
  inbox: 'propInbox',
  cat: 'propCat',
  newspaper: 'propNewspaper',
  'coffee-machine': 'propCoffee',
  bulletin: 'taskActivity',
  'water-cooler': 'propWaterCooler',
  printer: 'propPrinter',
  'restroom-info': 'restroomRoom',
};

const STATE_TONES: Record<string, string> = {
  online: 'online',
  offline: 'failed',
  unstable: 'warning',
  stale: 'warning',
  unknown: 'neutral',
};

export interface ScreenPoint {
  clientX: number;
  clientY: number;
}

export interface OfficeWorldProps {
  zones: Array<{ zone: OfficeZone; summary: ZoneSummary; visibleHosts: Agent[] }>;
  allVisibleHosts: Agent[];
  memberships: Map<string, ClusterVO[]>;
  activeTaskHosts: Set<string>;
  bossMood: BossMood;
  summary: OfficeSummary;
  totalHosts: number;
  stats: DashboardStats | null;
  recentTasks: Task[] | null;
  pendingApprovalsCount: number | null;
  securityUnresolved: number | null;
  selectedHostId: string | null;
  selectedClusterId: number | null;
  bossSelected: boolean;
  petCatSeq: number;
  now: number;
  isDark: boolean;
  motionEnabled: boolean;
  themeTokens: Record<string, string>;
  cameraRequest: { kind: 'fit' | 'boss' | 'lounge' | 'restroom' | 'zone' | 'host'; id?: string; seq: number } | null;
  onSelectBoss: (trigger: HTMLElement | null, point?: ScreenPoint) => void;
  onSelectProp: (prop: PropKind, trigger: HTMLElement | null, point?: ScreenPoint) => void;
  onSelectZone: (clusterId: number, trigger: HTMLElement | null, point?: ScreenPoint) => void;
  onChatZone: (clusterId: number) => void;
  onSelectHost: (hostId: string, trigger: HTMLElement | null, point?: ScreenPoint) => void;
  onDismissPopup: () => void;
  text: (key: OfficeKey, options?: Record<string, unknown>) => string;
}

interface LatestRenderState {
  floorplan: OfficeFloorplan;
  palette: StudioPalette;
  effectiveMotion: boolean;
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
  compact: boolean;
}

export function OfficeWorld({
  zones,
  allVisibleHosts,
  memberships,
  activeTaskHosts,
  bossMood,
  summary,
  totalHosts,
  stats,
  recentTasks,
  pendingApprovalsCount,
  securityUnresolved,
  selectedHostId,
  selectedClusterId,
  bossSelected,
  petCatSeq,
  now,
  isDark,
  motionEnabled,
  themeTokens,
  cameraRequest,
  onSelectBoss,
  onSelectProp,
  onSelectZone,
  onChatZone,
  onSelectHost,
  onDismissPopup,
  text,
}: OfficeWorldProps) {
  const viewportRef = useRef<HTMLDivElement | null>(null);
  const worldRef = useRef<HTMLDivElement | null>(null);
  const canvasRef = useRef<HTMLCanvasElement | null>(null);
  const simRef = useRef<OfficeSimulation | null>(null);
  const latestRef = useRef<LatestRenderState | null>(null);

  const [domHoverKey, setDomHoverKey] = useState<string | null>(null);
  const [canvasHover, setCanvasHover] = useState<{ key: string; wx: number; wy: number; label: string } | null>(null);
  const hoveredKey = domHoverKey ?? canvasHover?.key ?? null;

  const [reducedMotion, setReducedMotion] = useState(() =>
    typeof window !== 'undefined' && typeof window.matchMedia === 'function'
      ? window.matchMedia('(prefers-reduced-motion: reduce)').matches
      : false,
  );
  const [compact, setCompact] = useState(() => (typeof window !== 'undefined' ? window.innerWidth <= 680 : false));
  const [camera, setCamera] = useState({ x: 0, y: 0, scale: 1 });
  const dragRef = useRef<{
    active: boolean;
    moved: boolean;
    startX: number;
    startY: number;
    origX: number;
    origY: number;
  }>({
    active: false,
    moved: false,
    startX: 0,
    startY: 0,
    origX: 0,
    origY: 0,
  });

  useEffect(() => {
    if (typeof window === 'undefined' || typeof window.matchMedia !== 'function') return;
    const mq = window.matchMedia('(prefers-reduced-motion: reduce)');
    const sync = () => setReducedMotion(mq.matches);
    sync();
    mq.addEventListener?.('change', sync);
    return () => mq.removeEventListener?.('change', sync);
  }, []);

  const effectiveMotion = motionEnabled && !reducedMotion;

  const floorplan = useMemo(
    () => buildFloorplan(zones, allVisibleHosts, activeTaskHosts, now, text('ungrouped'), compact),
    [activeTaskHosts, allVisibleHosts, compact, now, text, zones],
  );

  const palette = useMemo(() => resolvePalette(isDark, themeTokens), [isDark, themeTokens]);

  const computeFitCamera = useCallback(() => {
    const el = viewportRef.current;
    const vw = el && el.clientWidth > 0 ? el.clientWidth : typeof window !== 'undefined' ? window.innerWidth : 1280;
    const vh = el && el.clientHeight > 0 ? el.clientHeight : typeof window !== 'undefined' ? window.innerHeight - 52 : 800;
    if (vw <= 680) {
      const scale = Math.min(1, (vw - 8) / floorplan.width);
      return { x: Math.max(0, Math.round((vw - floorplan.width * scale) / 2)), y: 6, scale };
    }
    const padTop = 58;
    const padBottom = 56;
    const padSide = 16;
    const scaleX = (vw - padSide * 2) / floorplan.width;
    const scaleY = (vh - padTop - padBottom) / floorplan.height;
    const scale = Math.max(0.48, Math.min(1.16, Math.min(scaleX, scaleY)));
    const x = Math.round((vw - floorplan.width * scale) / 2);
    const y = Math.round(padTop + Math.max(0, (vh - padTop - padBottom - floorplan.height * scale) / 2));
    return { x, y, scale };
  }, [floorplan.height, floorplan.width]);

  const focusPoint = useCallback(
    (wx: number, wy: number, targetScale?: number) => {
      const el = viewportRef.current;
      if (!el) return;
      const vw = Math.max(320, el.clientWidth);
      const vh = Math.max(420, el.clientHeight);
      const scale = targetScale ?? Math.max(0.85, Math.min(1.15, camera.scale));
      setCamera({
        scale,
        x: Math.round(vw / 2 - wx * scale),
        y: Math.round(vh / 2 - wy * scale),
      });
    },
    [camera.scale],
  );

  // Auto-fit when container resizes or initial layout changes
  useEffect(() => {
    const syncSize = () => {
      const vw = viewportRef.current?.clientWidth || (typeof window !== 'undefined' ? window.innerWidth : 1280);
      setCompact(vw <= 680);
      setCamera(computeFitCamera());
    };
    syncSize();
    if (typeof ResizeObserver === 'undefined' || !viewportRef.current) return;
    const ro = new ResizeObserver(syncSize);
    ro.observe(viewportRef.current);
    return () => ro.disconnect();
  }, [computeFitCamera]);

  // Handle external camera requests from HUD (Boss / Lounge / Restroom / Zone / Search Host / Fit)
  useEffect(() => {
    if (!cameraRequest) return;
    const id = window.requestAnimationFrame(() => {
      if (cameraRequest.kind === 'fit') {
        setCamera(computeFitCamera());
      } else if (cameraRequest.kind === 'boss') {
        const r = floorplan.bossRoom;
        focusPoint(r.x + r.w / 2, r.y + r.h / 2, 1.05);
      } else if (cameraRequest.kind === 'lounge') {
        const r = floorplan.loungeRoom;
        focusPoint(r.x + r.w / 2, r.y + r.h / 2, 1.05);
      } else if (cameraRequest.kind === 'restroom') {
        const r = floorplan.restroom;
        focusPoint(r.x + r.w / 2, r.y + r.h / 2, 1.12);
      } else if (cameraRequest.kind === 'zone' && cameraRequest.id) {
        const room = floorplan.rooms.find(r => r.zoneKey === cameraRequest.id);
        if (room) focusPoint(room.rect.x + room.rect.w / 2, room.rect.y + room.rect.h / 2, 0.98);
      } else if (cameraRequest.kind === 'host' && cameraRequest.id) {
        const desk = floorplan.allDesks.find(d => d.host.id === cameraRequest.id);
        if (desk) focusPoint(desk.rect.x + desk.rect.w / 2, desk.rect.y + desk.rect.h / 2, 1.08);
      }
    });
    return () => window.cancelAnimationFrame(id);
  }, [cameraRequest, computeFitCamera, floorplan, focusPoint]);

  // Petting the cat from popup or scene bursts hearts without resetting anything
  useEffect(() => {
    if (petCatSeq > 0) {
      simRef.current?.petCat(palette.primary);
    }
  }, [palette.primary, petCatSeq]);

  // Sync latest React props into persistent simulation ref WITHOUT resetting positions or tearing down RAF!
  useEffect(() => {
    if (!simRef.current) simRef.current = new OfficeSimulation(text);
    const sim = simRef.current;
    sim.setText(text);
    sim.sync(floorplan, bossMood, activeTaskHosts, now, compact);
    latestRef.current = {
      floorplan,
      palette,
      effectiveMotion,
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
      compact,
    };

    // When motion is paused / reduced, immediately paint a single crisp static frame on prop/hover updates
    if (!effectiveMotion) {
      const canvas = canvasRef.current;
      if (!canvas) return;
      let ctx: CanvasRenderingContext2D | null;
      try {
        ctx = canvas.getContext('2d');
      } catch {
        return;
      }
      if (!ctx) return;
      drawOfficeWorld({
        ctx,
        floorplan,
        sim,
        palette,
        animate: false,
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
      });
      canvas.dataset.supPos = Array.from(sim.supervisors.values())
        .map(s => `${s.clusterId}:${s.x.toFixed(1)},${s.y.toFixed(1)}`)
        .join(';');
    }
  }, [
    activeTaskHosts,
    bossMood,
    text,
    bossSelected,
    compact,
    effectiveMotion,
    floorplan,
    hoveredKey,
    now,
    palette,
    pendingApprovalsCount,
    recentTasks,
    securityUnresolved,
    selectedClusterId,
    selectedHostId,
    stats,
    summary,
    totalHosts,
  ]);

  // Persistent 2D Canvas Simulation & Render Loop — ONLY depends on canvas size & motion toggle!
  useEffect(() => {
    const canvas = canvasRef.current;
    if (!canvas) return;
    let ctx: CanvasRenderingContext2D | null;
    try {
      ctx = canvas.getContext('2d');
    } catch {
      return;
    }
    if (!ctx) return;

    if (!simRef.current) simRef.current = new OfficeSimulation(text);
    const sim = simRef.current;

    const dpr = Math.min(2, window.devicePixelRatio || 1);
    canvas.width = Math.round(floorplan.width * dpr);
    canvas.height = Math.round(floorplan.height * dpr);
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);

    let rafId = 0;
    let lastPerf = performance.now();
    let lastDomSyncPerf = -1000;

    const renderFrame = () => {
      const st = latestRef.current;
      const nowPerf = performance.now();
      const dt = Math.max(0, (nowPerf - lastPerf) / 1000);
      lastPerf = nowPerf;

      if (st) {
        if (effectiveMotion && dt > 0) {
          sim.step(dt, st.floorplan, st.hoveredKey, st.activeTaskHosts, st.now, st.compact, {
            hot: st.palette.hot,
            info: st.palette.info,
            muted: st.palette.muted,
            cool: st.palette.cool,
            primary: st.palette.primary,
          });
        }
        drawOfficeWorld({
          ctx: ctx!,
          floorplan: st.floorplan,
          sim,
          palette: st.palette,
          animate: effectiveMotion,
          bossMood: st.bossMood,
          summary: st.summary,
          totalHosts: st.totalHosts,
          stats: st.stats,
          recentTasks: st.recentTasks,
          pendingApprovalsCount: st.pendingApprovalsCount,
          securityUnresolved: st.securityUnresolved,
          activeTaskHosts: st.activeTaskHosts,
          selectedHostId: st.selectedHostId,
          selectedClusterId: st.selectedClusterId,
          bossSelected: st.bossSelected,
          hoveredKey: st.hoveredKey,
          now: st.now,
        });
        if (nowPerf - lastDomSyncPerf >= 120) {
          lastDomSyncPerf = nowPerf;
          canvas.dataset.supPos = Array.from(sim.supervisors.values())
            .map(s => `${s.clusterId}:${s.x.toFixed(1)},${s.y.toFixed(1)}`)
            .join(';');
        }
      }

      if (effectiveMotion && !document.hidden) {
        rafId = window.requestAnimationFrame(renderFrame);
      }
    };

    renderFrame();
    const onVis = () => {
      if (!document.hidden && effectiveMotion) {
        lastPerf = performance.now();
        cancelAnimationFrame(rafId);
        rafId = window.requestAnimationFrame(renderFrame);
      }
    };
    document.addEventListener('visibilitychange', onVis);
    return () => {
      cancelAnimationFrame(rafId);
      document.removeEventListener('visibilitychange', onVis);
    };
  }, [effectiveMotion, floorplan.height, floorplan.width]);

  const clientToWorld = useCallback(
    (clientX: number, clientY: number) => {
      const worldEl = worldRef.current;
      if (!worldEl) return null;
      const rect = worldEl.getBoundingClientRect();
      if (rect.width <= 0 || rect.height <= 0) return null;
      const scale = compact ? rect.width / floorplan.width : camera.scale;
      return {
        wx: (clientX - rect.left) / scale,
        wy: (clientY - rect.top) / scale,
      };
    },
    [camera.scale, compact, floorplan.width],
  );

  const onPointerDown = (event: ReactPointerEvent<HTMLDivElement>) => {
    if ((event.target as HTMLElement).closest('button, a, input, select')) return;
    dragRef.current = {
      active: true,
      moved: false,
      startX: event.clientX,
      startY: event.clientY,
      origX: camera.x,
      origY: camera.y,
    };
    event.currentTarget.setPointerCapture?.(event.pointerId);
  };

  const onPointerMove = (event: ReactPointerEvent<HTMLDivElement>) => {
    if (dragRef.current.active && !compact) {
      const dx = event.clientX - dragRef.current.startX;
      const dy = event.clientY - dragRef.current.startY;
      if (Math.hypot(dx, dy) > 5) dragRef.current.moved = true;
      if (dragRef.current.moved) {
        setCamera(prev => ({
          ...prev,
          x: dragRef.current.origX + dx,
          y: dragRef.current.origY + dy,
        }));
      }
      return;
    }

    // Hit-test live patrolling supervisors, walking employees, boss & props on Canvas!
    if ((event.target as HTMLElement).closest('button, a')) {
      if (canvasHover !== null) setCanvasHover(null);
      return;
    }
    const sim = simRef.current;
    const pt = clientToWorld(event.clientX, event.clientY);
    if (!sim || !pt) return;
    const hit = hitTestWorld(pt.wx, pt.wy, floorplan, sim);
    if (!hit) {
      if (canvasHover !== null) setCanvasHover(null);
      return;
    }

    let key = '';
    let label = '';
    if (hit.kind === 'supervisor') {
      key = `supervisor:${hit.zoneKey}`;
      const room = floorplan.rooms.find(r => r.zoneKey === hit.zoneKey);
      label = `${room?.zone.name ?? text('supervisor')} · ${text('supervisor')}`;
    } else if (hit.kind === 'boss') {
      key = 'boss';
      label = `${text('bossOffice')} · ${text('clickToInspect')}`;
    } else if (hit.kind === 'prop') {
      key = `prop:${hit.prop}`;
      label = text(PROP_LABEL_KEYS[hit.prop]);
    } else {
      key = `host:${hit.hostId}`;
      const host = allVisibleHosts.find(h => h.id === hit.hostId);
      label = host?.hostname || hit.hostId;
    }

    setCanvasHover(prev => {
      if (prev && prev.key === key && Math.hypot(prev.wx - hit.x, prev.wy - hit.y) < 2) return prev;
      return { key, wx: hit.x, wy: hit.y, label };
    });
  };

  const onPointerUp = (event: ReactPointerEvent<HTMLDivElement>) => {
    dragRef.current.active = false;
    try {
      event.currentTarget.releasePointerCapture?.(event.pointerId);
    } catch {
      // Ignore if not captured.
    }
  };

  const onViewportClick = (event: ReactMouseEvent<HTMLDivElement>) => {
    if (dragRef.current.moved) {
      dragRef.current.moved = false;
      return;
    }
    if ((event.target as HTMLElement).closest('button, a, input, select')) return;

    const sim = simRef.current;
    const pt = clientToWorld(event.clientX, event.clientY);
    if (!sim || !pt) {
      onDismissPopup();
      return;
    }
    const hit = hitTestWorld(pt.wx, pt.wy, floorplan, sim);
    if (!hit) {
      onDismissPopup();
      return;
    }
    const screenPt: ScreenPoint = { clientX: event.clientX, clientY: event.clientY };
    const root = viewportRef.current;
    if (hit.kind === 'supervisor') {
      const fallback = root?.querySelector<HTMLElement>(`[data-testid="office-supervisor-${hit.clusterId}"] button`) ?? null;
      onSelectZone(hit.clusterId, fallback, screenPt);
    } else if (hit.kind === 'boss') {
      const fallback = root?.querySelector<HTMLElement>('[data-testid="boss-office"] button') ?? null;
      onSelectBoss(fallback, screenPt);
    } else if (hit.kind === 'prop') {
      if (hit.prop === 'cat') sim.petCat(palette.primary);
      const fallback = root?.querySelector<HTMLElement>(`[data-testid="office-prop-${hit.prop}"]`) ?? null;
      onSelectProp(hit.prop, fallback, screenPt);
    } else {
      const fallback = root?.querySelector<HTMLElement>(`[data-testid="office-host-${hit.hostId}"]`) ?? null;
      onSelectHost(hit.hostId, fallback, screenPt);
    }
  };

  const onWheel = (event: ReactWheelEvent<HTMLDivElement>) => {
    const el = viewportRef.current;
    if (!el) return;
    event.preventDefault();
    const rect = el.getBoundingClientRect();
    const mx = event.clientX - rect.left;
    const my = event.clientY - rect.top;
    const factor = event.deltaY < 0 ? 1.09 : 0.915;
    setCamera(prev => {
      const nextScale = Math.max(0.42, Math.min(1.75, prev.scale * factor));
      const ratio = nextScale / prev.scale;
      return {
        scale: nextScale,
        x: Math.round(mx - (mx - prev.x) * ratio),
        y: Math.round(my - (my - prev.y) * ratio),
      };
    });
  };

  const zoomBy = (factor: number) => {
    const el = viewportRef.current;
    if (!el) return;
    const cx = el.clientWidth / 2;
    const cy = el.clientHeight / 2;
    setCamera(prev => {
      const nextScale = Math.max(0.42, Math.min(1.75, prev.scale * factor));
      const ratio = nextScale / prev.scale;
      return {
        scale: nextScale,
        x: Math.round(cx - (cx - prev.x) * ratio),
        y: Math.round(cy - (cy - prev.y) * ratio),
      };
    });
  };

  const worldStyle = {
    width: `${floorplan.width}px`,
    height: `${floorplan.height}px`,
    transform: `translate(${camera.x}px, ${camera.y}px) scale(${camera.scale})`,
  } as CSSProperties;
  // Compact mode scrolls vertically. CSS zoom keeps the document flow in sync so the
  // +/− controls and the mouse wheel still enlarge the floorplan on narrow screens.
  const compactWorldStyle = {
    width: `${floorplan.width}px`,
    height: `${floorplan.height}px`,
    margin: '0 auto',
    zoom: camera.scale,
  } as CSSProperties;

  return (
    <div
      ref={viewportRef}
      className="floor-viewport"
      data-compact={compact}
      data-hover-actor={Boolean(canvasHover)}
      onPointerDown={compact ? undefined : onPointerDown}
      onPointerMove={onPointerMove}
      onPointerUp={compact ? undefined : onPointerUp}
      onPointerCancel={compact ? undefined : onPointerUp}
      onPointerLeave={() => setCanvasHover(null)}
      onClick={onViewportClick}
      onWheel={compact ? undefined : onWheel}
    >
      <div
        ref={worldRef}
        className="floor-world"
        style={compact ? compactWorldStyle : worldStyle}
      >
        <canvas
          ref={canvasRef}
          className="floor-canvas"
          data-testid="office-canvas"
          style={{ width: floorplan.width, height: floorplan.height }}
          aria-hidden="true"
        />

        {/* Synchronized Semantic & Crisp Typography Interactive Overlay */}
        <div className="floor-overlay">
          {/* Live Floating Hover Pill over Moving Supervisors / Characters on Canvas */}
          {canvasHover && (
            <div
              className="floor-actor-tooltip"
              style={{ left: canvasHover.wx, top: canvasHover.wy - 22 }}
              aria-hidden="true"
            >
              {canvasHover.label}
            </div>
          )}

          {/* 1. Boss Office Room Sign & Interactive Hotspot */}
          <div
            className="floor-room-label"
            data-testid="boss-office"
            data-mood={bossMood}
            style={{
              left: floorplan.bossRoom.x + 12,
              top: floorplan.bossRoom.y + 10,
              width: floorplan.bossRoom.w - 24,
            }}
          >
            <button
              type="button"
              className="floor-room-sign floor-boss-sign"
              onMouseEnter={() => setDomHoverKey('boss')}
              onMouseLeave={() => setDomHoverKey(null)}
              onClick={event => onSelectBoss(event.currentTarget)}
            >
              <span className="floor-sign-code">HQ</span>
              <strong>{text('bossOffice')}</strong>
              <span className="floor-sign-meta">
                {summary.attention > 0 ? text('stateAttention', { count: summary.attention }) : text('stateNominal')}
              </span>
              <ArrowRightOutlined />
            </button>
          </div>

          {/* Clickable hit target over Boss desk */}
          <button
            type="button"
            className="floor-boss-hit"
            style={{
              left: floorplan.bossRoom.x + 38,
              top: floorplan.bossRoom.y + 84,
              width: Math.min(168, floorplan.bossRoom.w - 170),
              height: floorplan.bossRoom.h - 96,
            }}
            aria-label={`${text('bossOffice')} · ${text('bossClickHint')}`}
            onMouseEnter={() => setDomHoverKey('boss')}
            onMouseLeave={() => setDomHoverKey(null)}
            onClick={event => onSelectBoss(event.currentTarget)}
          />

          {/* Interactive Furniture & Props Hotspots */}
          {floorplan.props.map(prop => {
            const label = text(PROP_LABEL_KEYS[prop.id]);
            const isBulletin = prop.id === 'bulletin';
            return (
              <button
                key={prop.id}
                type="button"
                className={isBulletin ? 'floor-bulletin-hit floor-prop-hit' : 'floor-prop-hit'}
                data-prop={prop.id}
                data-testid={`office-prop-${prop.id}`}
                style={{
                  left: prop.rect.x,
                  top: prop.rect.y,
                  width: prop.rect.w,
                  height: prop.rect.h,
                }}
                title={label}
                aria-label={label}
                onMouseEnter={() => setDomHoverKey(`prop:${prop.id}`)}
                onMouseLeave={() => setDomHoverKey(null)}
                onClick={event => {
                  if (prop.id === 'cat') simRef.current?.petCat(palette.primary);
                  onSelectProp(prop.id, event.currentTarget);
                }}
              >
                {isBulletin ? (
                  <>
                    <span>{text('taskActivity')}</span>
                    <small>
                      {stats?.tasksAvailable && stats.todayTasks != null
                        ? `${text('todayMissions')} ${stats.todayTasks}`
                        : text('eventsHint')}
                    </small>
                  </>
                ) : (
                  <span className="floor-prop-tag">{label}</span>
                )}
              </button>
            );
          })}

          {/* 2. Lounge & Pantry Sign + Low-Load Chilling Guests */}
          <div
            className="floor-room-label"
            style={{
              left: floorplan.loungeRoom.x + 12,
              top: floorplan.loungeRoom.y + 10,
              width: floorplan.loungeRoom.w - 190,
            }}
          >
            <span className="floor-room-sign floor-static-sign">
              <span className="floor-sign-code">CAFE</span>
              <strong>{text('loungeRoom')}</strong>
              <span className="floor-sign-meta">
                {floorplan.loungeGuests.length > 0
                  ? text('loungeCount', { count: floorplan.loungeGuests.length })
                  : text('loungeEmpty')}
              </span>
            </span>
          </div>

          {floorplan.loungeGuests.map(guest => {
            const heat = hostHeat(guest.host, now);
            return (
              <button
                key={`lounge-${guest.host.id}`}
                type="button"
                className="floor-guest-pill floor-guest-lounge"
                style={{ left: guest.pos.x, top: guest.pos.y + 18 }}
                title={`${guest.host.hostname || guest.host.id} · ${text('inLoungeHint')}`}
                onMouseEnter={() => setDomHoverKey(`host:${guest.host.id}`)}
                onMouseLeave={() => setDomHoverKey(null)}
                onClick={event => onSelectHost(guest.host.id, event.currentTarget)}
              >
                <span className="floor-guest-name">{guest.host.hostname || guest.host.id}</span>
                {heat !== null && <small>{Math.round(heat)}%</small>}
              </button>
            );
          })}

          {/* 3. Restroom (WC) Sign + Offline Slacking Guests */}
          <div
            className="floor-room-label"
            style={{
              left: floorplan.restroom.x + 10,
              top: floorplan.restroom.y + 10,
              width: floorplan.restroom.w - 20,
            }}
          >
            <span className="floor-room-sign floor-static-sign" data-alert={floorplan.restroomGuests.length > 0}>
              <span className="floor-sign-code">WC</span>
              <strong>{text('restroomRoom')}</strong>
              <span className="floor-sign-meta">
                {floorplan.restroomGuests.length > 0
                  ? text('restroomCount', { count: floorplan.restroomGuests.length })
                  : text('restroomEmpty')}
              </span>
            </span>
          </div>

          {floorplan.restroomGuests.map(guest => (
            <button
              key={`wc-${guest.host.id}`}
              type="button"
              className="floor-guest-pill floor-guest-wc"
              style={{ left: guest.pos.x, top: guest.pos.y + 18 }}
              title={`${guest.host.hostname || guest.host.id} · ${text('inRestroomHint')}`}
              onMouseEnter={() => setDomHoverKey(`host:${guest.host.id}`)}
              onMouseLeave={() => setDomHoverKey(null)}
              onClick={event => onSelectHost(guest.host.id, event.currentTarget)}
            >
              <span className="floor-guest-name">{guest.host.hostname || guest.host.id}</span>
              <small>{text('offline')}</small>
            </button>
          ))}

          {/* 4. Department Rooms (Cluster Work Zones + Open Desk Area) */}
          {floorplan.rooms.map(room => {
            const isCluster = room.zone.id !== null;
            const zoneLabel = isCluster ? room.zone.name : text('ungrouped');
            const isPatrolling =
              isCluster &&
              effectiveMotion &&
              room.desks.length > 0 &&
              room.summary.mood !== 'empty' &&
              room.summary.mood !== 'unconfirmed';

            return (
              <section
                key={room.zoneKey}
                className="floor-dept-zone"
                data-testid={`office-zone-${room.zoneKey}`}
                data-empty={!room.zone.hosts.length}
                data-mood={room.summary.mood}
                style={{
                  left: room.rect.x,
                  top: room.rect.y,
                  width: room.rect.w,
                  height: room.rect.h,
                }}
              >
                <header className="floor-dept-header office-zone-header">
                  <div className="floor-dept-title">
                    <span className="floor-sign-code">{room.deptCode}</span>
                    <h2>{zoneLabel}</h2>
                    <small>{text('rackCount', { count: room.summary.total })}</small>
                    {!room.zone.membershipKnown && <Tag className="floor-unconfirmed">{text('unconfirmed')}</Tag>}
                  </div>

                  <div className="floor-dept-actions">
                    {isCluster ? (
                      <>
                        <span
                          className="floor-patrol-pill"
                          data-testid={`office-supervisor-${room.zone.id}`}
                          data-patrolling={isPatrolling}
                        >
                          <button
                            type="button"
                            className="floor-sup-btn"
                            onMouseEnter={() => setDomHoverKey(`supervisor:${room.zoneKey}`)}
                            onMouseLeave={() => setDomHoverKey(null)}
                            onClick={event => onSelectZone(room.zone.id!, event.currentTarget)}
                            aria-label={`${room.zone.name} · ${text('zoneDetails')}`}
                          >
                            <span>
                              {room.summary.mood === 'empty'
                                ? text('patrolEmpty')
                                : room.summary.mood === 'alert'
                                  ? text('patrolAlert', { count: room.summary.attention })
                                  : isPatrolling
                                    ? text('patrolNominal')
                                    : text('supervisor')}
                            </span>
                            <ArrowRightOutlined />
                          </button>
                        </span>
                        <button
                          type="button"
                          className="floor-sup-chat"
                          onClick={() => onChatZone(room.zone.id!)}
                          aria-label={`${room.zone.name} · ${text('chatCluster')}`}
                          title={text('chatCluster')}
                        >
                          <MessageOutlined />
                        </button>
                      </>
                    ) : (
                      <a className="floor-sup-btn" href="/cluster">
                        <span>{text('assignCluster')}</span>
                        <ArrowRightOutlined />
                      </a>
                    )}
                  </div>
                </header>

                {!room.zone.hosts.length && (
                  <div className="floor-empty-note">{text('emptyZone')}</div>
                )}

                {/* Cubicle Workstation Interactive Overlays */}
                {room.desks.map(desk => {
                  const host = desk.host;
                  const tone = hostTone(host, now);
                  const state = hostState(host, now);
                  const mood = employeeMood(host, now);
                  const loc = employeeLocation(host, now, activeTaskHosts.has(host.id));
                  const [cpu, mem, disk] = hostMetrics(host, now);
                  const heat = hostHeat(host, now);
                  const others = (memberships.get(host.id) ?? []).slice(1);
                  const relX = desk.rect.x - room.rect.x;
                  const relY = desk.rect.y - room.rect.y;
                  const locBadge =
                    loc === 'lounge'
                      ? text('badgeLounge')
                      : loc === 'restroom'
                        ? text('badgeRestroom')
                        : loc === 'desk_task'
                          ? text('activeTaskBadge')
                          : null;

                  return (
                    <button
                      key={host.id}
                      type="button"
                      className="floor-desk-hotspot studio-employee-desk"
                      style={{
                        left: relX,
                        top: relY,
                        width: desk.rect.w,
                        height: desk.rect.h,
                      }}
                      title={`${host.hostname || host.id}\n${text('ip')}: ${host.ip || text('unavailable')}\n${text(state)} · ${zoneLabel}`}
                      data-testid={`office-host-${host.id}`}
                      data-tone={tone}
                      data-state={state}
                      data-mood={mood}
                      data-location={loc}
                      data-selected={selectedHostId === host.id}
                      onMouseEnter={() => setDomHoverKey(`host:${host.id}`)}
                      onMouseLeave={() => setDomHoverKey(null)}
                      onClick={event => onSelectHost(host.id, event.currentTarget)}
                    >
                      <span className="floor-desk-top-row">
                        <span className="office-host-state" data-tone={STATE_TONES[state] ?? 'neutral'}>
                          <i aria-hidden="true" />
                          {text(state)}
                        </span>
                        {locBadge && <span className="floor-loc-tag" data-loc={loc}>{locBadge}</span>}
                        {others.length > 0 && <span className="floor-more-tag">+{others.length}</span>}
                      </span>

                      <span className="floor-desk-plate">
                        <span className="floor-desk-name-row">
                          <strong className="office-hostname">{host.hostname || host.id}</strong>
                          <span className="floor-desk-peak" data-tone={tone}>
                            {heat === null ? '—' : `${Math.round(heat)}%`}
                          </span>
                        </span>
                        <span className="office-meters floor-desk-metrics">
                          <span>C <b>{cpu === null ? text('unavailable') : `${Math.round(cpu)}%`}</b></span>
                          <span>M <b>{mem === null ? text('unavailable') : `${Math.round(mem)}%`}</b></span>
                          <span>D <b>{disk === null ? text('unavailable') : `${Math.round(disk)}%`}</b></span>
                        </span>
                      </span>
                    </button>
                  );
                })}
              </section>
            );
          })}
        </div>
      </div>

      {/* Bottom-Right Subtle Camera Zoom Controls */}
      <div className="floor-zoom-controls" role="group" aria-label={text('cameraControls')}>
        <button type="button" onClick={() => zoomBy(1.15)} aria-label={text('zoomIn')}>+</button>
        <button type="button" onClick={() => setCamera(computeFitCamera())} aria-label={text('resetView')}>
          {Math.round(camera.scale * 100)}%
        </button>
        <button type="button" onClick={() => zoomBy(0.87)} aria-label={text('zoomOut')}>−</button>
      </div>
    </div>
  );
}
