import { useInfiniteQuery, useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useRef, useState } from 'react';
import { Link, useParams } from 'react-router';
import { createIdempotencyKeys } from '../api/idempotency';
import { deadline, purchaseStatus, quantity, won } from '../purchase/publicApi';
import { RequestError } from '../status';
import {
  getSellerPurchase, listSellerPurchases, publishPurchase, sellerPurchasesKey, sellerPurchasesPath,
  type SellerPurchase,
} from './sellerApi';
import { SellerPurchaseForm } from './SellerPurchaseForm';

export function SellerPurchaseListPage() {
  const purchases = useInfiniteQuery({
    queryKey: sellerPurchasesKey,
    initialPageParam: null as string | null,
    queryFn: ({ pageParam, signal }) => listSellerPurchases(pageParam, signal),
    getNextPageParam: (page) => page.nextCursor,
  });
  const items = purchases.data?.pages.flatMap((page) => page.items);

  return <>
    <h1>내 공동구매</h1>
    <Link className="button primary" to={`${sellerPurchasesPath}/new`}>공동구매 등록</Link>
    {purchases.isPending && <p role="status">등록한 공동구매를 불러오고 있습니다.</p>}
    {items?.length === 0 && <p className="panel empty">등록한 공동구매가 없습니다.</p>}
    {items && items.length > 0 && <ul className="purchase-grid">
      {items.map((purchase) => <li className="purchase-card" key={purchase.id}>
        <span className={purchase.recruitmentOpen ? 'status open' : 'status'}>{purchaseStatus(purchase)}</span>
        <h2><Link to={`${sellerPurchasesPath}/${purchase.id}`}>{purchase.productName ?? '제목 없는 초안'}</Link></h2>
        {purchase.unitPrice !== null && <p className="price">{won.format(purchase.unitPrice)}<small> / 개</small></p>}
        <p className="secondary">수정 <KstTime value={purchase.updatedAt} /></p>
      </li>)}
    </ul>}
    {purchases.isError && <RequestError error={purchases.error}
      retry={purchases.isFetchNextPageError ? () => void purchases.fetchNextPage() : () => void purchases.refetch()} />}
    {purchases.hasNextPage && !purchases.isFetchNextPageError &&
      <button className="button" onClick={() => void purchases.fetchNextPage()} disabled={purchases.isFetching}>
        {purchases.isFetchingNextPage ? '불러오는 중…' : '공동구매 더 보기'}
      </button>}
  </>;
}

function KstTime({ value }: { value: string | null }) {
  return value ? <><time dateTime={value}>{deadline.format(new Date(value))}</time> KST</> : '미입력';
}

function useSellerPurchase(id: string, editing = false) {
  return useQuery({
    queryKey: [...sellerPurchasesKey, id],
    queryFn: ({ signal }) => getSellerPurchase(id, signal),
    refetchOnMount: editing ? 'always' : true,
    refetchOnWindowFocus: !editing,
    refetchOnReconnect: !editing,
  });
}

function SellerPurchaseDetail({ purchase }: { purchase: SellerPurchase }) {
  const cache = useQueryClient();
  const [keys] = useState(createIdempotencyKeys);
  const submitting = useRef(false);
  const publish = useMutation({
    mutationFn: ({ version, key }: { version: number; key: string }) => publishPurchase(purchase.id, version, key),
    onSuccess: (_, { key }) => {
      keys.complete(key);
      void cache.invalidateQueries({ queryKey: ['public', 'group-purchases'] });
      return cache.invalidateQueries({ queryKey: sellerPurchasesKey });
    },
    onSettled: () => { submitting.current = false; },
  });

  function submit() {
    if (submitting.current) return;
    submitting.current = true;
    const version = purchase.draftVersion;
    publish.mutate({ version, key: keys.keyFor(String(version)) });
  }

  const isDraft = purchase.status === 'DRAFT';
  const isPublished = !isDraft || publish.isSuccess;
  const target = purchase.initialRecruitmentTarget ?? purchase.projectedInitialRecruitmentTarget;
  return <article className="panel detail">
    <span className={purchase.recruitmentOpen ? 'status open' : 'status'}>{purchaseStatus(purchase)}</span>
    <h1>{purchase.productName ?? '제목 없는 초안'}</h1>
    {purchase.productDescription && <p className="description">{purchase.productDescription}</p>}
    <dl>
      <div><dt>개당 가격</dt><dd>{purchase.unitPrice === null ? '미입력' : won.format(purchase.unitPrice)}</dd></div>
      <div><dt>기준 수량</dt><dd>{purchase.baseQuantity === null ? '미입력' : `${quantity.format(purchase.baseQuantity)}개`}</dd></div>
      <div><dt>{isDraft ? '예상 모집 목표' : '초기 모집 목표'}</dt>
        <dd>{target === null ? '미입력' : `${quantity.format(target)}개`}</dd></div>
      <div><dt>최종 마감</dt><dd><KstTime value={purchase.finalDeadline} /></dd></div>
    </dl>
    {isDraft && !publish.isSuccess && <div className="actions">
      {!publish.isPending && <Link className="button" to={`${sellerPurchasesPath}/${purchase.id}/edit`}>초안 수정</Link>}
      <button className="button primary" onClick={submit} disabled={publish.isPending}>
        {publish.isPending ? '게시 중…' : '공동구매 게시'}
      </button>
    </div>}
    {publish.isSuccess && <p role="status">공동구매를 게시했습니다.</p>}
    {isPublished && <Link className="button" to={`/group-purchases/${purchase.id}`}>공개 상품 보기</Link>}
    {publish.isError && !isPublished && <RequestError error={publish.error} />}
  </article>;
}

export function SellerPurchaseDetailPage() {
  const { id = '' } = useParams();
  const purchase = useSellerPurchase(id);

  return <>
    <Link className="back-link" to={sellerPurchasesPath}>← 내 공동구매</Link>
    {purchase.isPending && <p role="status">공동구매 정보를 불러오고 있습니다.</p>}
    {purchase.isError && <RequestError error={purchase.error} retry={() => void purchase.refetch()} />}
    {purchase.data && <SellerPurchaseDetail key={id} purchase={purchase.data} />}
    {purchase.isSuccess && <button className="button" onClick={() => void purchase.refetch()} disabled={purchase.isFetching}>
      공동구매 상태 새로고침
    </button>}
  </>;
}

export function SellerPurchaseEditPage() {
  const { id = '' } = useParams();
  const purchase = useSellerPurchase(id, true);
  const detail = `${sellerPurchasesPath}/${id}`;

  if (purchase.isError) {
    return <RequestError error={purchase.error} retry={() => void purchase.refetch()} />;
  }
  if (!purchase.data || !purchase.isFetchedAfterMount) {
    return <p role="status">최신 초안을 불러오고 있습니다.</p>;
  }
  if (purchase.data.status !== 'DRAFT') {
    return <section className="panel detail">
      <h1>수정할 수 없는 상품입니다</h1>
      <Link to={detail}>공동구매 상세로 돌아가기</Link>
    </section>;
  }
  return <SellerPurchaseForm key={id} initialPurchase={purchase.data} />;
}
