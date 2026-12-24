import { useEffect, useState, useSyncExternalStore } from 'react';
import { Alert, Button, Card, Col, DatePicker, Empty, Flex, Row, Segmented, Select, Space, Spin, Table, Tag, Typography, theme } from 'antd';
import { Line } from '@ant-design/charts';
import dayjs from 'dayjs';
import HelpTip from '../../components/common/HelpTip';
import { useTranslation } from 'react-i18next';
import { getActualUsage, type UsageGroupBy, type UsageMetrics, type UsageQuery, type UsageReport } from '../../api/usage';
import { getSessionEpoch, subscribeSessionEpoch } from '../../api/request';
import { usePagedList } from '../../components/common/useListTools';

type MessageKey = keyof typeof import('../../i18n/locales/en-US.json')['usage'];

const DAY_MS = 86_400_000;
function recentRange(days: number): Pick<UsageQuery, 'from' | 'to'> {
  const to = new Date();
  to.setUTCSeconds(0, 0);
  return { from: new Date(to.getTime() - days * DAY_MS).toISOString(), to: to.toISOString() };
}
function draftTime(iso: string) { return iso.slice(0, 16); }
function relativeDays(draft: { from: string; to: string }): number | undefined {
  const days = (new Date(`${draft.to}Z`).getTime() - new Date(`${draft.from}Z`).getTime()) / DAY_MS;
  return days === 1 || days === 7 || days === 30 ? days : undefined;
}

function UsageContent({ epoch }: { epoch: number }) {
  const { t, i18n } = useTranslation();
  const { token } = theme.useToken();
  const text = (key: MessageKey) => t(`usage.${key}`);
  const [query, setQuery] = useState<UsageQuery>(() => ({ ...recentRange(7), groupBy: 'DAY', page: 0, size: 20 }));
  const { grid, column, button, reset } = usePagedList<UsageReport['items'][number]>([
    { key: 'key', label: text(query.groupBy), date: query.groupBy === 'DAY' },
    ...(['inputTokens', 'outputTokens', 'calls'] as const).map(key => ({ key, label: text(key) })),
    { key: 'status', label: text('status'), options: [{ value: 'true', label: text('complete') }, { value: 'false', label: text('incomplete') }] },
  ], () => setQuery(previous => ({ ...previous, page: 0 })), 'utcDay');
  const [draft, setDraft] = useState(() => ({ from: draftTime(query.from), to: draftTime(query.to) }));
  const [invalid, setInvalid] = useState(false);
  const [reload, setReload] = useState(0);
  const [result, setResult] = useState<{ query: UsageQuery; reload: number; report?: UsageReport; error?: 'loadError' | 'denseRange' } | null>(null);

  useEffect(() => {
    const controller = new AbortController();
    const current = () => !controller.signal.aborted && getSessionEpoch() === epoch;
    getActualUsage({ ...query, ...grid }, controller.signal).then(response => {
      if (!current()) return;
      if (response.code === 200 && response.data) setResult({ query, reload, report: response.data });
      else setResult({ query, reload, error: (response.errorCode ?? response.message) === 'USAGE_RANGE_TOO_DENSE_NARROW_RANGE' ? 'denseRange' : 'loadError' });
    }).catch(() => { if (current()) setResult({ query, reload, error: 'loadError' }); });
    return () => controller.abort();
  }, [query, reload, epoch, grid]);

  // Hide previous results in the same render that changes the query, before the next effect runs.
  const active = result?.query === query && result.reload === reload ? result : null;
  const report = active?.report;
  const number = (value: number | null) => value === null ? '—' : value.toLocaleString(i18n.language);
  const totalTokens = (usage: UsageMetrics, key: 'inputTokens' | 'outputTokens') => {
    const known = key === 'inputTokens' ? usage.knownInputTokens : usage.knownOutputTokens;
    return usage.complete ? number(known) : `≥ ${number(known)}`;
  };
  const tokenChart = report?.items.flatMap(item => [
    { label: item.key, series: text('inputTokens'), value: item.usage.knownInputTokens },
    { label: item.key, series: text('outputTokens'), value: item.usage.knownOutputTokens },
  ]) || [];
  const callChart = report?.items.flatMap(item => [
    { label: item.key, series: text('calls'), value: item.usage.calls },
    { label: item.key, series: text('unknownCalls'), value: item.usage.unknownCalls },
  ]) || [];
  const setRecent = (days: number) => {
    const range = recentRange(days);
    setDraft({ from: draftTime(range.from), to: draftTime(range.to) });
    setInvalid(false);
    setQuery(previous => ({ ...previous, ...range, page: 0 }));
  };
  const apply = () => {
    const from = new Date(`${draft.from}Z`);
    const to = new Date(`${draft.to}Z`);
    const duration = to.getTime() - from.getTime();
    if (!Number.isFinite(duration) || duration <= 0 || duration > 31 * DAY_MS) { setInvalid(true); return; }
    setInvalid(false);
    setQuery(previous => ({ ...previous, from: from.toISOString(), to: to.toISOString(), page: 0 }));
  };
  return <main style={{ maxWidth: 1200, margin: '0 auto', color: token.colorText }}>
    <Typography.Title level={3} className="settings-page-title" aria-label={text('title')}>{text('title')}<HelpTip interactive title={text('description')} ariaLabel={text('description')} /></Typography.Title>
    <Space wrap size={8} style={{ marginBottom: token.marginSM }}>
      <Segmented size="small" value={relativeDays(draft)}
        options={([1, 7, 30] as const).map(days => ({ value: days, label: text(`last${days}`) }))}
        onChange={value => setRecent(Number(value))} />
      <Button size="small" onClick={() => setReload(value => value + 1)}>{text('refresh')}</Button>
    </Space>
    <form onSubmit={event => { event.preventDefault(); apply(); }}>
      <Flex wrap align="end" gap="small" style={{ marginBottom: token.marginMD }}>
        <div data-testid="usage-range" style={{ display: 'grid', gap: 4, minWidth: 0, maxWidth: '100%' }}>
          <span><label htmlFor="usage-from">{text('from')}</label> – <label htmlFor="usage-to">{text('to')}</label></span>
          <DatePicker.RangePicker
            id={{ start: 'usage-from', end: 'usage-to' }}
            status={invalid ? 'error' : undefined}
            aria-describedby={invalid ? 'usage-range-error' : undefined}
            style={{ width: '100%', minWidth: 0 }}
            showTime={{ format: 'HH:mm' }}
            format="YYYY-MM-DD HH:mm"
            value={[dayjs(draft.from), dayjs(draft.to)]}
            onChange={dates => {
              if (!dates?.[0] || !dates[1]) return;
              setInvalid(false);
              setDraft({ from: dates[0].format('YYYY-MM-DDTHH:mm'), to: dates[1].format('YYYY-MM-DDTHH:mm') });
            }}
          />
        </div>
        <div style={{ display: 'grid', gap: 4 }}>
          <label htmlFor="usage-group">{text('groupBy')}</label>
          <Select id="usage-group" style={{ minWidth: 150 }} value={query.groupBy}
            options={(['DAY', 'MODEL', 'AGENT', 'SESSION'] as const).map(group => ({ value: group, label: text(group) }))}
            onChange={value => { reset(); setQuery(previous => ({ ...previous, groupBy: value as UsageGroupBy, page: 0 })); }} />
        </div>
        <Button htmlType="submit" size="small" type="primary">{text('apply')}</Button>
        {button}
      </Flex>
    </form>
    {invalid && <Alert id="usage-range-error" type="warning" title={text('invalidRange')} showIcon style={{ marginBottom: token.marginSM }} />}
    {active?.error && <Alert type="error" showIcon title={text(active.error)} action={<Button size="small" onClick={() => setReload(value => value + 1)}>{text('retry')}</Button>} />}
    {!active && <div role="status" aria-label={text('loading')} style={{ padding: token.paddingLG, textAlign: 'center' }}><Spin /></div>}
    {report && <>
      <Space wrap style={{ marginBottom: token.marginSM }}>
        <Tag color={report.totals.complete ? 'success' : 'warning'}>{text(report.totals.complete ? 'complete' : 'incomplete')}</Tag>
        <HelpTip interactive title={text('tokenHelp')} ariaLabel={text('tokenHelp')} />
        <Typography.Text type="secondary" style={{ overflowWrap: 'anywhere' }}>UTC · [{report.from}, {report.to})</Typography.Text>
      </Space>
      <Row gutter={[16, 16]} style={{ marginBottom: token.marginMD }}>
        <Col xs={24} xl={12}>
          <Card size="small" title={<Space>{text('inputOutputTrend')}<HelpTip interactive title={text('chartHint')} ariaLabel={text('chartHint')} /></Space>}>
            {tokenChart.length ? <Line data={tokenChart} xField="label" yField="value" colorField="series" height={210}
              smooth axis={{ x: { title: false, labelAutoRotate: true }, y: { title: false } }}
              scale={{ color: { range: [token.colorPrimary, token.colorSuccess] } }} style={{ lineWidth: 2 }} /> : <Empty description={text('empty')} />}
          </Card>
        </Col>
        <Col xs={24} xl={12}>
          <Card size="small" title={text('callTrend')}>
            {callChart.length ? <Line data={callChart} xField="label" yField="value" colorField="series" height={210}
              smooth axis={{ x: { title: false, labelAutoRotate: true }, y: { title: false } }}
              scale={{ color: { range: [token.colorPrimary, token.colorWarning] } }} style={{ lineWidth: 2 }} /> : <Empty description={text('empty')} />}
          </Card>
        </Col>
      </Row>
      <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(160px, 1fr))', gap: token.marginXS, marginBottom: token.marginSM }}>
        {(['inputTokens', 'outputTokens', 'calls'] as const).map(key => <Card key={key} size="small">
          <Typography.Text type="secondary">{text(key)}</Typography.Text>
          <div className="usage-kpi" style={{ fontSize: 22, fontWeight: 600, fontVariantNumeric: 'tabular-nums' }}>{key === 'calls' ? number(report.totals.recordedCalls) : totalTokens(report.totals, key)}</div>
        </Card>)}
        <Card size="small">
          <Typography.Text type="secondary">{text('status')}</Typography.Text>
          <div style={{ marginTop: 4 }}><Tag color={report.totals.complete ? 'success' : 'warning'}>{text(report.totals.complete ? 'complete' : 'incomplete')}</Tag></div>
        </Card>
      </div>
      <Table className="ops-table" size="small" rowKey="key" dataSource={report.items} locale={{ emptyText: text('empty') }}
        expandable={{
          expandedRowRender: row => <div className="usage-reconcile-grid">
            {(['recordedCalls', 'unknownCalls', 'unknownUsageCalls', 'pendingCalls', 'notSentCalls'] as const).map(key =>
              <span key={key}>{text(key)}: <strong className="oc-num">{number(row.usage[key])}</strong></span>)}
          </div>,
        }}
        columns={[
          { ...column('key'), dataIndex: 'key', width: 220, render: (value: string) => <span style={{ overflowWrap: 'anywhere' }}>{value}</span> },
          ...(['inputTokens', 'outputTokens', 'calls'] as const).map(key => ({
            ...column(key), align: 'right' as const,
            render: (_: unknown, row: UsageReport['items'][number]) => key === 'inputTokens' || key === 'outputTokens' ? totalTokens(row.usage, key) : number(key === 'calls' ? row.usage.recordedCalls : row.usage[key]),
          })),
          { ...column('status'), width: 150, render: (_: unknown, row: UsageReport['items'][number]) => <Tag color={row.usage.complete ? 'success' : 'warning'}>{text(row.usage.complete ? 'complete' : 'incomplete')}</Tag> },
        ]}
        scroll={{ x: 840 }} pagination={{ current: query.page + 1, pageSize: query.size, total: report.totalGroups, showSizeChanger: true, pageSizeOptions: [10, 20, 50, 100],
          onChange: (page, size) => setQuery(previous => ({ ...previous, page: size === previous.size ? page - 1 : 0, size })) }} />
    </>}
  </main>;
}

export default function UsageSettings() {
  const epoch = useSyncExternalStore(subscribeSessionEpoch, getSessionEpoch, getSessionEpoch);
  return <UsageContent key={epoch} epoch={epoch} />;
}
