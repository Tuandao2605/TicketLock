import React, { useState } from 'react';
import { getCsrf, readJson } from '../../shared/api/api';

export default function Registration() {
  const [email, setEmail] = useState('');
  const [password, setPassword] = useState('');
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState('');
  const [success, setSuccess] = useState(false);

  async function submit(event: React.FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (busy) return;
    setBusy(true);
    setMessage('');
    setSuccess(false);
    try {
      if (new TextEncoder().encode(password).length > 72) {
        throw new Error('Mật khẩu tối đa 72 ký tự.');
      }
      const csrf = await getCsrf();
      const response = await fetch('/api/auth/register', {
        method: 'POST',
        credentials: 'same-origin',
        headers: { 'Content-Type': 'application/json', [csrf.headerName]: csrf.token },
        body: JSON.stringify({ email, password }),
      });
      const data = await readJson(response);
      if (!response.ok) throw new Error(data.message || 'Đăng ký không thành công. Vui lòng thử lại.');
      setMessage(data.message);
      setSuccess(true);
      setPassword('');
    } catch (error) {
      setMessage(error instanceof TypeError ? 'Không thể kết nối đến máy chủ. Vui lòng thử lại sau.' : error.message);
    } finally {
      setBusy(false);
    }
  }

  return (
    <main>
      <p className="brand">ORBIT TICKETS</p>
      <h1>Tạo tài khoản</h1>
      <p>Tạo tài khoản để sẵn sàng khám phá các sự kiện giữa những vì sao.</p>
      <form onSubmit={submit}>
        <label htmlFor="email">Email</label>
        <input id="email" type="email" autoComplete="email" required maxLength={254}
          value={email} onChange={(event) => setEmail(event.target.value)} />
        <label htmlFor="password">Mật khẩu</label>
        <input id="password" type="password" autoComplete="new-password" required minLength={8} maxLength={72}
          value={password} onChange={(event) => setPassword(event.target.value)} />
        <small>Độ dài từ 8 đến 72 ký tự.</small>
        <button disabled={busy}>{busy ? 'Đang đăng ký…' : 'Đăng ký'}</button>
      </form>
      {message && <p role={success ? 'status' : 'alert'} className={success ? 'success' : 'error'}>{message}</p>}
      <p>Đã có tài khoản? <a href="/login">Đăng nhập</a></p>
    </main>
  );
}

