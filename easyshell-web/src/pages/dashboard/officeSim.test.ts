import { describe, expect, it } from 'vitest';
import type { Agent, ClusterDetailVO, ClusterVO } from '../../types';
import { buildOffice, summarizeZone } from './officeModel';
import { buildFloorplan } from './officeFloorplan';
import { OfficeSimulation } from './officeSim';

const now = Date.parse('2026-11-25T00:00:00Z');
const colors = { hot: '#d95757', info: '#5db8a6', muted: '#a09d96', cool: '#5db872', primary: '#cc785c' };

function makeFloorplan(hosts: Agent[]) {
  const clusters = [{ id: 1, name: 'Production', agentCount: hosts.length }] as ClusterVO[];
  const details = new Map([[1, { id: 1, name: 'Production', description: '', createdBy: 1, agents: hosts } as ClusterDetailVO]]);
  const office = buildOffice(hosts, clusters, details);
  const zones = office.zones.map(zone => ({
    zone,
    summary: summarizeZone(zone, now),
    visibleHosts: zone.hosts,
  }));
  return buildFloorplan(zones, office.hosts, new Set(), now, '自由工位区', false);
}

describe('office autonomous simulation', () => {
  it('never resets supervisor position across re-syncs, telemetry polls, or hover pauses', () => {
    const hosts = [
      { id: 'h1', hostname: 'api-1', status: 1, lastHeartbeat: new Date(now).toISOString(), cpuUsage: 88, memUsage: 40, diskUsage: 20 } as Agent,
      { id: 'h2', hostname: 'api-2', status: 1, lastHeartbeat: new Date(now).toISOString(), cpuUsage: 20, memUsage: 30, diskUsage: 20 } as Agent,
    ];
    const fp = makeFloorplan(hosts);
    const sim = new OfficeSimulation();
    sim.sync(fp, 'focused', new Set(), now, false);

    const startX = sim.supervisors.get('1')!.x;
    for (let i = 0; i < 90; i++) sim.step(0.05, fp, null, new Set(), now, false, colors);
    const movedPos = { x: sim.supervisors.get('1')!.x, y: sim.supervisors.get('1')!.y };
    expect(Math.hypot(movedPos.x - startX, movedPos.y - (fp.rooms[0].rect.y + 54))).toBeGreaterThan(5);

    // Re-sync (simulating React re-render or 10s poll) must NOT reset position!
    sim.sync(fp, 'focused', new Set(), now + 10_000, false);
    expect(sim.supervisors.get('1')!.x).toBe(movedPos.x);
    expect(sim.supervisors.get('1')!.y).toBe(movedPos.y);

    // Hovering pauses supervisor strictly in place without jumping back to start.
    for (let i = 0; i < 20; i++) sim.step(0.05, fp, 'supervisor:1', new Set(), now, false, colors);
    expect(sim.supervisors.get('1')!.x).toBe(movedPos.x);
    expect(sim.supervisors.get('1')!.y).toBe(movedPos.y);
    expect(sim.supervisors.get('1')!.pausedByHover).toBe(true);
  });

  it('walks employees smoothly via corridor when real load transitions from lounge to hot desk', () => {
    const calmHost = { id: 'h1', hostname: 'api-1', status: 1, lastHeartbeat: new Date(now).toISOString(), cpuUsage: 18, memUsage: 25, diskUsage: 20 } as Agent;
    const fpCalm = makeFloorplan([calmHost]);
    const sim = new OfficeSimulation();
    sim.sync(fpCalm, 'relaxed', new Set(), now, false);
    expect(sim.employees.get('h1')!.location).toBe('lounge');
    const loungeY = sim.employees.get('h1')!.y;

    // Now real telemetry spikes CPU to 91% -> employee starts walking back to desk!
    const hotHost = { ...calmHost, cpuUsage: 91 };
    const fpHot = makeFloorplan([hotHost]);
    sim.sync(fpHot, 'focused', new Set(), now + 1000, false);
    const emp = sim.employees.get('h1')!;
    expect(emp.location).toBe('desk_hot');
    expect(emp.waypoints.length).toBeGreaterThan(1);
    // Did NOT instantaneously teleport on the first frame!
    expect(emp.y).toBe(loungeY);

    // After walking over time, employee arrives right at their desk.
    for (let i = 0; i < 400; i++) sim.step(0.05, fpHot, null, new Set(), now + 1000, false, colors);
    expect(emp.waypoints).toHaveLength(0);
    expect(Math.abs(emp.y - (fpHot.allDesks[0].rect.y + 47))).toBeLessThan(2);
  });

  it('emits rising hearts and purr state when petting the office cat', () => {
    const fp = makeFloorplan([]);
    const sim = new OfficeSimulation();
    sim.sync(fp, 'relaxed', new Set(), now, false);
    sim.petCat('#cc785c');
    expect(sim.cat.purrTimer).toBeGreaterThan(0);
    expect(sim.particles.filter(p => p.kind === 'heart').length).toBe(4);
  });
});
