import { useId, useRef, useState, type CSSProperties, type ReactNode } from 'react';
import { Alert, Button, Modal, Select, Spin, message } from 'antd';
import {
  ApiOutlined, AppleOutlined, AppstoreOutlined, BarChartOutlined, BlockOutlined, CloudOutlined, CloudServerOutlined,
  ClusterOutlined, CodeOutlined, ConsoleSqlOutlined, DashboardOutlined, DatabaseOutlined, DesktopOutlined,
  ForkOutlined, GlobalOutlined, HddOutlined, InboxOutlined, LaptopOutlined, LockOutlined, PartitionOutlined,
  SaveOutlined, SecurityScanOutlined, SkinOutlined, SwapOutlined, ThunderboltOutlined, ToolOutlined, WindowsOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { updateAssetAppearance } from '../../api/inventoryAppearance';
import { useAssetAppearance } from '../../hooks/useInventoryAppearance';
import {
  assetColors, assetIconGroups, defaultAssetAppearance, normalizeAssetAppearance,
  type AssetAppearance, type AssetColor, type AssetIcon, type AssetKind, type AssetTarget,
} from '../../types/inventoryAppearance';
import './AssetAppearance.css';

const icons = {
  server: CloudServerOutlined,
  vm: LaptopOutlined,
  'bare-metal': HddOutlined,
  cloud: CloudOutlined,
  container: BlockOutlined,
  windows: WindowsOutlined,
  apple: AppleOutlined,
  database: DatabaseOutlined,
  network: PartitionOutlined,
  region: GlobalOutlined,
  edge: ApiOutlined,
  storage: InboxOutlined,
  gateway: SwapOutlined,
  firewall: LockOutlined,
  backup: SaveOutlined,
  application: AppstoreOutlined,
  web: DashboardOutlined,
  api: ForkOutlined,
  cache: ThunderboltOutlined,
  queue: PartitionOutlined,
  worker: ToolOutlined,
  monitoring: BarChartOutlined,
  terminal: CodeOutlined,
  development: ConsoleSqlOutlined,
  security: SecurityScanOutlined,
} satisfies Record<AssetIcon, typeof CloudServerOutlined>;

const defaultIcons = { host: DesktopOutlined, cluster: ClusterOutlined, ruleCluster: ThunderboltOutlined };

export function AssetAppearanceGlyph({
  kind, appearance, size = 32, className,
}: { kind: AssetKind; appearance?: AssetAppearance | null; size?: number; className?: string }) {
  const { icon, color } = normalizeAssetAppearance(appearance);
  const Icon = icon ? icons[icon] : defaultIcons[kind];
  return <span
    aria-hidden="true"
    className={`asset-appearance-glyph${className ? ` ${className}` : ''}`}
    data-color={color ?? 'default'}
    data-icon={icon ?? kind}
    style={{ '--asset-glyph-size': `${size}px` } as CSSProperties}
  ><Icon /></span>;
}

type EditorProps = {
  kind: AssetKind;
  value?: AssetAppearance | null;
  onChange?: (appearance: AssetAppearance) => void;
  disabled?: boolean;
  previewName?: string;
  expanded?: boolean;
};

export function AssetAppearanceEditor({
  kind, value, onChange, disabled, previewName, expanded = false,
}: EditorProps) {
  const { t } = useTranslation();
  const iconLabel = useId();
  const colorLabel = useId();
  const appearance = normalizeAssetAppearance(value);
  const blank = 'default';
  const defaultLabel = t('inventoryAppearance.default');
  const renderIcon = (icon: AssetIcon | null, label: string) => <span className="asset-appearance-choice">
    <AssetAppearanceGlyph kind={kind} size={24} appearance={{ icon, color: null }} />
    <span>{label}</span>
  </span>;
  const renderColor = (color: AssetColor | null, label: string) => <span className="asset-appearance-choice">
    <span className="asset-appearance-swatch" data-color={color ?? blank} aria-hidden="true" />
    <span>{label}</span>
  </span>;
  const fields = <div className="asset-appearance-fields">
    <div className="asset-appearance-preview">
      <AssetAppearanceGlyph kind={kind} size={38} appearance={appearance} />
      <span>{previewName?.trim() || t('inventoryAppearance.preview')}</span>
    </div>
    <div className="asset-appearance-options">
      <div className="asset-appearance-field">
        <span id={iconLabel}>{t('inventoryAppearance.icon')}</span>
        <Select<AssetIcon | typeof blank>
          aria-labelledby={iconLabel}
          disabled={disabled}
          value={appearance.icon ?? blank}
          showSearch={{ optionFilterProp: 'label' }}
          virtual={false}
          onChange={icon => onChange?.({ ...appearance, icon: icon === blank ? null : icon })}
          options={[
            { value: blank, label: defaultLabel },
            ...assetIconGroups.map(group => ({
              label: t(`inventoryAppearance.groups.${group.id}`),
              options: group.icons.map(icon => ({ value: icon, label: t(`inventoryAppearance.icons.${icon}`) })),
            })),
          ]}
          optionRender={option => renderIcon(option.value === blank ? null : option.value as AssetIcon, String(option.label))}
        />
      </div>
      <div className="asset-appearance-field">
        <span id={colorLabel}>{t('inventoryAppearance.color')}</span>
        <Select<AssetColor | typeof blank>
          aria-labelledby={colorLabel}
          disabled={disabled}
          value={appearance.color ?? blank}
          onChange={color => onChange?.({ ...appearance, color: color === blank ? null : color })}
          options={[
            { value: blank, label: defaultLabel },
            ...assetColors.map(color => ({ value: color, label: t(`inventoryAppearance.colors.${color}`) })),
          ]}
          optionRender={option => renderColor(option.value === blank ? null : option.value as AssetColor, String(option.label))}
        />
      </div>
    </div>
    <Button htmlType="button" size="small" disabled={disabled || (!appearance.icon && !appearance.color)}
      onClick={() => onChange?.(defaultAssetAppearance)}>{t('inventoryAppearance.restore')}</Button>
  </div>;
  return expanded ? fields : <details className="asset-appearance-disclosure">
    <summary>{t('inventoryAppearance.optional')}</summary>
    {fields}
  </details>;
}

type ModalProps = {
  open: boolean;
  target: AssetTarget;
  kind: AssetKind;
  name?: string;
  onClose: () => void;
  onSaved?: (appearance: AssetAppearance) => void;
};

export function AssetAppearanceEditModal(props: ModalProps) {
  return props.open ? <OpenAppearanceModal key={`${props.target.kind}/${props.target.id}`} {...props} /> : null;
}

function OpenAppearanceModal({ target, kind, name, onClose, onSaved }: ModalProps) {
  const { t } = useTranslation();
  const { data, failed, reload } = useAssetAppearance(target);
  const [draft, setDraft] = useState<AssetAppearance>();
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState<string>();
  const pending = useRef(false);
  const title = [t('inventoryAppearance.edit'), name].filter(Boolean).join(' · ');
  const value = draft ?? normalizeAssetAppearance(data?.appearance);
  const save = async () => {
    if (!data || pending.current) return;
    pending.current = true;
    setSaving(true);
    setError(undefined);
    try {
      const result = await updateAssetAppearance(target, value, data.generation);
      if (result.code !== 200) {
        setError(result.errorCode === 'INVENTORY_HOST_CHANGED' ? 'hostChanged' : 'saveFailed');
        return;
      }
      onSaved?.(normalizeAssetAppearance(result.data));
      message.success(t('inventoryAppearance.saved'));
      onClose();
    } catch {
      setError('saveFailed');
    } finally {
      pending.current = false;
      setSaving(false);
    }
  };
  return <Modal open title={title} onCancel={() => { if (!pending.current) onClose(); }} onOk={save}
    confirmLoading={saving} closable={!saving} keyboard={!saving} mask={{ closable: !saving }}
    okText={t('inventoryAppearance.save')} cancelText={t('common.cancel')}
    okButtonProps={{ disabled: !data || error === 'hostChanged' }} cancelButtonProps={{ disabled: saving }}>
    {!data ? failed ? <Alert type="error" showIcon title={t('inventoryAppearance.loadFailed')}
      action={<Button onClick={reload}>{t('common.retry')}</Button>} /> : <Spin /> : <div className="asset-appearance-fields">
      {kind === 'ruleCluster' && <p className="asset-appearance-hint">{t('inventoryAppearance.independent')}</p>}
      {error && <Alert showIcon type="error" title={t(`inventoryAppearance.${error}`)} />}
      <AssetAppearanceEditor kind={kind} previewName={name} value={value} onChange={setDraft} disabled={saving} expanded />
    </div>}
  </Modal>;
}

export function AssetAppearanceEditButton({
  label, icon = <SkinOutlined aria-hidden />, ...props
}: Omit<ModalProps, 'open' | 'onClose'> & { label?: string; icon?: ReactNode }) {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  return <>
    <Button htmlType="button" icon={icon} onClick={() => setOpen(true)}>{label ?? t('inventoryAppearance.edit')}</Button>
    <AssetAppearanceEditModal {...props} open={open} onClose={() => setOpen(false)} />
  </>;
}
