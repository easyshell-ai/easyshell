import request from './request';
import type { ApiResponse } from '../types';

export interface MarketScript {
  id: string;
  slug: string;
  name: string;
  description: string | null;
  scriptType: string;
  category: string;
  tags: string[] | null;
  version: string | null;
  downloads: number | null;
  stars: number | null;
  isOfficial: boolean | null;
  securityReview: string | null;
  publishedAt: string | null;
  authorName: string | null;
  authorUsername: string | null;
}

export interface MarketScriptDetail extends MarketScript {
  content: string;
  readme: string | null;
  license: string | null;
  supportedOS: string[] | null;
  supportedArchitectures: string[] | null;
}

export interface MarketCatalog {
  data: MarketScript[];
  pagination: {
    page: number;
    limit: number;
    total: number;
    totalPages: number;
  };
}

export async function getMarketCatalog(params: {
  page?: number;
  limit?: number;
  q?: string;
  category?: string;
  sort?: string;
}): Promise<MarketCatalog> {
  const response = await request.get<unknown, ApiResponse<MarketCatalog>>('/v1/market/scripts', { params });
  if (response.code !== 200 || !response.data) {
    throw new Error(response.message || 'Failed to load script market');
  }
  return response.data;
}

export async function getMarketScript(slug: string): Promise<MarketScriptDetail> {
  const response = await request.get<unknown, ApiResponse<MarketScriptDetail>>(`/v1/market/scripts/${encodeURIComponent(slug)}`);
  if (response.code !== 200 || !response.data) {
    throw new Error(response.message || 'Failed to load marketplace script');
  }
  return response.data;
}
