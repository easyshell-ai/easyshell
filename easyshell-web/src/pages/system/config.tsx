import { useCallback, useEffect, useRef, useState } from 'react';
import { Alert, Button, Spin, Typography, message } from 'antd';
import HelpTip from '../../components/HelpTip';
import { useTranslation } from 'react-i18next';
import { getSettingCatalog, getSystemConfigList, saveSystemConfig } from '../../api/system';
import { getSessionEpoch, subscribeSessionEpoch } from '../../api/request';
import type { SettingDefinitionVO, SystemConfigVO } from '../../types';
import { settingEditable } from './settingMetadata';
import SettingsSections, { settingsCopy } from './SettingsSections';

interface Props {
  ownerPage?: 'system' | 'advanced' | 'all';
  highlightKey?: string;
  keys?: string[];
  compact?: boolean;
}

/** Catalog-driven settings page. A persisted row is not needed for a supported default. */
const SystemConfig: React.FC<Props> = ({ ownerPage = 'all', highlightKey, keys, compact = false }) => {
  const { t, i18n } = useTranslation();
  const copy = settingsCopy(i18n?.language);
  const [configs, setConfigs] = useState<SystemConfigVO[]>([]);
  const [catalog, setCatalog] = useState<SettingDefinitionVO[]>([]);
  const [drafts, setDrafts] = useState<Record<string, string>>({});
  const [loading, setLoading] = useState(true);
  const [fetchError, setFetchError] = useState(false);
  const [savingKey, setSavingKey] = useState<string | null>(null);
  const generation = useRef(0);
  const pending = useRef<symbol | null>(null);

  const fetchConfigs = useCallback(() => {
    const request = ++generation.current;
    const epoch = getSessionEpoch();
    const current = () => request === generation.current && epoch === getSessionEpoch();
    setLoading(true);
    setCatalog([]);
    setFetchError(false);
    Promise.all([getSystemConfigList(), getSettingCatalog()]).then(([res, metadata]) => {
      if (!current()) return;
      if (res.code !== 200 || !Array.isArray(res.data) || metadata.code !== 200 || !Array.isArray(metadata.data)) throw new Error('catalog');
      setConfigs(res.data);
      setCatalog(metadata.data);
    }).catch(() => {
      if (current()) { setFetchError(true); setCatalog([]); }
    }).finally(() => { if (current()) setLoading(false); });
  }, []);

  const invalidate = useCallback(() => { ++generation.current; pending.current = null; }, []);

  useEffect(() => {
    let active = true;
    void Promise.resolve().then(() => { if (active) fetchConfigs(); });
    const unsubscribe = subscribeSessionEpoch(() => {
      ++generation.current;
      pending.current = null;
      setSavingKey(null);
      setConfigs([]);
      setCatalog([]);
      setDrafts({});
      fetchConfigs();
    });
    return () => { active = false; invalidate(); unsubscribe(); };
  }, [fetchConfigs, invalidate]);

  const values = Object.fromEntries(configs.map(item => [item.configKey, item.configValue]));
  const selectedKeys = keys ? new Set(keys) : null;
  const ownedCatalog = catalog.filter(definition => {
    if (selectedKeys) return selectedKeys.has(definition.key);
    const owner = definition.ownerPage || 'advanced';
    if (!(ownerPage === 'all' ? ['system', 'advanced'].includes(owner) : owner === ownerPage)) return false;
    // Memory/SOP behaviour lives with its knowledge pages, not in the generic advanced list.
    return ownerPage !== 'advanced' || !['memory', 'sop'].includes(definition.section || '');
  });
  const ownedConfigs: SystemConfigVO[] = ownedCatalog.map(definition => {
    const stored = configs.find(item => item.configKey === definition.key);
    if (stored) return stored;
    return {
      id: 0,
      configKey: definition.key,
      configValue: definition.defaultValue ?? '',
      configGroup: definition.ownerPage || ownerPage,
      description: definition.descriptionKey,
    } as SystemConfigVO;
  });

  const writable = (key: string) => {
    const definition = catalog.find(item => item.key === key);
    const modelKey = definition?.applicability?.modelKey;
    return !loading && !fetchError && Boolean(definition && !definition.secret
      && (selectedKeys ? selectedKeys.has(key)
        : ownerPage === 'all' ? ['system', 'advanced'].includes(definition.ownerPage || 'advanced')
          : (definition.ownerPage || 'advanced') === ownerPage)
      && ['boolean', 'enum', 'integer', 'number', 'string', 'url', 'cron'].includes(definition.type)
      && (!modelKey || Object.hasOwn(values, modelKey))
      && settingEditable(catalog, key, 'GENERIC', modelKey ? values[modelKey] : ''));
  };

  const save = async (config: SystemConfigVO) => {
    const key = config.configKey;
    if (pending.current || !writable(key) || !Object.hasOwn(drafts, key)) return;
    const definition = catalog.find(item => item.key === key)!;
    const value = drafts[key];
    const numeric = Number(value);
    const isNumeric = ['integer', 'number'].includes(definition.type);
    if ((isNumeric && (!value.trim() || !Number.isFinite(numeric)
      || definition.type === 'integer' && !Number.isInteger(numeric)
      || definition.minimum != null && numeric < definition.minimum
      || definition.maximum != null && numeric > definition.maximum))
      || (definition.allowedValues?.length > 0 && !definition.allowedValues.includes(value))
      || (definition.type === 'boolean' && !['true', 'false'].includes(value))) {
      message.error(t('config.constraintFailed', { defaultValue: copy.invalid })); return;
    }
    const operation = Symbol();
    const epoch = getSessionEpoch();
    const request = generation.current;
    const current = () => pending.current === operation && epoch === getSessionEpoch() && request === generation.current;
    pending.current = operation;
    setSavingKey(key);
    try {
      const result = await saveSystemConfig({ configKey: key, configValue: value, configGroup: config.configGroup, description: config.description });
      if (!current()) return;
      if (result.code !== 200) { message.error(t('config.saveError', { defaultValue: copy.saveError })); return; }
      setConfigs(previous => {
        const exists = previous.some(item => item.configKey === key);
        return exists ? previous.map(item => item.configKey === key ? { ...item, configValue: value } : item)
          : [...previous, { ...config, id: result.data?.id ?? 0, configValue: value }];
      });
      setDrafts(previous => { const next = { ...previous }; delete next[key]; return next; });
      message.success(t('config.saveSuccess', { defaultValue: copy.saved }));
    } catch {
      if (current()) message.error(t('config.saveError', { defaultValue: copy.saveError }));
    } finally {
      if (pending.current === operation) { pending.current = null; setSavingKey(null); }
    }
  };

  const title = ownerPage === 'system'
    ? t('config.systemTitle', { defaultValue: copy.systemTitle })
    : t('config.title', { defaultValue: copy.title });

  return <div>
    {!compact && <Typography.Title level={4}>{title}<HelpTip text={t('config.sections.intro', { defaultValue: copy.intro })} /></Typography.Title>}
    {fetchError && <Alert type="error" title={t('config.catalogFailed', { defaultValue: copy.catalogFailed })}
      action={<Button disabled={!!savingKey} onClick={fetchConfigs}>{t('common.retry', { defaultValue: copy.retry })}</Button>} />}
    <Spin spinning={loading}>
      <SettingsSections configs={ownedConfigs} catalog={ownedCatalog} drafts={drafts} writable={writable}
        savingKey={savingKey} highlightKey={highlightKey}
        onChange={(key, value) => setDrafts(previous => ({ ...previous, [key]: value }))} onSave={save} />
    </Spin>
  </div>;
};

export default SystemConfig;
