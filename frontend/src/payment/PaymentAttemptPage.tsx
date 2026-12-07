import { Link, useParams } from 'react-router';
import { participationStatus } from '../participation/participationApi';
import { deadline, won } from '../purchase/publicApi';
import { RequestError } from '../status';
import type { PaymentAttempt } from './paymentApi';
import { paymentAttemptIsFinal, usePaymentAttempt } from './usePaymentAttempt';

function paymentLabel(attempt: PaymentAttempt) {
  if (attempt.refundProgress === 'REFUNDED') return '환불 완료';
  if (attempt.refundProgress) return '환불 처리 중';
  if (attempt.progress === 'IN_PROGRESS') return '결제 처리 대기';
  if (attempt.progress === 'CHECKING_RESULT') return '결제 결과 확인 중';
  switch (attempt.result) {
    case 'APPROVED': return '결제 승인';
    case 'DECLINED': return '결제 거절';
    case 'STOPPED_BEFORE_APPROVAL': return '결제 중단';
    default: return '결제 결과를 확인할 수 없습니다';
  }
}

function PaymentAttemptDetail({ id }: { id: string }) {
  const { query, expired } = usePaymentAttempt(id);
  const attempt = query.data;
  const pending = attempt && !paymentAttemptIsFinal(attempt);

  return <>
    <Link className="back-link" to={attempt ? `/me/participations/${attempt.participationId}` : '/me/participations'}>
      ← {attempt ? '참여 상세' : '내 참여'}
    </Link>
    <article className="panel detail">
      <h1>결제 결과</h1>
      {query.isPending && <p role="status">결제 정보를 불러오고 있습니다.</p>}
      {query.isError && <RequestError error={query.error} />}
      {attempt && <>
        <p className="status" role="status">{paymentLabel(attempt)}</p>
        <dl>
          <div><dt>결제 금액</dt><dd>{won.format(attempt.amount)}</dd></div>
          <div><dt>참여 상태</dt><dd>{participationStatus(attempt.status)}</dd></div>
          <div><dt>요청 접수</dt><dd><time dateTime={attempt.acceptedAt}>
            {deadline.format(new Date(attempt.acceptedAt))}
          </time> KST</dd></div>
          {attempt.approvedAt && <div><dt>승인 시각</dt><dd><time dateTime={attempt.approvedAt}>
            {deadline.format(new Date(attempt.approvedAt))}
          </time> KST</dd></div>}
        </dl>
      </>}
      {pending && expired && <p role="status">
        서버에서 처리 중입니다. 잠시 후 새로고침하거나 내 참여에서 다시 확인해 주세요.
      </p>}
      {attempt?.progress === 'IN_PROGRESS' && <p className="secondary">
        결제 명령 소비를 끈 로컬 환경에서는 결제가 처리 대기 상태로 남을 수 있습니다.
      </p>}
      <button className="button" onClick={() => void query.refetch()} disabled={query.isFetching}>
        결제 상태 새로고침
      </button>
    </article>
  </>;
}

export function PaymentAttemptPage() {
  const { id = '' } = useParams();
  return <PaymentAttemptDetail key={id} id={id} />;
}
