import { useCallback, useRef, useState, type ComponentRef } from 'react';
import { Link } from 'react-router-dom';
import { Alert, Button, Empty, Form, Input, Modal, Segmented, Select, Space, Switch, Tag, Typography, message } from 'antd';
import { ApiOutlined, EyeOutlined, PlusOutlined, ReloadOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import {
  discoverMcpTools, getMcpActivity, getMcpTools, installMcp, recoverMcpLookup, runMcpLookup, setExtensionEnabled, setMcpToolEnabled,
  type Extension, type McpActivity, type McpInput, type McpTool,
} from '../../api/extensions';
import { newIdempotencyKey } from '../../utils/idempotencyKey';
import { getSessionEpoch } from '../../api/request';
import FormModal from '../../components/form/FormModal';
import { businessErrorCode } from '../../i18n/visibleError';
import { parseMcpConfig } from './mcpConfig';
import { forgetLookup, pendingLookup, rememberLookup } from './mcpLookupRecovery';
import { checked, failureMessage, useRemote, type Remote } from './remote';

const exampleConfig = { mcpServers: { Catalog: { type: 'streamable-http', url: 'https://example.com/mcp' } } };

function McpConnection({ onClose, onSaved }: { onClose: () => void; onSaved: (id: string) => void }) {
  const { t } = useTranslation();
  const [form] = Form.useForm<McpInput>();
  const [busy, setBusy] = useState(false);
  const saving = useRef(false);
  const [urlDirty, setUrlDirty] = useState(false);
  const [error, setError] = useState('');
  const [mode, setMode] = useState<'url' | 'json'>('url');
  const [config, setConfig] = useState('');
  const configInput = useRef<ComponentRef<typeof Input.TextArea>>(null);
  const [choices, setChoices] = useState<McpInput[]>([]);
  const [choice, setChoice] = useState<number>();
  const reading = mode === 'json' && !choices.length;

  function reset() {
    setError('');
    setConfig('');
    setChoices([]);
    setChoice(undefined);
    setUrlDirty(false);
    form.resetFields();
  }

  async function save(values: McpInput) {
    if (saving.current) return;
    saving.current = true;
    setBusy(true);
    setError('');
    try {
      const result = await installMcp({ ...values, name: values.name.trim(), sourceUrl: values.sourceUrl.trim() });
      if (result.code !== 200 || !result.data) {
        const code = businessErrorCode(result);
        const key = code === 'MCP_CONNECTION_ALREADY_EXISTS' ? 'knowledge.mcpDuplicate'
          : code === 'MCP_HEADERS_UNSUPPORTED' ? 'knowledge.mcpHeadersUnsupported'
            : code === 'MCP_ENDPOINT_INVALID' ? 'knowledge.mcpInvalidAddress' : 'knowledge.mcpSaveFailed';
        setError(t(key));
        return;
      }
      onSaved(result.data.id);
    } catch {
      setError(t('knowledge.mcpSaveFailed'));
    } finally {
      saving.current = false;
      setBusy(false);
    }
  }

  function submit() {
    if (mode === 'url') { form.submit(); return; }
    if (choices.length) {
      if (choice != null) void save(choices[choice]);
      return;
    }
    try {
      const entries = parseMcpConfig(config);
      if (!entries.length) {
        setError(t('knowledge.mcpNoHttpConfig'));
        configInput.current?.focus();
        return;
      }
      setChoices(entries);
      setChoice(entries.length === 1 ? 0 : undefined);
      setConfig('');
      setError('');
    } catch {
      setError(t('knowledge.mcpInvalidConfig'));
      configInput.current?.focus();
    }
  }

  return <FormModal open title={t('knowledge.addMcp')} busy={busy} dirty={urlDirty || !!config} onCancel={onClose}
    onOk={submit} okButtonProps={{ disabled: mode === 'json' && choices.length > 0 && choice == null }}
    okText={t(reading ? 'knowledge.mcpReadConfig' : 'common.save')}>
    <Space orientation="vertical" size="middle" style={{ width: '100%', marginBottom: 16 }}>
      <Segmented block value={mode} disabled={busy} options={[
        { value: 'url', label: 'Streamable HTTP' }, { value: 'json', label: 'JSON' },
      ]} onChange={value => { reset(); setMode(value === 'json' ? 'json' : 'url'); }} />
      <Typography.Text type="secondary">{t('knowledge.mcpSharedHint')}</Typography.Text>
    </Space>
    <Form form={form} layout="vertical" disabled={busy} scrollToFirstError={{ focus: true }}
      onValuesChange={(_, values) => { setUrlDirty(!!(values.name || values.sourceUrl)); setError(''); }}
      onFinish={values => { if (mode === 'url') void save(values); }}>
      {mode === 'url' ? <>
        <Form.Item name="name" label={t('knowledge.mcpName')} rules={[{ required: true, whitespace: true, max: 128 }]}><Input /></Form.Item>
        <Form.Item name="sourceUrl" label={t('knowledge.mcpUrl')} rules={[{ required: true, whitespace: true, message: t('knowledge.mcpInvalidAddress') }]}>
          <Input.Password placeholder="https://example.com/mcp" autoComplete="off" spellCheck={false} />
        </Form.Item>
      </> : reading ? <Form.Item label={t('knowledge.mcpJsonConfig')} htmlFor="mcp-config" required
        validateStatus={error ? 'error' : undefined}
        help={error && <div id="mcp-config-error" role="alert">{error} <Typography.Text code>{JSON.stringify(exampleConfig)}</Typography.Text></div>}>
        <Input.TextArea id="mcp-config" ref={configInput} className="es-form-code" value={config}
          onChange={event => { setConfig(event.target.value); setError(''); }} rows={8} maxLength={64_000}
          aria-invalid={!!error} aria-describedby={error ? 'mcp-config-error' : undefined} aria-required
          autoComplete="off" autoCorrect="off" autoCapitalize="none" spellCheck={false}
          placeholder={JSON.stringify(exampleConfig, null, 2)} />
      </Form.Item> : <>
        <Form.Item label={t('knowledge.mcpChooseServer')} htmlFor="mcp-service" required>
          <Select id="mcp-service" value={choice} onChange={value => { setChoice(value); setError(''); }}
            placeholder={t('knowledge.mcpChooseServer')} options={choices.map((entry, index) => ({ value: index, label: entry.name }))} />
        </Form.Item>
        <Button onClick={reset}>{t('common.back')}</Button>
      </>}
      {!reading && error && <Alert showIcon type="error" title={error} />}
    </Form>
  </FormModal>;
}

function McpDetails({ extension, healthy, onClose, onToggle, toggling }: {
  extension: Extension; healthy: boolean; onClose: () => void;
  onToggle: () => void; toggling: boolean;
}) {
  const { t } = useTranslation();
  const toolsFallback = t('knowledge.mcpToolsLoadFailed');
  const activityFallback = t('knowledge.mcpActivityLoadFailed');
  const loadTools = useCallback(async () => checked(await getMcpTools(extension.id), toolsFallback), [extension.id, toolsFallback]);
  const loadActivity = useCallback(async () => checked(await getMcpActivity(extension.id), activityFallback), [extension.id, activityFallback]);
  const tools = useRemote(loadTools, true, toolsFallback);
  const activity = useRemote(loadActivity, true, activityFallback);
  const [toolBusy, setToolBusy] = useState('');
  const [toolError, setToolError] = useState('');
  const [selectedLookup, setSelectedLookup] = useState<McpTool>();
  const [lookupBusy, setLookupBusy] = useState(false);
  const [lookupError, setLookupError] = useState('');
  const [latestActivity, setLatestActivity] = useState<McpActivity>();
  const [unrecordedId, setUnrecordedId] = useState<string>();
  const inFlight = useRef(false);
  const pendingId = selectedLookup && pendingLookup(extension.id, selectedLookup.name);
  const retrying = !!pendingId && pendingId === unrecordedId;
  const recovering = !!pendingId && !retrying;
  const canLookup = healthy && extension.enabled && !tools.loading && !tools.error && !toolBusy;
  const selectedIsCurrent = tools.data?.some(tool => tool.name === selectedLookup?.name && tool.digest === selectedLookup.digest
    && tool.enabled && tool.eligible);
  const canConfirm = recovering || (canLookup && selectedIsCurrent);
  const actionText = t(recovering ? 'knowledge.checkLookup' : retrying ? 'knowledge.retrySameLookup' : 'knowledge.runLookup');
  const recentActivity = activity.data ?? [];
  const cachedReceipt = latestActivity && recentActivity.find(event => event.id === latestActivity.id);
  const activityRows = latestActivity && (!cachedReceipt
    || (cachedReceipt.state !== 'SUCCEEDED' && latestActivity.state !== 'DISPATCHING'))
    ? [latestActivity, ...recentActivity.filter(event => event.id !== latestActivity.id)] : recentActivity;
  const [tested, setTested] = useState(false);

  async function updateTools(tool?: McpTool) {
    const fallback = t(tool ? 'knowledge.mcpToolGrantFailed' : 'knowledge.mcpDiscoveryFailed');
    setToolBusy(tool ? tool.name : ':discover');
    setToolError('');
    try {
      if (tool) checked(await setMcpToolEnabled(extension.id, tool.name, tool.digest, !tool.enabled), fallback);
      else {
        checked(await discoverMcpTools(extension.id), fallback);
        setTested(true);
      }
      await tools.reload(true);
    } catch (failure) {
      setToolError(failureMessage(failure, fallback));
      if (!tool) setTested(false);
      if (tool) await tools.reload(true);
    } finally {
      setToolBusy('');
    }
  }

  async function confirmLookup() {
    if (!selectedLookup || !canConfirm || inFlight.current) return;
    const toolName = selectedLookup.name;
    const previousId = pendingLookup(extension.id, toolName);
    const requestId = previousId ?? newIdempotencyKey();
    const shouldRecover = previousId !== null && previousId !== unrecordedId;
    const epoch = getSessionEpoch();
    inFlight.current = true;
    setLookupBusy(true);
    setLookupError('');
    setUnrecordedId(undefined);
    try {
      // The receipt key must survive a lost response or page reload before a POST can be sent.
      rememberLookup(extension.id, toolName, requestId);
      const response = shouldRecover
        ? await recoverMcpLookup(extension.id, toolName, requestId)
        : await runMcpLookup(extension.id, toolName, requestId);
      if (epoch !== getSessionEpoch()) return;
      if (response.code >= 400 && response.code < 500 && response.code !== 408 && !previousId) {
        forgetLookup(extension.id, toolName, requestId);
      }
      const result = checked(response, t('knowledge.mcpLookupFailed'));
      if (!result && shouldRecover) {
        // A missing receipt can race the original POST. An explicit retry must reuse its ID.
        setUnrecordedId(requestId);
        return;
      }
      if (!result) throw new Error(t('knowledge.mcpLookupFailed'));
      if (result.state !== 'DISPATCHING') forgetLookup(extension.id, toolName, requestId);
      setLatestActivity(result);
      setSelectedLookup(undefined);
    } catch (failure) {
      setLookupError(failureMessage(failure, t('knowledge.mcpLookupFailed')));
    } finally {
      inFlight.current = false;
      setLookupBusy(false);
    }
  }

  return (
    <Modal open title={extension.name} width={760} onCancel={() => !lookupBusy && !toolBusy && onClose()}
      footer={<Button disabled={lookupBusy || !!toolBusy} onClick={onClose}>{t('common.close')}</Button>}>
      <Space wrap size={6} className="knowledge-mcp-meta">
        <Tag color={extension.enabled ? 'green' : 'default'}>{t(extension.enabled ? 'common.enabled' : 'common.disabled')}</Tag>
        <Typography.Text type="secondary">{extension.sourceUrl}</Typography.Text>
        <Switch size="small" checked={extension.enabled} loading={toggling} disabled={!healthy || toggling || !!toolBusy || lookupBusy}
          aria-label={t('knowledge.mcpUseInChat')} onChange={onToggle} />
        <Typography.Text>{t('knowledge.mcpUseInChat')}</Typography.Text>
      </Space>
      <div className="knowledge-section-header">
        <Typography.Title level={5}>{t('knowledge.mcpTools')}</Typography.Title>
        <Button size="small" icon={<ApiOutlined aria-hidden />} loading={toolBusy === ':discover'} disabled={!!toolBusy || tools.loading || !healthy}
          onClick={() => void updateTools()}>{t('knowledge.mcpTestConnection')}</Button>
      </div>
      <Typography.Paragraph type="secondary">{t('knowledge.mcpLookupHint')}</Typography.Paragraph>
      {tested && !toolError && <Typography.Text type="success">{t('knowledge.mcpConnectionOk')}</Typography.Text>}
      {(toolError || tools.error) && <Alert showIcon type="error" title={toolError || tools.error} />}
      {tools.data?.map(tool => <div key={tool.name} className="knowledge-workspace-row">
        <div className="knowledge-workspace-main">
          <Space wrap size={6}>
            <Typography.Text strong>{tool.name}</Typography.Text>
            <Tag color={!tool.eligible ? 'default' : tool.enabled ? 'green' : 'blue'}>
              {t(!tool.eligible ? 'knowledge.toolNotEligible' : tool.enabled ? 'knowledge.toolGranted' : 'knowledge.toolEligible')}
            </Tag>
          </Space>
          {tool.description && <Typography.Paragraph type="secondary">{tool.description}</Typography.Paragraph>}
        </div>
        <Space wrap size={6}>
          {(tool.eligible || tool.enabled) && <Switch size="small" checked={tool.enabled}
            aria-label={`${tool.name} · ${t('common.enabled')}`} loading={toolBusy === tool.name}
            disabled={!!toolBusy || tools.loading || !!tools.error || !healthy} onChange={() => void updateTools(tool)} />}
          {(pendingLookup(extension.id, tool.name) || (canLookup && tool.eligible && tool.enabled)) &&
          <Button size="small" type="primary" disabled={lookupBusy} onClick={() => {
            setLookupError('');
            setUnrecordedId(undefined);
            setSelectedLookup(tool);
          }}>{t(pendingLookup(extension.id, tool.name) ? 'knowledge.checkLookup' : 'knowledge.runLookup')}</Button>}
        </Space>
        {selectedLookup?.name === tool.name && <div role="group" aria-label={tool.name} className="knowledge-lookup-confirm">
          <Typography.Paragraph>{t(recovering ? 'knowledge.recoverLookupConfirm'
            : retrying ? 'knowledge.lookupReceiptMissing' : 'knowledge.runLookupConfirm')}</Typography.Paragraph>
          {lookupError && <Alert showIcon type="error" title={lookupError} />}
          <Space wrap size={6}>
            <Button size="small" disabled={lookupBusy} onClick={() => setSelectedLookup(undefined)}>{t('common.cancel')}</Button>
            <Button size="small" type="primary" loading={lookupBusy} disabled={lookupBusy || !canConfirm}
              onClick={() => void confirmLookup()}>{actionText}</Button>
          </Space>
        </div>}
      </div>)}
      {!tools.loading && !tools.error && !tools.data?.length && <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('knowledge.noMcpTools')} />}
      <div className="knowledge-section-header knowledge-activity-heading">
        <Typography.Title level={5}>{t('knowledge.mcpActivity')}</Typography.Title>
        <Button size="small" icon={<ReloadOutlined />} loading={activity.loading} onClick={() => void activity.reload()}>{t('knowledge.refreshActivity')}</Button>
      </div>
      {activity.error && <Alert showIcon type="error" title={activity.error} />}
      {activityRows.map(event => <div key={event.id} className="knowledge-workspace-row">
        <div className="knowledge-workspace-main">
          <Space wrap size={6}>
            <Typography.Text strong>{event.toolName}</Typography.Text>
            <Tag color={event.state === 'SUCCEEDED' ? 'green' : 'gold'}>{t(`knowledge.lookupState.${event.state}`, event.state)}</Tag>
            <Typography.Text type="secondary">{event.createdAt && new Date(event.createdAt).toLocaleString()}</Typography.Text>
          </Space>
          {event.resultSummary && <pre className="knowledge-review-body">{event.resultSummary}</pre>}
        </div>
      </div>)}
      {!activity.loading && !activity.error && !activityRows.length && <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('knowledge.noMcpActivity')} />}
    </Modal>
  );
}

export default function McpPanel({ extensions }: { extensions: Remote<Extension[]> }) {
  const { t } = useTranslation();
  const [addOpen, setAddOpen] = useState(false);
  const [viewId, setViewId] = useState<string>();
  const [busy, setBusy] = useState<string>();
  const [error, setError] = useState('');
  const connections = extensions.data?.filter(extension => extension.kind === 'MCP') ?? [];
  const viewed = connections.find(extension => extension.id === viewId);
  const healthy = !extensions.loading && !extensions.error;

  async function changeStatus(extension: Extension) {
    setBusy(extension.id);
    setError('');
    try {
      checked(await setExtensionEnabled(extension.id, !extension.enabled), t('knowledge.mcpStatusFailed'));
      await extensions.reload(true);
      message.success(t('common.success'));
    } catch (failure) {
      setError(failureMessage(failure, t('knowledge.mcpStatusFailed')));
    } finally {
      setBusy(undefined);
    }
  }

  return <section className="knowledge-section">
    <div className="knowledge-section-header">
      <Typography.Title level={5}>MCP</Typography.Title>
      <Space wrap size={6}>
        <Link to="/ai-capabilities">{t('header.ai_capabilities')}</Link>
        <Button size="small" icon={<ReloadOutlined />} loading={extensions.loading} onClick={() => void extensions.reload()}>{t('common.refresh')}</Button>
        <Button size="small" type="primary" icon={<PlusOutlined aria-hidden />} onClick={() => setAddOpen(true)}>{t('knowledge.addMcp')}</Button>
      </Space>
    </div>
    {(extensions.error || error) && <Alert showIcon type="error" title={extensions.error || error} />}
    {connections.map(extension => <article className="knowledge-workspace-row" key={extension.id}>
      <div className="knowledge-workspace-main">
        <Space wrap size={6}>
          <Typography.Text strong>{extension.name}</Typography.Text>
          <Tag color={extension.enabled ? 'green' : 'default'}>{t(extension.enabled ? 'common.enabled' : 'common.disabled')}</Tag>
        </Space>
        <Typography.Paragraph type="secondary">{extension.sourceUrl}</Typography.Paragraph>
      </div>
      <Space wrap size={6}>
        <Button size="small" icon={<EyeOutlined aria-hidden />} onClick={() => setViewId(extension.id)}>{t('knowledge.viewMcp')}</Button>
      </Space>
    </article>)}
    {!extensions.loading && !extensions.error && !connections.length && <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('knowledge.noMcp')} />}
    {viewed && <McpDetails key={viewed.id} extension={viewed} healthy={healthy}
      toggling={busy === viewed.id} onToggle={() => void changeStatus(viewed)}
      onClose={() => setViewId(undefined)} />}
    {addOpen && <McpConnection onClose={() => setAddOpen(false)} onSaved={id => {
      setAddOpen(false);
      setViewId(id);
      message.success(t('knowledge.mcpSaved'));
      void extensions.reload(true);
    }} />}
  </section>;
}
