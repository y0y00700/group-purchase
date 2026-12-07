import { api } from '../auth/session';

const participationLabels = {
  APPLIED: '참여 접수',
  CANCELLED: '참여 취소',
  PAID: '결제 완료',
  CONFIRMED: '공동구매 확정',
  REFUND_PENDING: '환불 대기',
  REFUNDED: '환불 완료',
} as const;

export type Participation = {
  id: string;
  groupPurchaseId: string;
  status: keyof typeof participationLabels;
  quantity: number;
  unitPrice: number;
  amount: number;
  appliedAt: string;
  cancelledAt: string | null;
  approvalDeadline: string | null;
  paymentAllowed: boolean;
  retryAllowed: boolean;
  blockingReason: string | null;
  latestPaymentAttemptId: string | null;
};
type ParticipationPage = { items: Participation[]; nextCursor: string | null };
type ParticipationReceipt = { id: string };

export const participationKey = ['private', 'participations'] as const;

export function participationStatus(status: Participation['status']) {
  return participationLabels[status] ?? status;
}

export function listParticipations(cursor: string | null, signal: AbortSignal) {
  const query = new URLSearchParams({ limit: '12' });
  if (cursor !== null) query.set('cursor', cursor);
  return api.request<ParticipationPage>(`/api/participations/mine?${query}`, { signal });
}

export function getParticipation(id: string, signal: AbortSignal) {
  return api.request<Participation>(`/api/participations/mine/${encodeURIComponent(id)}`, { signal });
}

export function applyForPurchase(id: string, quantity: number, idempotencyKey: string) {
  return api.request<ParticipationReceipt>(`/api/group-purchases/${encodeURIComponent(id)}/participations`, {
    method: 'POST', body: { quantity }, idempotencyKey,
  });
}

export function cancelParticipation(id: string, idempotencyKey: string) {
  return api.request<ParticipationReceipt>(`/api/participations/${encodeURIComponent(id)}/cancel`, {
    method: 'POST', idempotencyKey,
  });
}
