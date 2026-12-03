import { getCsrf, readJson } from '../../shared/api/api.js';

export class BookingApiError extends Error {
  constructor(status, code, message) {
    super(message);
    this.status = status;
    this.code = code;
  }
}

// Responses carry the server's Date where available, avoiding reliance on the device clock.
/**
 * @param {string} path
 * @param {{method?: string, body?: unknown, key?: string, version?: number, signal?: AbortSignal}} [options]
 */
export async function bookingRequest(path, { method = 'GET', body, key, version, signal } = {}) {
  const headers = { Accept: 'application/json' };
  if (key) headers['Idempotency-Key'] = key;
  if (version !== undefined) headers['X-Reservation-Version'] = String(version);
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  if (method !== 'GET') {
    const csrf = await getCsrf();
    headers[csrf.headerName] = csrf.token;
  }
  const sentAt = Date.now();
  const response = await fetch(path, { method, credentials: 'same-origin', headers,
    body: body === undefined ? undefined : JSON.stringify(body), cache: 'no-store', signal });
  const receivedAt = Date.now();
  const serverDate = Date.parse(response.headers.get('date'));
  const clockOffset = Number.isFinite(serverDate) ? serverDate - (sentAt + receivedAt) / 2 : null;
  if (response.status === 204) return { status: 204, data: null, clockOffset };
  let data;
  try { data = await readJson(response); } catch (error) {
    if (response.status === 401) throw new BookingApiError(401, 'UNAUTHENTICATED', 'Phiên đăng nhập đã hết hạn. Vui lòng đăng nhập lại.');
    if (response.status === 403) throw new BookingApiError(403, 'FORBIDDEN', 'Bạn không có quyền thực hiện thao tác này.');
    throw error;
  }
  if (!response.ok) {
    const fallback = response.status === 401 ? 'Phiên đăng nhập đã hết hạn. Vui lòng đăng nhập lại.'
      : response.status === 403 ? 'Bạn không có quyền thực hiện thao tác này.'
      : response.status === 404 ? 'Không tìm thấy thông tin yêu cầu.' : 'Không thể xử lý yêu cầu. Vui lòng thử lại.';
    throw new BookingApiError(response.status, data?.code, data?.message || fallback);
  }
  return { status: response.status, data, clockOffset, retryAfter: response.headers.get('retry-after') };
}

export function formatMoney(price) {
  if (!price || !Number.isSafeInteger(price.amount)) return 'Chưa có giá';
  try {
    const formatter = new Intl.NumberFormat('vi-VN', { style: 'currency', currency: price.currency });
    return formatter.format(price.amount / (10 ** formatter.resolvedOptions().maximumFractionDigits));
  } catch { return `${price.amount} ${price.currency}`; }
}

export function remainingTime(expiresAt, clockOffset, now = Date.now()) {
  const deadline = Date.parse(expiresAt);
  if (!Number.isFinite(deadline)) return null;
  return Math.max(0, Math.ceil((deadline - (now + (clockOffset ?? 0))) / 1000));
}

export function countdownText(seconds) {
  if (seconds === null) return 'Không rõ thời hạn';
  return `${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, '0')}`;
}
