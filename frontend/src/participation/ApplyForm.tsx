import { useMutation, useQueryClient } from '@tanstack/react-query';
import { useRef, useState, type FormEvent } from 'react';
import { Link, useNavigate } from 'react-router';
import { createIdempotencyKeys } from '../api/idempotency';
import { RequestError } from '../status';
import { applyForPurchase, participationKey } from './participationApi';

export function ApplyForm({ purchaseId, recruitmentOpen }: { purchaseId: string; recruitmentOpen: boolean }) {
  const [quantity, setQuantity] = useState('1');
  const [keys] = useState(createIdempotencyKeys);
  const submitting = useRef(false);
  const cache = useQueryClient();
  const navigate = useNavigate();
  const apply = useMutation({
    mutationFn: ({ count, key }: { count: number; key: string }) => applyForPurchase(purchaseId, count, key),
    onSuccess: (_, { key }) => {
      keys.complete(key);
      void cache.invalidateQueries({ queryKey: participationKey });
      void cache.invalidateQueries({ queryKey: ['public', 'group-purchases'] });
    },
    onSettled: () => { submitting.current = false; },
  });

  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const count = Number(quantity);
    if (submitting.current || !recruitmentOpen || !Number.isInteger(count) || count < 1 || count > 1_000_000) return;
    submitting.current = true;
    apply.mutate({ count, key: keys.keyFor(String(count)) }, {
      onSuccess: ({ id }) => { void navigate(`/me/participations/${id}`); },
    });
  }

  if (!recruitmentOpen && !apply.isError) return null;
  return <section className="panel detail">
    <h2>공동구매 참여</h2>
    {recruitmentOpen && <form className="purchase-form" onSubmit={submit}>
      <label htmlFor="participation-quantity">참여 수량</label>
      <input id="participation-quantity" type="number" min="1" max="1000000" step="1" required
        value={quantity} onChange={(event) => setQuantity(event.target.value)} disabled={apply.isPending} />
      <button className="button primary" disabled={apply.isPending}>
        {apply.isPending ? '참여 요청 중…' : '참여 신청'}
      </button>
    </form>}
    {apply.isError && <RequestError error={apply.error} />}
    {apply.isError && <Link to="/me/participations">내 참여에서 확인</Link>}
  </section>;
}
