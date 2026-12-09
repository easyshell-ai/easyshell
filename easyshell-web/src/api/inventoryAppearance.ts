import request from './request';
import type { ApiResponse } from '../types';
import type { AssetAppearance, AssetTarget } from '../types/inventoryAppearance';

export interface HostAppearances {
  agents: Record<string, AssetAppearance>;
  credentials: Record<string, AssetAppearance>;
}

export interface AssetAppearanceView {
  appearance: AssetAppearance;
  generation: number | null;
}

const base = '/v1/inventory-appearance';
const url = (target: AssetTarget) => `${base}/${target.kind}/${encodeURIComponent(target.id)}`;

export function getHostAppearances(signal?: AbortSignal): Promise<ApiResponse<HostAppearances>> {
  return request.get(`${base}/hosts`, { signal });
}

export function getAssetAppearance(target: AssetTarget, signal?: AbortSignal): Promise<ApiResponse<AssetAppearanceView>> {
  return request.get(url(target), { signal });
}

export function updateAssetAppearance(
  target: AssetTarget, appearance: AssetAppearance, generation: number | null,
): Promise<ApiResponse<AssetAppearance>> {
  return request.put(url(target), appearance, { params: target.kind === 'agents' ? { generation } : undefined });
}
