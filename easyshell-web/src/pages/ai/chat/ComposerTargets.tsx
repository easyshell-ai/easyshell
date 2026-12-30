import { useMemo, useState, type ComponentProps } from 'react';
import { Button, TreeSelect } from 'antd';
import { ApartmentOutlined, DownOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { ComposerPopup } from './ComposerSheet';
import MobileTargetChooser from './MobileTargetChooser';

type TargetSelection = ComponentProps<typeof MobileTargetChooser>;

function DesktopTargetChooser({ groups, ids, onChange, loading }: TargetSelection) {
  const { t } = useTranslation();
  // TreeSelect has one namespace. A host may occur in several groups and its ID may itself be a group name.
  const { treeData, members } = useMemo(() => {
    const members = new Map<string, string[]>();
    const treeData = groups.map(group => {
      const hosts = group.children ?? [];
      members.set(group.key, hosts.map(host => host.value));
      const children = hosts.map(host => {
        members.set(host.key, [host.value]);
        return { ...host, value: host.key };
      });
      return { ...group, value: group.key, children, disabled: !children.length };
    });
    return { treeData, members };
  }, [groups]);
  const selected = new Set(ids);
  const checked = groups.flatMap(group => (group.children ?? []).filter(host => selected.has(host.value)).map(host => host.key));
  return <TreeSelect
    aria-label={t('chat.selectTargets')}
    treeData={treeData} value={checked}
    onChange={(values, _labels, info) => {
      if (info.triggerValue == null && !values.length) return onChange([]);
      const targets = members.get(String(info.triggerValue));
      if (!targets?.length || info.checked == null) return;
      const next = new Set(selected);
      for (const id of targets) {
        if (info.checked) next.add(id);
        else next.delete(id);
      }
      onChange([...next]);
    }}
    treeCheckable showCheckedStrategy={TreeSelect.SHOW_CHILD}
    placeholder={t('chat.selectTargets')} style={{ width: '100%' }}
    allowClear loading={loading} treeDefaultExpandAll
    showSearch treeNodeFilterProp="title"
  />;
}

export default function ComposerTargets({ mobile, locked, lockedLabel, scope, onReset, ...selection }: TargetSelection & {
  mobile: boolean;
  locked?: boolean;
  lockedLabel?: string;
  scope: 'global' | 'cluster' | 'explicit-empty' | 'selected';
  onReset?: () => void;
}) {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  if (locked && open) setOpen(false);
  const title = t('workspace.chooseTargets');
  const label = locked && lockedLabel ? lockedLabel : t(`workspace.targetScope.${scope}`, { count: selection.ids.length });
  const summary = <p className="workspace-targets-popover-note">{label}</p>;
  const Chooser = mobile ? MobileTargetChooser : DesktopTargetChooser;
  return <ComposerPopup mobile={mobile} title={title} open={open} onOpenChange={next => { if (!locked) setOpen(next); }}
    content={!locked && <div className="workspace-targets-popover">
      {mobile ? summary : <div className="workspace-targets-popover-title">{title}</div>}
      <Chooser {...selection} />
      {!mobile && summary}
      <div className="workspace-targets-popover-actions">
        <Button size="small" onClick={() => selection.onChange([])}>{t('workspace.targetScope.clear')}</Button>
        {onReset && <Button size="small" type="link" onClick={onReset}>{t('workspace.targetScope.reset')}</Button>}
        <Button size="small" type="primary" style={{ marginLeft: 'auto' }} onClick={() => setOpen(false)}>
          {t('common.confirm')}
        </Button>
      </div>
    </div>}>
    <button type="button" className="workspace-codex-trigger workspace-scope-summary"
      aria-label={locked && lockedLabel ? lockedLabel : title} aria-expanded={open} disabled={locked} title={label}>
      <ApartmentOutlined />
      <span className="workspace-scope-label">{label}</span>
      <DownOutlined className="workspace-codex-chevron" />
    </button>
  </ComposerPopup>;
}
