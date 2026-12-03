import { useCallback, useEffect, useRef, useState } from 'react';
import type { Booking, HoldIntent, Reservation, Seat, Session } from '../../shared/types';
import { bookingRequest } from './bookingApi.js';

const storageKey = (userId: string) => `ticketlock.hold.v1.${userId}`;
const errorMessage = (error: Error) => error instanceof TypeError ? 'Không thể kết nối. Kết quả chưa rõ; hãy kiểm tra hoặc thử lại cùng yêu cầu.' : error.message;

function load(userId: string): HoldIntent | null {
  try { const saved = sessionStorage.getItem(storageKey(userId)); return saved ? JSON.parse(saved) : null; } catch { return null; }
}
function save(userId: string, value: HoldIntent) {
  // Never send a create request unless its key and payload are recoverable after reload.
  sessionStorage.setItem(storageKey(userId), JSON.stringify(value));
}
function newKey() { return globalThis.crypto.randomUUID(); }
function retryAfterAt(value: string | null | undefined) {
  const seconds = Number(value);
  return Date.now() + (Number.isFinite(seconds) && seconds > 0 ? Math.min(seconds, 3600) : 1) * 1000;
}

export function useHold({ session, showId, selected, selectedSeats, onHoldCreated, onRefreshSeats }: { session?: Session; showId: string | null; selected: string[]; selectedSeats: Seat[]; onHoldCreated: () => void; onRefreshSeats: () => void }) {
  const userId = session?.status === 'signed-in' ? session.user.userId ?? null : null;
  const customer = session?.status === 'signed-in' && session.user.authorities?.includes('ROLE_CUSTOMER');
  const [intent, setIntent] = useState<HoldIntent | null>(null);
  const [reservation, setReservation] = useState<Reservation | null>(null);
  const [booking, setBooking] = useState<Booking | null>(null);
  const [offset, setOffset] = useState<number | null>(null);
  const [busy, setBusy] = useState(false);
  const inFlight = useRef(false);
  const [message, setMessage] = useState('');
  const [now, setNow] = useState(Date.now());
  const [initializedFor, setInitializedFor] = useState<string | null>(null);
  const [tabReady, setTabReady] = useState(false);
  const [tabError, setTabError] = useState(false);

  const persist = useCallback((next: HoldIntent) => { if (!userId) throw new Error('Phiên đăng nhập không hợp lệ.'); save(userId, next); setIntent(next); }, [userId]);
  useEffect(() => {
    setIntent(userId ? load(userId) : null); setReservation(null); setBooking(null); setOffset(null);
    setMessage(''); setInitializedFor(userId);
  }, [userId]);
  // Browsers may clone sessionStorage when a tab is duplicated. A live tab lock
  // distinguishes that copy from a reload and prevents the two tabs sharing an intent.
  useEffect(() => {
    if (!userId) { setTabReady(false); return undefined; }
    const activeUserId = userId;
    let cancelled = false;
    let release: (() => void) | undefined;
    setTabReady(false); setTabError(false);
    if (!navigator.locks?.request) { setTabError(true); return undefined; }
    async function claim() {
      let tabId = sessionStorage.getItem('ticketlock.tab.v1');
      if (!tabId) { tabId = newKey(); sessionStorage.setItem('ticketlock.tab.v1', tabId); }
      const take = (id: string) => navigator.locks.request(`ticketlock.tab.${id}`, { ifAvailable: true }, async lock => {
        if (cancelled) return;
        if (!lock) {
          // Only the cloned tab's storage is cleared; the original tab keeps its hold.
          sessionStorage.removeItem(storageKey(activeUserId));
          sessionStorage.removeItem('ticketlock.tab.v1');
          setIntent(null); setReservation(null); setBooking(null);
          return false;
        }
        setTabReady(true);
        await new Promise<void>(resolve => { release = resolve; if (cancelled) resolve(); });
        return true;
      });
      while (!cancelled) {
        const acquired = await take(tabId);
        if (acquired !== false || cancelled) return;
        tabId = newKey(); sessionStorage.setItem('ticketlock.tab.v1', tabId);
      }
    }
    claim().catch(() => { if (!cancelled) setTabError(true); });
    return () => { cancelled = true; release?.(); };
  }, [userId]);
  useEffect(() => { const timer = setInterval(() => setNow(Date.now()), 1000); return () => clearInterval(timer); }, []);

  const updateReservation = useCallback(async (id: string) => {
    const result = await bookingRequest(`/api/v1/reservations/${encodeURIComponent(id)}`);
    setReservation(result.data); if (result.clockOffset !== null) setOffset(result.clockOffset);
    return result.data;
  }, []);
  const lookup = useCallback(async (type: 'hold' | 'booking', current: HoldIntent) => {
    const key = type === 'hold' ? current.holdKey : current.bookingKey;
    const path = type === 'hold' ? '/api/v1/reservation-requests' : '/api/v1/booking-requests';
    const result = await bookingRequest(path, { key });
    if (result.status === 202) { persist({ ...current, retryAfterAt: retryAfterAt(result.retryAfter) }); setMessage('Yêu cầu đang được xử lý. Hãy kiểm tra lại sau.'); return; }
    if (result.data.status === 'FAILED') {
      if (type === 'hold') { persist({ ...current, holdFailed: true }); onRefreshSeats(); }
      else persist({ ...current, bookingFailed: true });
      setMessage(result.data.error?.message || 'Yêu cầu không thành công.'); return;
    }
    if (type === 'hold') {
      const next = { ...current, reservationId: result.data.reservation.id };
      persist(next); await updateReservation(next.reservationId); onHoldCreated();
      setMessage('Đã giữ ghế. Vui lòng kiểm tra giá thực tế trước khi tạo booking.');
    } else {
      const next = { ...current, bookingId: result.data.booking.id };
      persist(next);
      const detail = await bookingRequest(`/api/v1/bookings/${encodeURIComponent(next.bookingId)}`);
      setBooking(detail.data); setMessage('Đã tạo booking; booking chưa được thanh toán.');
    }
  }, [onHoldCreated, onRefreshSeats, persist, updateReservation]);

  // Recovery only reads server state. In particular, a 404 request lookup never initiates a new hold.
  useEffect(() => {
    if (!userId || initializedFor !== userId || !tabReady || !intent) return;
    let active = true;
    (async () => {
      try {
        if (intent.reservationId) {
          const result = await bookingRequest(`/api/v1/reservations/${encodeURIComponent(intent.reservationId)}`);
          if (!active) return;
          setReservation(result.data); if (result.clockOffset !== null) setOffset(result.clockOffset);
        }
        if (intent.bookingId) {
          const result = await bookingRequest(`/api/v1/bookings/${encodeURIComponent(intent.bookingId)}`);
          if (active) setBooking(result.data);
        }
      } catch (error) { if (active) setMessage(errorMessage(error)); }
    })();
    return () => { active = false; };
  }, [userId, initializedFor, tabReady, intent?.reservationId, intent?.bookingId]);

  async function perform(action: () => Promise<unknown>) {
    if (inFlight.current) return;
    inFlight.current = true;
    setBusy(true); setMessage('');
    try { await action(); } catch (error) {
      if (error.status === 404) setMessage('Chưa tìm thấy kết quả. Yêu cầu có thể vẫn đang được phục hồi; chỉ thử lại với cùng yêu cầu.');
      else setMessage(errorMessage(error));
    } finally { inFlight.current = false; setBusy(false); }
  }
  async function sendHold(current: HoldIntent) {
    let result;
    try {
      result = await bookingRequest('/api/v1/reservations', { method: 'POST', key: current.holdKey, body: current.holdBody });
    } catch (error) {
      if (error.status && error.status >= 400 && error.status < 500 && ![401, 403, 429].includes(error.status)) {
        persist({ ...current, holdFailed: true }); onRefreshSeats();
      }
      throw error;
    }
    if (result.status === 202) { persist({ ...current, retryAfterAt: retryAfterAt(result.retryAfter) }); setMessage('Yêu cầu giữ ghế đang xử lý. Hãy kiểm tra lại sau.'); return; }
    const next = { ...current, reservationId: result.data.id };
    persist(next); if (result.clockOffset !== null) setOffset(result.clockOffset);
    onHoldCreated();
    await updateReservation(result.data.id);
    setMessage('Đã giữ ghế. Vui lòng kiểm tra giá thực tế trước khi tạo booking.');
  }
  async function startHold() {
    if (!showId) throw new Error('Vui lòng chọn suất diễn.');
    const current = { holdKey: newKey(), holdCreatedAt: Date.now(), holdBody: { showId, showSeatIds: [...selected] }, labels: Object.fromEntries(selectedSeats.map(s => [s.showSeatId, s.label])), quotedPrices: Object.fromEntries(selectedSeats.map(s => [s.showSeatId, s.price])) };
    persist(current);
    await sendHold(current);
  }
  async function sendBooking(current: HoldIntent) {
    try {
      const result = await bookingRequest('/api/v1/bookings', { method: 'POST', key: current.bookingKey, body: { reservationId: current.reservationId } });
      if (result.status === 202) { persist({ ...current, retryAfterAt: retryAfterAt(result.retryAfter) }); setMessage('Yêu cầu tạo booking đang xử lý. Hãy kiểm tra lại sau.'); return; }
      const next = { ...current, bookingId: result.data.id };
      persist(next); setBooking(result.data); setMessage('Đã tạo booking; booking chưa được thanh toán.');
    } catch (error) {
      if (error.status && error.status >= 400 && error.status < 500 && ![401, 403, 429].includes(error.status)) {
        persist({ ...current, bookingFailed: true });
        if (error.status === 409 && current.reservationId) await updateReservation(current.reservationId);
      }
      throw error;
    }
  }
  async function createBooking() {
    if (!intent?.reservationId) throw new Error('Không tìm thấy giữ ghế.');
    const current = { ...intent, bookingKey: newKey(), bookingCreatedAt: Date.now(), bookingFailed: false };
    persist(current); await sendBooking(current);
  }
  async function cancel() {
    if (!intent?.reservationId) throw new Error('Không tìm thấy giữ ghế.');
    const latest = await updateReservation(intent.reservationId);
    if (latest.status !== 'HELD') { setMessage('Giữ ghế đã thay đổi. Trạng thái mới đã được cập nhật.'); return; }
    try {
      await bookingRequest(`/api/v1/reservations/${encodeURIComponent(latest.id)}`, { method: 'DELETE', version: latest.version });
    } catch (error) {
      if (error.status === 409) await updateReservation(intent.reservationId);
      throw error;
    }
    await updateReservation(latest.id);
    if (intent.bookingId) { const result = await bookingRequest(`/api/v1/bookings/${encodeURIComponent(intent.bookingId)}`); setBooking(result.data); }
    onRefreshSeats(); setMessage('Đã hủy giữ ghế.');
  }
  function reset() {
    if (!userId) return;
    sessionStorage.removeItem(storageKey(userId)); setIntent(null); setReservation(null); setBooking(null); setMessage('');
  }
  async function refreshStatus() {
    if (!intent?.reservationId) throw new Error('Không tìm thấy giữ ghế.');
    await updateReservation(intent.reservationId);
    setMessage('Đã cập nhật trạng thái giữ ghế.');
  }
  return { userId, customer, intent, reservation, booking, offset, busy, message, now, initializedFor, tabReady, tabError,
    perform, lookup, sendHold, sendBooking, startHold, createBooking, cancel, reset, updateReservation, refreshStatus };
}
