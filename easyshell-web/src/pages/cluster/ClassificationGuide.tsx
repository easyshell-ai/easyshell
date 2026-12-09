import { useState } from 'react';
import { BookOutlined, QuestionCircleOutlined } from '@ant-design/icons';
import { Button, Modal, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router-dom';
import { ruleEditorPath } from './officialRuleTemplates';

type Context = 'list' | 'editor' | 'preview';

export default function ClassificationGuide({ context, editorPath = ruleEditorPath }: { context: Context; editorPath?: string }) {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  const close = () => setOpen(false);
  const preview = context === 'preview';
  // Internal pages share the tab's login when opened from the editor, keeping its draft mounted.
  const referenceLink = context === 'editor' ? { target: '_blank', rel: 'opener' } : { onClick: close };

  return <>
    <Button icon={<QuestionCircleOutlined aria-hidden />} onClick={() => setOpen(true)}>
      {t('classificationGuide.title')}
    </Button>
    <Modal open={open} onCancel={close} title={t('classificationGuide.title')}
      closable={{ 'aria-label': t('common.close') }} footer={null} width={650}>
      <div className="cluster-guide">
        <Typography.Paragraph>{t(`classificationGuide.${context}Intro`)}</Typography.Paragraph>
        <section>
          <h3>{t(preview ? 'classificationGuide.manualPreviewTitle' : 'classificationGuide.manualTitle')}</h3>
          <ol>
            {preview ? <>
              <li>{t('classificationGuide.manualPreviewChoose')}</li>
              <li>{t('classificationGuide.manualPreviewReview')}</li>
              <li>{t('classificationGuide.manualPreviewAdd')}</li>
            </> : <>
              <li>{t('classificationGuide.manualConfigure')}</li>
              <li>{t('classificationGuide.manualReview')}</li>
              <li>{t('classificationGuide.manualPublish')}</li>
            </>}
          </ol>
          <Typography.Paragraph type="secondary">{t('classificationGuide.shellNote')}</Typography.Paragraph>
          <Typography.Paragraph type="secondary">{t('classificationGuide.tagSources')}</Typography.Paragraph>
          {context === 'editor' ? (
            <Button onClick={close}>{t('classificationGuide.returnToEditor')}</Button>
          ) : (
            <Link to={editorPath} onClick={close}>{t('classificationGuide.openEditor')}</Link>
          )}
        </section>
        <section>
          <h3>{t('classificationGuide.aiTitle')}</h3>
          <ol>
            <li>{t('classificationGuide.aiDraft')}</li>
            <li>{t('classificationGuide.aiMode')}</li>
            <li>{t('classificationGuide.aiApprove')}</li>
          </ol>
          <Link to="/ai/chat?ruleCluster=create" {...referenceLink}>{t('classificationGuide.openChat')}</Link>
        </section>
        <Link className="cluster-guide-knowledge" to="/knowledge?base=kb_system_platform&entry=kbe_system_rule_clusters"
          {...referenceLink}>
          <BookOutlined aria-hidden />
          {t('classificationGuide.knowledge')}
        </Link>
      </div>
    </Modal>
  </>;
}
