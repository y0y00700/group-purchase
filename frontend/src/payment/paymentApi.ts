import { api } from '../auth/session';
import type { Participation } from '../participation/participationApi';

export type PaymentAttempt = {
  participationId: string;
  amount: number;
  acceptedAt: string;
  approvedAt: string | null;
  progress: 'IN_PROGRESS' | 'CHECKING_RESULT' | 'APPLIED';
  result: 'UNKNOWN' | 'APPROVED' | 'DECLINED' | 'STOPPED_BEFORE_APPROVAL' | null;
  reservation: 'HELD' | 'CONVERTED' | 'RELEASED';
  refundProgress: 'REQUESTED' | 'CHECKING_RESULT' | 'REFUNDED' | null;
  status: Participation['status'];
};

export function requestPayment(id: string, idempotencyKey: string) {
  return api.request<{ paymentAttemptId: string }>(`/api/participations/${encodeURIComponent(id)}/payment-attempts`, {
    method: 'POST', idempotencyKey,
  });
}

export function getPaymentAttempt(id: string, signal: AbortSignal) {
  return api.request<PaymentAttempt>(`/api/payment-attempts/mine/${encodeURIComponent(id)}`, { signal });
}
