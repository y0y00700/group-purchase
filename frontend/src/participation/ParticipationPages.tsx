import { useInfiniteQuery, useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useRef, useState } from 'react';
import { Link, useNavigate, useParams } from 'react-router';
import { createIdempotencyKeys } from '../api/idempotency';
import { paymentBlockingMessage } from '../api/problem';
import { requestPayment } from '../payment/paymentApi';
import { deadline, getPublicPurchase, quantity, won } from '../purchase/publicApi';
import { RequestError } from '../status';
import {
  cancelParticipation, getParticipation, listParticipations, participationKey, participationStatus,
  type Participation,
} from './participationApi';

export function ParticipationListPage() {
  const participations = useInfiniteQuery({
    queryKey: participationKey,
    initialPageParam: null as string | null,
    queryFn: ({ pageParam, signal }) => listParticipations(pageParam, signal),
    getNextPageParam: (page) => page.nextCursor,
  });
  const items = participations.data?.pages.flatMap((page) => page.items);

  return <>
    <h1>내 참여</h1>
    {participations.isPending && <p role="status">참여 내역을 불러오고 있습니다.</p>}
    {items?.length === 0 && <p className="panel empty">참여 내역이 없습니다.</p>}
    {items && items.length > 0 && <ul className="purchase-grid">
      {items.map((entry) => <li className="purchase-card" key={entry.id}>
        <span className="status">{participationStatus(entry.status)}</span>
        <h2><Link to={`/me/participations/${entry.id}`}>참여 {entry.id.slice(0, 8)}</Link></h2>
        <p>{quantity.format(entry.quantity)}개 · {won.format(entry.amount)}</p>
        <p className="secondary">
          <time dateTime={entry.appliedAt}>{deadline.format(new Date(entry.appliedAt))}</time> KST
        </p>
        <Link to={`/group-purchases/${entry.groupPurchaseId}`}>공동구매 상품</Link>
      </li>)}
    </ul>}
    {participations.isError && <RequestError error={participations.error}
      retry={participations.isFetchNextPageError
        ? () => void participations.fetchNextPage()
        : () => void participations.refetch()} />}
    {participations.hasNextPage && !participations.isFetchNextPageError &&
      <button className="button" onClick={() => void participations.fetchNextPage()}
        disabled={participations.isFetching}>
        {participations.isFetchingNextPage ? '불러오는 중…' : '참여 내역 더 보기'}
      </button>}
  </>;
}

type Action = 'cancel' | 'pay';

function ParticipationActions({ entry }: { entry: Participation }) {
  const cache = useQueryClient();
  const navigate = useNavigate();
  const submitting = useRef(false);
  const [cancelKeys] = useState(createIdempotencyKeys);
  const [paymentKeys] = useState(createIdempotencyKeys);
  const mutation = useMutation({
    async mutationFn({ action, key }: { action: Action; key: string }) {
      if (action === 'cancel') {
        await cancelParticipation(entry.id, key);
        return null;
      }
      return requestPayment(entry.id, key);
    },
    onSuccess: (_, { action, key }) => {
      (action === 'cancel' ? cancelKeys : paymentKeys).complete(key);
      void cache.invalidateQueries({ queryKey: participationKey });
      void cache.invalidateQueries({ queryKey: ['public', 'group-purchases'] });
    },
    onSettled: () => { submitting.current = false; },
  });

  function submit(action: Action) {
    if (submitting.current) return;
    submitting.current = true;
    const keys = action === 'cancel' ? cancelKeys : paymentKeys;
    mutation.mutate({ action, key: keys.keyFor(entry.id) }, {
      onSuccess: (receipt) => {
        if (receipt) void navigate(`/me/payment-attempts/${receipt.paymentAttemptId}`);
      },
    });
  }

  const cancelled = mutation.isSuccess && mutation.variables.action === 'cancel';
  const canCancel = !cancelled && entry.status === 'APPLIED' && entry.latestPaymentAttemptId === null;
  const blocked = entry.status === 'APPLIED' && !entry.paymentAllowed && entry.blockingReason;
  return <>
    {cancelled && <p role="status">참여를 취소했습니다.</p>}
    {!cancelled && blocked && <p className="secondary">{paymentBlockingMessage(blocked)}</p>}
    <div className="actions">
      {!cancelled && entry.paymentAllowed && <button className="button primary"
        onClick={() => submit('pay')} disabled={mutation.isPending}>
        {entry.retryAllowed ? '결제 다시 요청' : '결제 요청'}
      </button>}
      {canCancel && <button className="button" onClick={() => submit('cancel')} disabled={mutation.isPending}>
        참여 취소
      </button>}
      {entry.latestPaymentAttemptId && <Link className="button" to={`/me/payment-attempts/${entry.latestPaymentAttemptId}`}>
        최근 결제 결과
      </Link>}
    </div>
    {mutation.isPending && <p role="status">요청을 보내고 있습니다.</p>}
    {mutation.isError && <RequestError error={mutation.error} />}
  </>;
}

function ParticipationDetail({ entry }: { entry: Participation }) {
  const product = useQuery({
    queryKey: ['public', 'group-purchases', entry.groupPurchaseId],
    queryFn: ({ signal }) => getPublicPurchase(entry.groupPurchaseId, signal),
  });

  return <>
    <span className="status">{participationStatus(entry.status)}</span>
    <h1>참여 상세</h1>
    <Link to={`/group-purchases/${entry.groupPurchaseId}`}>{product.data?.productName ?? '공동구매 상품'}</Link>
    <dl>
      <div><dt>참여 수량</dt><dd>{quantity.format(entry.quantity)}개</dd></div>
      <div><dt>개당 가격</dt><dd>{won.format(entry.unitPrice)}</dd></div>
      <div><dt>결제 금액</dt><dd>{won.format(entry.amount)}</dd></div>
      <div><dt>참여 일시</dt><dd><time dateTime={entry.appliedAt}>
        {deadline.format(new Date(entry.appliedAt))}
      </time> KST</dd></div>
      {entry.approvalDeadline && <div><dt>승인 마감</dt><dd><time dateTime={entry.approvalDeadline}>
        {deadline.format(new Date(entry.approvalDeadline))}
      </time> KST</dd></div>}
      {entry.cancelledAt && <div><dt>취소 일시</dt><dd><time dateTime={entry.cancelledAt}>
        {deadline.format(new Date(entry.cancelledAt))}
      </time> KST</dd></div>}
    </dl>
    <ParticipationActions key={entry.id} entry={entry} />
  </>;
}

export function ParticipationDetailPage() {
  const { id = '' } = useParams();
  const result = useQuery({
    queryKey: [...participationKey, id],
    queryFn: ({ signal }) => getParticipation(id, signal),
  });

  return <>
    <Link className="back-link" to="/me/participations">← 내 참여</Link>
    {result.isPending && <p role="status">참여 정보를 불러오고 있습니다.</p>}
    {result.isError && <RequestError error={result.error} retry={() => void result.refetch()} />}
    {result.data && <article className="panel detail">
      <ParticipationDetail entry={result.data} />
      {!result.isError && <button className="button" onClick={() => void result.refetch()} disabled={result.isFetching}>
        참여 상태 새로고침
      </button>}
    </article>}
  </>;
}
