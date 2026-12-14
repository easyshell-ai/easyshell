import { useState, useEffect } from 'react';
import { Alert, Button, Card, Input, Table, Typography } from 'antd';
import { ReloadOutlined, RightOutlined, SearchOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { useMediaQuery } from '../../hooks/useResponsive';
import { getInspectReports } from '../../api/ai';
import type { AiInspectReport, PageResponse } from '../../types';
import { taskTypeMap } from '../../utils/status';
import { formatDateTime } from '../../utils/format';
import InspectionLogDrawer, { ReportStatus } from './InspectionLogDrawer';
import './ai-ops.css';

export default function AiReports({ embedded = false }: { embedded?: boolean }) {
  const compact = useMediaQuery('(max-width: 991px)');
  const { t } = useTranslation();
  const [page, setPage] = useState(0);
  const [pageSize, setPageSize] = useState(10);
  const [detailId, setDetailId] = useState<number>();
  const [query, setQuery] = useState('');
  const [revision, setRevision] = useState(0);
  const [data, setData] = useState<PageResponse<AiInspectReport>>();
  const [listError, setListError] = useState('');
  const [loading, setLoading] = useState(true);
  const reload = () => {
    setLoading(true);
    setRevision(value => value + 1);
  };
  useEffect(() => {
    let active = true;
    const fail = (code?: number) => {
      setData(undefined);
      setListError(code === 503 ? 'resourceIdentity.unavailable' : 'resourceIdentity.fetchFailed');
    };
    getInspectReports(page, pageSize).then(response => {
      if (!active) return;
      if (response.code !== 200 || !response.data) return fail(response.code);
      setData(response.data);
      setListError('');
    }).catch(error => {
      if (active) fail(error?.response?.data?.code);
    }).finally(() => { if (active) setLoading(false); });
    return () => { active = false; };
  }, [page, pageSize, revision]);
  const taskType = (type: string) => t(taskTypeMap[type]?.label ?? type);
  const reportName = (report: AiInspectReport) => <div className="ops-cell">
    <Button type="text" className="ops-record-title" onClick={() => setDetailId(report.id)}>
      <span>{report.taskName}</span><RightOutlined aria-hidden />
    </Button>
    <small>#{report.id} · {taskType(report.taskType)}</small>
  </div>;
  const columns = compact ? [{
    key: 'report', render: (_: unknown, report: AiInspectReport) => <article className="ops-compact-row">
      <div className="ops-record-main">{reportName(report)}<ReportStatus status={report.status} /></div>
      {report.targetSummary && <div>{report.targetSummary}</div>}
      <time className="ops-record-meta" dateTime={report.createdAt}>{formatDateTime(report.createdAt)}</time>
    </article>,
  }] : [
    { title: t('reports.col.taskName'), key: 'taskName', render: (_: unknown, record: AiInspectReport) => reportName(record) },
    { title: t('reports.col.targetSummary'), dataIndex: 'targetSummary', width: '24%',
      render: (text: string) => <span className="ops-record-preview" title={text}>{text || '—'}</span> },
    { title: t('reports.col.status'), dataIndex: 'status', width: '18%',
      render: (status: string) => <ReportStatus status={status} /> },
    { title: t('reports.col.createdAt'), dataIndex: 'createdAt', width: 184,
      render: (time: string) => <time className="ops-record-meta" dateTime={time}>{formatDateTime(time)}</time> },
  ];
  const term = query.trim().toLowerCase();
  const filtered = data?.content.filter(report => !term ||
    [`#${report.id}`, report.taskName, report.targetSummary, report.taskType, taskType(report.taskType)]
      .join(' ').toLowerCase().includes(term));

  return <div className="ops-stack">
    {!embedded && <Typography.Title level={4} style={{ margin: 0 }}>{t('reports.title')}</Typography.Title>}
    <div className="ops-work-toolbar ops-report-toolbar">
      <Input allowClear prefix={<SearchOutlined aria-hidden />} placeholder={t('reports.search')} value={query}
        onChange={event => setQuery(event.target.value)} aria-label={t('reports.search')} />
      <Button type="text" icon={<ReloadOutlined aria-hidden />} onClick={reload}>{t('common.refresh')}</Button>
    </div>
    {listError
      ? <Alert type="error" showIcon title={t(listError)} />
      : <Card className="ops-table-shell" styles={{ body: { padding: 0 } }}>
        <Table<AiInspectReport> className="ops-table" rowKey="id" loading={loading}
          dataSource={filtered} columns={columns} tableLayout="fixed" showHeader={!compact}
          locale={{ emptyText: term ? <>
            {t('reports.noPageMatches')}
            <Button type="link" onClick={() => setQuery('')}>{t('inventoryAudit.clearFilters')}</Button>
          </> : t('reports.noReports') }}
          pagination={{
            current: page + 1, pageSize, total: data?.totalElements, hideOnSinglePage: (data?.totalElements ?? 0) <= 10,
            showSizeChanger: !compact, showTotal: term ? undefined : count => t('common.total', { count }),
            onChange: (p, ps) => { setPage(p - 1); setPageSize(ps); reload(); },
          }} />
      </Card>}
    <InspectionLogDrawer id={detailId} close={() => setDetailId(undefined)} />
  </div>;
}
