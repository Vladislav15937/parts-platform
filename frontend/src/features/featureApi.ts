import { request } from '../api/client';
export type FeatureMode = 'ENABLED' | 'DISABLED' | 'PILOT';
export interface FeatureEntry {
  mode: FeatureMode; owner: string; reviewOn: string;
  changedAt: string; changedBy: string | null;
}
export interface FeatureFlag extends FeatureEntry {
  key: string; title: string; pilotCodes: string[];
}
export interface FeatureHistory {
  items: (FeatureEntry & { pilotCodes: string })[]; total: number;
}
export const featureFlags = () => request<FeatureFlag[]>('/api/admin/features');
export const featureHistory = (key: string) =>
  request<FeatureHistory>(`/api/admin/features/${encodeURIComponent(key)}/history`);
export const changeFeature = (flag: FeatureFlag) => request<void>(
  `/api/admin/features/${encodeURIComponent(flag.key)}`, {
    method: 'PUT', body: { mode: flag.mode, owner: flag.owner,
      reviewOn: flag.reviewOn, pilotCodes: flag.pilotCodes },
  });
export const modeTitle = (mode: FeatureMode) => ({
  ENABLED: 'Включена', DISABLED: 'Выключена', PILOT: 'Для своих',
})[mode];
