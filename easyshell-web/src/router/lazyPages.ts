import { lazy } from 'react';
import { OPS_PLANS_PATH } from './paths';

const loadLogin = () => import('../pages/login');
const loadChat = () => import('../pages/ai/chat');
const loadOps = () => import('../pages/ai/OpsWorkspace');
const Login = lazy(loadLogin);
const Dashboard = lazy(() => import('../pages/dashboard'));
const Host = lazy(() => import('../pages/host'));
const HostDetail = lazy(() => import('../pages/host/detail'));
const Script = lazy(() => import('../pages/script'));
const ScriptWorkbench = lazy(() => import('../pages/script/ScriptWorkbench'));
const Task = lazy(() => import('../pages/task'));
const Cluster = lazy(() => import('../pages/cluster'));
const ClusterDetail = lazy(() => import('../pages/cluster/ClusterDetailPage'));
const ClusterRuleEditor = lazy(() => import('../pages/cluster/ClusterRuleEditor'));
const Audit = lazy(() => import('../pages/audit'));
const TerminalPage = lazy(() => import('../pages/terminal'));
const TerminalLanding = lazy(() => import('../pages/tools/TerminalLanding'));
const FilesLanding = lazy(() => import('../pages/tools/FilesLanding'));
const FileManagerPage = lazy(() => import('../pages/files'));
const Users = lazy(() => import('../pages/system/users'));
const SystemConfig = lazy(() => import('../pages/system/config'));
const AppearanceSettings = lazy(() => import('../pages/system/AppearanceSettings'));
const UsageSettings = lazy(() => import('../pages/system/UsageSettings'));
const AiConfig = lazy(() => import('../pages/system/ai'));
const BotConfig = lazy(() => import('../pages/system/bot'));
const RiskConfig = lazy(() => import('../pages/system/risk'));
const AgentConfig = lazy(() => import('../pages/system/agents'));
const AiChat = lazy(loadChat);
const AiScheduled = lazy(() => import('../pages/ai/scheduled'));
const AiReports = lazy(() => import('../pages/ai/reports'));
const AiInspection = lazy(() => import('../pages/ai/inspection'));
const OpsWorkspace = lazy(loadOps);
const OpsPlanDetail = lazy(() => import('../pages/ai/OpsPlanDetail'));
const Security = lazy(() => import('../pages/security/SecurityRoute'));
const KnowledgePage = lazy(() => import('../pages/knowledge'));
const Monitor = lazy(() => import('../pages/monitor'));
const SecurityScanDetail = lazy(() => import('../pages/security/ScanDetailPage'));
const AiApproval = lazy(() => import('../pages/ai/approval'));
const AiCapabilities = lazy(() => import('../pages/ai/capabilities'));
const WorkflowList = lazy(() => import('../pages/workflow'));
const WorkflowEditor = lazy(() => import('../pages/workflow/editor'));
const WorkflowVersionViewer = lazy(() => import('../pages/workflow/view'));
const WorkflowRunList = lazy(() => import('../pages/workflow/run'));
const WorkflowRunMonitor = lazy(() => import('../pages/workflow/run/monitor'));
const WorkflowApprovals = lazy(() => import('../pages/workflow/approvals'));
const ApprovalCenter = lazy(() => import('../pages/approval'));

// Overlap static downloads with startup checks. Only the router mounts a page or
// requests private data, and a failed import is handled by the route boundary.
export function preloadPage(path: string) {
  switch (path) {
    case '/login': void loadLogin().catch(() => {}); break;
    case '/':
    case '/ai/chat': void loadChat().catch(() => {}); break;
    case OPS_PLANS_PATH: void loadOps().catch(() => {}); break;
  }
}

export {
  Login,
  Dashboard,
  Host,
  HostDetail,
  Script,
  ScriptWorkbench,
  Task,
  Cluster,
  ClusterDetail,
  ClusterRuleEditor,
  Audit,
  TerminalPage,
  TerminalLanding,
  FilesLanding,
  FileManagerPage,
  Users,
  SystemConfig,
  AppearanceSettings,
  UsageSettings,
  AiConfig,
  BotConfig,
  RiskConfig,
  AgentConfig,
  AiChat,
  AiScheduled,
  AiReports,
  AiInspection,
  OpsWorkspace,
  OpsPlanDetail,
  Security,
  SecurityScanDetail,
  KnowledgePage,
  Monitor,
  AiApproval,
  AiCapabilities,
  WorkflowList,
  WorkflowEditor,
  WorkflowVersionViewer,
  WorkflowRunList,
  WorkflowRunMonitor,
  WorkflowApprovals,
  ApprovalCenter,
};
