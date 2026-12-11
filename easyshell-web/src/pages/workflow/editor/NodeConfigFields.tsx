import React, { useEffect, useRef, useState } from 'react';
import { Alert, Button, Input, Select, Space, Typography } from 'antd';
import { DeleteOutlined, PlusOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import {
  EMPTY_TARGETS,
  NOTIFY_CHANNELS,
  TARGETS_MODES,
  joinNumberList,
  parseNumberList,
  type TargetsMode,
  type TargetsValue,
} from './nodeConfig';
import type { WorkflowVariableGroup } from '../variables';
import { VariableInput } from './inspector/VariablePicker';

/**
 * Composite node fields for target selection, parameter pairs, and notification channels.
 *
 * Targets change shape by mode, and parameters and channels are objects or arrays.
 * Like EdgeEditModal, use controlled value/onChange fields and let NodeFormPanel
 * assemble them into node.config on submit instead of treating them as scalar form fields.
 */

const { Text } = Typography;

/* Target selection */

export interface TargetOption {
  value: string;
  label: string;
}

export interface TargetOptions {
  hosts?: TargetOption[];
  clusters?: TargetOption[];
  tags?: TargetOption[];
  /** If a list API fails, use free-form input for that field where permitted so editing can continue. */
  hostStatus?: 'loading' | 'ready' | 'error';
  fallbackClusters?: boolean;
  fallbackTags?: boolean;
}

export interface TargetsEditorProps {
  value?: TargetsValue;
  onChange?: (next: TargetsValue) => void;
  options?: TargetOptions;
  groups?: WorkflowVariableGroup[];
  onRetryHosts?: () => void;
}

/**
 * Select a target mode and display only the fields for that mode. NodeFormPanel
 * persists only the active key so a previous mode cannot leave stale IDs behind.
 *
 * Explicit host selection never falls back to free-form input. Dynamic targets
 * are validated again at runtime.
 */
export const TargetsEditor: React.FC<TargetsEditorProps> = ({ value, onChange, options, groups, onRetryHosts }) => {
  const { t } = useTranslation();
  const current = value || EMPTY_TARGETS;
  const patch = (next: Partial<TargetsValue>) => onChange?.({ ...current, ...next });

  const hostOptions = options?.hosts;
  const clusterOptions = options?.clusters;
  const tagOptions = options?.tags;

  return (
    <Space direction="vertical" size={8} style={{ width: '100%' }}>
      <Select
        value={current.mode}
        onChange={(mode: TargetsMode) => patch({ mode })}
        options={TARGETS_MODES.map((mode) => ({
          value: mode,
          label: t(`workflow.form.targetsMode.${mode}`),
        }))}
        style={{ width: '100%' }}
        aria-label={t('workflow.form.targets')}
      />
      {current.mode === 'explicit' && (
        <>
          <Select
            mode="multiple"
            value={current.agentIds}
            onChange={(agentIds: string[]) => patch({ agentIds: options?.hostStatus === 'ready' ? agentIds : agentIds.filter((id) => current.agentIds.includes(id)) })}
            options={options?.hostStatus === 'ready' ? hostOptions || [] : []}
            loading={!options?.hostStatus || options.hostStatus === 'loading'}
            placeholder={t('workflow.form.agentIdsPlaceholder')}
            style={{ width: '100%' }}
            aria-label={t('workflow.form.agentIds')}
            showSearch
            optionFilterProp="label"
          />
          {(!options?.hostStatus || options.hostStatus === 'loading') && <Alert type="info" showIcon message={t('workflow.form.hostsLoading')} />}
          {options?.hostStatus === 'error' && <Alert type="warning" showIcon message={t('workflow.form.hostsFailed')} action={onRetryHosts && <Button size="small" onClick={onRetryHosts}>{t('workflow.form.retryHosts')}</Button>} />}
          {options?.hostStatus === 'ready' && !hostOptions?.length && <Alert type="info" showIcon message={t('workflow.form.hostsEmpty')} />}
          {options?.hostStatus === 'ready' && current.agentIds.some((id) => !hostOptions?.some((host) => host.value === id)) && <Alert type="warning" showIcon message={t('workflow.form.hostsUnavailable')} />}
        </>
      )}
      {current.mode !== 'explicit' && <Alert type="info" showIcon message={t('workflow.form.dynamicTargetsPermissionHint')} />}
      {current.mode === 'cluster' &&
        (clusterOptions && !options?.fallbackClusters ? (
          <Select
            mode="multiple"
            value={current.clusterIds.map(String)}
            onChange={(ids: string[]) => patch({ clusterIds: ids.map(Number).filter(Number.isFinite) })}
            options={clusterOptions}
            placeholder={t('workflow.form.clusterIdsPlaceholder')}
            style={{ width: '100%' }}
            aria-label={t('workflow.form.clusterIds')}
            showSearch
            optionFilterProp="label"
          />
        ) : (
          <Input
            value={joinNumberList(current.clusterIds)}
            onChange={(event) => patch({ clusterIds: parseNumberList(event.target.value) })}
            placeholder="1, 2"
            aria-label={t('workflow.form.clusterIds')}
          />
        ))}
      {current.mode === 'tag' &&
        (tagOptions && !options?.fallbackTags ? (
          <Select
            mode="multiple"
            value={current.tagIds.map(String)}
            onChange={(ids: string[]) => patch({ tagIds: ids.map(Number).filter(Number.isFinite) })}
            options={tagOptions}
            placeholder={t('workflow.form.tagIdsPlaceholder')}
            style={{ width: '100%' }}
            aria-label={t('workflow.form.tagIds')}
            showSearch
            optionFilterProp="label"
          />
        ) : (
          <Input
            value={joinNumberList(current.tagIds)}
            onChange={(event) => patch({ tagIds: parseNumberList(event.target.value) })}
            placeholder="3, 7"
            aria-label={t('workflow.form.tagIds')}
          />
        ))}
      {current.mode === 'variable' && (
        <VariableInput
          value={current.variableRef}
          onChange={(variableRef) => patch({ variableRef })}
          groups={groups || []}
          mode="path"
          placeholder="nodes.pick.output.hosts"
          monospace
          ariaLabel={t('workflow.form.variableRef')}
        />
      )}
    </Space>
  );
};

/* Parameter key/value editor */

export interface ParametersEditorProps {
  value?: Record<string, string>;
  onChange?: (next: Record<string, string>) => void;
  /** Accessible name for the group. An unnamed Ant Design Form.Item does not bind its label to the control. */
  ariaLabel?: string;
  /** Upstream variables available to the value field's VariablePicker. */
  groups?: WorkflowVariableGroup[];
  /** Label overrides for reuse as the code node's inputs editor. */
  addLabel?: string;
  emptyText?: string;
  keyPlaceholder?: string;
  keyAriaLabel?: string;
  valueAriaLabel?: string;
  onValidityChange?: (valid: boolean) => void;
}

/**
 * Edit script placeholder names ({{NAME}}) and values, which may be literals or ${path} expressions.
 *
 * Keep an empty key in form state while the user names a newly added row.
 * NodeFormPanel strips it before persisting the definition. Do not add a second
 * empty key, because a Record can only hold one and would silently lose a row.
 */
export const ParametersEditor: React.FC<ParametersEditorProps> = ({
  value,
  onChange,
  ariaLabel,
  groups = [],
  addLabel,
  emptyText,
  keyPlaceholder,
  keyAriaLabel,
  valueAriaLabel,
  onValidityChange,
}) => {
  const { t } = useTranslation();
  const [entries, setEntries] = useState<Array<[string, string]>>(() => Object.entries(value || {}));
  const emitted = useRef(value);
  useEffect(() => {
    if (value !== emitted.current) {
      const rows = Object.entries(value || {});
      setEntries(rows);
      const keys = rows.map(([key]) => key.trim()).filter(Boolean);
      onValidityChange?.(new Set(keys).size === keys.length);
    }
  }, [value, onValidityChange]);
  const hasUnnamed = entries.some(([key]) => !key.trim());
  const normalizedKeys = entries.map(([key]) => key.trim()).filter(Boolean);
  const duplicate = new Set(normalizedKeys).size !== normalizedKeys.length;
  useEffect(() => { onValidityChange?.(!duplicate); }, [duplicate, onValidityChange]);

  const emit = (next: Array<[string, string]>) => {
    setEntries(next);
    const keys = next.map(([key]) => key.trim()).filter(Boolean);
    onValidityChange?.(new Set(keys).size === keys.length);
    if (new Set(keys).size !== keys.length) return;
    const record: Record<string, string> = {};
    for (const [key, item] of next) record[key.trim()] = item;
    emitted.current = record;
    onChange?.(record);
  };

  return (
    <Space direction="vertical" size={8} style={{ width: '100%' }} role="group" aria-label={ariaLabel}>
      {duplicate && <Alert type="error" title={t('workflow.form.duplicateParameter')} />}
      {entries.length === 0 && <Text type="secondary">{emptyText || t('workflow.form.parametersEmpty')}</Text>}
      {entries.map(([key, item], index) => (
        <Space key={index} size={4} style={{ width: '100%' }} align="start">
          <Input
            value={key}
            onChange={(event) => {
              const next = [...entries];
              next[index] = [event.target.value, item];
              emit(next);
            }}
            placeholder={keyPlaceholder || t('workflow.form.parameterKey')}
            style={{ width: 120, fontFamily: 'monospace' }}
            aria-label={keyAriaLabel || t('workflow.form.parameterKey')}
          />
          <div style={{ flex: 1, minWidth: 0 }}>
            <VariableInput
              value={item}
              onChange={(next) => {
                const entries_ = [...entries];
                entries_[index] = [key, next];
                emit(entries_);
              }}
              groups={groups}
              mode="template"
              ariaLabel={valueAriaLabel || t('workflow.form.parameterValue')}
              placeholder="${nodes.n1.output.x}"
              monospace
            />
          </div>
          <Button
            danger
            icon={<DeleteOutlined />}
            aria-label={t('common.remove')}
            onClick={() => emit(entries.filter((_, position) => position !== index))}
          />
        </Space>
      ))}
      <Button
        block
        icon={<PlusOutlined />}
        disabled={hasUnnamed}
        onClick={() => emit([...entries, ['', '']])}
      >
        {addLabel || t('workflow.form.addParameter')}
      </Button>
    </Space>
  );
};

/* Notification channel selection */

export interface ChannelsEditorProps {
  value?: string[];
  onChange?: (next: string[]) => void;
}

/** Offer only the six channel keys supported by the server. Typos entered as free text would be skipped at runtime. */
export const ChannelsEditor: React.FC<ChannelsEditorProps> = ({ value, onChange }) => {
  const { t } = useTranslation();
  const selected = value || [];
  return (
    <Select
      mode="multiple"
      value={selected}
      onChange={(next: string[]) => onChange?.(next)}
      options={NOTIFY_CHANNELS.map((channel) => ({
        value: channel,
        label: t(`workflow.form.channelOption.${channel}`),
      }))}
      style={{ width: '100%' }}
      aria-label={t('workflow.form.channels')}
    />
  );
};
