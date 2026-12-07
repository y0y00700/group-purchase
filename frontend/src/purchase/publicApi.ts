import { api } from '../auth/session';

export type PurchaseStatus = 'DRAFT' | 'RECRUITING' | 'PAYMENT_OPEN' | 'CHECKING_RESULTS' | 'CONFIRMED' | 'EXPIRED';

export type PublicPurchase = {
  id: string;
  status: PurchaseStatus;
  productName: string;
  unitPrice: number;
  baseQuantity: number;
  finalDeadline: string;
  initialRecruitmentTarget: number;
  publishedAt: string;
  recruitmentOpen: boolean;
};
type PurchaseDetail = PublicPurchase & { productDescription: string };
type PurchasePage = { items: PublicPurchase[]; nextCursor: string | null };

export function getPublicPurchases(cursor: string | null, signal: AbortSignal) {
  const query = new URLSearchParams({ limit: '12' });
  if (cursor !== null) query.set('cursor', cursor);
  return api.request<PurchasePage>(`/api/group-purchases?${query}`, { signal, clearSessionOn401: false });
}

export function getPublicPurchase(id: string, signal: AbortSignal) {
  return api.request<PurchaseDetail>(`/api/group-purchases/${encodeURIComponent(id)}`, {
    signal, clearSessionOn401: false,
  });
}

const statusLabels: Record<PurchaseStatus, string> = {
  DRAFT: '임시 저장',
  RECRUITING: '모집 종료',
  PAYMENT_OPEN: '결제 진행 중',
  CHECKING_RESULTS: '결과 확인 중',
  CONFIRMED: '공동구매 확정',
  EXPIRED: '공동구매 종료',
};

export function purchaseStatus(purchase: Pick<PublicPurchase, 'status' | 'recruitmentOpen'>) {
  return purchase.recruitmentOpen ? '모집 중' : statusLabels[purchase.status];
}

export const won = new Intl.NumberFormat('ko-KR', { style: 'currency', currency: 'KRW' });
export const quantity = new Intl.NumberFormat('ko-KR');
export const deadline = new Intl.DateTimeFormat('ko-KR', {
  dateStyle: 'medium', timeStyle: 'short', timeZone: 'Asia/Seoul',
});
