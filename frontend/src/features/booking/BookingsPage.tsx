import React, { useEffect, useState } from 'react';
import { bookingRequest, formatMoney } from './bookingApi.js';
import type { Booking, Page, PageState } from '../../shared/types';
import SiteHeader from '../../shared/components/SiteHeader';
import { useSession } from '../../shared/hooks/useSession';

const statusLabel: Record<string, string> = { PENDING: 'Đang giữ ghế · Chưa thanh toán', CANCELLED: 'Đã hủy', EXPIRED: 'Đã hết hạn' };
function deadline(value: string) {
  const date = new Date(value);
  return Number.isNaN(date.getTime()) ? '—' : new Intl.DateTimeFormat('vi-VN', { dateStyle: 'medium', timeStyle: 'short' }).format(date);
}

export default function BookingsPage() {
  const session = useSession();
  const [page, setPage] = useState(0);
  const [state, setState] = useState<PageState<Page<Booking>>>({ status: 'loading' });
  const [detail, setDetail] = useState<PageState<Booking> | null>(null);
  const [reload, setReload] = useState(0);
  useEffect(() => {
    const abort = new AbortController();
    setState({ status: 'loading' }); setDetail(null);
    bookingRequest(`/api/v1/bookings?page=${page}&size=10`, { signal: abort.signal })
      .then(({ data }) => { if (!abort.signal.aborted) setState({ status: 'ready', data }); })
      .catch(error => { if (!abort.signal.aborted) setState({ status: 'error', error }); });
    return () => abort.abort();
  }, [page, reload]);
  async function open(id: string) {
    setDetail({ status: 'loading' });
    try { const { data } = await bookingRequest(`/api/v1/bookings/${encodeURIComponent(id)}`); setDetail({ status: 'ready', data }); }
    catch (error) { setDetail({ status: 'error', error }); }
  }
  return <div className="dashboard-shell events-shell">
    <SiteHeader current="bookings" session={session} layout="sidebar" />
    <main className="dashboard-main events-main">
      <div className="events-intro"><p className="explorer-kicker">ORBIT TICKETS / BOOKING</p><h1>Booking <em>của bạn</em></h1><p>Booking chưa phải là vé và chưa được thanh toán.</p></div>
      <section className="explorer-panel booking-panel" aria-label="Danh sách booking">
        {state.status === 'loading' && <p role="status">Đang tải booking…</p>}
        {state.status === 'error' && <div role="alert"><p>{state.error?.message}</p>{state.error?.status === 401 ? <a href="/login">Đăng nhập</a> : <button type="button" onClick={() => setReload(n => n + 1)}>Thử lại</button>}</div>}
        {state.status === 'ready' && <>{!state.data.items.length ? <p>Chưa có booking nào. <a href="/events">Khám phá sự kiện</a></p> : <div className="booking-list">{state.data.items.map(item => <article key={item.id} className="booking-card"><div><strong>{statusLabel[item.status] || item.status}</strong><p>Hạn giữ: {deadline(item.expiresAt)}</p><p>Tổng: {formatMoney(item.total)}</p></div><button type="button" onClick={() => open(item.id)}>Xem chi tiết</button></article>)}</div>}
          <div className="explorer-pagination"><button type="button" disabled={page === 0} onClick={() => setPage(p => p - 1)}>Trang trước</button><span>Trang {page + 1}</span><button type="button" disabled={(page + 1) * 10 >= state.data.totalElements} onClick={() => setPage(p => p + 1)}>Trang sau</button></div></>}
      </section>
      {detail && <section className="explorer-panel booking-panel" aria-live="polite"><h2>Chi tiết booking</h2>{detail.status === 'loading' ? <p>Đang tải…</p> : detail.status === 'error' ? <p role="alert">{detail.error?.message}</p> : detail.status === 'ready' ? <><p>Trạng thái: {statusLabel[detail.data.status] || detail.data.status}</p><p>Hạn giữ: {deadline(detail.data.expiresAt)}</p><p>Tổng: {formatMoney(detail.data.total)}</p><p>Mã booking: <span className="booking-id">{detail.data.id}</span></p><p>Mã giữ ghế: <span className="booking-id">{detail.data.reservationId}</span></p></> : null}</section>}
    </main>
  </div>;
}
