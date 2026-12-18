import { describe, expect, it } from 'vitest';
import { getNavigationBreadcrumbs, navigationDestinations, navigationSections, primaryNavigationDestinations, resolveNavigation, workspaces, workspaceLocation } from './navigation';
import en from '../i18n/locales/en-US.json';
import zh from '../i18n/locales/zh-CN.json';
import routerSource from '../router/index.tsx?raw';
import lazyPagesSource from '../router/lazyPages.ts?raw';

describe('authenticated navigation metadata', () => {
  it('does not expose retired group routes, navigation or lazy pages', () => {
    expect(resolveNavigation('/ai/team').selected).toBeUndefined();
    expect(navigationDestinations.some(item => item.path.startsWith('/ai/team'))).toBe(false);
    expect(routerSource).not.toContain("path: 'ai/team'");
    expect(lazyPagesSource).not.toContain('pages/ai/team');
  });
  it('keeps AI operations next to chat and selects it for plan details', () => {
    expect(primaryNavigationDestinations.map(item => item.path)).toEqual(['/ai/chat', '/ai/ops', '/knowledge']);
    expect(resolveNavigation('/ai/ops/plans/24').menuPath).toBe('/ai/ops');
    expect(navigationSections.some(section => section.key === 'overview')).toBe(false);
    expect(getNavigationBreadcrumbs('/overview')).toEqual([{ label: 'nav.dashboard', path: undefined }]);
    expect(getNavigationBreadcrumbs('/ai/chat')).toEqual([{ label: 'nav.dashboard', path: '/overview' }, { label: 'nav.ai_chat', path: undefined }]);
  });
  it('covers every declared authenticated router path without changing the router', () => {
    const paths = [...routerSource.matchAll(/path: '([^']+)'/g)].map(match => match[1]).filter(path => !path.startsWith('/'));
    expect(paths.length).toBeGreaterThan(20);
    for (const path of paths) {
      const concrete = '/' + path.replace(/:[^/]+/g, 'resource-123');
      expect(resolveNavigation(concrete).selected, concrete).toBeDefined();
    }
  });
  it.each(navigationDestinations.map(item => [item.path, item.path]))('%s selects %s', (path, selected) => {
    expect(resolveNavigation(path).selected?.path).toBe(selected);
  });
  it.each([
    ['/host/agent-1', '/host'], ['/terminal/agent-1', '/terminal'], ['/files/agent-1', '/files'], ['/script/new', '/script'],
    ['/script/edit/12', '/script'], ['/workflow/editor/12', '/workflow'], ['/workflow/run/run-1', '/workflow/run'],
    ['/workflow/view/12/versions/34?expectBaseVersion=2', '/workflow'],
    ['/task?taskId=t1', '/task'], ['/workflow/approvals', '/workflow/approvals'], ['/ai/approval', '/ai/approval'],
    ['/system/memory', '/knowledge'], ['/system/sop', '/knowledge'],
  ])('%s selects its exact destination %s', (path, selected) => expect(resolveNavigation(path).selected?.path).toBe(selected));
  it.each(['/hostile', '/host/a/extra', '/workflow/running', '/workflow/editor', '/workflow/run/r/extra', '/workflow/view/12/versions', '/workflow/view/12/versions/34/extra', '/ai', '/system'])('does not prefix-match %s', path => {
    expect(resolveNavigation(path).selected).toBeUndefined();
  });
  it('assigns each visible destination to one workspace, including query-driven panes', () => {
    const paths = workspaces.flatMap(mode => mode.items.map(item => item.path));
    expect(new Set(paths).size).toBe(paths.length);
    for (const { path } of navigationDestinations.filter(item => !item.hidden)) expect(paths).toContain(path);
    for (const path of paths) expect(workspaceLocation(path).selected).toBe(path);
    expect(workspaceLocation('/ai/inspection/plans/42').workspace.key).toBe('ops');
    expect(workspaceLocation('/workflow/approvals').workspace.key).toBe('review');
    for (const path of ['/overview', '/market', '/script/edit/12', '/workflow/run/42', '/workflow/editor/12']) {
      expect(workspaceLocation(path).workspace.key, path).toBe('resources');
    }
    for (const path of ['/ai/inspection', '/ai/scheduled', '/ai/reports', '/security/scans/12']) {
      expect(workspaceLocation(path).workspace.key, path).toBe('ops');
    }
    expect(workspaceLocation('/task?taskId=t1').workspace.key).toBe('review');
    expect(resolveNavigation('/system/agents').section?.key).toBe('settings');
    expect(resolveNavigation('/system/agents').section?.showGroupCrumb).toBe(true);
    expect(resolveNavigation('/ai/approval').section?.showGroupCrumb).not.toBe(true);
  });
  it('highlights a visible destination for every workspace route, including legacy deep links', () => {
    const visible = new Set([...primaryNavigationDestinations, ...navigationSections
      .filter(section => section.key !== 'settings').flatMap(section => section.destinations.filter(item => !item.hidden))]
      .map(item => item.path));
    for (const [, path] of routerSource.matchAll(/path: '([^'/][^']*)'/g)) {
      const route = resolveNavigation(`/${path.replace(/:[^/]+/g, '42')}/?from=history`);
      if (route.section?.key !== 'settings') expect(visible.has(route.menuPath!), path).toBe(true);
    }
    expect(resolveNavigation('/ai/reports/?reportId=12').menuPath).toBe('/ai/inspection');
    expect(resolveNavigation('/workflow/run/12').menuPath).toBe('/workflow');
    expect(resolveNavigation('/workflow/approvals').menuPath).toBe('/approvals');
  });
  it('uses only real destinations as breadcrumb links and hides resource IDs', () => {
    for (const path of [...navigationDestinations.map(item => item.path), '/workflow/run/secret-id', '/workflow/view/secret-id/versions/secret-id', '/terminal/secret-id', '/files/secret-id', '/script/edit/secret-id']) {
      for (const crumb of getNavigationBreadcrumbs(path)) {
        if (crumb.path) expect(navigationDestinations.some(item => item.path === crumb.path)).toBe(true);
        expect(crumb.label).not.toContain('secret-id');
      }
    }
    expect(getNavigationBreadcrumbs('/workflow/run/123')).toEqual([
      { label: 'nav.dashboard', path: '/overview' },
      { label: 'nav.rail.resources' },
      { label: 'nav.workflow_run', path: '/workflow/run' },
      { label: 'nav.run_detail' },
    ]);
    expect(getNavigationBreadcrumbs('/workflow/view/12/versions/34')).toEqual([
      { label: 'nav.dashboard', path: '/overview' },
      { label: 'nav.rail.resources' },
      { label: 'nav.workflow', path: '/workflow' },
      { label: 'workflowVersionViewer.title' },
    ]);
  });
  it('has unique destinations and bilingual labels', () => {
    expect(new Set(navigationDestinations.map(item => item.path)).size).toBe(navigationDestinations.length);
    for (const item of navigationDestinations) {
      for (const locale of [en, zh]) expect(item.label.split('.').reduce<unknown>((value, key) => (value as Record<string, unknown>)[key], locale)).toBeTypeOf('string');
    }
  });
});
