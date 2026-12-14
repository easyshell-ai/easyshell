import { createBrowserRouter, Navigate } from 'react-router-dom';
import MainLayout from '../layouts/MainLayout';
import LazyLoad from './LazyLoad';
import SetupGate from './SetupGate';
import LegacyOpsPlan from './LegacyOpsPlan';
import RouteErrorPage from './RouteErrorPage';
import { KNOWLEDGE_EXPERIENCE_PATH } from './paths';
import Setup from '../pages/setup';
import {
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
} from './lazyPages';

const router = createBrowserRouter([
  { element: <SetupGate />, children: [
  { path: '/setup', element: <Setup /> },
  {
    path: '/login',
    element: <LazyLoad><Login /></LazyLoad>,
  },
  {
    path: '/',
    element: <MainLayout />,
    children: [
      {
        // A pathless layout boundary: a page crash replaces the content area only,
        // so the navigation and account menu from MainLayout remain available.
        errorElement: <RouteErrorPage />,
        children: [
          { path: 'approvals', element: <LazyLoad><ApprovalCenter /></LazyLoad> },
          {
            index: true,
            element: <Navigate to="/ai/chat" replace />,
          },
          { path: 'overview', element: <LazyLoad><Dashboard /></LazyLoad> },
          { path: 'system/appearance', element: <LazyLoad><AppearanceSettings /></LazyLoad> },
          { path: 'system/usage', element: <LazyLoad><UsageSettings /></LazyLoad> },
          {
            path: 'host',
            element: <LazyLoad><Host /></LazyLoad>,
          },
          {
            path: 'host/:agentId',
            element: <LazyLoad><HostDetail /></LazyLoad>,
          },
          {
            path: 'terminal',
            element: <LazyLoad><TerminalLanding /></LazyLoad>,
          },
          {
            path: 'terminal/:agentId',
            element: <LazyLoad><TerminalPage /></LazyLoad>,
          },
          {
            path: 'files',
            element: <LazyLoad><FilesLanding /></LazyLoad>,
          },
          {
            path: 'files/:agentId',
            element: <LazyLoad><FileManagerPage /></LazyLoad>,
          },
          {
            path: 'script',
            element: <LazyLoad><Script /></LazyLoad>,
          },
          {
            path: 'market',
            element: <Navigate to="/script?tab=market" replace />,
          },
          {
            path: 'script/new',
            element: <LazyLoad><ScriptWorkbench /></LazyLoad>,
          },
          {
            path: 'script/edit/:id',
            element: <LazyLoad><ScriptWorkbench /></LazyLoad>,
          },
          {
            path: 'task',
            element: <LazyLoad><Task /></LazyLoad>,
          },
          {
            path: 'workflow',
            element: <LazyLoad><WorkflowList /></LazyLoad>,
          },
          {
            path: 'workflow/editor/:id',
            element: <LazyLoad><WorkflowEditor /></LazyLoad>,
          },
          {
            path: 'workflow/view/:id/versions/:versionId',
            element: <LazyLoad><WorkflowVersionViewer /></LazyLoad>,
          },
          {
            path: 'workflow/run',
            element: <LazyLoad><WorkflowRunList /></LazyLoad>,
          },
          {
            path: 'workflow/run/:runId',
            element: <LazyLoad><WorkflowRunMonitor /></LazyLoad>,
          },
          {
            path: 'workflow/approvals',
            element: <LazyLoad><WorkflowApprovals /></LazyLoad>,
          },
          {
            path: 'cluster',
            element: <LazyLoad><Cluster /></LazyLoad>,
          },
          {
            path: 'cluster/rules/new',
            element: <LazyLoad><ClusterRuleEditor /></LazyLoad>,
          },
          {
            path: 'cluster/:id/rule/edit',
            element: <LazyLoad><ClusterRuleEditor /></LazyLoad>,
          },
          {
            path: 'cluster/:id',
            element: <LazyLoad><ClusterDetail /></LazyLoad>,
          },
          {
            path: 'ai/chat',
            element: <LazyLoad><AiChat /></LazyLoad>,
          },
          {
            path: 'ai-capabilities',
            element: <LazyLoad><AiCapabilities /></LazyLoad>,
          },
          { path: 'ai/ops', element: <LazyLoad><OpsWorkspace /></LazyLoad> },
          { path: 'ai/ops/plans/:planId', element: <LazyLoad><OpsPlanDetail /></LazyLoad> },
          { path: 'ai/inspection', element: <LazyLoad><AiInspection /></LazyLoad> },
          { path: 'ai/inspection/plans/:planId', element: <LegacyOpsPlan /> },
          {
            path: 'ai/scheduled',
            element: <LazyLoad><AiInspection defaultTab="schedules" /></LazyLoad>,
          },
          { path: 'ai/reports', element: <LazyLoad><AiInspection defaultTab="reports" /></LazyLoad> },
          {
            path: 'security',
            element: <LazyLoad><Security /></LazyLoad>,
          },
          {
            path: 'knowledge',
            element: <LazyLoad><KnowledgePage /></LazyLoad>,
          },
          {
            path: 'security/scans/:scanId',
            element: <LazyLoad><SecurityScanDetail /></LazyLoad>,
          },
          {
            path: 'monitor',
            element: <LazyLoad><Monitor /></LazyLoad>,
          },
          {
            path: 'ai/approval',
            element: <LazyLoad><AiApproval /></LazyLoad>,
          },
          {
            path: 'audit',
            element: <LazyLoad><Audit /></LazyLoad>,
          },
          {
            path: 'system/users',
            element: <LazyLoad><Users /></LazyLoad>,
          },
          {
            path: 'system/config',
            element: <LazyLoad><SystemConfig /></LazyLoad>,
          },
          {
            path: 'system/ai',
            element: <LazyLoad><AiConfig /></LazyLoad>,
          },
          {
            path: 'system/bot',
            element: <LazyLoad><BotConfig /></LazyLoad>,
          },
          {
            path: 'system/risk',
            element: <LazyLoad><RiskConfig /></LazyLoad>,
          },
          {
            path: 'system/agents',
            element: <LazyLoad><AgentConfig /></LazyLoad>,
          },
          {
            path: 'system/memory',
            element: <Navigate to={KNOWLEDGE_EXPERIENCE_PATH} replace />,
          },
          {
            path: 'system/sop',
            element: <Navigate to={KNOWLEDGE_EXPERIENCE_PATH} replace />,
          },
        ],
      },
    ],
  },
  ] },
]);

export default router;
