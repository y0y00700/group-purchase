import { useQuery } from '@tanstack/react-query';
import { useEffect, useState, useSyncExternalStore } from 'react';
import { ApiProblem } from '../api/problem';
import { getPaymentAttempt, type PaymentAttempt } from './paymentApi';

const interval = 2_000;
const limit = 60_000;

function subscribeVisibility(callback: () => void) {
  document.addEventListener('visibilitychange', callback);
  return () => document.removeEventListener('visibilitychange', callback);
}

function tabIsVisible() {
  return document.visibilityState === 'visible';
}

export function paymentAttemptIsFinal(attempt: PaymentAttempt) {
  return attempt.progress === 'APPLIED'
    && attempt.refundProgress !== 'REQUESTED' && attempt.refundProgress !== 'CHECKING_RESULT';
}

export function usePaymentAttempt(id: string) {
  const visible = useSyncExternalStore(subscribeVisibility, tabIsVisible);
  const [expired, setExpired] = useState(false);

  useEffect(() => {
    const timer = window.setTimeout(() => setExpired(true), limit);
    return () => window.clearTimeout(timer);
  }, []);

  const query = useQuery({
    queryKey: ['private', 'payment-attempts', id],
    queryFn: ({ signal }) => getPaymentAttempt(id, signal),
    staleTime: 0,
    gcTime: 0,
    enabled: ({ state }) => visible && !expired && !(state.data && paymentAttemptIsFinal(state.data))
      && !(state.error instanceof ApiProblem && state.error.status >= 400 && state.error.status < 500),
    refetchInterval: interval,
    refetchOnWindowFocus: false,
    refetchOnReconnect: false,
  });

  return { query, expired };
}
