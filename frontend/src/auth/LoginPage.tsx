import { useId, type FormEvent } from 'react';
import { Link, useNavigate, useSearchParams } from 'react-router';
import { RequestError } from '../status';
import { loginDestination, useLogin } from './session';

export function LoginPage() {
  const [params] = useSearchParams();
  const navigate = useNavigate();
  const login = useLogin();
  const loginId = useId();
  const passwordId = useId();

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (login.isPending) return;
    const form = new FormData(event.currentTarget);
    try {
      await login.mutateAsync({
        loginId: String(form.get('loginId') ?? ''),
        password: String(form.get('password') ?? ''),
      });
      void navigate(loginDestination(params.get('next')), { replace: true });
    } catch {
      // The mutation state renders the server failure next to the form.
    }
  }

  return <section className="panel login">
    <h1>로그인</h1>
    <form onSubmit={submit}>
      <label htmlFor={loginId}>아이디</label>
      <input id={loginId} name="loginId" autoComplete="username" required />
      <label htmlFor={passwordId}>비밀번호</label>
      <input id={passwordId} name="password" type="password" autoComplete="current-password" required />
      <button className="button primary" disabled={login.isPending}>
        {login.isPending ? '로그인 중…' : '로그인'}
      </button>
    </form>
    {login.isError && <RequestError error={login.error} />}
    <Link to="/">공동구매 목록</Link>
  </section>;
}
