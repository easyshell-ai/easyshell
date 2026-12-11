import React, { useRef } from 'react';
import { Button, Space, Tabs, Tag, Tooltip, Typography } from 'antd';
import { DeleteOutlined, SaveOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import type { VariableSpec, WorkflowDefinition, WorkflowNode } from '../../types';
import NodeFormPanel from '../NodeFormPanel';
import { NodeTypeIcon } from '../NodeIcon';
import { NodeDocs } from './NodeDocs';
import { DataFlowTab } from './DataFlowTab';

/**
 * The node inspector provides Config, Data, and Docs tabs (§3.1 and §3.3).
 *
 * The editor controls whether this content appears in the 420 px sidebar or a
 * Drawer on narrow screens. Do not nest an additional Drawer here.
 */
export interface NodeInspectorProps {
  node: WorkflowNode;
  workflowId?: number;
  definition: WorkflowDefinition;
  onSave: (key: string, patch: Partial<WorkflowNode>) => void;
  onSaveMeta?: (variables: Record<string, VariableSpec>, label?: string) => void;
  onRequestDelete: (key: string) => void;
  remoteOptions?: boolean;
}

export const NodeInspector: React.FC<NodeInspectorProps> = ({
  node,
  workflowId,
  definition,
  onSave,
  onSaveMeta,
  onRequestDelete,
  remoteOptions,
}) => {
  const { t } = useTranslation();
  const fixed = node.type === 'start' || node.type === 'end';
  const submitRef = useRef<(() => Promise<void>) | null>(null);

  return (
    <section className="wf-inspector" data-testid="node-inspector" aria-label={t('workflow.inspector.title')}>
      <header className="wf-inspector-head">
        <span className="wf-inspector-icon">
          <NodeTypeIcon type={node.type} />
        </span>
        <div className="wf-inspector-title">
          <Typography.Text strong ellipsis>
            {node.name}
          </Typography.Text>
          <div className="wf-inspector-sub">
            <Tag>{t(`workflow.node.type.${node.type}`)}</Tag>
            <Typography.Text code type="secondary">
              {node.key}
            </Typography.Text>
            {fixed && <Tag>{t('workflow.node.fixed')}</Tag>}
          </div>
        </div>
      </header>
      <Tabs
        className="wf-inspector-tabs"
        defaultActiveKey="config"
        items={[
          {
            key: 'config',
            label: <span data-testid="node-inspector-tab-config">{t('workflow.inspector.tabs.config')}</span>,
            children: (
              <NodeFormPanel
                node={node}
                workflowId={workflowId}
                open
                definition={definition}
                onSave={onSave}
                onSaveMeta={onSaveMeta}
                onRequestDelete={onRequestDelete}
                remoteOptions={remoteOptions}
                showFooter={false}
                submitRef={submitRef}
              />
            ),
          },
          {
            key: 'data',
            label: <span data-testid="node-inspector-tab-data">{t('workflow.inspector.tabs.data')}</span>,
            children: <DataFlowTab definition={definition} node={node} />,
          },
          {
            key: 'docs',
            label: <span data-testid="node-inspector-tab-docs">{t('workflow.inspector.tabs.docs')}</span>,
            children: <NodeDocs type={node.type} />,
          },
        ]}
      />
      <footer className="wf-inspector-footer wf-inspector-footer-bar">
        <Space>
          <Button icon={<SaveOutlined />} type="primary" onClick={() => void submitRef.current?.()}>
            {t('common.save')}
          </Button>
          <Tooltip title={fixed ? t('workflow.inspector.deleteDisabled') : undefined}>
            <Button danger icon={<DeleteOutlined />} disabled={fixed} onClick={() => onRequestDelete(node.key)}>
              {t('common.delete')}
            </Button>
          </Tooltip>
          {fixed && <Tag>{t('workflow.node.fixed')}</Tag>}
        </Space>
      </footer>
    </section>
  );
};

export default NodeInspector;
