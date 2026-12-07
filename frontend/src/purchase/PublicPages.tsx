import { useInfiniteQuery, useQuery } from '@tanstack/react-query';
import { Link, useParams } from 'react-router';
import { useMember } from '../auth/session';
import { ApplyForm } from '../participation/ApplyForm';
import { RequestError } from '../status';
import {
  deadline, getPublicPurchase, getPublicPurchases, purchaseStatus, quantity, won, type PublicPurchase,
} from './publicApi';

function StatusBadge({ purchase }: { purchase: PublicPurchase }) {
  return <span className={purchase.recruitmentOpen ? 'status open' : 'status'}>
    {purchaseStatus(purchase)}
  </span>;
}

function PurchaseCard({ purchase }: { purchase: PublicPurchase }) {
  return <li className="purchase-card">
    <StatusBadge purchase={purchase} />
    <h2><Link to={'/group-purchases/' + purchase.id}>{purchase.productName}</Link></h2>
    <p className="price">{won.format(purchase.unitPrice)}<small> / 개</small></p>
    <p className="secondary">마감 <time dateTime={purchase.finalDeadline}>
      {deadline.format(new Date(purchase.finalDeadline))}
    </time> KST</p>
  </li>;
}

export function PurchaseList() {
  const purchases = useInfiniteQuery({
    queryKey: ['public', 'group-purchases'],
    initialPageParam: null as string | null,
    queryFn: ({ pageParam, signal }) => getPublicPurchases(pageParam, signal),
    getNextPageParam: (page) => page.nextCursor,
  });

  return <>
    <h1>공동구매 목록</h1>
    {purchases.isPending && <p role="status">공동구매 목록을 불러오고 있습니다.</p>}
    {purchases.data && purchases.data.pages[0].items.length === 0 &&
      <p className="panel empty">현재 모집 중인 공동구매가 없습니다.</p>}
    {purchases.data && <ul className="purchase-grid">
      {purchases.data.pages.flatMap((page) =>
        page.items.map((purchase) => <PurchaseCard key={purchase.id} purchase={purchase} />))}
    </ul>}
    {purchases.isError && <RequestError error={purchases.error}
      retry={purchases.isFetchNextPageError
        ? () => void purchases.fetchNextPage()
        : () => void purchases.refetch()} />}
    {purchases.hasNextPage && !purchases.isFetchNextPageError &&
      <button className="button" onClick={() => void purchases.fetchNextPage()} disabled={purchases.isFetching}>
        {purchases.isFetchingNextPage ? '불러오는 중…' : '공동구매 더 보기'}
      </button>}
  </>;
}

export function PurchaseDetailPage() {
  const { id = '' } = useParams();
  const member = useMember();
  const result = useQuery({
    queryKey: ['public', 'group-purchases', id],
    queryFn: ({ signal }) => getPublicPurchase(id, signal),
  });

  return <>
    <Link className="back-link" to="/">← 공동구매 목록</Link>
    {result.isPending && <p role="status">공동구매 정보를 불러오고 있습니다.</p>}
    {result.isError && <RequestError error={result.error} retry={() => void result.refetch()} />}
    {result.data && <article className="panel detail">
      <StatusBadge purchase={result.data} />
      <h1>{result.data.productName}</h1>
      <p className="price">{won.format(result.data.unitPrice)}<small> / 개</small></p>
      {result.data.productDescription && <p className="description">{result.data.productDescription}</p>}
      <dl>
        <div><dt>기본 수량</dt><dd>{quantity.format(result.data.baseQuantity)}개</dd></div>
        <div><dt>초기 모집 목표</dt><dd>{quantity.format(result.data.initialRecruitmentTarget)}개</dd></div>
        <div><dt>최종 마감</dt><dd><time dateTime={result.data.finalDeadline}>
          {deadline.format(new Date(result.data.finalDeadline))}
        </time> KST</dd></div>
      </dl>
    </article>}
    {result.data && member.data?.roles.includes('BUYER') && <ApplyForm
      key={`${member.data.memberId}:${id}`} purchaseId={id} recruitmentOpen={result.data.recruitmentOpen} />}
    {result.data?.recruitmentOpen && member.data === null && <Link className="button primary"
      to={'/login?' + new URLSearchParams({ next: `/group-purchases/${encodeURIComponent(id)}` })}>
      로그인하고 참여하기
    </Link>}
  </>;
}
