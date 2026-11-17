import { useCallback, useEffect, useRef, useState } from 'react';
import { Alert, Button, Spin, Typography, message } from 'antd';
import { useTranslation } from 'react-i18next';
import { getSettingCatalog, getSystemConfigList, saveSystemConfig } from '../../api/system';
import { getSessionEpoch, subscribeSessionEpoch } from '../../api/request';
import type { SettingDefinitionVO, SystemConfigVO } from '../../types';
import { settingEditable } from './settingMetadata';
import SettingsSections, { settingsCopy, retiredSetting } from './SettingsSections';

const SystemConfig: React.FC = () => {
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
  const writable = (key: string) => {
    const definition = catalog.find(item => item.key === key);
    const modelKey = definition?.applicability?.modelKey;
    return !loading && !fetchError && !retiredSetting(key) && Boolean(definition && !definition.secret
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
      setConfigs(previous => previous.map(item => item.configKey === key ? { ...item, configValue: value } : item));
      setDrafts(previous => { const next = { ...previous }; delete next[key]; return next; });
      message.success(t('config.saveSuccess', { defaultValue: copy.saved }));
    } catch {
      if (current()) message.error(t('config.saveError', { defaultValue: copy.saveError }));
    } finally {
      if (pending.current === operation) { pending.current = null; setSavingKey(null); }
    }
  };

  return <div>
    <Typography.Title level={4}>{t('config.title', { defaultValue: copy.title })}</Typography.Title>
    <Typography.Paragraph type="secondary">{t('config.sections.intro', { defaultValue: copy.intro })}</Typography.Paragraph>
    {fetchError && <Alert type="error" title={t('config.catalogFailed', { defaultValue: copy.catalogFailed })}
      action={<Button disabled={!!savingKey} onClick={fetchConfigs}>{t('common.retry', { defaultValue: copy.retry })}</Button>} />}
    <Spin spinning={loading}>
      <SettingsSections configs={configs} catalog={catalog} drafts={drafts} writable={writable} savingKey={savingKey}
        onChange={(key, value) => setDrafts(previous => ({ ...previous, [key]: value }))} onSave={save} />
    </Spin>
  </div>;
};

export default SystemConfig;
