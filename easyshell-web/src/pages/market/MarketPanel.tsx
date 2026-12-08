import { useEffect, useMemo, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import {
  Alert, Button, Card, Empty, Input, Pagination, Select, Space, Spin, Tag, Tooltip, Typography, theme,
} from 'antd';
import {
  AppstoreOutlined, DownloadOutlined, EditOutlined, ExportOutlined, QuestionCircleOutlined,
  ReloadOutlined, SafetyCertificateOutlined, SearchOutlined, StarOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { getMarketCatalog, type MarketCatalog } from '../../api/market';
import { scriptOSOptions } from '../../utils/scriptOS';
import ScriptOSTags from '../script/ScriptOSTags';
import './market.css';

const OFFICIAL_MARKET = 'https://easyshell.ai/scripts';
const PAGE_SIZE = 24;
const categoryOptions = [
  'monitoring', 'deployment', 'maintenance', 'security', 'backup', 'network',
  'performance', 'cleanup', 'database', 'container', 'cloud', 'other',
];

type CatalogResult =
  | { key: string; catalog: MarketCatalog }
  | { key: string; error: 'load' | 'unsupported-filter' };

export default function MarketPanel() {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const navigate = useNavigate();
  const [result, setResult] = useState<CatalogResult>();
  const [query, setQuery] = useState('');
  const [category, setCategory] = useState<string | undefined>();
  const [os, setOS] = useState<string | undefined>();
  const [page, setPage] = useState(1);
  const [reload, setReload] = useState(0);
  const refresh = () => setReload((value) => value + 1);
  const requestKey = JSON.stringify([query, category, os, page, reload]);
  const loading = result?.key !== requestKey;
  const error = !loading && 'error' in result ? result.error : undefined;
  const catalog = !loading && 'catalog' in result ? result.catalog : undefined;
  const scripts = catalog?.data;

  useEffect(() => {
    const controller = new AbortController();
    const { signal } = controller;
    getMarketCatalog({ page, limit: PAGE_SIZE, q: query.trim() || undefined, category, os, sort: 'downloads' }, signal)
      .then((catalog) => {
        if (signal.aborted) return;
        setResult(os && catalog.appliedOS !== os
          ? { key: requestKey, error: 'unsupported-filter' }
          : { key: requestKey, catalog });
      })
      .catch(() => {
        if (!signal.aborted) setResult({ key: requestKey, error: 'load' });
      });
    return () => controller.abort();
  }, [category, os, page, query, requestKey]);

  const cards = useMemo(() => scripts?.map((script) => (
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
        <ScriptOSTags values={script.supportedOS} />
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
          <Select
            allowClear
            value={os}
            onChange={value => { setPage(1); setOS(value); }}
            placeholder={t('script.allOperatingSystems')}
            aria-label={t('script.operatingSystems')}
            style={{ width: 190 }}
            options={scriptOSOptions}
            showSearch={{ optionFilterProp: 'label' }}
          />
        </div>
        <Space wrap>
          <Tooltip title={t('market.help')} placement="bottomRight">
            <Button type="text" size="small" icon={<QuestionCircleOutlined />} aria-label={t('market.helpLabel')} />
          </Tooltip>
          <Button type="link" href={OFFICIAL_MARKET} target="_blank" rel="noopener noreferrer" icon={<ExportOutlined />}>
            {t('market.viewAll')}
          </Button>
          <Button icon={<ReloadOutlined />} loading={loading} onClick={refresh}>{t('common.refresh')}</Button>
        </Space>
      </div>

      {loading ? (
        <div className="market-loading"><Spin size="large" /></div>
      ) : error ? (
        <Alert
          type="error"
          showIcon
          title={t('market.error')}
          description={t(error === 'unsupported-filter' ? 'market.osFilterUnavailable' : 'market.errorHint')}
          action={error === 'unsupported-filter'
            ? <Button size="small" onClick={() => { setPage(1); setOS(undefined); }}>{t('script.allOperatingSystems')}</Button>
            : <Button size="small" onClick={refresh}>{t('common.retry')}</Button>}
        />
      ) : !catalog || catalog.data.length === 0 ? (
        <Empty
          image={Empty.PRESENTED_IMAGE_SIMPLE}
          description={<Space orientation="vertical" size={4}>
            <strong>{t('market.empty')}</strong>
            <Typography.Text type="secondary">{t(os ? 'market.osEmptyHint' : 'market.emptyHint')}</Typography.Text>
            <Button type="primary" ghost icon={<ExportOutlined />} href={OFFICIAL_MARKET} target="_blank" rel="noopener noreferrer">
              {t('market.viewAll')}
            </Button>
          </Space>}
        />
      ) : (
        <>
          <div className="market-grid">{cards}</div>
          {catalog.pagination.totalPages > 1 && (
            <div className="market-pagination">
              <Typography.Text type="secondary">{t('market.total', { total: catalog.pagination.total })}</Typography.Text>
              <Pagination current={page} pageSize={PAGE_SIZE} total={catalog.pagination.total} showSizeChanger={false} onChange={setPage} />
            </div>
          )}
        </>
      )}
    </div>
  );
}
