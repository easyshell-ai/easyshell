import { useState, type Key, type ReactNode } from 'react';
import { Empty, Pagination, Spin } from 'antd';
import './ai-ops.css';

export const opsListPageSize = 12;

export default function OpsCompactList<T>({ items, loading, empty, itemKey, renderItem, page, onPageChange }: {
  items: T[];
  loading: boolean;
  empty: ReactNode;
  itemKey: (item: T) => Key;
  renderItem: (item: T) => ReactNode;
  page?: number;
  onPageChange?: (page: number) => void;
}) {
  const [localPage, setLocalPage] = useState(1);
  const current = Math.min(page ?? localPage, Math.max(1, Math.ceil(items.length / opsListPageSize)));
  const start = (current - 1) * opsListPageSize;
  return <Spin spinning={loading}>
    {items.length ? <>
      <ul className="ops-record-list">
        {items.slice(start, start + opsListPageSize).map(item => <li key={itemKey(item)}>{renderItem(item)}</li>)}
      </ul>
      {items.length > opsListPageSize && <Pagination className="ops-record-pagination" simple
        current={current} pageSize={opsListPageSize} total={items.length} onChange={next => (onPageChange ?? setLocalPage)(next)} />}
    </> : !loading && <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={empty} />}
  </Spin>;
}
