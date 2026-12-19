import { useState, type ReactNode } from 'react';
import { Button, Input, Table } from 'antd';
import { ReloadOutlined, SearchOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router-dom';
import { useMediaQuery } from '../../hooks/useResponsive';
import { useListTools } from '../../components/common/useListTools';
import type { Agent } from '../../types';
import { opsHostConnection } from './opsPresentation';
import type { PlanTrigger } from './planTriggers';

export type PlanHost = { id: string; name: string; host?: Agent };

export default function OpsHostTable({ rows, rules, loading, reload, clusters }: {
  rows: PlanHost[]; rules?: PlanTrigger[]; loading: boolean; reload: () => void; clusters?: ReactNode;
}) {
  const { t } = useTranslation();
  const compact = useMediaQuery('(max-width: 767px)');
  const [query, setQuery] = useState('');
  const [page, setPage] = useState(1);
  const term = query.trim().toLowerCase();
  const placeholder = t('security.invest.findings.hostFilterPlaceholder');
  const status = ({ host }: PlanHost) => {
    const state = opsHostConnection(host);
    return <span className="ops-plan-state" data-tone={state === 1 ? 'active' : state === 2 ? 'warning' : undefined}>
      {t(state === 1 ? 'host.online' : state === 2 ? 'host.unstable' : state === 0 ? 'host.offline' : 'common.unknown')}
    </span>;
  };
  const counts = new Map<string, number>();
  for (const rule of rules ?? []) {
    const ids = new Set<string>();
    if (rule.kind === 'host' && !rule.definition.deleted) {
      for (const item of rule.definition.instances) if (item.status !== 'RETIRED') ids.add(item.agentId);
    } else if (rule.kind === 'trigger' && rule.binding.row.probe.targetAgentId) {
      ids.add(rule.binding.row.probe.targetAgentId);
    }
    for (const id of ids) counts.set(id, (counts.get(id) ?? 0) + 1);
  }
  const tools = useListTools(rows.filter(({ host, name }) => !term || [name, host?.ip, host?.id, host?.os]
    .some(text => text?.toLowerCase().includes(term))), [
    { key: 'name', label: t('host.hostname'), value: row => row.name },
    { key: 'ip', label: t('host.ipAddress'), value: row => row.host?.ip },
    { key: 'os', label: t('host.os'), value: row => row.host?.os },
    { key: 'status', label: t('host.status'), value: row => opsHostConnection(row.host), options: [
      { value: '1', label: t('host.online') }, { value: '2', label: t('host.unstable') }, { value: '0', label: t('host.offline') },
    ] },
    { key: 'rules', label: t('aiOps.linkedRules'), value: row => rules && row.host ? counts.get(row.id) ?? 0 : null },
  ], () => setPage(1));
  const filtered = tools.rows;
  return <section className="ops-plan-sheet ops-host-table" data-section="scope">
    <div className="ops-work-toolbar">
      <h4>{t('aiOps.hostList')}</h4>
      <div className="ops-toolbar-actions">
        {tools.button}
        <Input allowClear prefix={<SearchOutlined aria-hidden />} aria-label={placeholder} placeholder={placeholder}
          value={query} onChange={event => { setQuery(event.target.value); setPage(1); }} />
        <Button type="text" icon={<ReloadOutlined aria-hidden />} aria-label={t('common.refresh')} onClick={reload} />
      </div>
    </div>
    {clusters}
    <Table<PlanHost> rowKey="id" size="small" loading={loading} dataSource={filtered} tableLayout="fixed"
      pagination={{ current: Math.min(page, Math.max(1, Math.ceil(filtered.length / 5))), pageSize: 5,
        onChange: setPage, showSizeChanger: false, hideOnSinglePage: true, simple: compact }}
      locale={{ emptyText: t(term ? 'host.noMatchingRecords' : 'common.noData') }}
      columns={[
        { ...tools.column('name'), render: (_, { name, host, id }) => <div className="ops-cell">
          {host ? <Link className="ops-plan-resource-link" to={`/host/${encodeURIComponent(id)}`}>{name}</Link> : name}
          {compact && host?.ip && host.ip !== name && <small>{host.ip}</small>}
        </div> },
        { ...tools.column('ip'), hidden: compact, render: (_, { host }) => host?.ip || '—' },
        { ...tools.column('os'), hidden: compact, width: '19%', render: (_, { host }) => host?.os || '—' },
        { ...tools.column('status'), width: compact ? '26%' : '16%', render: (_, row) => status(row) },
        { ...tools.column('rules'), align: 'right', width: compact ? '24%' : '15%',
          render: (_, { id, host }) => rules && host ? counts.get(id) ?? 0 : '—' },
      ]} />
  </section>;
}
