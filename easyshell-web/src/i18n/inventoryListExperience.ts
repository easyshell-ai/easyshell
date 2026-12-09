const english = {
  apply: 'Apply',
  selectShown: 'Select the {{count}} displayed items',
  minimum: 'Minimum',
  maximum: 'Maximum',
  noData: 'No data',
  notReported: 'Not reported',
  unscheduled: 'Unscheduled',
  invalidRange: 'The start of the range must be no greater than the end.',
  gib: 'GiB',
  onlineMembers: 'Online members',
  averageCpu: 'Average CPU (%)',
  averageMemory: 'Average memory (%)',
  averageDisk: 'Average disk (%)',
  tagsUnavailable: 'Unable to refresh host tags. Tag search and filters may be incomplete or use older data.',
};

const chinese: typeof english = {
  apply: '应用',
  selectShown: '选择已显示的 {{count}} 项',
  minimum: '最小值',
  maximum: '最大值',
  noData: '无数据',
  notReported: '未上报',
  unscheduled: '未计划',
  invalidRange: '范围的起始值不能大于结束值。',
  gib: 'GiB',
  onlineMembers: '在线成员数',
  averageCpu: '平均 CPU（%）',
  averageMemory: '平均内存（%）',
  averageDisk: '平均磁盘（%）',
  tagsUnavailable: '无法更新主机标签。标签搜索和筛选结果可能不完整或使用旧数据。',
};

export const inventoryListExperienceFor = (language?: string) => language?.startsWith('zh') ? chinese : english;
