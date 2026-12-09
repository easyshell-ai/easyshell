const english = {
  optional: 'Appearance (optional)',
  edit: 'Edit appearance',
  save: 'Save appearance',
  saved: 'Appearance saved',
  loadFailed: 'Could not load appearance.',
  saveFailed: 'Could not save appearance.',
  hostChanged: 'This host has changed. Close the editor and open it again from the current record.',
  independent: 'Appearance can be saved without publishing a rule.',
  preview: 'Preview',
  restore: 'Restore defaults',
  icon: 'Icon',
  color: 'Color',
  default: 'Default',
  groups: { compute: 'Compute', infrastructure: 'Infrastructure', workload: 'Workload' },
  icons: {
    server: 'Server', vm: 'Virtual machine', 'bare-metal': 'Bare metal', cloud: 'Cloud', container: 'Container',
    windows: 'Windows', apple: 'Apple', database: 'Database', network: 'Network', region: 'Region', edge: 'Edge',
    storage: 'Storage', gateway: 'Gateway', firewall: 'Firewall', backup: 'Backup', application: 'Application',
    web: 'Web service', api: 'API service', cache: 'Cache', queue: 'Message queue', worker: 'Worker',
    monitoring: 'Monitoring', terminal: 'Terminal', development: 'Development', security: 'Security',
  },
  colors: { slate: 'Slate', blue: 'Blue', teal: 'Teal', amber: 'Amber', violet: 'Violet', rose: 'Rose' },
};

const simplified: typeof english = {
  optional: '外观（可选）',
  edit: '编辑外观',
  save: '保存外观',
  saved: '已保存外观',
  loadFailed: '无法加载外观。',
  saveFailed: '无法保存外观。',
  hostChanged: '主机已变化，请关闭编辑器并从当前记录重新打开。',
  independent: '可以单独保存外观，无需发布规则。',
  preview: '预览',
  restore: '恢复默认',
  icon: '图标',
  color: '颜色',
  default: '默认',
  groups: { compute: '计算', infrastructure: '基础设施', workload: '工作负载' },
  icons: {
    server: '服务器', vm: '虚拟机', 'bare-metal': '裸金属', cloud: '云服务', container: '容器',
    windows: 'Windows', apple: 'Apple', database: '数据库', network: '网络', region: '地域', edge: '边缘',
    storage: '存储', gateway: '网关', firewall: '防火墙', backup: '备份', application: '应用',
    web: 'Web 服务', api: 'API 服务', cache: '缓存', queue: '消息队列', worker: '工作节点',
    monitoring: '监控', terminal: '终端', development: '开发', security: '安全',
  },
  colors: { slate: '岩灰', blue: '蓝色', teal: '青色', amber: '琥珀色', violet: '紫色', rose: '玫红' },
};

const traditional: typeof english = {
  optional: '外觀（選填）',
  edit: '編輯外觀',
  save: '儲存外觀',
  saved: '已儲存外觀',
  loadFailed: '無法載入外觀。',
  saveFailed: '無法儲存外觀。',
  hostChanged: '主機已變更，請關閉編輯器並從目前記錄重新開啟。',
  independent: '可以單獨儲存外觀，無需發布規則。',
  preview: '預覽',
  restore: '恢復預設',
  icon: '圖示',
  color: '色彩',
  default: '預設',
  groups: { compute: '運算', infrastructure: '基礎設施', workload: '工作負載' },
  icons: {
    server: '伺服器', vm: '虛擬機器', 'bare-metal': '裸機', cloud: '雲端服務', container: '容器',
    windows: 'Windows', apple: 'Apple', database: '資料庫', network: '網路', region: '區域', edge: '邊緣',
    storage: '儲存', gateway: '閘道', firewall: '防火牆', backup: '備份', application: '應用程式',
    web: 'Web 服務', api: 'API 服務', cache: '快取', queue: '訊息佇列', worker: '工作節點',
    monitoring: '監控', terminal: '終端機', development: '開發', security: '安全',
  },
  colors: { slate: '岩灰', blue: '藍色', teal: '青色', amber: '琥珀色', violet: '紫色', rose: '玫紅' },
};

export function inventoryAppearanceFor(language: string) {
  if (language === 'zh-CN') return simplified;
  if (language === 'zh-TW') return traditional;
  return english;
}
