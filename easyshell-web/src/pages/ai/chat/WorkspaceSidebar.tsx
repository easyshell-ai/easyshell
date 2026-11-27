import React from 'react';
import { Alert, Spin, theme } from 'antd';
import { useTranslation } from 'react-i18next';
import ChatSidebar, { type SidebarSessionGroup } from './ChatSidebar';
import type { TreeNode } from './types';
import { maskChatSecrets } from '../../../utils/chatDisplay';

type WorkspaceSidebarProps = React.ComponentProps<typeof ChatSidebar> & {
  targetTreeData: TreeNode[];
  hosts: Array<{ id: string }>;
  targetsStatus: 'loading' | 'ready' | 'error';
  onSelectCluster: (id: string) => void;
  onNewChatInProject?: (id: string) => void;
  activeWorkspaceClusterId?: number | null;
  onSelectGlobal?: () => void;
};

/** Workspace membership comes exclusively from the server session projection. */
const WorkspaceSidebar: React.FC<WorkspaceSidebarProps> = ({
  targetTreeData, hosts, targetsStatus, onSelectCluster, onNewChatInProject, activeWorkspaceClusterId = null, onSelectGlobal, ...sessionProps
}) => {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const clusters = targetTreeData.filter(node => node.value.startsWith('cluster_'));
  const hostIds = new Set(hosts.map(host => host.id));
  const visibleSessions = sessionProps.sessions.filter(session => !session.securityInvestigation);
  const groups: SidebarSessionGroup[] = [{ key: 'global', title: t('workspace.globalSessions'),
    sessions: visibleSessions.filter(session => session.workspaceClusterId == null),
    onSelect: onSelectGlobal, active: activeWorkspaceClusterId === null },
  ...(targetsStatus === 'ready' ? clusters.map(cluster => {
    const id = cluster.value.slice('cluster_'.length);
    return { key: cluster.key, title: maskChatSecrets(cluster.title || `#${id}`),
      sessions: visibleSessions.filter(session => String(session.workspaceClusterId) === id),
      onSelect: () => onSelectCluster(id), active: String(activeWorkspaceClusterId) === id,
      onNewChat: onNewChatInProject ? () => onNewChatInProject(id) : undefined,
      disabled: !!cluster.children?.length && !cluster.children.every(child => hostIds.has(child.value)) };
  }) : [])];
  // Keep readable conversations discoverable even if their project left the target catalog.
  const unavailable = visibleSessions.filter(session => session.workspaceClusterId != null
    && !groups.some(group => group.sessions.some(item => item.id === session.id)));
  if (unavailable.length) groups.push({ key: 'unavailable', title: t('workspace.unavailableProjects'), sessions: unavailable, onSelect: undefined, active: false });
  return <ChatSidebar {...sessionProps} sessions={visibleSessions} groups={groups}>
      {targetsStatus === 'loading' ? <div className="workspace-clusters-status"><Spin size="small" /></div>
        : targetsStatus === 'error' ? <Alert type="warning" showIcon title={t('workspace.targetLoadFailed')} />
          : clusters.length === 0 ? <div className="workspace-clusters-status" style={{ color: token.colorTextTertiary }}>
            {t('workspace.noClusterTargets')}
           </div> : null}
  </ChatSidebar>;
};

export default WorkspaceSidebar;
