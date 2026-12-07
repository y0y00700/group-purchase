import { useMutation, useQueryClient } from '@tanstack/react-query';
import { useRef, useState, type FormEvent } from 'react';
import { Link, useNavigate } from 'react-router';
import { createIdempotencyKeys } from '../api/idempotency';
import { RequestError } from '../status';
import {
  registerPurchase, revisePurchase, sellerPurchasesKey, sellerPurchasesPath,
  type SellerPurchase, type SellingTerms,
} from './sellerApi';

function deadlineInput(instant: string | null | undefined) {
  if (!instant) return '';
  const kst = new Date(new Date(instant).getTime() + 9 * 60 * 60 * 1_000);
  return kst.toISOString().slice(0, -1);
}

function readTerms(form: HTMLFormElement): SellingTerms {
  const values = new FormData(form);
  const text = (name: string) => String(values.get(name) ?? '').trim() || null;
  const number = (name: string) => {
    const value = text(name);
    return value === null ? null : Number(value);
  };
  const localDeadline = text('finalDeadline');
  const deadlineWithSeconds = localDeadline?.length === 16 ? localDeadline + ':00' : localDeadline;
  return {
    productName: text('productName'),
    productDescription: text('productDescription'),
    unitPrice: number('unitPrice'),
    baseQuantity: number('baseQuantity'),
    finalDeadline: deadlineWithSeconds ? deadlineWithSeconds + '+09:00' : null,
  };
}

export function SellerPurchaseForm({ initialPurchase }: { initialPurchase?: SellerPurchase }) {
  // Keep the field values and the draft version from the same read, even after a background refetch.
  const [purchase] = useState(initialPurchase);
  const [keys] = useState(createIdempotencyKeys);
  const submitting = useRef(false);
  const navigate = useNavigate();
  const cache = useQueryClient();
  const save = useMutation({
    mutationFn: ({ terms, key }: { terms: SellingTerms; key: string }) => purchase
      ? revisePurchase(purchase.id, terms, purchase.draftVersion, key)
      : registerPurchase(terms, key),
    onSuccess: (_, { key }) => {
      keys.complete(key);
      return cache.invalidateQueries({ queryKey: sellerPurchasesKey });
    },
    onSettled: () => { submitting.current = false; },
  });

  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (submitting.current) return;
    const terms = readTerms(event.currentTarget);
    submitting.current = true;
    save.mutate({ terms, key: keys.keyFor(JSON.stringify(terms)) }, {
      onSuccess: ({ id }) => { void navigate(`${sellerPurchasesPath}/${id}`, { replace: true }); },
    });
  }

  return <section className="panel detail">
    <h1>{purchase ? '상품 초안 수정' : '공동구매 등록'}</h1>
    <p>비워 둔 항목은 게시 전에 채울 수 있습니다.</p>
    <form className="seller-form" onSubmit={submit} aria-label="상품 초안">
      <fieldset disabled={save.isPending}>
        <label htmlFor="product-name">상품명</label>
        <input id="product-name" name="productName" maxLength={100} defaultValue={purchase?.productName ?? ''} />
        <label htmlFor="product-description">상품 설명</label>
        <textarea id="product-description" name="productDescription" rows={4} maxLength={2000}
          defaultValue={purchase?.productDescription ?? ''} />
        <label htmlFor="unit-price">개당 가격 (원)</label>
        <input id="unit-price" name="unitPrice" type="number" min="1" max="1000000000" step="1"
          defaultValue={purchase?.unitPrice ?? ''} />
        <label htmlFor="base-quantity">기준 수량 (개)</label>
        <input id="base-quantity" name="baseQuantity" type="number" min="10" max="1000000" step="1"
          defaultValue={purchase?.baseQuantity ?? ''} />
        <label htmlFor="final-deadline">최종 마감 (KST)</label>
        <input id="final-deadline" name="finalDeadline" type="datetime-local" step="0.001"
          defaultValue={deadlineInput(purchase?.finalDeadline)} />
        <div className="actions">
          <button className="button primary" type="submit">{save.isPending ? '저장 중…' : '초안 저장'}</button>
          <Link to={purchase ? `${sellerPurchasesPath}/${purchase.id}` : sellerPurchasesPath}>돌아가기</Link>
        </div>
      </fieldset>
    </form>
    {save.isError && <RequestError error={save.error} />}
  </section>;
}
