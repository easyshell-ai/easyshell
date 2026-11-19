import { useEffect, useState, useSyncExternalStore } from 'react';
import { Alert, Button, Card, Col, Empty, Row, Space, Spin, Table, Tag, Typography, theme } from 'antd';
import { Line } from '@ant-design/charts';
import HelpTip from '../../components/HelpTip';
import { useTranslation } from 'react-i18next';
import { getActualUsage, type UsageGroupBy, type UsageMetrics, type UsageQuery, type UsageReport } from '../../api/usage';
import { getSessionEpoch, subscribeSessionEpoch } from '../../api/request';

// These fallbacks also provide the complete locale payload for the settings integration.
const USAGE_MESSAGES = {
  en: {
    title: 'Usage', description: 'Actual reported model usage for the selected time range.',
    from: 'From (UTC)', to: 'To (UTC)', groupBy: 'Group by', DAY: 'Day (UTC)', MODEL: 'Model', AGENT: 'Agent', SESSION: 'Session',
    last1: 'Last 1 day', last7: 'Last 7 days', last30: 'Last 30 days', apply: 'Apply range', refresh: 'Refresh',
    invalidRange: 'Choose a valid UTC range of up to 31 days. The end time is excluded.',
    loadError: 'Unable to load usage. Retry or narrow the time range.', retry: 'Retry',
    denseRange: 'Too many records. Narrow the time range to load usage.',
    coverage: 'Includes team model records and recorded chat invocations only. Historical and legacy chats are not fully covered; complete refers only to the selected records.',
    firstRecorded: 'First recorded chat (not a coverage guarantee):',
    recordedCalls: 'Recorded entries', calls: 'Confirmed calls', unknownCalls: 'Unconfirmed calls',
    unknownUsageCalls: 'Usage missing', pendingCalls: 'Pending', notSentCalls: 'Not sent (NOT_SENT)',
    inputTokens: 'Input tokens', outputTokens: 'Output tokens', knownInputTokens: 'Known input subtotal', knownOutputTokens: 'Known output subtotal',
    complete: 'Complete', incomplete: 'Incomplete', status: 'Token completeness',
    countHelp: 'Confirmed calls have a provider response. Unconfirmed calls have an uncertain outcome. Usage missing counts terminal records without valid tokens and can overlap those calls. Pending is still running or queued. NOT_SENT confirms no dispatch and contributes no tokens.',
    tokenHelp: 'When completeness is partial, input/output tokens show the reported subtotal (at least this many tokens; records without valid tokens are not counted).',
    inputOutputTrend: 'Reported token trend', callTrend: 'Call trend',
    chartHint: 'Charts follow the current grouping and page. The token chart uses reported subtotals.',
    empty: 'No recorded usage in this range.', loading: 'Loading usage',
  },
  zh: {
    title: '用量', description: '所选时间范围内模型实际报告的用量。',
    from: '开始时间（UTC）', to: '结束时间（UTC）', groupBy: '分组方式', DAY: '按日（UTC）', MODEL: '模型', AGENT: 'Agent', SESSION: '会话',
    last1: '近 1 天', last7: '近 7 天', last30: '近 30 天', apply: '应用时间范围', refresh: '刷新',
    invalidRange: '请选择有效的 UTC 时间范围，最多 31 天，不包含结束时间。',
    loadError: '无法加载用量，请重试或缩小时间范围。', retry: '重试',
    denseRange: '记录过多，请缩小时间范围后重试。',
    coverage: '仅覆盖团队模型记录和已记录的聊天调用，不完整覆盖历史及旧版聊天。“完整”仅指所选记录的用量完整。',
    firstRecorded: '首条聊天记录时间（不保证此后全部覆盖）：',
    recordedCalls: '记录数', calls: '已确认调用', unknownCalls: '未确认调用',
    unknownUsageCalls: '用量缺失', pendingCalls: '待完成', notSentCalls: '未发送（NOT_SENT）',
    inputTokens: '输入 token', outputTokens: '输出 token', knownInputTokens: '已知输入小计', knownOutputTokens: '已知输出小计',
    complete: '完整', incomplete: '不完整', status: 'Token 完整性',
    countHelp: '已确认调用表示收到提供方响应；未确认调用表示调用结果不确定。用量缺失统计没有有效 token 的终态记录，可与调用数重叠。待完成表示排队或运行中；NOT_SENT 表示确认未派发，不计入 token。',
    tokenHelp: '完整性为“不完整”时，输入/输出 token 显示已上报记录的小计（实际至少为这个数量；没有有效 token 的记录不计入）。',
    inputOutputTrend: 'Token 趋势（已上报）', callTrend: '调用趋势',
    chartHint: '图表跟随当前分组与当前页；Token 图使用已上报小计。',
    empty: '该范围内暂无已记录用量。', loading: '正在加载用量',
  },
};

type MessageKey = keyof typeof USAGE_MESSAGES.en;
const DAY_MS = 86_400_000;
function recentRange(days: number): Pick<UsageQuery, 'from' | 'to'> {
  const to = new Date();
  to.setUTCSeconds(0, 0);
  return { from: new Date(to.getTime() - days * DAY_MS).toISOString(), to: to.toISOString() };
}
function draftTime(iso: string) { return iso.slice(0, 16); }

function UsageContent({ epoch }: { epoch: number }) {
  const { t, i18n } = useTranslation();
  const { token } = theme.useToken();
  const language = (i18n.resolvedLanguage || i18n.language || 'en').startsWith('zh') ? 'zh' : 'en';
  const text = (key: MessageKey) => t(`usage.${key}`, { defaultValue: USAGE_MESSAGES[language][key] });
  const [query, setQuery] = useState<UsageQuery>(() => ({ ...recentRange(7), groupBy: 'DAY', page: 0, size: 20 }));
  const [draft, setDraft] = useState(() => ({ from: draftTime(query.from), to: draftTime(query.to) }));
  const [invalid, setInvalid] = useState(false);
  const [reload, setReload] = useState(0);
  const [result, setResult] = useState<{ query: UsageQuery; reload: number; report?: UsageReport; error?: 'loadError' | 'denseRange' } | null>(null);

  useEffect(() => {
    const controller = new AbortController();
    const current = () => !controller.signal.aborted && getSessionEpoch() === epoch;
    getActualUsage(query, controller.signal).then(response => {
      if (!current()) return;
      if (response.code === 200 && response.data) setResult({ query, reload, report: response.data });
      else setResult({ query, reload, error: response.message === 'USAGE_RANGE_TOO_DENSE_NARROW_RANGE' ? 'denseRange' : 'loadError' });
    }).catch(() => { if (current()) setResult({ query, reload, error: 'loadError' }); });
    return () => controller.abort();
  }, [query, reload, epoch]);

  // Hide previous results in the same render that changes the query, before the next effect runs.
  const active = result?.query === query && result.reload === reload ? result : null;
  const report = active?.report;
  const number = (value: number | null) => value === null ? '—' : value.toLocaleString(language === 'zh' ? 'zh-CN' : 'en-US');
  const totalTokens = (usage: UsageMetrics, key: 'inputTokens' | 'outputTokens') => {
    const known = key === 'inputTokens' ? usage.knownInputTokens : usage.knownOutputTokens;
    return usage.complete ? number(known) : `≥ ${number(known)}`;
  };
  const counts = ['recordedCalls', 'calls', 'unknownCalls', 'unknownUsageCalls', 'pendingCalls', 'notSentCalls'] as const;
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
  const controlStyle = { color: token.colorText, background: token.colorBgContainer, border: `1px solid ${token.colorBorder}`, borderRadius: token.borderRadiusSM, padding: '4px 8px', font: 'inherit', maxWidth: '100%' };

  return <main style={{ maxWidth: 1200, margin: '0 auto', color: token.colorText }}>
    <Typography.Title level={3} aria-label={text('title')}>{text('title')}<HelpTip text={text('description')} label={text('description')} /></Typography.Title>
    <Space wrap size="small" style={{ marginBottom: token.marginSM }}>
      {([1, 7, 30] as const).map(days => <Button key={days} size="small" onClick={() => setRecent(days)}>{text(`last${days}`)}</Button>)}
      <Button size="small" onClick={() => setReload(value => value + 1)}>{text('refresh')}</Button>
    </Space>
    <form onSubmit={event => { event.preventDefault(); apply(); }}>
      <Space wrap align="end" style={{ marginBottom: token.marginMD }}>
        {(['from', 'to'] as const).map(key => <label key={key} style={{ display: 'grid', gap: 4 }}>
          {text(key)}<input type="datetime-local" required value={draft[key]} style={controlStyle} onChange={event => setDraft(previous => ({ ...previous, [key]: event.target.value }))} />
        </label>)}
        <Button htmlType="submit" size="small">{text('apply')}</Button>
        <label style={{ display: 'grid', gap: 4 }}>{text('groupBy')}
          <select value={query.groupBy} style={controlStyle} onChange={event => setQuery(previous => ({ ...previous, groupBy: event.target.value as UsageGroupBy, page: 0 }))}>
            {(['DAY', 'MODEL', 'AGENT', 'SESSION'] as const).map(group => <option key={group} value={group}>{text(group)}</option>)}
          </select>
        </label>
      </Space>
    </form>
    {invalid && <Alert type="warning" title={text('invalidRange')} showIcon style={{ marginBottom: token.marginSM }} />}
    {active?.error && <Alert type="error" showIcon title={text(active.error)} action={<Button size="small" onClick={() => setReload(value => value + 1)}>{text('retry')}</Button>} />}
    {!active && <div role="status" aria-label={text('loading')} style={{ padding: token.paddingLG, textAlign: 'center' }}><Spin /></div>}
    {report && <>
      <Space wrap style={{ marginBottom: token.marginSM }}>
        <Tag color={report.totals.complete ? 'success' : 'warning'}>{text(report.totals.complete ? 'complete' : 'incomplete')}</Tag>
        <HelpTip text={text('tokenHelp')} label={text('tokenHelp')} />
        <Typography.Text type="secondary">UTC · [{report.from}, {report.to})</Typography.Text>
      </Space>
      <Row gutter={[16, 16]} style={{ marginBottom: token.marginMD }}>
        <Col xs={24} xl={12}>
          <Card size="small" title={<Space>{text('inputOutputTrend')}<HelpTip text={text('chartHint')} label={text('chartHint')} /></Space>}>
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
      <div style={{ display: 'flex', justifyContent: 'flex-end', marginBottom: 4 }}><HelpTip text={text('countHelp')} label={text('countHelp')} /></div>
      <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(140px, 1fr))', gap: token.marginXS, marginBottom: token.marginSM }}>
        {(['inputTokens', 'outputTokens', ...counts] as const).map(key => <Card key={key} size="small">
          <Typography.Text type="secondary">{text(key)}</Typography.Text>
          <div style={{ fontSize: token.fontSizeLG, fontVariantNumeric: 'tabular-nums' }}>{key === 'inputTokens' || key === 'outputTokens' ? totalTokens(report.totals, key) : number(report.totals[key])}</div>
        </Card>)}
      </div>
      <Table size="small" rowKey="key" dataSource={report.items} scroll={{ x: 1100 }} locale={{ emptyText: text('empty') }}
        columns={[
          { title: text(query.groupBy), dataIndex: 'key', width: 180, render: (value: string) => <span style={{ overflowWrap: 'anywhere' }}>{value}</span> },
          ...(['inputTokens', 'outputTokens', ...counts] as const).map(key => ({
            title: text(key), key, align: 'right' as const,
            render: (_: unknown, row: UsageReport['items'][number]) => key === 'inputTokens' || key === 'outputTokens' ? totalTokens(row.usage, key) : number(row.usage[key]),
          })),
          { title: text('status'), key: 'status', render: (_: unknown, row: UsageReport['items'][number]) => <Tag color={row.usage.complete ? 'success' : 'warning'}>{text(row.usage.complete ? 'complete' : 'incomplete')}</Tag> },
        ]}
        pagination={{ current: query.page + 1, pageSize: query.size, total: report.totalGroups, showSizeChanger: true, pageSizeOptions: [10, 20, 50, 100],
          onChange: (page, size) => setQuery(previous => ({ ...previous, page: size === previous.size ? page - 1 : 0, size })) }} />
    </>}
  </main>;
}

export default function UsageSettings() {
  const epoch = useSyncExternalStore(subscribeSessionEpoch, getSessionEpoch, getSessionEpoch);
  return <UsageContent key={epoch} epoch={epoch} />;
}
