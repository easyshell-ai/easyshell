import { useCallback, useEffect, useMemo, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import {
  Alert, Button, Card, Empty, Input, Pagination, Select, Space, Spin, Tag, Tooltip, Typography, theme,
} from 'antd';
import {
  AppstoreOutlined, DownloadOutlined, EditOutlined, ExportOutlined, QuestionCircleOutlined,
  ReloadOutlined, SafetyCertificateOutlined, SearchOutlined, StarOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { getMarketCatalog, type MarketScript } from '../../api/market';
import './market.css';

const OFFICIAL_MARKET = 'https://easyshell.ai/scripts';
const PAGE_SIZE = 24;
const categoryOptions = [
  'monitoring', 'deployment', 'maintenance', 'security', 'backup', 'network',
  'performance', 'cleanup', 'database', 'container', 'cloud', 'other',
];

export default function MarketPanel() {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const navigate = useNavigate();
  const [scripts, setScripts] = useState<MarketScript[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState(false);
  const [query, setQuery] = useState('');
  const [category, setCategory] = useState<string | undefined>();
  const [page, setPage] = useState(1);
  const [total, setTotal] = useState(0);
  const [totalPages, setTotalPages] = useState(0);

  const load = useCallback(() => {
    setLoading(true);
    setError(false);
    getMarketCatalog({ page, limit: PAGE_SIZE, q: query.trim() || undefined, category, sort: 'downloads' })
      .then((catalog) => {
        setScripts(catalog.data);
        setTotal(catalog.pagination.total);
        setTotalPages(catalog.pagination.totalPages);
      })
      .catch(() => {
        setScripts([]);
        setTotal(0);
        setTotalPages(0);
        setError(true);
      })
      .finally(() => setLoading(false));
  }, [category, page, query]);

  useEffect(() => { load(); }, [load]);

  const cards = useMemo(() => scripts.map((script) => (
    <Card key={script.slug} className="market-plugin-card" styles={{ body: { display: 'flex', flexDirection: 'column', gap: 12, height: '100%' } }}>
      <div className="market-plugin-top">
        <span className="market-plugin-icon"><AppstoreOutlined /></span>
        <div className="market-plugin-title">
          <strong title={script.name}>{script.name}</strong>
          <span>{t('market.by', { author: script.authorName || script.authorUsername || 'EasyShell' })}</span>
        </div>
        {script.isOfficial && <Tag color="gold" className="market-plugin-badge">{t('market.official')}</Tag>}
      </div>

      <Typography.Paragraph className="market-plugin-description" ellipsis={{ rows: 3 }}>
        {script.description || t('market.noDescription')}
      </Typography.Paragraph>

      <Space size={[4, 4]} wrap className="market-plugin-tags">
        <Tag>{script.category}</Tag>
        <Tag>{script.scriptType}</Tag>
        {script.securityReview === 'approved' && (
          <Tag color="green" icon={<SafetyCertificateOutlined />}>{t('market.reviewed')}</Tag>
        )}
      </Space>

      <div className="market-plugin-footer">
        <Space size={12} className="market-plugin-stats">
          <span><DownloadOutlined /> {script.downloads ?? 0}</span>
          <span><StarOutlined /> {script.stars ?? 0}</span>
          <span>v{script.version || '1.0.0'}</span>
        </Space>
        <Space size={4} wrap>
          <Tooltip title={t('market.editHint')}>
            <Button
              size="small"
              icon={<EditOutlined />}
              onClick={() => navigate(`/script/new?marketSlug=${encodeURIComponent(script.slug)}`)}
            >
              {t('market.editCopy')}
            </Button>
          </Tooltip>
          <Button
            type="link"
            size="small"
            icon={<ExportOutlined />}
            href={`${OFFICIAL_MARKET}/${encodeURIComponent(script.slug)}`}
            target="_blank"
            rel="noopener noreferrer"
          >
            {t('market.view')}
          </Button>
        </Space>
      </div>
    </Card>
  )), [navigate, scripts, t]);

  return (
    <div className="market-panel" style={{ color: token.colorText }}>
      <div className="market-panel-toolbar">
        <div className="market-filter-bar">
          <Input
            allowClear
            prefix={<SearchOutlined />}
            value={query}
            onChange={event => { setPage(1); setQuery(event.target.value); }}
            placeholder={t('market.search')}
            aria-label={t('market.search')}
            style={{ width: 300, maxWidth: '100%' }}
          />
          <Select
            allowClear
            value={category}
            onChange={value => { setPage(1); setCategory(value); }}
            placeholder={t('market.category')}
            aria-label={t('market.category')}
            style={{ width: 180 }}
            options={categoryOptions.map(value => ({ value, label: value }))}
          />
        </div>
        <Space wrap>
          <Tooltip title={t('market.help')} placement="bottomRight">
            <Button type="text" size="small" icon={<QuestionCircleOutlined />} aria-label={t('market.helpLabel')} />
          </Tooltip>
          <Button type="link" href={OFFICIAL_MARKET} target="_blank" rel="noopener noreferrer" icon={<ExportOutlined />}>
            {t('market.viewAll')}
          </Button>
          <Button icon={<ReloadOutlined />} loading={loading} onClick={load}>{t('common.refresh')}</Button>
        </Space>
      </div>

      {loading && scripts.length === 0 ? (
        <div className="market-loading"><Spin size="large" /></div>
      ) : error ? (
        <Alert
          type="error"
          showIcon
          title={t('market.error')}
          description={t('market.errorHint')}
          action={<Button size="small" onClick={load}>{t('common.retry')}</Button>}
        />
      ) : scripts.length === 0 ? (
        <Empty
          image={Empty.PRESENTED_IMAGE_SIMPLE}
          description={<Space orientation="vertical" size={4}>
            <strong>{t('market.empty')}</strong>
            <Typography.Text type="secondary">{t('market.emptyHint')}</Typography.Text>
            <Button type="primary" ghost icon={<ExportOutlined />} href={OFFICIAL_MARKET} target="_blank" rel="noopener noreferrer">
              {t('market.viewAll')}
            </Button>
          </Space>}
        />
      ) : (
        <>
          <div className="market-grid">{cards}</div>
          {totalPages > 1 && (
            <div className="market-pagination">
              <Typography.Text type="secondary">{t('market.total', { total })}</Typography.Text>
              <Pagination current={page} pageSize={PAGE_SIZE} total={total} showSizeChanger={false} onChange={setPage} />
            </div>
          )}
        </>
      )}
    </div>
  );
}
