import { useEffect, useState } from 'react';
import { Alert, Button, Checkbox, Empty, Pagination, Select, Space, Tag, Typography } from 'antd';
import type { DefaultOptionType } from 'antd/es/select';
import { PlusOutlined, ReloadOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate } from 'react-router-dom';
import dayjs from 'dayjs';
import { getClassificationPreview } from '../../api/cluster';
import { getRuleTemplates } from '../../api/clusterRules';
import type { ClassificationDecision, ClassificationPreview, ClassificationPreviewItem, ClassificationTemplate } from '../../api/cluster';
import type { Agent } from '../../types';
import ClassificationGuide from './ClassificationGuide';
import { getOfficialRuleTemplate, officialRuleTemplates, officialTemplateGroup, ruleEditorPath } from './officialRuleTemplates';
import { RuleReason } from './RuleHostResults';
import { useRuleQuery } from './useRuleQuery';

export type PreviewCandidate = Pick<ClassificationPreviewItem, 'agentId' | 'generation'>;

interface Props {
  clusterId: number;
  members: Agent[];
  onReview: (candidates: PreviewCandidate[], trigger: HTMLElement) => void;
  initialTemplateId?: string;
}

const pageSize = 20;
const decisionOrder: Record<ClassificationDecision, number> = { MATCH: 0, UNKNOWN: 1, MISS: 2 };
const decisionColor: Record<ClassificationDecision, string> = { MATCH: 'success', UNKNOWN: 'warning', MISS: 'default' };
const officialOptions = officialRuleTemplates.map(starter => ({
  value: starter.key === 'operating-system' ? 'UBUNTU' : `official:${starter.key}`,
  label: starter.label,
  description: starter.key === 'operating-system' ? 'Preview Ubuntu hosts using collected operating-system facts.' : starter.description,
}));

function PreviewResults({ clusterId, members, onReview, template }: Props & { template: ClassificationTemplate }) {
  const { t } = useTranslation();
  const [page, setPage] = useState(1);
  const [attempt, setAttempt] = useState(0);
  const [selection, setSelection] = useState<{ preview: ClassificationPreview; ids: string[] }>();
  const [result, setResult] = useState<{ page: number; attempt: number; members: Agent[]; data: ClassificationPreview | null }>();

  useEffect(() => {
    const controller = new AbortController();
    getClassificationPreview(clusterId, template, page, pageSize, controller.signal)
      .then(response => {
        if (controller.signal.aborted) return;
        if (response.code !== 200 || response.data?.template !== template || response.data.page !== page) throw new Error('preview');
        const lastPage = Math.max(1, Math.ceil(response.data.total / pageSize));
        if (page > lastPage) {
          setPage(lastPage);
          return;
        }
        setResult({ page, attempt, members, data: response.data });
      })
      .catch(() => {
        if (!controller.signal.aborted) setResult({ page, attempt, members, data: null });
      });
    return () => controller.abort();
  }, [attempt, clusterId, members, page, template]);

  const current = result?.page === page && result.attempt === attempt && result.members === members ? result : undefined;
  const preview = current?.data;
  const selected = selection && selection.preview === preview ? selection.ids : [];
  const items = [...(preview?.items ?? [])].sort((a, b) => decisionOrder[a.decision] - decisionOrder[b.decision]);
  const isMember = (item: ClassificationPreviewItem) => item.member || members.some(member => member.id === item.agentId);
  const eligible = items.filter(item => item.decision === 'MATCH' && !isMember(item));
  const candidates = eligible.filter(item => selected.includes(item.agentId))
    .map(({ agentId, generation }) => ({ agentId, generation }));
  const allSelected = eligible.length > 0 && candidates.length === eligible.length;

  return <div className="cluster-rule-stack">
    <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', flexWrap: 'wrap', gap: 8 }}>
      <div role="status">
        {!current ? <span className="cluster-workspace-muted">{t('common.loading')}</span> : preview ? <Space wrap size={6}>
          <Tag color="success" style={{ marginInlineEnd: 0 }}>{t('classification.decision.MATCH')}: {preview.counts.match}</Tag>
          <Tag color="warning" style={{ marginInlineEnd: 0 }}>{t('classification.decision.UNKNOWN')}: {preview.counts.unknown}</Tag>
          <Tag style={{ marginInlineEnd: 0 }}>{t('classification.decision.MISS')}: {preview.counts.miss}</Tag>
          <Tag color="blue" style={{ marginInlineEnd: 0 }}>{t('classification.members')}: {preview.counts.members}</Tag>
        </Space> : null}
      </div>
      <Space wrap size={8}>
        {preview && <Typography.Text type="secondary" style={{ fontSize: 12 }}>
          {t('classification.evaluatedAt', { time: dayjs(preview.evaluatedAt).format('YYYY-MM-DD HH:mm:ss') })}
        </Typography.Text>}
        <Button size="small" icon={<ReloadOutlined aria-hidden />} loading={!current} onClick={() => setAttempt(value => value + 1)}>
          {t('common.refresh')}
        </Button>
      </Space>
    </div>

    {preview === null && <Alert type="error" showIcon title={t('classification.loadFailed')} />}
    {preview && <>
      {eligible.length > 1 && <Checkbox checked={allSelected} indeterminate={candidates.length > 0 && !allSelected}
        onChange={event => setSelection({ preview, ids: event.target.checked ? eligible.map(item => item.agentId) : [] })}>
        {t('classificationGuide.selectPageMatches')}
      </Checkbox>}
      {items.length === 0 && <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('classification.noHosts')} />}
      {items.length > 0 && <ul className="cluster-classification-results">
        {items.map(item => {
          const member = isMember(item);
          const label = item.hostname || item.agentId;
          return <li key={item.agentId}>
            <div className="cluster-result-card-head">
              {item.decision === 'MATCH' && !member ? (
                <Checkbox checked={selected.includes(item.agentId)} onChange={event => {
                  const { checked } = event.target;
                  setSelection({ preview, ids: checked ? [...selected, item.agentId] : selected.filter(id => id !== item.agentId) });
                }}>
                  <Typography.Text strong>{label}</Typography.Text>
                </Checkbox>
              ) : <Typography.Text strong>{label}</Typography.Text>}
              <Space wrap size={4}>
                <Tag color={decisionColor[item.decision]} style={{ marginInlineEnd: 0 }}>{t(`classification.decision.${item.decision}`)}</Tag>
                {member && <Tag style={{ marginInlineEnd: 0 }}>{t('classification.member')}</Tag>}
              </Space>
            </div>
            <div className="cluster-result-reason" style={{ marginTop: 4 }}><RuleReason code={item.reason} /></div>
            {(item.source || item.observedAt) && <details>
              <summary>{t('classification.evidence')}</summary>
              <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                 {[item.source && t(`classification.source.${item.source}`, {
                    defaultValue: item.source === 'CAPACITY' ? t('ruleConditions.capacitySource') : t('common.unknown'),
                 }),
                  item.observedAt && t('hostFacts.observed') + ': ' + dayjs(item.observedAt).format('YYYY-MM-DD HH:mm:ss')]
                  .filter(Boolean).join(' · ')}
              </Typography.Text>
            </details>}
          </li>;
        })}
      </ul>}
    </>}
    {(result?.data?.total ?? 0) > pageSize && (
      <Pagination size="small" current={page} pageSize={pageSize} total={result?.data?.total}
        showSizeChanger={false} responsive onChange={setPage} />
    )}
    <div>
      <Button type="primary" icon={<PlusOutlined aria-hidden />} disabled={candidates.length === 0}
        onClick={event => onReview(candidates, event.currentTarget)}>
        {t('classification.review')}
      </Button>
    </div>
  </div>;
}

export default function ClassificationPreviewPanel(props: Props) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const [template, setTemplate] = useState<ClassificationTemplate | undefined>(
    () => props.initialTemplateId ? `custom:${props.initialTemplateId}` : undefined,
  );
  const editorPath = `${ruleEditorPath}?returnCluster=${props.clusterId}`;
  const { result, retry } = useRuleQuery(getRuleTemplates);
  const chooseTemplate = (value: string) => {
    if (value.startsWith('official:')) {
      const starter = getOfficialRuleTemplate(value.slice('official:'.length));
      if (starter) navigate(`${editorPath}&template=${starter.key}`);
    } else if (value === 'UBUNTU' || value === 'MYSQL_SYSTEM_PACKAGE' || value.startsWith('custom:')) {
      setTemplate(value as ClassificationTemplate);
    }
  };
  return <section id="cluster-classification-preview" aria-label={t('classification.title')} className="cluster-classification-preview">
    <div className="cluster-rule-stack">
      <div className="cluster-template-bar-row">
        <label className="cluster-rule-label cluster-template-bar-select">
          <span>{t('classification.templateLabel')}</span>
          <Select<string, DefaultOptionType & { description?: string }>
            aria-label={t('classification.templateLabel')} value={template} transitionName="" virtual={false}
            classNames={{ popup: { root: 'cluster-template-popup' } }}
            placeholder={t('clusterCustomRule.templatePlaceholder')} onChange={chooseTemplate}
            optionRender={option => option.data.description ? <div className="cluster-official-template-option">
              <div>{option.label}</div>
              <Typography.Text type="secondary">{option.data.description}</Typography.Text>
            </div> : option.label}
            options={[
              { label: officialTemplateGroup, options: officialOptions },
              { value: 'MYSQL_SYSTEM_PACKAGE', label: t('classification.template.MYSQL_SYSTEM_PACKAGE') },
              ...(result?.data?.length ? [{ label: t('clusterCustomRule.myTemplates'), options: result.data.map(item => ({
                value: `custom:${item.id}` as const, label: item.name,
              })) }] : []),
            ]} />
        </label>
        <ClassificationGuide context="preview" editorPath={editorPath} />
      </div>
      <Space wrap size={8}>
        <Typography.Text type="secondary" style={{ fontSize: 12.5 }}>{t('classification.hint')}</Typography.Text>
        <Link to={editorPath}>{t('clusterCustomRule.createTemplate')}</Link>
      </Space>
      {result && !result.data && <Alert type="warning" showIcon title={t('clusterCustomRule.templateLoadFailed')}
        action={<Button size="small" onClick={retry}>{t('common.retry')}</Button>} />}
      {template && <PreviewResults key={template} {...props} template={template} />}
    </div>
  </section>;
}
