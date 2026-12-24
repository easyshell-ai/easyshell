import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { Alert, Button, Checkbox, Form, Input, Select, Space, Steps, Tag, TimePicker, Typography } from 'antd';
import {
  ArrowLeftOutlined,
  DownOutlined,
  EyeOutlined,
  RightOutlined,
} from '@ant-design/icons';
import { Link, useLocation, useNavigate, useParams, useSearchParams } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import dayjs from 'dayjs';
import { getClusterDetail } from '../../api/cluster';
import { getClusterRule, previewClusterRule, publishClusterRule } from '../../api/clusterRules';
import { getTagList } from '../../api/tag';
import { CalendarPreview, OverlapSelect, ZoneSelect } from '../../components/schedule/CalendarFields';
import { viewerZone } from '../../utils/timeZone';
import PageShell from '../../layouts/PageShell';
import HelpTip from '../../components/common/HelpTip';
import { AssetAppearanceEditButton, AssetAppearanceEditor, AssetAppearanceGlyph } from '../../components/common/AssetAppearance';
import type { ClusterCustomFieldRequest, ClusterDetailVO, ClusterFieldValue } from '../../types';
import type { ClusterRule, RuleDraft, RuleGroup, RulePreview, RuleSchedule } from '../../types/clusterRules';
import { normalizeAssetAppearance } from '../../types/inventoryAppearance';
import ClassificationGuide from './ClassificationGuide';
import ClusterCustomFieldDefinitionList from './ClusterCustomFieldDefinitionList';
import ClusterCustomFieldInputs from './ClusterCustomFieldInputs';
import ClusterRulePreview from './ClusterRulePreview';
import RuleConditionFields from './RuleConditionFields';
import RuleTemplatePicker from './RuleTemplatePicker';
import { getOfficialRuleTemplate } from './officialRuleTemplates';
import {
  hasTagIdCondition, incompleteRule, readRuleResponse, ruleErrorCode, ruleErrorText, RuleRequestError, scheduleLabel, templateRule, weekdayLabel,
} from './rulePresentation';
import { isEmptyClusterFieldValue } from './clusterCustomFields';
import { useRuleQuery } from './useRuleQuery';
import { useClusterAccountKey, useClusterOwner } from './useClusterOwner';
import './cluster.css';

const days = [1, 2, 3, 4, 5, 6, 7];
const initialSchedule = (): RuleSchedule => ({ frequency: 'DAILY', time: '03:00', zone: viewerZone() });
const validTime = /^([01]\d|2[0-3]):[0-5]\d$/;
const refreshPreviewCodes = new Set(['RULE_PREVIEW_EXPIRED', 'RULE_PREVIEW_CHANGED', 'RULE_VERSION_CHANGED']);

type BasicFields = Pick<RuleDraft, 'name' | 'description' | 'customFields'>;
type EditorBase = { detail: ClusterDetailVO; rule: ClusterRule };
type Pending = 'preview' | 'publish' | 'reload';
type PreviewState = { data: RulePreview; draft: RuleDraft; rosterCount: number };

async function readEditorBase(id: number, signal: AbortSignal): Promise<EditorBase> {
  const detail = readRuleResponse(await getClusterDetail(id, signal));
  if (signal.aborted || detail.id !== id) throw new RuleRequestError('RULE_VERSION_CHANGED');
  if (detail.ruleSummary?.type !== 'RULE') throw new RuleRequestError('MANUAL_CLUSTER');
  const rule = readRuleResponse(await getClusterRule(id, signal));
  if (rule.clusterId !== id || (detail.membershipRevision != null && detail.membershipRevision !== rule.membershipRevision)) {
    throw new RuleRequestError('RULE_VERSION_CHANGED');
  }
  return { detail, rule };
}

export default function ClusterRuleEditor() {
  const { id } = useParams<{ id: string }>();
  const account = useClusterAccountKey();
  return <RuleEditorRoute key={`${account}:${id ?? 'new'}`} id={id === undefined ? undefined : Number(id)} />;
}

function RuleEditorRoute({ id }: { id?: number }) {
  const { t } = useTranslation();
  const load = useCallback(async (signal: AbortSignal) => ({
    code: 200, message: '', data: id === undefined ? null : await readEditorBase(id, signal),
  }), [id]);
  const { result, retry } = useRuleQuery(load);
  if (result && 'data' in result) return <RuleEditor id={id} initialBase={result.data ?? null} />;
  return <PageShell title={t(id === undefined ? 'ruleCluster.newTitle' : 'ruleCluster.editTitle')} loading={!result}
    extra={<Link to={id === undefined ? '/cluster' : `/cluster/${id}`}><Button icon={<ArrowLeftOutlined />}>{t('common.back')}</Button></Link>}>
    {result && <Alert type="error" showIcon title={ruleErrorText(t, result.error)}
      action={<Button onClick={retry}>{t('common.retry')}</Button>} />}
  </PageShell>;
}

function RuleEditor({ id, initialBase }: { id?: number; initialBase: EditorBase | null }) {
  const current = useClusterOwner();
  const { t, i18n } = useTranslation();
  const navigate = useNavigate();
  const { state } = useLocation();
  const incomingName = id === undefined && typeof state?.draft?.name === 'string' ? state.draft.name : '';
  const incomingDescription = id === undefined && typeof state?.draft?.description === 'string' ? state.draft.description : '';
  const [initialFields] = useState(() => {
    if (initialBase) return (initialBase.detail.customFields ?? []).map(field => ({ ...field, key: String(field.id) }));
    const fields: ClusterCustomFieldRequest[] = Array.isArray(state?.draft?.customFields) ? state.draft.customFields : [];
    return fields.map(({ label, type, required, options }, index) =>
      ({ label, type, required, options, key: `field-${index + 1}` }));
  });
  const [searchParams] = useSearchParams();
  const [initialTemplate] = useState(() => id === undefined
    ? getOfficialRuleTemplate(searchParams.get('template')) : undefined);
  const [savedTemplateId, setSavedTemplateId] = useState<string>();
  const requestedReturn = Number(searchParams.get('returnCluster'));
  const returnCluster = id === undefined && Number.isSafeInteger(requestedReturn) && requestedReturn > 0
    ? requestedReturn : undefined;
  const [form] = Form.useForm<BasicFields>();
  const [base, setBase] = useState(initialBase);
  const [appearance, setAppearance] = useState(() => normalizeAssetAppearance(
    id === undefined ? state?.draft?.appearance : initialBase?.detail.appearance,
  ));
  const [rule, setRule] = useState<RuleGroup>(() => initialBase?.rule.rule
     ?? (initialTemplate ? templateRule(initialTemplate.condition) : { operator: 'ALL', conditions: [] }));
  const [schedule, setSchedule] = useState(() => initialBase?.rule.schedule ?? initialSchedule());
  const [scheduleOpen, setScheduleOpen] = useState(false);
  const [values, setValues] = useState(initialBase?.rule.autoAddFieldValues ?? {});
  const [takeOver, setTakeOver] = useState(false);
  const [editFields, setEditFields] = useState(id === undefined);
  const [advancedOpen, setAdvancedOpen] = useState(id === undefined && initialFields.length > 0);
  const [preview, setPreview] = useState<PreviewState | null>(null);
  const [pending, setPending] = useState<Pending | null>(null);
  const [error, setError] = useState<string | null>();
  const [expired, setExpired] = useState(false);
  const [uncertain, setUncertain] = useState(false);
  const controller = useRef<AbortController | null>(null);
  const fieldNumber = useRef(initialFields.length);
  const heading = useRef<HTMLSpanElement>(null);
  const previewButton = useRef<HTMLButtonElement | HTMLAnchorElement>(null);
  const fields = Form.useWatch('customFields', form);
  const watchedName = Form.useWatch('name', form);
  const currentFields = base?.detail.customFields ?? [];
  const defaults = editFields ? fields?.map(field => ({
    ...field, id: field.key, options: field.options ?? [], required: field.required ?? false,
  })) ?? [] : currentFields;
  const needsTags = hasTagIdCondition(rule);
  const loadTags = useCallback(() => needsTags ? getTagList() : Promise.resolve({ code: 200, message: '', data: [] }), [needsTags]);
  const { result: tagResult, retry: retryTags } = useRuleQuery(loadTags);
  const tags = tagResult?.data ?? [];
  const backPath = returnCluster ? `/cluster/${returnCluster}?classification=1${savedTemplateId
    ? `&savedTemplate=${encodeURIComponent(savedTemplateId)}` : ''}`
    : id === undefined ? '/cluster' : `/cluster/${id}?tab=rule`;

  const previewCron = useMemo(() => {
    if (!validTime.test(schedule.time)) return undefined;
    const [hour, minute] = schedule.time.split(':');
    const day = schedule.frequency === 'WEEKLY' ? schedule.dayOfWeek ?? 1 : '*';
    return `0 ${minute} ${hour} * * ${day}`;
  }, [schedule]);

  useEffect(() => () => controller.current?.abort(), []);
  useEffect(() => {
    if (!preview) return;
    heading.current?.focus();
    const expiry = Date.parse(preview.data.expiresAt);
    if (!Number.isFinite(expiry)) return;
    const timer = setTimeout(() => setExpired(true), Math.max(0, expiry - Date.now()));
    return () => clearTimeout(timer);
  }, [preview]);

  const begin = (action: Pending) => {
    if (!current() || controller.current) return;
    const request = new AbortController();
    controller.current = request;
    setPending(action);
    setError(undefined);
    return request;
  };

  const finish = (request: AbortController) => {
    if (request.signal.aborted) return;
    controller.current = null;
    setPending(null);
  };

  const requestPreview = async ({ name, description, customFields }: BasicFields) => {
    if (!name.trim() || !validTime.test(schedule.time) || incompleteRule(rule)) {
      setError('DRAFT_INVALID');
      return;
    }
    const definitionKeys = editFields
      ? (customFields ?? []).map(field => ({ key: field.key, required: field.required }))
      : currentFields.map(field => ({ key: String(field.id), required: field.required }));
    if (definitionKeys.some(field => field.required && isEmptyClusterFieldValue(values[field.key]))) {
      setAdvancedOpen(true);
      setError('RULE_FIELDS_INVALID');
      return;
    }
    const request = begin('preview');
    if (!request) return;
    const autoAddFieldValues = Object.fromEntries(Object.entries(values).filter(([key, value]) =>
      definitionKeys.some(field => field.key === key) && !isEmptyClusterFieldValue(value)));
    const draft: RuleDraft = {
      name: name.trim(),
      description: description?.trim() ?? '',
      rule,
      schedule: {
        ...schedule, overlapPolicy: schedule.overlapPolicy ?? 'FIRST',
        dayOfWeek: schedule.frequency === 'WEEKLY' ? schedule.dayOfWeek ?? 1 : undefined,
      },
      autoAddFieldValues,
      ...(editFields ? {
        customFields: (customFields ?? []).map((field, sortOrder) => ({
          key: field.key, id: id === undefined ? undefined : field.id, label: field.label, type: field.type,
          options: field.type === 'text' ? [] : field.options, required: field.required, sortOrder,
        })),
      } : {}),
      ...(base ? { baseRuleVersion: base.rule.ruleVersion, execution: takeOver ? 'TAKE_OVER' : 'KEEP' } : {}),
    };
    try {
      const data = readRuleResponse(await previewClusterRule(id, draft, request.signal));
      if (request.signal.aborted) return;
      setExpired(false);
      setPreview({ data, draft, rosterCount: base?.detail.agents.length ?? 0 });
    } catch (failure) {
      if (!request.signal.aborted) setError(ruleErrorCode(failure));
    } finally {
      finish(request);
    }
  };

  const publish = async () => {
    if (!preview || (expired && !uncertain)) return;
    const request = begin('publish');
    if (!request) return;
    try {
      const styled = id === undefined && (appearance.icon || appearance.color);
      const published = readRuleResponse(await (styled
        ? publishClusterRule(id, preview.data.previewId, request.signal, appearance)
        : publishClusterRule(id, preview.data.previewId, request.signal)));
      if (!Number.isSafeInteger(published.clusterId) || published.clusterId <= 0 || (id != null && published.clusterId !== id)) {
        throw new Error('publication');
      }
      if (current() && !request.signal.aborted) navigate(`/cluster/${published.clusterId}`, { replace: true });
    } catch (failure) {
      if (request.signal.aborted) return;
      if (!(failure instanceof RuleRequestError)) {
        setUncertain(true);
        setError('CONFIRMATION_UNKNOWN');
        return;
      }
      const code = ruleErrorCode(failure);
      setUncertain(false);
      if (code && refreshPreviewCodes.has(code)) setExpired(true);
      setError(code);
    } finally {
      finish(request);
    }
  };

  const reloadBase = async () => {
    if (id === undefined) return;
    const request = begin('reload');
    if (!request) return;
    try {
      const next = await readEditorBase(id, request.signal);
      if (request.signal.aborted) return;
      setBase(next);
      setAppearance(normalizeAssetAppearance(next.detail.appearance));
      setTakeOver(false);
      setPreview(null);
      setError('BASE_UPDATED');
    } catch (failure) {
      if (!request.signal.aborted) setError(ruleErrorCode(failure));
    } finally {
      finish(request);
    }
  };

  const backToDraft = () => {
    setPreview(null);
    if (error !== 'RULE_VERSION_CHANGED') setError(undefined);
    requestAnimationFrame(() => previewButton.current?.focus());
  };
  const banner = error === undefined ? null : <Alert
    type={error === 'BASE_UPDATED' ? 'info' : 'warning'} showIcon title={ruleErrorText(t, error)}
    action={error === 'RULE_VERSION_CHANGED'
      ? <Button size="small" loading={pending === 'reload'} onClick={() => void reloadBase()}>{t('ruleCluster.reloadBase')}</Button> : undefined}
  />;
  const paused = base?.rule.status === 'PAUSED';

  return <PageShell
    title={<span className="cluster-workspace-title">
      <Link className="cluster-workspace-back" to={backPath} aria-label={t('common.back')}>
        <ArrowLeftOutlined aria-hidden />
      </Link>
      <AssetAppearanceGlyph kind="ruleCluster" appearance={appearance} size={28} />
      <span ref={heading} tabIndex={-1}>
        {t(preview ? 'ruleCluster.preview' : id === undefined ? 'ruleCluster.newTitle' : 'ruleCluster.editTitle')}
      </span>
      {base && <Tag color="blue" style={{ marginInlineEnd: 0 }}>{t('ruleCluster.version', { version: base.rule.ruleVersion })}</Tag>}
    </span>}
    description={base?.detail.name}
    extra={<Space wrap>
      {returnCluster && <Link to={backPath}>{t('classificationGuide.returnToPreview')}</Link>}
      {id !== undefined && <AssetAppearanceEditButton target={{ kind: 'clusters', id }} kind="ruleCluster"
        name={base?.detail.name} onSaved={setAppearance} />}
      <ClassificationGuide context="editor" />
    </Space>}
  >
    <div className={`${preview ? 'cluster-rule-preview-shell' : 'cluster-rule-editor-shell'} cluster-rule-stack`}>
      <div className="cluster-rule-steps-card">
        <Steps size="small" current={preview ? 1 : 0} items={[
          { title: t('ruleCluster.configure') },
          { title: t('ruleCluster.preview') },
          { title: t('ruleCluster.publish') },
        ]} />
      </div>

      {banner}

      {preview ? <>
        {expired && !uncertain && !error && <Alert type="warning" showIcon title={ruleErrorText(t, 'RULE_PREVIEW_EXPIRED')} />}
        {paused && <Alert type="warning" showIcon title={t('ruleCluster.publishPausedHint')} />}
        <ClusterRulePreview draft={preview.draft} preview={preview.data} tags={tags} memberCount={preview.rosterCount}
          currentFields={currentFields}
          publishing={pending === 'publish'} uncertain={uncertain} disabled={expired && !uncertain}
          onBack={backToDraft} onPublish={() => void publish()} />
      </> : (
        <Form form={form} layout="vertical" onFinish={requestPreview} disabled={pending !== null}
          onFinishFailed={({ errorFields }) => {
            const first = errorFields[0];
            if (first?.name[0] === 'customFields') setAdvancedOpen(true);
            if (first) requestAnimationFrame(() => {
              if (current()) form.scrollToField(first.name, { focus: true });
            });
          }}
          initialValues={{ name: initialBase?.detail.name ?? incomingName, description: initialBase?.detail.description ?? incomingDescription,
            customFields: initialFields }}>
          <div className="cluster-rule-stack">
            <section className="cluster-rule-section-card">
              <div className="cluster-rule-section-head">
                <span className="cluster-rule-section-title">{t('ruleCluster.basics')}</span>
              </div>
              <div className="cluster-rule-section-body">
                <Form.Item name="name" label={t('cluster.field.name')} style={{ marginBottom: 0 }} rules={[{
                  required: true, whitespace: true, message: t('cluster.field.nameRequired'),
                }]}>
                  <Input maxLength={128} placeholder={t('cluster.field.namePlaceholder')} />
                </Form.Item>
                <Form.Item name="description" label={t('cluster.field.description')} style={{ marginBottom: 0 }}>
                  <Input.TextArea rows={2} maxLength={512} placeholder={t('cluster.field.descriptionPlaceholder')} />
                </Form.Item>
                {id === undefined && <AssetAppearanceEditor kind="ruleCluster" value={appearance} onChange={setAppearance}
                  previewName={watchedName} disabled={pending !== null} />}
              </div>
            </section>

            <section className="cluster-rule-section-card">
              <div className="cluster-rule-section-head">
                <Space size={8}>
                  <span className="cluster-rule-section-title">{t('ruleCluster.conditions')}</span>
                  <HelpTip title={t('ruleCluster.unknownPolicy')} />
                </Space>
                {rule.conditions.length > 0 && (
                  <Tag style={{ marginInlineEnd: 0 }}>{rule.conditions.length}</Tag>
                )}
              </div>
              <div className="cluster-rule-section-body">
                  <RuleTemplatePicker rule={rule} onChange={setRule}
                   onSaved={returnCluster ? setSavedTemplateId : undefined} disabled={pending !== null} />
                <RuleConditionFields rule={rule} tags={tags} disabled={pending !== null} onChange={setRule} />
                {tagResult && !tagResult.data && <Alert type="warning" showIcon title={t('ruleCluster.tagsUnavailable')}
                  action={<Button size="small" onClick={retryTags}>{t('common.retry')}</Button>} />}
              </div>
            </section>

            <section className="cluster-rule-advanced-card">
              <button type="button" className="cluster-rule-advanced-trigger" aria-expanded={scheduleOpen}
                onClick={() => setScheduleOpen(open => !open)}>
                <Space wrap size={8}>
                  <span>{t('ruleCluster.schedule.title')}</span>
                  <Typography.Text type="secondary">{scheduleLabel(t, schedule, i18n.language)}</Typography.Text>
                </Space>
                {scheduleOpen ? <DownOutlined aria-hidden /> : <RightOutlined aria-hidden />}
              </button>
              {scheduleOpen && <div className="cluster-rule-advanced-body">
                <div className="cluster-rule-schedule-fields">
                  <label className="cluster-rule-label">
                    <span>{t('ruleCluster.schedule.frequency')}</span>
                    <Select<RuleSchedule['frequency']> aria-label={t('ruleCluster.schedule.frequency')} value={schedule.frequency}
                      onChange={frequency => setSchedule(current => ({ ...current, frequency }))}
                      options={(['DAILY', 'WEEKLY'] as const).map(value => ({ value, label: t(`ruleCluster.schedule.${value}`) }))} />
                  </label>
                  {schedule.frequency === 'WEEKLY' && <label className="cluster-rule-label">
                    <span>{t('ruleCluster.schedule.day')}</span>
                    <Select<number> aria-label={t('ruleCluster.schedule.day')} value={schedule.dayOfWeek ?? 1}
                      onChange={dayOfWeek => setSchedule(current => ({ ...current, dayOfWeek }))}
                      options={days.map(value => ({ value, label: weekdayLabel(value, i18n.language) }))} />
                  </label>}
                  <label className="cluster-rule-label">
                    <span>{t('ruleCluster.schedule.time')}</span>
                    <TimePicker aria-label={t('ruleCluster.schedule.time')}
                      value={validTime.test(schedule.time) ? dayjs(`2000-01-01T${schedule.time}:00`) : null}
                      format="HH:mm" inputReadOnly allowClear={false}
                      onChange={value => {
                        if (value) setSchedule(current => ({ ...current, time: value.format('HH:mm') }));
                      }} />
                  </label>
                  <label className="cluster-rule-label">
                    <span>{t('ruleCluster.schedule.zone')}</span>
                    <ZoneSelect aria-label={t('ruleCluster.schedule.zone')} value={schedule.zone}
                      onChange={zone => setSchedule(current => ({ ...current, zone }))} />
                  </label>
                  <label className="cluster-rule-label">
                    <span>{t('calendar.overlap')}</span>
                    <OverlapSelect aria-label={t('calendar.overlap')} value={schedule.overlapPolicy}
                      onChange={overlapPolicy => setSchedule(current => ({ ...current, overlapPolicy }))} />
                  </label>
                </div>
                <CalendarPreview cron={previewCron} zone={schedule.zone} overlap={schedule.overlapPolicy} />
              </div>}
            </section>

            <section className="cluster-rule-advanced-card">
              <button
                type="button"
                className="cluster-rule-advanced-trigger"
                aria-expanded={advancedOpen}
                onClick={() => setAdvancedOpen(open => !open)}
              >
                <Space size={8}>
                  <span>{t('clusterCustomRule.advanced')}</span>
                  {defaults.length > 0 && <Tag style={{ marginInlineEnd: 0 }}>{defaults.length}</Tag>}
                </Space>
                {advancedOpen ? <DownOutlined aria-hidden /> : <RightOutlined aria-hidden />}
              </button>
              <div className="cluster-rule-advanced-body" hidden={!advancedOpen}>
                {id !== undefined && (
                  <Checkbox checked={editFields} onChange={event => setEditFields(event.target.checked)}>
                    {t('ruleCluster.editFieldDefinitions')}
                  </Checkbox>
                )}
                {editFields && <ClusterCustomFieldDefinitionList newFieldKey={() => `field-${++fieldNumber.current}`} />}
                {defaults.length > 0 && (
                  <div className="cluster-rule-sub-stack">
                    <Space size={6}>
                      <Typography.Text strong>{t('ruleCluster.joinDefaults')}</Typography.Text>
                      <HelpTip title={t('ruleCluster.joinDefaultsHint')} />
                    </Space>
                    <ClusterCustomFieldInputs fields={defaults.filter(field => field.label && field.id)} values={values}
                      onChange={(updated: Record<string, ClusterFieldValue>) => setValues(updated)} disabled={pending !== null} />
                  </div>
                )}
                {base && (
                  <div className="cluster-rule-sub-stack" style={{ paddingTop: 14, borderTop: '1px solid var(--es-color-border-secondary)' }}>
                    <Typography.Text strong>{t('ruleCluster.executor')} · #{base.rule.executorId}</Typography.Text>
                    <Checkbox checked={takeOver} onChange={event => setTakeOver(event.target.checked)}>
                      {t('ruleCluster.takeOver')}
                    </Checkbox>
                  </div>
                )}
              </div>
            </section>

            <div className="cluster-rule-action-bar">
              <Button onClick={() => navigate(backPath)} disabled={pending !== null}>
                {t('common.cancel')}
              </Button>
              <Button ref={previewButton} type="primary" icon={<EyeOutlined aria-hidden />} htmlType="submit" loading={pending === 'preview'}>
                {t('ruleCluster.preview')}
              </Button>
            </div>
          </div>
        </Form>
      )}
    </div>
  </PageShell>;
}
