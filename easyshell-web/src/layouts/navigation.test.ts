import { describe, expect, it } from 'vitest';
import { getNavigationBreadcrumbs, navigationDestinations, navigationSections, primaryNavigationDestinations, resolveNavigation } from './navigation';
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
  it('keeps chat and dashboard as independent primary destinations', () => {
    expect(primaryNavigationDestinations.map(item => item.path)).toEqual(['/ai/chat', '/overview']);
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
  it('keeps sections grouped but always visible in the sidebar', () => {
    expect(navigationSections.every(section => !('collapsible' in section))).toBe(true);
    expect(resolveNavigation('/system/agents').section?.key).toBe('intelligence');
    expect(resolveNavigation('/system/agents').section?.showGroupCrumb).toBe(true);
    expect(resolveNavigation('/ai/approval').section?.showGroupCrumb).not.toBe(true);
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
      { label: 'nav.group.ai_workspace' },
      { label: 'nav.workflow_run', path: '/workflow/run' },
      { label: 'nav.run_detail' },
    ]);
    expect(getNavigationBreadcrumbs('/workflow/view/12/versions/34')).toEqual([
      { label: 'nav.dashboard', path: '/overview' },
      { label: 'nav.group.ai_workspace' },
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
