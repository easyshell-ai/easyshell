import { OPS_PLANS_PATH } from '../router/paths';

/** Presentation metadata only: URLs and page ownership remain in the router. */
export interface NavigationDestination {
  path: string;
  label: string;
  hidden?: boolean;
}
export interface NavigationSection {
  key: string;
  label: string;
  /** Include the section label as a breadcrumb context, never as a collapsible menu. */
  showGroupCrumb?: boolean;
  destinations: NavigationDestination[];
}
const destination = (path: string, label: string): NavigationDestination => ({ path, label });
export const primaryNavigationDestinations: NavigationDestination[] = [
  destination('/ai/chat', 'nav.ai_chat'), destination('/overview', 'nav.dashboard'),
];
export const navigationSections: NavigationSection[] = [
  { key: 'infrastructure', label: 'nav.group.infrastructure', destinations: [destination('/host', 'nav.host'), destination('/cluster', 'nav.cluster')] },
  { key: 'intelligence', label: 'nav.group.ai_workspace', showGroupCrumb: true, destinations: [
    destination('/script', 'nav.script_library'),
    { ...destination('/market', 'nav.script_market'), hidden: true },
    destination('/workflow', 'nav.workflow'),
    { ...destination('/workflow/run', 'nav.workflow_run'), hidden: true },
    destination(OPS_PLANS_PATH, 'nav.ai_ops'),
    destination('/ai/inspection', 'nav.ai_scheduled'),
    destination('/security', 'nav.security'),
    destination('/knowledge', 'nav.knowledge'),
    { ...destination('/ai-capabilities', 'header.ai_capabilities'), hidden: true },
    { ...destination('/system/agents', 'nav.system_agents'), hidden: true },
  ] },
  { key: 'common_tools', label: 'nav.group.common_tools', showGroupCrumb: true, destinations: [
    destination('/terminal', 'nav.terminal'), destination('/files', 'nav.files'), destination('/monitor', 'nav.monitor'),
  ] },
  { key: 'operations', label: 'nav.group.operations', destinations: [
    destination('/task', 'nav.task_center'), destination('/approvals', 'nav.approval_center'),
    { ...destination('/ai/approval', 'nav.task_confirmations'), hidden: true }, { ...destination('/workflow/approvals', 'nav.workflow_confirmations'), hidden: true }, destination('/audit', 'nav.audit'),
  ] },
  { key: 'settings', label: 'nav.system', showGroupCrumb: true, destinations: [
    destination('/system/appearance', 'nav.system_appearance'),
    destination('/system/usage', 'nav.system_usage'),
    destination('/system/config', 'nav.system_config'), destination('/system/ai', 'nav.system_ai'), destination('/system/users', 'nav.system_users'),
    destination('/system/bot', 'nav.system_bot'), destination('/system/risk', 'nav.system_risk'),
  ] },
];
export const navigationDestinations = [...primaryNavigationDestinations, ...navigationSections.flatMap(section => section.destinations)];
interface DetailRoute { pattern: string; destination: string; label: string }
const detailRoutes: DetailRoute[] = [
  { pattern: '/host/:agentId', destination: '/host', label: 'nav.host_detail' },
  { pattern: '/cluster/rules/new', destination: '/cluster', label: 'ruleCluster.newTitle' },
  { pattern: '/cluster/:id/rule/edit', destination: '/cluster', label: 'ruleCluster.editTitle' },
  { pattern: '/cluster/:id', destination: '/cluster', label: 'cluster.detail.title' },
  { pattern: '/terminal/:agentId', destination: '/terminal', label: 'commonTools.session' },
  { pattern: '/files/:agentId', destination: '/files', label: 'terminal.files.title' },
  { pattern: '/script/new', destination: '/script', label: 'script.createScript' },
  { pattern: '/script/edit/:id', destination: '/script', label: 'script.editScript' },
  { pattern: '/workflow/editor/:id', destination: '/workflow', label: 'nav.workflow_editor' },
  { pattern: '/workflow/view/:id/versions/:versionId', destination: '/workflow', label: 'workflowVersionViewer.title' },
  { pattern: '/workflow/run/:runId', destination: '/workflow/run', label: 'nav.run_detail' },
  { pattern: '/security/scans/:scanId', destination: '/security', label: 'security.invest.detailCrumb' },
  { pattern: `${OPS_PLANS_PATH}/plans/:planId`, destination: OPS_PLANS_PATH, label: 'aiOps.planView.title' },
  { pattern: '/ai/inspection/plans/:planId', destination: OPS_PLANS_PATH, label: 'aiOps.planView.title' },
];
function matches(pattern: string, pathname: string): boolean {
  const expected = pattern.split('/').filter(Boolean);
  const actual = pathname.split('/').filter(Boolean);
  return expected.length === actual.length && expected.every((segment, i) => segment.startsWith(':') || segment === actual[i]);
}
const NAVIGATION_ALIASES: Record<string, string> = {
  '/ai/scheduled': '/ai/inspection',
  '/ai/reports': '/ai/inspection',
  '/system/memory': '/knowledge',
  '/system/sop': '/knowledge',
};

export function resolveNavigation(url: string) {
  const raw = url.split(/[?#]/)[0];
  const pathname = NAVIGATION_ALIASES[raw] ?? raw;
  const direct = navigationDestinations.find(item => matches(item.path, pathname));
  const detail = direct ? undefined : detailRoutes.find(item => matches(item.pattern, pathname));
  const selected = direct ?? navigationDestinations.find(item => item.path === detail?.destination);
  const section = selected ? navigationSections.find(item => item.destinations.includes(selected)) : undefined;
  return { selected, detail, section };
}
export interface NavigationCrumb { label: string; path?: string }
export function getNavigationBreadcrumbs(pathname: string): NavigationCrumb[] {
  const { selected, detail, section } = resolveNavigation(pathname);
  const crumbs: NavigationCrumb[] = [{ label: 'nav.dashboard', path: selected?.path === '/overview' ? undefined : '/overview' }];
  if (!selected || selected.path === '/overview') return crumbs;
  if (section?.showGroupCrumb) crumbs.push({ label: section.label });
  crumbs.push({ label: selected.label, path: detail ? selected.path : undefined });
  if (detail) crumbs.push({ label: detail.label });
  return crumbs;
}
