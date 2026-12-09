import { useEffect, useRef, useState } from 'react';
import { Alert, Button, Input, Modal, Select, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { isAxiosError } from 'axios';
import { addTagToAgent, createTag, getAgentTags, getTagList } from '../../api/tag';
import { getSessionEpoch, sanitizeErrorMessage } from '../../api/request';
import type { ApiResponse, TagVO } from '../../types';
import { MAX_TAG_NAME_LENGTH, validTagName } from './hostTagPresentation';

export default function ManualHostTag({ agentId, jumpToTags, currentTags, onAdded }: {
  agentId: string;
  jumpToTags: boolean;
  currentTags: TagVO[];
  onAdded: (tag: TagVO) => void;
}) {
  const { t } = useTranslation();
  const trigger = useRef<React.ComponentRef<typeof Button>>(null);
  const busy = useRef(false);
  const mounted = useRef(false);
  const [open, setOpen] = useState(false);
  const [working, setWorking] = useState(false);
  const [name, setName] = useState('');
  const [tags, setTags] = useState<TagVO[] | null>(null);
  const [error, setError] = useState('');
  const invalid = !!name && (!name.trim() || !validTagName(name));
  const selected = tags?.find(tag => tag.name === name);
  const alreadyPresent = selected && currentTags.some(tag => tag.id === selected.id && tag.name === selected.name);
  const failed = t('common.operationFailed');

  useEffect(() => {
    mounted.current = true;
    return () => { mounted.current = false; };
  }, []);

  useEffect(() => {
    if (jumpToTags) trigger.current?.focus();
  }, [jumpToTags]);

  async function run(operation: (current: () => boolean) => Promise<void>) {
    if (busy.current) return;
    const epoch = getSessionEpoch();
    const current = () => mounted.current && getSessionEpoch() === epoch;
    busy.current = true;
    setWorking(true);
    setError('');
    try {
      await operation(current);
    } catch (error) {
      const message = isAxiosError<ApiResponse<unknown>>(error) ? error.response?.data?.message
        : error instanceof Error ? error.message : '';
      if (current()) setError(sanitizeErrorMessage(message) || failed);
    } finally {
      busy.current = false;
      if (mounted.current) setWorking(false);
    }
  }

  async function loadTags(current: () => boolean) {
    const res = await getTagList();
    if (res.code !== 200 || !Array.isArray(res.data)) throw new Error(res.message || failed);
    if (current()) setTags(res.data);
    return res.data;
  }

  async function reconcileRenamedTag(current: () => boolean) {
    if (!current()) return;
    setName('');
    setTags(null);
    // Keep the conflict message and offer to reload again if the catalog is unreachable.
    await loadTags(current).catch(() => {});
    if (current()) setError(t('hostTagSuggestions.nameChanged'));
  }

  const submit = () => void run(async current => {
    const expectedName = name;
    if (!tags || !expectedName.trim() || !validTagName(expectedName) || alreadyPresent) return;
    let tag = selected;
    if (!tag) {
      const res = await createTag({ name: expectedName }).catch(() => null);
      if (!current()) return;
      if (res?.code === 200 && res.data) {
        if (res.data.name !== expectedName) {
          await reconcileRenamedTag(current);
          return;
        }
        tag = res.data;
        setTags([...tags, tag]);
      } else {
        tag = (await loadTags(current)).find(item => item.name === expectedName);
        if (!tag) throw new Error(res?.message || failed);
      }
    }
    if (!current()) return;
    let result: ApiResponse<void> | undefined;
    try {
      result = await addTagToAgent(tag.id, agentId, expectedName);
    } catch (error) {
      if (!current()) return;
      if (isAxiosError<ApiResponse<void>>(error) && error.response?.data?.errorCode === 'TAG_NAME_CHANGED') {
        await reconcileRenamedTag(current);
        return;
      }
      const refreshed = await getAgentTags(agentId).catch(() => null);
      if (refreshed?.code !== 200 || !refreshed.data?.some(item => item.id === tag.id && item.name === expectedName)) throw error;
    }
    if (result && result.code !== 200) {
      if (result.errorCode === 'TAG_NAME_CHANGED') {
        await reconcileRenamedTag(current);
        return;
      }
      throw new Error(result.message || failed);
    }
    if (current()) {
      onAdded(tag);
      setOpen(false);
    }
  });

  return <>
    <Button id="host-tags" ref={trigger} size="small" onClick={() => {
      setTags(null);
      setName('');
      setOpen(true);
      void run(async current => { await loadTags(current); });
    }}>{t('hostTagSuggestions.manualAdd')}</Button>
    <Modal title={t('hostTagSuggestions.manualAdd')} open={open} onOk={submit}
      okText={t('hostTagSuggestions.addTag')} cancelText={t('common.cancel')}
      onCancel={() => { if (!busy.current) setOpen(false); }}
      okButtonProps={{ 'aria-label': t('hostTagSuggestions.addTag'), disabled: working || !tags || !name.trim() || invalid || !!alreadyPresent }}
      confirmLoading={working && !!tags} cancelButtonProps={{ disabled: working }}
      closable={false} keyboard={!working} mask={{ closable: false }} destroyOnHidden>
      <div className="host-tag-review">
        {error && <Alert type="error" showIcon title={error} />}
        {!tags && !working && <Button onClick={() => void run(async current => { await loadTags(current); })}>{t('common.retry')}</Button>}
        {!tags && working && <p role="status">{t('common.loading')}</p>}
        {tags && <>
          <label htmlFor="manual-host-tag-name">{t('hostTagSuggestions.tagName')}</label>
          <Input id="manual-host-tag-name" value={name} maxLength={MAX_TAG_NAME_LENGTH} disabled={working}
            aria-invalid={invalid} aria-describedby="manual-host-tag-hint" onPressEnter={submit} onChange={event => setName(event.target.value)} />
          {tags.length > 0 && <Select showSearch={{ optionFilterProp: 'label' }} disabled={working}
            aria-label={t('hostTagSuggestions.selectExisting')} placeholder={t('hostTagSuggestions.selectExisting')}
            value={selected?.id} options={tags.map(tag => ({ value: tag.id, label: tag.name }))}
            onChange={id => setName(tags.find(tag => tag.id === id)?.name ?? '')} />}
          <Typography.Text id="manual-host-tag-hint" type={invalid ? 'danger' : 'secondary'} role="status">
            {invalid ? t('hostTagSuggestions.nameInvalid', { max: MAX_TAG_NAME_LENGTH })
              : t(alreadyPresent ? 'hostTagSuggestions.status.ALREADY_PRESENT' : selected ? 'hostTagSuggestions.reuse' : 'hostTagSuggestions.reuseOrCreate')}
          </Typography.Text>
        </>}
      </div>
    </Modal>
  </>;
}
