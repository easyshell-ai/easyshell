import { useEffect, useRef, useState } from 'react';
import { Alert, Button, Input, Select, Space, Tag, Typography } from 'antd';
import { PlayCircleOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import HelpTip from '../../components/common/HelpTip';
import { readRuleShellTest, startRuleShellTest } from '../../api/clusterRules';
import { getHostList } from '../../api/host';
import { getScript, getScriptList } from '../../api/script';
import type { ShellComparison, ShellCondition, ShellTestResult } from '../../types/clusterRules';
import { newIdempotencyKey } from '../../utils/idempotencyKey';
import { readRuleResponse, ruleErrorCode, ruleErrorText, validShellCondition } from './rulePresentation';
import { useRuleQuery } from './useRuleQuery';

const comparisons: ShellComparison[] = ['EQUALS', 'NOT_EQUALS', 'CONTAINS', 'NOT_CONTAINS'];
const emptyShell: ShellCondition = { script: '', comparison: 'CONTAINS', expected: '' };

export default function RuleShellFields({ shell = emptyShell, disabled, onChange }: {
  shell?: ShellCondition;
  disabled: boolean;
  onChange: (shell: ShellCondition) => void;
}) {
  const { t } = useTranslation();
  const [source, setSource] = useState<'inline' | 'library'>(shell.scriptName ? 'library' : 'inline');
  const [testOpen, setTestOpen] = useState(false);
  const legacyComparison = shell.comparison !== 'CONTAINS';
  const expectedLabel = t(legacyComparison ? 'clusterCustomRule.expected' : 'ruleConditions.containsText');
  function update(next: ShellCondition) {
    setTestOpen(false);
    onChange(next);
  }

  return <div className="cluster-shell-fields">
    <div className={source === 'library' ? 'cluster-shell-source-grid' : undefined}>
      <label className="cluster-rule-label">
        <span>{t('clusterCustomRule.scriptSource')}</span>
        <Select aria-label={t('clusterCustomRule.scriptSource')} value={source} disabled={disabled}
          onChange={value => {
            setSource(value);
            if (value === 'inline') update({ ...shell, scriptName: undefined });
            else if (!shell.scriptName) update({ ...shell, script: '' });
          }}
          options={(['inline', 'library'] as const).map(value => ({ value, label: t(`clusterCustomRule.${value}`) }))} />
      </label>
      {source === 'library' && <ScriptPicker disabled={disabled} name={shell.scriptName}
        onSelect={(script, name) => update({ ...shell, script, scriptName: name })} />}
    </div>

    <label className="cluster-rule-label">
      <span>{t('clusterCustomRule.script')}</span>
      <Input.TextArea value={shell.script} rows={4} maxLength={8192} disabled={disabled}
        readOnly={source === 'library'} className="cluster-shell-code"
        onChange={event => update({ ...shell, script: event.target.value })} />
    </label>

    <div className={legacyComparison ? 'cluster-shell-comparison' : undefined}>
      {legacyComparison && <label className="cluster-rule-label">
        <span className="cluster-rule-label-head">
          <span>{t('clusterCustomRule.comparison')}</span>
          <HelpTip title={t('clusterCustomRule.outputPolicy')} />
        </span>
        <Select aria-label={t('clusterCustomRule.comparison')} value={shell.comparison} disabled={disabled}
          onChange={comparison => update({ ...shell, comparison })}
          options={comparisons.map(value => ({ value, label: t(`clusterCustomRule.compare.${value}`) }))} />
      </label>}
      <label className="cluster-rule-label">
        <span className="cluster-rule-label-head">
          <span>{expectedLabel}</span>
          {!legacyComparison && <HelpTip title={t('clusterCustomRule.outputPolicy')} />}
        </span>
        <Input aria-label={expectedLabel} value={shell.expected} maxLength={1024} disabled={disabled}
          onChange={event => update({ ...shell, expected: event.target.value })} />
      </label>
    </div>

    {testOpen ? <ShellTestRun key={JSON.stringify(shell)} shell={shell} disabled={disabled} /> : (
      <div>
        <Button size="small" icon={<PlayCircleOutlined aria-hidden />}
          disabled={disabled || !validShellCondition(shell)} onClick={() => setTestOpen(true)}>
          {t('clusterCustomRule.tryOnHost')}
        </Button>
      </div>
    )}
  </div>;
}

function ScriptPicker({ disabled, name, onSelect }: { disabled: boolean; name?: string; onSelect: (script: string, name: string) => void }) {
  const { t } = useTranslation();
  const { result, retry } = useRuleQuery(getScriptList);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState(false);
  const serial = useRef(0);
  useEffect(() => () => { serial.current++; }, []);
  async function select(id: number) {
    const attempt = ++serial.current;
    setPending(true);
    setError(false);
    try {
      const script = readRuleResponse(await getScript(id));
      if (attempt !== serial.current) return;
      if (script.id !== id || script.isTemplate || script.scriptType !== 'shell' || !script.content?.trim() || script.content.length > 8192) {
        throw new Error('Incompatible script');
      }
      onSelect(script.content, script.name.slice(0, 128));
    } catch {
      if (attempt === serial.current) setError(true);
    } finally {
      if (attempt === serial.current) setPending(false);
    }
  }
  return <div className="cluster-rule-stack" style={{ gap: 6 }}>
    <label className="cluster-rule-label">
      <span>{t('clusterCustomRule.chooseScript')}</span>
      <Select<number> aria-label={t('clusterCustomRule.chooseScript')} placeholder={name || t('clusterCustomRule.chooseScript')}
        showSearch={{ optionFilterProp: 'label' }} value={undefined} disabled={disabled || pending}
        loading={!result || pending} onSelect={id => void select(id)}
        options={(result?.data ?? []).filter(script => script.scriptType === 'shell')
          .map(script => ({ value: script.id, label: script.name }))} />
    </label>
    {name && <Typography.Text type="secondary" style={{ fontSize: 12 }}>{t('clusterCustomRule.snapshot', { name })}</Typography.Text>}
    {error && <Alert type="error" showIcon title={t('clusterCustomRule.scriptUnavailable')} />}
    {result && !result.data && <Alert type="error" showIcon title={t('clusterCustomRule.scriptUnavailable')}
      action={<Button size="small" onClick={retry}>{t('common.retry')}</Button>} />}
  </div>;
}

function ShellTestRun({ shell, disabled }: { shell: ShellCondition; disabled: boolean }) {
  const { t } = useTranslation();
  const { result: hosts, retry } = useRuleQuery(getHostList);
  const [agentId, setAgentId] = useState<string>();
  const [result, setResult] = useState<ShellTestResult>();
  const [error, setError] = useState<string | null>();
  const [busy, setBusy] = useState(false);
  const run = useRef<AbortController | null>(null);
  const requestId = useRef<{ host: string; id: string } | null>(null);
  const available = (hosts?.data ?? []).filter(host => host.connected && host.generation && host.lifecycleState !== 'DELETING');
  const host = available.find(candidate => candidate.id === agentId);
  useEffect(() => () => run.current?.abort(), []);

  async function execute() {
    if (!host?.generation || run.current || !validShellCondition(shell)) return;
    const controller = new AbortController();
    run.current = controller;
    setBusy(true);
    setError(undefined);
    setResult(undefined);
    try {
      const key = requestId.current?.host === host.id ? requestId.current.id : newIdempotencyKey();
      requestId.current = { id: key, host: host.id };
      let receipt = readRuleResponse(await startRuleShellTest({
        requestId: key, agentId: host.id, generation: host.generation, shell,
      }, controller.signal));
      for (let attempt = 0; receipt.pending && attempt < 45 && !controller.signal.aborted; attempt++) {
        await new Promise(resolve => window.setTimeout(resolve, 1000));
        if (controller.signal.aborted) return;
        receipt = readRuleResponse(await readRuleShellTest(key, host.id, controller.signal));
      }
      if (controller.signal.aborted) return;
      if (receipt.pending) throw new Error('Shell receipt deadline');
      requestId.current = null;
      setResult(receipt);
    } catch (failure) {
      if (!controller.signal.aborted) setError(ruleErrorCode(failure));
    } finally {
      run.current = null;
      if (!controller.signal.aborted) setBusy(false);
    }
  }

  return <div className="cluster-shell-test">
    <div className="cluster-shell-test-row">
      <label className="cluster-rule-label">
        <span>{t('clusterCustomRule.testHost')}</span>
        <Select value={agentId} aria-label={t('clusterCustomRule.testHost')} disabled={disabled || busy}
          showSearch={{ optionFilterProp: 'label' }} loading={!hosts}
          options={available.map(item => ({ value: item.id, label: `${item.hostname} · ${item.ip || item.id}` }))}
          onChange={id => { setAgentId(id); setResult(undefined); setError(undefined); }} />
      </label>
      <Button type="primary" ghost icon={<PlayCircleOutlined aria-hidden />} disabled={disabled || !host} loading={busy} onClick={() => void execute()}>
        {t('clusterCustomRule.executeTest')}
      </Button>
    </div>
    {hosts && !hosts.data && <Alert type="error" showIcon title={t('common.operationFailed')}
      action={<Button size="small" onClick={retry}>{t('common.retry')}</Button>} />}
    {error !== undefined && <Alert type="error" showIcon title={ruleErrorText(t, error)} />}
    {result && <div role="status" className="cluster-rule-stack" style={{ gap: 6 }}>
      <Space wrap size={6}>
        <Tag
          color={result.evidence.decision === 'MATCH' ? 'success' : result.evidence.decision === 'UNKNOWN' ? 'warning' : 'default'}
          style={{ marginInlineEnd: 0 }}
        >
          {t(`classification.decision.${result.evidence.decision}`)}
        </Tag>
      </Space>
      {result.output == null
        ? <div className="cluster-result-reason">{t(`clusterCustomRule.result.${result.evidence.reason}`)}</div>
        : <pre className="cluster-shell-output">{result.output || t('clusterCustomRule.emptyOutput')}</pre>}
    </div>}
  </div>;
}
