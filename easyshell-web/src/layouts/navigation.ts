import { KNOWLEDGE_EXPERIENCE_PATH, OPS_INCIDENTS_PATH, OPS_PLANS_PATH } from '../router/paths';

/** Presentation metadata only: URLs and page ownership remain in the router. */
export interface NavigationDestination {
  path: string;
  label: string;
  hidden?: boolean;
  menuParent?: string;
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
  destination('/overview', 'nav.dashboard'),
  destination('/ai/chat', 'nav.ai_chat'),
  destination(OPS_PLANS_PATH, 'nav.ai_ops'),
  destination('/knowledge', 'nav.knowledge'),
];
export const navigationSections: NavigationSection[] = [
  { key: 'infrastructure', label: 'nav.group.infrastructure', showGroupCrumb: true, destinations: [
    destination('/host', 'nav.host'),
    destination('/cluster', 'nav.cluster'),
    destination('/terminal', 'nav.terminal'),
    destination('/files', 'nav.files'),
  ] },
  { key: 'operations', label: 'nav.group.response', showGroupCrumb: true, destinations: [
    destination('/monitor', 'nav.monitor'),
    destination('/security', 'nav.security'),
  ] },
  { key: 'automation', label: 'nav.group.automation', showGroupCrumb: true, destinations: [
    destination('/ai/inspection', 'nav.ai_scheduled'),
    destination('/script', 'nav.script_library'),
    { ...destination('/market', 'nav.script_market'), hidden: true, menuParent: '/script' },
    destination('/workflow', 'nav.workflow'),
    { ...destination('/workflow/run', 'nav.workflow_run'), hidden: true, menuParent: '/workflow' },
    destination('/task', 'nav.task_center'),
  ] },
  { key: 'review', label: 'nav.group.operations', destinations: [
    destination('/approvals', 'nav.approval_center'),
    { ...destination('/ai/approval', 'nav.task_confirmations'), hidden: true, menuParent: '/approvals' },
    { ...destination('/workflow/approvals', 'nav.workflow_confirmations'), hidden: true, menuParent: '/approvals' },
    destination('/audit', 'nav.audit'),
  ] },
  { key: 'settings', label: 'nav.system', showGroupCrumb: true, destinations: [
    destination('/ai-capabilities', 'header.ai_capabilities'),
    destination('/system/agents', 'nav.system_agents'),
    destination('/system/appearance', 'nav.system_appearance'),
    destination('/system/usage', 'nav.system_usage'),
    destination('/system/config', 'nav.system_config'), destination('/system/ai', 'nav.system_ai'), destination('/system/users', 'nav.system_users'),
    destination('/system/bot', 'nav.system_bot'), destination('/system/risk', 'nav.system_risk'),
  ] },
];
export const navigationDestinations = [...primaryNavigationDestinations, ...navigationSections.flatMap(section => section.destinations)];

const visibleIn = (group: string) => navigationSections.find(section => section.key === group)!
  .destinations.filter(item => !item.hidden);

export const workspaces = [
  { key: 'chat', label: 'nav.ai_chat', items: [destination('/ai/chat', 'nav.ai_chat')] },
  { key: 'ops', label: 'nav.ai_ops', items: [
    destination(OPS_PLANS_PATH, 'aiOps.plans'),
    destination(OPS_INCIDENTS_PATH, 'aiOps.incidents'),
    ...visibleIn('operations'),
    destination('/overview', 'nav.dashboard'),
  ] },
  { key: 'resources', label: 'nav.rail.resources', items: visibleIn('infrastructure') },
  { key: 'automation', label: 'nav.group.automation', items: visibleIn('automation') },
  { key: 'knowledge', label: 'nav.knowledge', items: [
    destination('/knowledge', 'knowledge.sectionLibrary'),
    destination(KNOWLEDGE_EXPERIENCE_PATH, 'knowledge.sectionExperience'),
    destination('/knowledge?section=skills', 'knowledge.sectionSkills'),
    destination('/knowledge?section=mcp', 'nav.rail.mcp'),
  ] },
  { key: 'review', label: 'nav.rail.review', items: visibleIn('review') },
  { key: 'settings', label: 'nav.system', items: visibleIn('settings') },
] as const;

export type Workspace = typeof workspaces[number];

export function workspaceLocation(url: string) {
  const { menuPath } = resolveNavigation(url);
  const workspace = workspaces.find(mode => mode.items.some(item => item.path === menuPath)) ?? workspaces[0];
  const query = new URLSearchParams(url.split('?')[1]);
  let selected = menuPath;
  if (menuPath === OPS_PLANS_PATH && query.get('tab') === 'operations') selected = OPS_INCIDENTS_PATH;
  if (menuPath === '/knowledge' && !query.has('entry')) {
    const section = query.get('section');
    selected = workspace.items.find(item => item.path === `/knowledge?section=${section}`)?.path ?? menuPath;
  }
  return { workspace, selected };
}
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
  const raw = url.split(/[?#]/)[0].replace(/\/+$/, '');
  const pathname = NAVIGATION_ALIASES[raw] ?? raw;
  const direct = navigationDestinations.find(item => matches(item.path, pathname));
  const detail = direct ? undefined : detailRoutes.find(item => matches(item.pattern, pathname));
  const selected = direct ?? navigationDestinations.find(item => item.path === detail?.destination);
  const section = selected ? navigationSections.find(item => item.destinations.includes(selected)) : undefined;
  return { selected, detail, section, menuPath: selected?.menuParent ?? selected?.path };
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
