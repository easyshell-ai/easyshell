import { PlusOutlined, ReloadOutlined, SearchOutlined } from '@ant-design/icons';
import { Button, Input } from 'antd';
import { useTranslation } from 'react-i18next';
import './ai-ops.css';

export default function OpsListToolbar({ search, query, onSearch, refresh, create, label, filters }: {
  filters?: React.ReactNode;
  search: string;
  query: string;
  onSearch: (query: string) => void;
  refresh: () => void;
  create: () => void;
  label: string;
}) {
  const { t } = useTranslation();
  return <div className="ops-work-toolbar ops-list-toolbar">
    <Input allowClear prefix={<SearchOutlined aria-hidden />} aria-label={search} placeholder={search}
      value={query} onChange={event => onSearch(event.target.value)} />
    <div className="ops-toolbar-actions">
      {filters}
      <Button type="text" icon={<ReloadOutlined aria-hidden />} onClick={refresh}>{t('common.refresh')}</Button>
      <Button type="primary" icon={<PlusOutlined aria-hidden />} onClick={create}>{label}</Button>
    </div>
  </div>;
}
