import { useState } from 'react';
import { SearchOutlined } from '@ant-design/icons';
import { Checkbox, Input, Spin } from 'antd';
import { useTranslation } from 'react-i18next';
import type { TreeNode } from './types';

export default function MobileTargetChooser({ groups, ids, onChange, loading }: {
  groups: TreeNode[];
  ids: string[];
  onChange: (ids: string[]) => void;
  loading: boolean;
}) {
  const { t } = useTranslation();
  const [search, setSearch] = useState('');
  const selected = new Set(ids);
  const query = search.trim().toLowerCase();
  const visibleGroups = groups.map(group => ({
    ...group,
    hosts: (group.children ?? []).filter(host =>
      group.title.toLowerCase().includes(query) || host.title.toLowerCase().includes(query)),
  })).filter(group => group.hosts.length > 0);
  const select = (targets: string[], checked: boolean) => {
    targets.forEach(id => { if (checked) selected.add(id); else selected.delete(id); });
    onChange([...selected]);
  };

  return <>
    <Input
      className="workspace-composer-sheet-search"
      aria-label={t('chat.selectTargets')}
      placeholder={t('chat.selectTargets')}
      prefix={<SearchOutlined aria-hidden />}
      value={search}
      onChange={event => setSearch(event.target.value)}
      allowClear
    />
    {loading && <Spin />}
    {!loading && !visibleGroups.length && <p className="workspace-composer-sheet-note">{t('common.noData')}</p>}
    {visibleGroups.map(group => {
      const targets = group.hosts.map(host => host.value);
      const count = targets.filter(id => selected.has(id)).length;
      return (
        <div className="workspace-mobile-target-group" key={group.key}>
          <Checkbox checked={count === targets.length} indeterminate={count > 0 && count < targets.length}
            onChange={event => select(targets, event.target.checked)}>{group.title}</Checkbox>
          {group.hosts.map(host => (
            <Checkbox key={host.key} checked={selected.has(host.value)}
              onChange={event => select([host.value], event.target.checked)}>{host.title}</Checkbox>
          ))}
        </div>
      );
    })}
  </>;
}
