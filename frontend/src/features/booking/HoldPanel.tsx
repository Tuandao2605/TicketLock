import React from 'react';
import type { Seat, Session } from '../../shared/types';
import { countdownText, formatMoney, remainingTime } from './bookingApi.js';
import { useHold } from './useHold';

const MAX_RETRY_AGE = 23 * 60 * 60 * 1000;
function retrySafe(createdAt: number | undefined, now: number) {
  return typeof createdAt === 'number' && Number.isFinite(createdAt) && now >= createdAt && now - createdAt < MAX_RETRY_AGE;
}

export default function HoldPanel(props: { session?: Session; showId: string | null; selected: string[]; selectedSeats: Seat[]; onHoldCreated: () => void; onRefreshSeats: () => void }) {
  const { session, showId, selected } = props;
  const { userId, customer, intent, reservation, booking, offset, busy, message, now, initializedFor, tabReady, tabError,
    perform, lookup, sendHold, sendBooking, startHold, createBooking, cancel, reset, updateReservation, refreshStatus } = useHold(props);
  if (session?.status === 'loading' || session?.status === 'offline') return <p>Đang kiểm tra phiên đăng nhập trước khi giữ ghế.</p>;
  if (!userId) return <p><a href="/login">Đăng nhập</a> để giữ ghế.</p>;
  if (!customer) return <p>Chức năng giữ ghế dành cho tài khoản khách hàng.</p>;
  if (tabError) return <p role="alert">Trình duyệt chưa hỗ trợ giữ ghế độc lập giữa các tab. Vui lòng dùng trình duyệt mới hơn qua HTTPS hoặc localhost.</p>;
  if (initializedFor !== userId || !tabReady) return <p>Đang khôi phục thông tin giữ ghế…</p>;
  const seconds = reservation?.status === 'HELD' ? remainingTime(reservation.expiresAt, offset, now) : null;
  const active = reservation?.status === 'HELD' && seconds !== 0;
  const pendingHold = intent && !intent.reservationId && !intent.holdFailed;
  const pendingBooking = intent?.bookingKey && !intent.bookingId && !intent.bookingFailed;
  const waiting = (intent?.retryAfterAt ?? 0) > now;
  const holdRetrySafe = retrySafe(intent?.holdCreatedAt, now);
  const bookingRetrySafe = retrySafe(intent?.bookingCreatedAt, now);
  const priceChanged = reservation?.seats.some(seat => {
    const quoted = intent?.quotedPrices?.[seat.showSeatId];
    return quoted && (quoted.amount !== seat.price.amount || quoted.currency !== seat.price.currency);
  });
  return <section className="hold-panel" aria-label="Giữ ghế">
    {!intent && <button type="button" disabled={busy || !showId || !selected.length} onClick={() => perform(startHold)}>Giữ ghế đã chọn</button>}
    {pendingHold && <><p>Đang chờ xác nhận yêu cầu giữ ghế. Không tạo yêu cầu mới khi chưa rõ kết quả.</p><div className="hold-actions"><button type="button" disabled={busy || waiting} onClick={() => perform(() => lookup('hold', intent))}>Kiểm tra kết quả</button><button type="button" disabled={busy || waiting || !holdRetrySafe} onClick={() => perform(() => sendHold(intent))}>Thử lại cùng yêu cầu</button></div>{!holdRetrySafe && <p>Đã quá thời gian an toàn để gửi lại. Hãy tra cứu kết quả và đối chiếu booking trước khi thực hiện yêu cầu mới.</p>}</>}
    {intent?.holdFailed && <><p>Yêu cầu giữ ghế không thành công. Hãy cập nhật sơ đồ và chọn lại.</p><button type="button" onClick={reset}>Chọn lại ghế</button></>}
    {intent?.reservationId && !reservation && <div><p>Chưa thể tải thông tin giữ ghế.</p><button type="button" disabled={busy} onClick={() => perform(() => updateReservation(intent.reservationId!))}>Thử tải lại giữ ghế</button></div>}
    {reservation && intent && <><h3>Thông tin giữ ghế</h3><p>Trạng thái: {reservation.status === 'HELD' && seconds === 0 ? 'Đã đến thời hạn giữ, cần kiểm tra lại' : ({ HELD: 'Đang giữ', CANCELLED: 'Đã hủy', EXPIRED: 'Đã hết hạn', CONFIRMED: 'Đã xác nhận' }[reservation.status] || reservation.status)}</p>
      {reservation.status === 'HELD' && <p>Thời gian còn lại {offset === null ? '(ước tính theo đồng hồ thiết bị)' : '(ước tính)'}: <strong>{countdownText(seconds)}</strong></p>}
      <p>Hạn giữ theo server: {new Date(reservation.expiresAt).toLocaleString('vi-VN')}</p>
      <ul>{reservation.seats.map(seat => <li key={seat.showSeatId}>Ghế {intent.labels?.[seat.showSeatId] || seat.showSeatId}: {formatMoney(seat.price)}</li>)}</ul>
      <p><strong>Giá thực tế: {formatMoney(reservation.total)}</strong></p>{priceChanged && <p role="alert">Giá đã thay đổi so với lúc chọn ghế. Vui lòng xem lại giá thực tế trước khi tạo booking; bạn có thể hủy giữ ghế nếu không đồng ý.</p>}<p>Giá trên là giá server xác nhận khi giữ ghế. Booking chưa phải thanh toán hay vé.</p>
      <div className="hold-actions"><button type="button" disabled={busy} onClick={() => perform(refreshStatus)}>Cập nhật trạng thái</button>
      {active && !intent.bookingId && !pendingBooking && !intent.bookingFailed && <button type="button" disabled={busy} onClick={() => perform(createBooking)}>Tạo booking</button>}
      {reservation.status === 'HELD' && !pendingBooking && <button type="button" disabled={busy} onClick={() => perform(cancel)}>Hủy giữ ghế</button>}
      {(reservation.status !== 'HELD' && !pendingBooking) && <button type="button" disabled={busy} onClick={reset}>Chọn ghế khác</button>}</div>
    </>}
    {pendingBooking && <><p>Đang chờ xác nhận booking. Không tạo yêu cầu mới khi chưa rõ kết quả.</p><div className="hold-actions"><button type="button" disabled={busy || waiting} onClick={() => perform(() => lookup('booking', intent))}>Kiểm tra booking</button><button type="button" disabled={busy || waiting || !bookingRetrySafe} onClick={() => perform(() => sendBooking(intent))}>Thử lại tạo booking</button></div>{!bookingRetrySafe && <p>Đã quá thời gian an toàn để gửi lại. Hãy tra cứu kết quả và đối chiếu booking trước khi thực hiện yêu cầu mới.</p>}</>}
    {intent?.bookingFailed && <p>Không thể tạo booking từ yêu cầu này. <a href="/bookings">Xem booking của bạn</a> hoặc kiểm tra trạng thái giữ ghế.</p>}
    {booking && <p>Booking: {reservation?.status === 'CANCELLED' ? 'Đã hủy' : reservation?.status === 'EXPIRED' ? 'Hết hạn' : reservation?.status === 'HELD' && seconds === 0 ? 'Đã đến hạn, cần kiểm tra lại' : ({ PENDING: 'Chưa thanh toán', EXPIRED: 'Hết hạn', CANCELLED: 'Đã hủy' } as Record<string, string>)[booking.status] || booking.status}. <a href="/bookings">Xem booking</a></p>}
    {message && <p role="status">{message}</p>}
  </section>;
}
