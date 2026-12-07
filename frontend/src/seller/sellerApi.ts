import { api } from '../auth/session';
import type { PurchaseStatus } from '../purchase/publicApi';

export type SellingTerms = {
  productName: string | null;
  productDescription: string | null;
  unitPrice: number | null;
  baseQuantity: number | null;
  finalDeadline: string | null;
};

type SellerPurchaseSummary = Omit<SellingTerms, 'productDescription'> & {
  id: string;
  status: PurchaseStatus;
  recruitmentOpen: boolean;
  initialRecruitmentTarget: number | null;
  updatedAt: string;
};

export type SellerPurchase = SellerPurchaseSummary & {
  productDescription: string | null;
  draftVersion: number;
  projectedInitialRecruitmentTarget: number | null;
};

type SellerPage = { items: SellerPurchaseSummary[]; nextCursor: string | null };
type PurchaseReceipt = { id: string };

export const sellerPurchasesKey = ['private', 'seller', 'group-purchases'] as const;
export const sellerPurchasesPath = '/seller/group-purchases';

export function listSellerPurchases(cursor: string | null, signal: AbortSignal) {
  const query = new URLSearchParams({ limit: '12' });
  if (cursor !== null) query.set('cursor', cursor);
  return api.request<SellerPage>(`/api/group-purchases/mine?${query}`, { signal });
}

export function getSellerPurchase(id: string, signal: AbortSignal) {
  return api.request<SellerPurchase>(`/api/group-purchases/mine/${encodeURIComponent(id)}`, { signal });
}

export function registerPurchase(terms: SellingTerms, idempotencyKey: string) {
  return api.request<PurchaseReceipt>('/api/group-purchases', {
    method: 'POST', body: terms, idempotencyKey,
  });
}

export function revisePurchase(id: string, terms: SellingTerms, draftVersion: number, idempotencyKey: string) {
  return api.request<PurchaseReceipt>(`/api/group-purchases/${encodeURIComponent(id)}`, {
    method: 'PUT', body: { ...terms, draftVersion }, idempotencyKey,
  });
}

export function publishPurchase(id: string, draftVersion: number, idempotencyKey: string) {
  return api.request<PurchaseReceipt>(`/api/group-purchases/${encodeURIComponent(id)}/publish`, {
    method: 'POST', body: { draftVersion }, idempotencyKey,
  });
}
