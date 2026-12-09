export const assetIconGroups = [
  { id: 'compute', icons: ['server', 'vm', 'bare-metal', 'cloud', 'container', 'windows', 'apple'] },
  { id: 'infrastructure', icons: ['database', 'network', 'region', 'edge', 'storage', 'gateway', 'firewall', 'backup'] },
  { id: 'workload', icons: ['application', 'web', 'api', 'cache', 'queue', 'worker', 'monitoring', 'terminal', 'development', 'security'] },
] as const;

export const assetColors = ['slate', 'blue', 'teal', 'amber', 'violet', 'rose'] as const;

export type AssetIcon = typeof assetIconGroups[number]['icons'][number];
export type AssetColor = typeof assetColors[number];
export type AssetKind = 'host' | 'cluster' | 'ruleCluster';
export type AssetTarget =
  | { kind: 'agents'; id: string }
  | { kind: 'credentials' | 'clusters'; id: number };

export interface AssetAppearance {
  icon: AssetIcon | null;
  color: AssetColor | null;
}

export const defaultAssetAppearance: AssetAppearance = { icon: null, color: null };
const assetIcons = assetIconGroups.flatMap<AssetIcon>(group => group.icons);

export function normalizeAssetAppearance(value: unknown): AssetAppearance {
  if (!value || typeof value !== 'object') return defaultAssetAppearance;
  const { icon, color } = value as Partial<AssetAppearance>;
  return {
    icon: assetIcons.find(choice => choice === icon) ?? null,
    color: assetColors.find(choice => choice === color) ?? null,
  };
}
