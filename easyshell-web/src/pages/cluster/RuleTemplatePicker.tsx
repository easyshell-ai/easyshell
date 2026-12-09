import { useRef, useState } from 'react';
import { Alert, Button, Input, Modal, Popconfirm, Select } from 'antd';
import { DeleteOutlined, SaveOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import HelpTip from '../../components/common/HelpTip';
import { deleteRuleTemplate, getRuleTemplates, saveRuleTemplate } from '../../api/clusterRules';
import type { RuleGroup, RuleTemplate } from '../../types/clusterRules';
import { incompleteRule, readRuleResponse, ruleErrorCode, ruleErrorText } from './rulePresentation';
import { useRuleQuery } from './useRuleQuery';

export default function RuleTemplatePicker({ rule, disabled, onChange, onSaved }: {
  rule: RuleGroup;
  disabled: boolean;
  onChange: (rule: RuleGroup) => void;
  onSaved?: (templateId: string) => void;
}) {
  const { t } = useTranslation();
  const { result, retry } = useRuleQuery(getRuleTemplates);
  const [selected, setSelected] = useState<string>();
  const [editing, setEditing] = useState<{ id?: string; name: string }>();
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<string | null>();
  const busy = useRef(false);
  const saved = result?.data ?? [];
  const current = saved.find(template => template.id === selected);

  function select(value: string) {
    setSelected(value);
    if (value === 'blank') onChange({ operator: 'ALL', conditions: [] });
    else {
      const template = saved.find(item => item.id === value);
      if (template) onChange(template.rule);
    }
  }

  async function mutate(action: () => Promise<unknown>) {
    if (busy.current) return;
    busy.current = true;
    setPending(true);
    setError(undefined);
    try {
      await action();
      retry();
      setEditing(undefined);
    } catch (failure) {
      setError(ruleErrorCode(failure));
    } finally {
      busy.current = false;
      setPending(false);
    }
  }

  function save() {
    if (!editing?.name.trim() || incompleteRule(rule)) return;
    void mutate(async () => {
      const template = readRuleResponse(await saveRuleTemplate({ name: editing.name.trim(), rule }, editing.id));
      setSelected(template.id);
      onSaved?.(template.id);
    });
  }

  function remove(template: RuleTemplate) {
    void mutate(async () => {
      readRuleResponse(await deleteRuleTemplate(template.id));
      setSelected(undefined);
    });
  }

  return <div className="cluster-template-bar">
    <div className="cluster-template-bar-row">
      <label className="cluster-rule-label cluster-template-bar-select">
        <span className="cluster-rule-label-head">
          <span>{t('clusterCustomRule.template')}</span>
          <HelpTip title={t('clusterCustomRule.templateHelp')} />
        </span>
        <Select<string> aria-label={t('clusterCustomRule.template')} disabled={disabled || pending} value={selected}
          placeholder={t('clusterCustomRule.templatePlaceholder')} onChange={select} virtual={false} transitionName=""
          classNames={{ popup: { root: 'cluster-template-popup' } }}
          options={[
            { label: t('clusterCustomRule.blank'), value: 'blank' },
            ...(saved.length ? [{ label: t('clusterCustomRule.myTemplates'), options: saved.map(template => ({
              value: template.id, label: template.name,
            })) }] : []),
          ]} />
      </label>
      <div className="cluster-template-bar-actions">
        <Button icon={<SaveOutlined aria-hidden />} disabled={disabled || pending || incompleteRule(rule)}
          onClick={() => { setError(undefined); setEditing({ name: '' }); }}>
          {t('clusterCustomRule.saveTemplate')}
        </Button>
        {current && <>
          <Button disabled={disabled || pending || incompleteRule(rule)}
            onClick={() => { setError(undefined); setEditing({ id: current.id, name: current.name }); }}>
            {t('clusterCustomRule.updateTemplate')}
          </Button>
          <Popconfirm title={t('clusterCustomRule.deleteTemplate')} onConfirm={() => remove(current)}
            okText={t('common.confirm')} cancelText={t('common.cancel')}>
            <Button type="text" danger icon={<DeleteOutlined aria-hidden />} disabled={disabled || pending}>
              {t('common.delete')}
            </Button>
          </Popconfirm>
        </>}
      </div>
    </div>
    {result && !result.data && <Alert type="warning" showIcon title={t('clusterCustomRule.templateLoadFailed')}
      action={<Button size="small" onClick={retry}>{t('common.retry')}</Button>} />}
    {!editing && error !== undefined && <Alert type="error" showIcon title={ruleErrorText(t, error)} />}
    <Modal open={!!editing} title={t(editing?.id ? 'clusterCustomRule.updateTemplate' : 'clusterCustomRule.saveTemplate')}
      onCancel={() => { if (!busy.current) setEditing(undefined); }} onOk={save} confirmLoading={pending}
      okText={t('common.confirm')} cancelText={t('common.cancel')} okButtonProps={{ disabled: !editing?.name.trim() }}>
      <div className="cluster-rule-stack" style={{ marginTop: 8 }}>
        {editing && <label className="cluster-rule-label">
          <span>{t('clusterCustomRule.templateName')}</span>
          <Input value={editing.name} onChange={event => setEditing({ ...editing, name: event.target.value })}
            maxLength={128} disabled={pending} />
        </label>}
        {error !== undefined && <Alert type="error" showIcon title={ruleErrorText(t, error)} />}
      </div>
    </Modal>
  </div>;
}
