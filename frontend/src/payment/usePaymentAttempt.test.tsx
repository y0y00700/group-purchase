import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act, renderHook } from '@testing-library/react';
import type { ReactNode } from 'react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { getPaymentAttempt, type PaymentAttempt } from './paymentApi';
import { paymentAttemptIsFinal, usePaymentAttempt } from './usePaymentAttempt';

vi.mock('./paymentApi', () => ({ getPaymentAttempt: vi.fn() }));
const request = vi.mocked(getPaymentAttempt);

const pending: PaymentAttempt = {
  participationId: 'participation', amount: 1200, acceptedAt: '2026-12-07T00:00:00Z',
  approvedAt: null, progress: 'IN_PROGRESS', result: null, reservation: 'HELD',
  refundProgress: null, status: 'APPLIED',
};
const approved: PaymentAttempt = {
  ...pending, progress: 'APPLIED', result: 'APPROVED', reservation: 'CONVERTED', status: 'PAID',
};

beforeEach(() => {
  vi.useFakeTimers();
  vi.spyOn(document, 'visibilityState', 'get').mockReturnValue('visible');
  request.mockReset().mockResolvedValue(pending);
});

afterEach(() => {
  vi.restoreAllMocks();
  vi.useRealTimers();
});

function renderPayment() {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return renderHook(() => usePaymentAttempt('attempt'), {
    wrapper: ({ children }: { children: ReactNode }) =>
      <QueryClientProvider client={client}>{children}</QueryClientProvider>,
  });
}

async function advance(milliseconds: number) {
  await act(async () => { await vi.advanceTimersByTimeAsync(milliseconds); });
}

it('checks every two seconds until a final result is applied', async () => {
  request.mockResolvedValueOnce(pending).mockResolvedValueOnce(approved);
  const { result } = renderPayment();
  await advance(10);
  expect(request).toHaveBeenCalledTimes(1);

  await advance(2_000);
  expect(request).toHaveBeenCalledTimes(2);
  expect(result.current.query.data?.result).toBe('APPROVED');

  await advance(6_000);
  expect(request).toHaveBeenCalledTimes(2);
});

it('pauses in a hidden tab and fetches immediately when the tab becomes visible', async () => {
  const visibility = vi.mocked(Object.getOwnPropertyDescriptor(document, 'visibilityState')!.get!);
  renderPayment();
  await advance(10);
  act(() => {
    visibility.mockReturnValue('hidden');
    document.dispatchEvent(new Event('visibilitychange'));
  });
  await advance(6_000);
  expect(request).toHaveBeenCalledTimes(1);

  act(() => {
    visibility.mockReturnValue('visible');
    document.dispatchEvent(new Event('visibilitychange'));
  });
  await advance(10);
  expect(request).toHaveBeenCalledTimes(2);
});

it('stops automatic polling at 60 seconds and allows a manual check', async () => {
  const { result } = renderPayment();
  await advance(60_001);
  expect(result.current.expired).toBe(true);
  expect(result.current.query.data?.progress).toBe('IN_PROGRESS');
  const count = request.mock.calls.length;

  await advance(6_000);
  expect(request).toHaveBeenCalledTimes(count);
  await act(async () => { await result.current.query.refetch(); });
  expect(request).toHaveBeenCalledTimes(count + 1);
});

it('waits for a pending refund even when the approval result has been applied', () => {
  expect(paymentAttemptIsFinal({ ...approved, refundProgress: 'REQUESTED' })).toBe(false);
  expect(paymentAttemptIsFinal({ ...approved, refundProgress: 'CHECKING_RESULT' })).toBe(false);
  expect(paymentAttemptIsFinal({ ...approved, refundProgress: 'REFUNDED' })).toBe(true);
  expect(paymentAttemptIsFinal({ ...approved, result: 'DECLINED', reservation: 'RELEASED' })).toBe(true);
});
