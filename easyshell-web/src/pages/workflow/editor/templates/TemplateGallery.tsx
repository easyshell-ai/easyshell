import React, { useState } from 'react';
import { Alert, Button, Card, Modal, Space, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import type { WorkflowDefinition } from '../../types';
import { WORKFLOW_TEMPLATES, type WorkflowTemplateId } from './index';

/**
 * Template gallery (§3.4). Applying a template replaces the current graph.
 * Ask for confirmation if it already contains nodes other than start and end.
 */
export interface TemplateGalleryProps {
  open: boolean;
  definition: WorkflowDefinition;
  onCancel: () => void;
  onApply: (definition: WorkflowDefinition, templateId: WorkflowTemplateId) => void;
}

export const TemplateGallery: React.FC<TemplateGalleryProps> = ({ open, definition, onCancel, onApply }) => {
  const { t } = useTranslation();
  const [pending, setPending] = useState<WorkflowTemplateId | null>(null);

  const hasContent = (definition.nodes || []).some((node) => node.type !== 'start' && node.type !== 'end');
  const apply = (id: WorkflowTemplateId) => {
    const template = WORKFLOW_TEMPLATES.find((item) => item.id === id);
    if (!template) return;
    onApply(template.build(), id);
    setPending(null);
  };

  return (
    <Modal
      title={t('workflow.template.title')}
      open={open}
      onCancel={onCancel}
      footer={<Button onClick={onCancel}>{t('common.cancel')}</Button>}
      width={760}
    >
      <div data-testid="workflow-template-gallery" className="wf-template-gallery">
        <Alert type="info" showIcon message={t('workflow.template.intro')} style={{ marginBottom: 12 }} />
        <div className="wf-template-grid">
          {WORKFLOW_TEMPLATES.map((template) => (
            <Card
              key={template.id}
              size="small"
              className="wf-template-card"
              title={
                <Space>
                  <span>{template.id === 'aiReview' ? t('workflow.template.aiReview.safeName') : t(`workflow.template.${template.id}.safeName`)}</span>
                  <Tag color="blue">{t('workflow.template.badge')}</Tag>
                  <Tag color={template.id === 'restart' ? 'red' : template.id === 'aiReview' ? 'purple' : 'orange'}>
                    {template.id === 'aiReview'
                      ? t('workflow.template.aiReview.realAiCall')
                      : t(template.id === 'restart' ? 'workflow.template.realSideEffects' : 'workflow.template.simulated')}
                  </Tag>
                </Space>
              }
              actions={[
                <Button
                  key="apply"
                  type="primary"
                  data-testid={`workflow-template-${template.id}`}
                  onClick={() => (hasContent ? setPending(template.id) : apply(template.id))}
                >
                  {t('workflow.template.apply')}
                </Button>,
              ]}
            >
              <Typography.Paragraph type="secondary" style={{ marginBottom: 0 }}>
                {template.id === 'aiReview'
                  ? t('workflow.template.aiReview.safeDesc')
                  : t(`workflow.template.${template.id}.safeDesc`)}
              </Typography.Paragraph>
              {template.id === 'restart' && (
                <Alert type="warning" showIcon message={t('workflow.template.restart.executionWarning')} />
              )}
              {template.id === 'aiReview' && (
                <Alert type="warning" showIcon message={t('workflow.template.aiReview.externalInputWarning')} />
              )}
            </Card>
          ))}
        </div>
      </div>

      <Modal
        title={t('workflow.template.replaceTitle')}
        open={pending !== null}
        onCancel={() => setPending(null)}
        onOk={() => pending && apply(pending)}
        okText={t('workflow.template.replaceConfirm')}
        cancelText={t('common.cancel')}
        okButtonProps={{ danger: true }}
      >
        {t('workflow.template.replaceBody')}
      </Modal>
    </Modal>
  );
};

export default TemplateGallery;
