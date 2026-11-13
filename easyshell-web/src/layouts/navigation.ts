/** Presentation metadata only: URLs and page ownership remain in the router. */
export interface NavigationDestination {
  path: string;
  label: string;
}
export interface NavigationSection {
  key: string;
  label: string;
  collapsible?: boolean;
  destinations: NavigationDestination[];
}
const destination = (path: string, label: string): NavigationDestination => ({ path, label });
export const navigationSections: NavigationSection[] = [
  { key: 'overview', label: 'nav.group.overview', destinations: [destination('/', 'nav.dashboard')] },
  { key: 'infrastructure', label: 'nav.group.infrastructure', destinations: [destination('/host', 'nav.host'), destination('/cluster', 'nav.cluster')] },
  { key: 'automation', label: 'nav.group.automation', destinations: [
    destination('/script', 'nav.script_library'), destination('/task', 'nav.task'), destination('/workflow', 'nav.workflow'),
    destination('/workflow/run', 'nav.workflow_run'), destination('/ai/scheduled', 'nav.ai_schedules'),
  ] },
  { key: 'intelligence', label: 'nav.group.ai_workspace', collapsible: true, destinations: [
    destination('/ai/chat', 'nav.ai_chat'), destination('/ai/reports', 'nav.ai_reports'),
    destination('/system/agents', 'nav.system_agents'), destination('/system/memory', 'nav.system_memory'),
    destination('/system/sop', 'nav.system_sop'), destination('/system/ai', 'nav.system_ai'),
  ] },
  { key: 'operations', label: 'nav.group.operations', destinations: [
    destination('/ai/approval', 'nav.task_confirmations'), destination('/workflow/approvals', 'nav.workflow_confirmations'), destination('/audit', 'nav.audit'),
  ] },
  { key: 'settings', label: 'nav.system', collapsible: true, destinations: [
    destination('/system/users', 'nav.system_users'), destination('/system/config', 'nav.system_config'),
    destination('/system/bot', 'nav.system_bot'), destination('/system/risk', 'nav.system_risk'),
  ] },
];
export const navigationDestinations = navigationSections.flatMap(section => section.destinations);
interface DetailRoute { pattern: string; destination: string; label: string }
const detailRoutes: DetailRoute[] = [
  { pattern: '/host/:agentId', destination: '/host', label: 'nav.host_detail' },
  { pattern: '/terminal/:agentId', destination: '/host', label: 'nav.terminal' },
  { pattern: '/script/new', destination: '/script', label: 'script.createScript' },
  { pattern: '/script/edit/:id', destination: '/script', label: 'script.editScript' },
  { pattern: '/workflow/editor/:id', destination: '/workflow', label: 'nav.workflow_editor' },
  { pattern: '/workflow/run/:runId', destination: '/workflow/run', label: 'nav.run_detail' },
];
function matches(pattern: string, pathname: string): boolean {
  const expected = pattern.split('/').filter(Boolean);
  const actual = pathname.split('/').filter(Boolean);
  return expected.length === actual.length && expected.every((segment, i) => segment.startsWith(':') || segment === actual[i]);
}
export function resolveNavigation(url: string) {
  const pathname = url.split(/[?#]/)[0];
  const direct = navigationDestinations.find(item => matches(item.path, pathname));
  const detail = direct ? undefined : detailRoutes.find(item => matches(item.pattern, pathname));
  const selected = direct ?? navigationDestinations.find(item => item.path === detail?.destination);
  const section = selected ? navigationSections.find(item => item.destinations.includes(selected)) : undefined;
  return { selected, detail, section };
}
export function getNavigationOpenKeys(pathname: string): string[] {
  const section = resolveNavigation(pathname).section;
  return section?.collapsible ? [section.key] : [];
}
export interface NavigationCrumb { label: string; path?: string }
export function getNavigationBreadcrumbs(pathname: string): NavigationCrumb[] {
  const { selected, detail, section } = resolveNavigation(pathname);
  const crumbs: NavigationCrumb[] = [{ label: 'nav.dashboard', path: selected?.path === '/' ? undefined : '/' }];
  if (!selected || selected.path === '/') return crumbs;
  if (section?.collapsible) crumbs.push({ label: section.label });
  crumbs.push({ label: selected.label, path: detail ? selected.path : undefined });
  if (detail) crumbs.push({ label: detail.label });
  return crumbs;
}
