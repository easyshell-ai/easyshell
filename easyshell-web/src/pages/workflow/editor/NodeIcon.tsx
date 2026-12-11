import React from 'react';
import {
  AuditOutlined,
  BranchesOutlined,
  ClockCircleOutlined,
  CodeOutlined,
  MessageOutlined,
  NotificationOutlined,
  PlayCircleOutlined,
  RobotOutlined,
  StopOutlined,
  SwapOutlined,
  TagsOutlined,
} from '@ant-design/icons';
import type { WorkflowNodeType } from '../types';

const ICONS: Record<WorkflowNodeType, React.ReactNode> = {
  start: <PlayCircleOutlined />,
  'script-exec': <CodeOutlined />,
  transform: <SwapOutlined />,
  condition: <BranchesOutlined />,
  'ai-analyze': <RobotOutlined />,
  llm: <MessageOutlined />,
  classifier: <TagsOutlined />,
  code: <CodeOutlined />,
  approval: <AuditOutlined />,
  notify: <NotificationOutlined />,
  wait: <ClockCircleOutlined />,
  end: <StopOutlined />,
};

/** Shared icon mapping for the twelve node types used by the palette, inspector, and help. */
export const NodeTypeIcon: React.FC<{ type: WorkflowNodeType }> = ({ type }) => <>{ICONS[type]}</>;

export default NodeTypeIcon;
