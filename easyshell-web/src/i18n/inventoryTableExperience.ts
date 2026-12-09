const english = {
  settings: 'Table settings',
  columns: 'Columns',
  density: 'Row density',
  comfortable: 'Comfortable',
  standard: 'Standard',
  dense: 'Compact',
  columnOrderHint: 'Drag columns or use the arrow buttons to change their order.',
  moveUp: 'Move {{column}} up',
  moveDown: 'Move {{column}} down',
  resize: 'Resize {{column}}',
  reset: 'Restore defaults',
  paginationRange: '{{start}}–{{end}} / {{total}}',
  paginationTotal: '{{total}} total',
  cardsShown: 'Showing {{shown}} / {{total}}',
  cardsAllShown: 'Showing all {{total}}',
  loadMore: 'Load more',
  loadMoreError: 'Could not load more items.',
  retryLoadMore: 'Retry',
};

const simplified: typeof english = {
  settings: '表格设置',
  columns: '显示列',
  density: '行密度',
  comfortable: '宽松',
  standard: '标准',
  dense: '紧凑',
  columnOrderHint: '拖动列或使用箭头按钮调整顺序。',
  moveUp: '上移{{column}}',
  moveDown: '下移{{column}}',
  resize: '调整{{column}}列宽',
  reset: '恢复默认',
  paginationRange: '{{start}}–{{end}} / {{total}}',
  paginationTotal: '共 {{total}} 项',
  cardsShown: '已显示 {{shown}} / {{total}}',
  cardsAllShown: '已显示全部 {{total}} 项',
  loadMore: '加载更多',
  loadMoreError: '无法加载更多项目。',
  retryLoadMore: '重试',
};

const traditional: typeof english = {
  settings: '表格設定',
  columns: '顯示欄',
  density: '資料列密度',
  comfortable: '寬鬆',
  standard: '標準',
  dense: '緊湊',
  columnOrderHint: '拖曳欄位或使用箭頭按鈕調整順序。',
  moveUp: '向上移動{{column}}',
  moveDown: '向下移動{{column}}',
  resize: '調整{{column}}欄寬',
  reset: '恢復預設',
  paginationRange: '{{start}}–{{end}} / {{total}}',
  paginationTotal: '共 {{total}} 項',
  cardsShown: '已顯示 {{shown}} / {{total}}',
  cardsAllShown: '已顯示全部 {{total}} 項',
  loadMore: '載入更多',
  loadMoreError: '無法載入更多項目。',
  retryLoadMore: '重試',
};

export type InventoryTableMessage = keyof typeof english;

export function inventoryTableExperienceFor(language: string) {
  if (language === 'zh-CN') return simplified;
  if (language === 'zh-TW') return traditional;
  return english;
}
