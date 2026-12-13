import test from 'node:test';
import assert from 'node:assert/strict';
import { JSDOM } from 'jsdom';
import { createServer } from 'vite';
import { fileURLToPath } from 'node:url';

const dom = new JSDOM('<!doctype html><html><body><div id="root"></div></body></html>', { url: 'http://localhost/' });
globalThis.window = dom.window;
globalThis.document = dom.window.document;
globalThis.sessionStorage = dom.window.sessionStorage;
Object.defineProperty(globalThis, 'navigator', { value: dom.window.navigator, configurable: true });
const normalLocks = { request: async (name, options, callback) => callback({ name }) };
Object.defineProperty(navigator, 'locks', { value: normalLocks, configurable: true });
globalThis.IS_REACT_ACT_ENVIRONMENT = true;
const React = await import('react');
const { createRoot } = await import('react-dom/client');
const vite = await createServer({ root: fileURLToPath(new URL('..', import.meta.url)), server: { middlewareMode: true }, appType: 'custom', logLevel: 'silent' });
const { default: SiteHeader } = await vite.ssrLoadModule('/src/shared/components/SiteHeader.tsx');
const { default: EventExplorer } = await vite.ssrLoadModule('/src/features/events/EventExplorer.tsx');
const { default: Profile } = await vite.ssrLoadModule('/src/features/profile/Profile.tsx');
const { default: Dashboard } = await vite.ssrLoadModule('/src/features/home/Dashboard.tsx');
const { default: EventsPage } = await vite.ssrLoadModule('/src/features/events/EventsPage.tsx');
const { default: BookingsPage } = await vite.ssrLoadModule('/src/features/booking/BookingsPage.tsx');
const { default: HoldPanel } = await vite.ssrLoadModule('/src/features/booking/HoldPanel.tsx');
const { default: Login } = await vite.ssrLoadModule('/src/features/auth/Login.tsx');
const { default: Registration } = await vite.ssrLoadModule('/src/features/auth/Registration.tsx');
const { resolvePage } = await vite.ssrLoadModule('/src/app/routes.js');
const root = createRoot(document.getElementById('root'));
const originalFetch = globalThis.fetch;
const response = body => new Response(JSON.stringify(body), { headers: { 'Content-Type': 'application/json' } });
const flush = async () => { await React.act(async () => { await new Promise(resolve => setTimeout(resolve, 0)); }); };
const render = async element => { await React.act(async () => root.render(element)); await flush(); };
const click = async button => { assert.ok(button); await React.act(async () => button.dispatchEvent(new dom.window.MouseEvent('click', { bubbles: true }))); await flush(); };
const buttonWithText = text => [...document.querySelectorAll('button')].find(b => b.textContent.includes(text));

test('three pages have real navigation links and current-page semantics', async () => {
  for (const current of ['home', 'events', 'profile']) {
    await render(React.createElement(SiteHeader, { current, session: { status: 'guest' } }));
    const links = [...document.querySelectorAll('nav a')];
    assert.deepEqual(links.map(a => a.getAttribute('href')), ['/', '/events', '/bookings', '/profile']);
    assert.ok(links.every(a => a.tabIndex === 0));
    assert.equal(links.filter(a => a.getAttribute('aria-current') === 'page').length, 1);
    assert.equal(links.find(a => a.getAttribute('aria-current') === 'page').textContent, { home: 'Khám phá', events: 'Sự kiện', profile: 'Tài khoản' }[current]);
  }
});

test('events sidebar keeps navigation links and marks the current page', async () => {
  await render(React.createElement(SiteHeader, { current: 'events', layout: 'sidebar', session: { status: 'guest' } }));
  const sidebar = document.querySelector('aside.events-sidebar');
  assert.ok(sidebar);
  assert.deepEqual([...sidebar.querySelectorAll('nav a')].map(a => a.getAttribute('href')), ['/', '/events', '/bookings', '/profile']);
  assert.equal(sidebar.querySelector('nav a[aria-current="page"]').getAttribute('href'), '/events');
  assert.equal(sidebar.querySelector('.events-side-account').getAttribute('href'), '/login');
});

test('pages keep distinct content and consistent navigation', async () => {
  globalThis.fetch = async path => path === '/me' || path === '/api/users/me'
    ? new Response('', { status: 401 }) : response({ items: [], totalElements: 0 });
  for (const [Component, route, heading] of [[Dashboard, '/', /Sự kiện giữa/], [EventsPage, '/events', /Khám phá sự kiện/], [Profile, '/profile', /Hồ sơ cá nhân/]]) {
    await render(React.createElement(Component));
    assert.equal(document.querySelector('aside nav a[aria-current="page"]').getAttribute('href'), route);
    assert.match(document.querySelector('main h1').textContent, heading);
    assert.deepEqual([...document.querySelectorAll('aside nav a')].map(a => a.getAttribute('href')), ['/', '/events', '/bookings', '/profile']);
  }
  assert.equal(resolvePage('/events/'), '/events');
  assert.equal(resolvePage('/profile'), '/profile');
  assert.equal(resolvePage('/unknown'), 'not-found');
});

test('event/show selection uses IDs and resets when switching shows', async () => {
  const calls = [];
  globalThis.fetch = async (path, options) => {
    calls.push(path);
    assert.equal(options.credentials, 'same-origin');
    if (path.startsWith('/api/v1/events?')) return response({ items: [{ id: 'event-1', name: 'Galaxy', description: '' }], totalElements: 1 });
    if (path.startsWith('/api/v1/events/event-1/shows')) return response({ items: [{ id: 'show-1', startsAt: '2099-01-01T12:00:00Z', venue: 'Hall One' }, { id: 'show-2', startsAt: '2099-01-02T12:00:00Z', venue: 'Hall Two' }], totalElements: 2 });
    if (path === '/api/v1/shows/show-1') return response({ venue: 'Hall One', startsAt: '2099-01-01T12:00:00Z' });
    if (path === '/api/v1/shows/show-2') return response({ venue: 'Hall Two', startsAt: '2099-01-02T12:00:00Z' });
    if (path.endsWith('/seats')) return response({ capturedAt: '2099-01-01T00:00:00Z', seats: [
      { showSeatId: path.includes('show-1') ? 'seat-first' : 'seat-second', label: 'A1', status: 'AVAILABLE', price: { amount: 150000, currency: 'VND' } },
      { showSeatId: 'seat-held', label: 'A2', status: 'HELD', price: { amount: 150000, currency: 'VND' } },
      { showSeatId: 'seat-sold', label: 'A3', status: 'SOLD', price: { amount: 150000, currency: 'VND' } },
    ] });
    throw new Error(`Unexpected route: ${path}`);
  };
  await render(React.createElement(EventExplorer));
  await click(buttonWithText('Galaxy'));
  const showButtons = [...document.querySelectorAll('button')].filter(b => b.textContent.includes('Hall'));
  assert.equal(showButtons.length, 2);
  await click(showButtons[0]);
  const seats = [...document.querySelectorAll('.seat-grid button')];
  assert.equal(seats.length, 3);
  assert.equal(seats[1].disabled, true);
  assert.equal(seats[2].disabled, true);
  await click(seats[0]);
  assert.equal(seats[0].getAttribute('aria-pressed'), 'true');
  assert.match(document.body.textContent, /Đã chọn 1 ghế/);
  assert.match(document.body.textContent, /Lọc theo giá/);
  assert.match(document.body.textContent, /Ghế A1.*150\.000/);
  assert.match(document.body.textContent, /Tổng tham khảo.*150\.000/);
  assert.match(document.body.textContent, /Đăng nhập để giữ ghế/);
  await click(buttonWithText('Đổi sự kiện / suất diễn'));
  await click(showButtons[1]);
  assert.ok(calls.includes('/api/v1/shows/show-1/seats'));
  assert.ok(calls.includes('/api/v1/shows/show-2/seats'));
  assert.equal(document.querySelector('.seat-grid button').getAttribute('aria-pressed'), 'false');
  assert.match(document.body.textContent, /chưa giữ chỗ hoặc đặt vé/);
});

test('price filter keeps selected seats in the review panel and permits removing them', async () => {
  await React.act(async () => root.render(React.createElement('div')));
  globalThis.fetch = async path => {
    if (path.startsWith('/api/v1/events?')) return response({ items: [{ id: 'event-price', name: 'Price Event' }], totalElements: 1 });
    if (path.startsWith('/api/v1/events/event-price/shows')) return response({ items: [{ id: 'show-price', startsAt: '2099-01-01T12:00:00Z', venue: 'Price Hall' }], totalElements: 1 });
    if (path === '/api/v1/shows/show-price') return response({ venue: 'Price Hall', startsAt: '2099-01-01T12:00:00Z' });
    if (path === '/api/v1/shows/show-price/seats') return response({ capturedAt: '2099-01-01T00:00:00Z', seats: [
      { showSeatId: 'seat-a', label: 'A1', status: 'AVAILABLE', price: { amount: 100000, currency: 'VND' } },
      { showSeatId: 'seat-b', label: 'B1', status: 'AVAILABLE', price: { amount: 200000, currency: 'VND' } },
    ] });
    throw new Error(`Unexpected route: ${path}`);
  };
  await render(React.createElement(EventExplorer));
  await click(buttonWithText('Price Event'));
  await click(buttonWithText('Price Hall'));
  await click([...document.querySelectorAll('.seat-grid button')][0]);
  const filter = document.querySelector('#price-filter');
  await React.act(async () => { filter.value = 'VND:200000'; filter.dispatchEvent(new dom.window.Event('change', { bubbles: true })); });
  assert.equal(document.querySelectorAll('.seat-grid button').length, 1);
  assert.equal(document.querySelector('.seat-grid button').textContent, 'B1');
  assert.match(document.querySelector('.ticket-selected-list').textContent, /Ghế A1/);
  assert.match(document.querySelector('.ticket-total').textContent, /100\.000/);
  await click(document.querySelector('[aria-label="Bỏ chọn ghế A1"]'));
  assert.match(document.querySelector('.ticket-selection').textContent, /Chọn ghế trên sơ đồ/);
});

test('a late response from the previous show cannot replace the current snapshot', async () => {
  await React.act(async () => root.render(React.createElement('div')));
  const delayed = [];
  globalThis.fetch = async path => {
    if (path.startsWith('/api/v1/events?')) return response({ items: [{ id: 'event-1', name: 'Race Event' }], totalElements: 1 });
    if (path.startsWith('/api/v1/events/event-1/shows')) return response({ items: [{ id: 'slow', startsAt: '2099-01-01T12:00:00Z', venue: 'Slow' }, { id: 'fast', startsAt: '2099-01-02T12:00:00Z', venue: 'Fast' }], totalElements: 2 });
    if (path.startsWith('/api/v1/shows/slow')) return new Promise(resolve => delayed.push([path, resolve]));
    if (path === '/api/v1/shows/fast') return response({ venue: 'Fast', startsAt: '2099-01-02T12:00:00Z' });
    if (path === '/api/v1/shows/fast/seats') return response({ capturedAt: '2099-01-01T00:00:00Z', seats: [{ showSeatId: 'fast-seat', label: 'F1', status: 'AVAILABLE', price: { amount: 1, currency: 'VND' } }] });
    throw new Error(`Unexpected route: ${path}`);
  };
  await render(React.createElement(EventExplorer));
  await click(buttonWithText('Race Event'));
  await click(buttonWithText('Slow'));
  await click(buttonWithText('Đổi sự kiện / suất diễn'));
  await click(buttonWithText('Fast')); 
  assert.ok(document.querySelector('.seat-grid button').textContent.includes('F1'));
  assert.equal(delayed.length, 2);
  await React.act(async () => {
    for (const [path, resolve] of delayed) resolve(response(path.endsWith('/seats')
      ? { capturedAt: '2099-01-01T00:00:00Z', seats: [{ showSeatId: 'slow-seat', label: 'S1', status: 'AVAILABLE', price: { amount: 1, currency: 'VND' } }] }
      : { venue: 'Slow', startsAt: '2099-01-01T12:00:00Z' }));
  });
  await flush();
  assert.equal(document.querySelector('.seat-grid button').textContent, 'F1');
});

test('event explorer renders empty and forbidden states', async () => {
  await React.act(async () => root.render(React.createElement('div')));
  globalThis.fetch = async () => response({ items: [], totalElements: 0 });
  await render(React.createElement(EventExplorer));
  assert.match(document.body.textContent, /Chưa có sự kiện đang mở/);
  await React.act(async () => root.render(React.createElement('div')));
  globalThis.fetch = async () => new Response('', { status: 403 });
  await render(React.createElement(EventExplorer));
  assert.match(document.querySelector('[role="alert"]').textContent, /không có quyền/);
});

test('account page handles guest and authenticated session', async () => {
  globalThis.fetch = async () => new Response('', { status: 401 });
  await render(React.createElement(Profile));
  assert.match(document.body.textContent, /Bạn chưa đăng nhập/);
  assert.equal(document.querySelector('nav a[aria-current="page"]').getAttribute('href'), '/profile');
  globalThis.fetch = async () => response({ id: 'fixture-id', email: 'fixture@example.test', role: 'CUSTOMER', createdAt: '2025-01-01T00:00:00Z' });
  await React.act(async () => root.render(React.createElement('div')));
  await render(React.createElement(Profile));
  assert.match(document.body.textContent, /fixture@example.test/);
  assert.equal(document.querySelector('nav a[aria-current="page"]').getAttribute('href'), '/profile');
  globalThis.fetch = async () => new Response('', { status: 403 });
  await React.act(async () => root.render(React.createElement('div')));
  await render(React.createElement(Profile));
  assert.match(document.querySelector('[role="alert"]').textContent, /không có quyền/);
});

test('booking page loads owned bookings and current detail from the server', async () => {
  const booking = { id: 'booking-1', reservationId: 'hold-1', status: 'PENDING', expiresAt: '2099-01-01T00:00:00Z', total: { amount: 120000, currency: 'VND' } };
  const calls = [];
  globalThis.fetch = async path => {
    calls.push(path);
    if (path === '/me') return response({ username: 'customer@example.test' });
    if (path === '/api/v1/bookings?page=0&size=10') return response({ items: [booking], totalElements: 1 });
    if (path === '/api/v1/bookings/booking-1') return response({ ...booking, status: 'EXPIRED' });
    throw new Error(`Unexpected route: ${path}`);
  };
  await render(React.createElement(BookingsPage));
  assert.match(document.body.textContent, /Chưa thanh toán/);
  await click(buttonWithText('Xem chi tiết'));
  assert.match(document.body.textContent, /Trạng thái: Đã hết hạn/);
  assert.ok(calls.includes('/api/v1/bookings/booking-1'));
});

test('hold survives unknown response and reload; retry uses the original key and payload', async () => {
  sessionStorage.clear(); document.cookie = 'XSRF-TOKEN=test-token';
  const session = { status: 'signed-in', user: { userId: 'customer-1', authorities: ['ROLE_CUSTOMER'] } };
  const props = { session, showId: 'show-1', selected: ['seat-1'], selectedSeats: [{ showSeatId: 'seat-1', label: 'A1' }], onHoldCreated: () => {}, onRefreshSeats: () => {} };
  const payloads = [];
  let reservationReads = 0;
  const reservation = { id: 'hold-1', status: 'HELD', version: 0, expiresAt: '2099-01-01T00:00:00Z', seats: [{ showSeatId: 'seat-1', price: { amount: 140000, currency: 'VND' } }], total: { amount: 140000, currency: 'VND' } };
  globalThis.fetch = async (path, options = {}) => {
    if (path === '/api/auth/csrf') return response({ cookieName: 'XSRF-TOKEN', headerName: 'X-XSRF-TOKEN' });
    if (path === '/api/v1/reservations' && options.method === 'POST') {
      payloads.push({ key: options.headers['Idempotency-Key'], body: options.body, csrf: options.headers['X-XSRF-TOKEN'] });
      if (payloads.length === 1) throw new TypeError('lost response');
      return response({ id: 'hold-1' });
    }
    if (path === '/api/v1/reservations/hold-1') { reservationReads++; return response(reservation); }
    throw new Error(`Unexpected route: ${path}`);
  };
  await render(React.createElement(HoldPanel, props));
  await click(buttonWithText('Giữ ghế đã chọn'));
  assert.match(document.body.textContent, /kết quả chưa rõ/i);
  await React.act(async () => root.render(React.createElement('div')));
  await render(React.createElement(HoldPanel, props));
  assert.match(document.body.textContent, /Đang chờ xác nhận/);
  assert.equal(payloads.length, 1);
  await click(buttonWithText('Thử lại cùng yêu cầu'));
  assert.equal(payloads.length, 2);
  assert.deepEqual(payloads[1], payloads[0]);
  assert.equal(payloads[1].csrf, 'test-token');
  assert.match(document.body.textContent, /Giá thực tế:.*140\.000/);
  assert.ok(buttonWithText('Tạo booking'));
  assert.ok(reservationReads > 0);
  sessionStorage.clear();
});

test('booking requires a separate click, and cancellation uses current reservation version', async () => {
  sessionStorage.clear(); document.cookie = 'XSRF-TOKEN=test-token';
  const session = { status: 'signed-in', user: { userId: 'customer-2', authorities: ['ROLE_CUSTOMER'] } };
  const props = { session, showId: 'show-1', selected: ['seat-1'], selectedSeats: [{ showSeatId: 'seat-1', label: 'A1' }], onHoldCreated: () => {}, onRefreshSeats: () => {} };
  let cancelled = false; const calls = [];
  const reservation = () => ({ id: 'hold-2', status: cancelled ? 'CANCELLED' : 'HELD', version: cancelled ? 4 : 3, expiresAt: '2099-01-01T00:00:00Z', seats: [{ showSeatId: 'seat-1', price: { amount: 100, currency: 'VND' } }], total: { amount: 100, currency: 'VND' } });
  globalThis.fetch = async (path, options = {}) => {
    calls.push([path, options]);
    if (path === '/api/auth/csrf') return response({ cookieName: 'XSRF-TOKEN', headerName: 'X-XSRF-TOKEN' });
    if (path === '/api/v1/reservations') return response({ id: 'hold-2' });
    if (path === '/api/v1/reservations/hold-2' && options.method === 'DELETE') { assert.equal(options.headers['X-Reservation-Version'], '3'); assert.equal(options.headers['X-XSRF-TOKEN'], 'test-token'); cancelled = true; return new Response(null, { status: 204 }); }
    if (path === '/api/v1/reservations/hold-2') return response(reservation());
    if (path === '/api/v1/bookings') return response({ id: 'booking-2', reservationId: 'hold-2', status: 'PENDING', expiresAt: reservation().expiresAt, total: reservation().total });
    if (path === '/api/v1/bookings/booking-2') return response({ id: 'booking-2', status: cancelled ? 'CANCELLED' : 'PENDING' });
    throw new Error(`Unexpected route: ${path}`);
  };
  await render(React.createElement(HoldPanel, props));
  await click(buttonWithText('Giữ ghế đã chọn'));
  assert.equal(calls.filter(([path]) => path === '/api/v1/bookings').length, 0);
  await click(buttonWithText('Tạo booking'));
  assert.equal(calls.filter(([path]) => path === '/api/v1/bookings').length, 1);
  await click(buttonWithText('Hủy giữ ghế'));
  assert.match(document.body.textContent, /Đã hủy giữ ghế/);
  assert.match(document.body.textContent, /Booking: Đã hủy/);
  sessionStorage.clear();
});

test('independent tabs retain their own requests and do not create holds on reload', async () => {
  const storeA = new JSDOM('', { url: 'http://localhost/' }).window.sessionStorage;
  const storeB = new JSDOM('', { url: 'http://localhost/' }).window.sessionStorage;
  const session = { status: 'signed-in', user: { userId: 'same-owner', authorities: ['ROLE_CUSTOMER'] } };
  const props = seat => ({ session, showId: 'show-1', selected: [seat], selectedSeats: [{ showSeatId: seat, label: seat }], onHoldCreated: () => {}, onRefreshSeats: () => {} });
  document.cookie = 'XSRF-TOKEN=test-token';
  const sent = [];
  globalThis.fetch = async (path, options = {}) => {
    if (path === '/api/auth/csrf') return response({ cookieName: 'XSRF-TOKEN', headerName: 'X-XSRF-TOKEN' });
    if (path === '/api/v1/reservations') { sent.push({ key: options.headers['Idempotency-Key'], body: JSON.parse(options.body) }); throw new TypeError('timeout'); }
    throw new Error(`Unexpected route: ${path}`);
  };
  try {
    globalThis.sessionStorage = storeA;
    await render(React.createElement(HoldPanel, props('seat-a')));
    await click(buttonWithText('Giữ ghế đã chọn'));
    await React.act(async () => root.render(React.createElement('div')));
    globalThis.sessionStorage = storeB;
    await render(React.createElement(HoldPanel, props('seat-b')));
    await click(buttonWithText('Giữ ghế đã chọn'));
    assert.equal(sent.length, 2);
    assert.notEqual(sent[0].key, sent[1].key);
    assert.deepEqual(sent.map(item => item.body.showSeatIds), [['seat-a'], ['seat-b']]);
    await React.act(async () => root.render(React.createElement('div')));
    globalThis.sessionStorage = storeA;
    await render(React.createElement(HoldPanel, props('seat-a')));
    assert.equal(sent.length, 2);
    assert.match(document.body.textContent, /Đang chờ xác nhận/);
    assert.equal(JSON.parse(storeA.getItem('ticketlock.hold.v1.same-owner')).holdKey, sent[0].key);
    assert.equal(JSON.parse(storeB.getItem('ticketlock.hold.v1.same-owner')).holdKey, sent[1].key);
  } finally { globalThis.sessionStorage = dom.window.sessionStorage; }
});

test('price changes are highlighted before booking and expired holds cannot be silently discarded', async () => {
  sessionStorage.clear(); document.cookie = 'XSRF-TOKEN=test-token';
  const session = { status: 'signed-in', user: { userId: 'price-owner', authorities: ['ROLE_CUSTOMER'] } };
  const props = { session, showId: 'show', selected: ['seat'], selectedSeats: [{ showSeatId: 'seat', label: 'A1', price: { amount: 100, currency: 'VND' } }], onHoldCreated: () => {}, onRefreshSeats: () => {} };
  globalThis.fetch = async path => {
    if (path === '/api/auth/csrf') return response({ cookieName: 'XSRF-TOKEN', headerName: 'X-XSRF-TOKEN' });
    if (path === '/api/v1/reservations') return response({ id: 'hold-price' });
    if (path === '/api/v1/reservations/hold-price') return response({ id: 'hold-price', status: 'HELD', version: 0, expiresAt: '2000-01-01T00:00:00Z', seats: [{ showSeatId: 'seat', price: { amount: 200, currency: 'VND' } }], total: { amount: 200, currency: 'VND' } });
    throw new Error(`Unexpected route: ${path}`);
  };
  await render(React.createElement(HoldPanel, props));
  await click(buttonWithText('Giữ ghế đã chọn'));
  assert.match(document.body.textContent, /Giá đã thay đổi/);
  assert.match(document.body.textContent, /cần kiểm tra lại/);
  assert.equal(buttonWithText('Tạo booking'), undefined);
  assert.equal(buttonWithText('Chọn ghế khác'), undefined);
  assert.ok(buttonWithText('Hủy giữ ghế'));
  sessionStorage.clear();
});

test('a duplicated tab with a live tab lock does not inherit the original hold', async () => {
  sessionStorage.clear();
  sessionStorage.setItem('ticketlock.tab.v1', 'cloned-tab');
  sessionStorage.setItem('ticketlock.hold.v1.clone-owner', JSON.stringify({ holdKey: 'old-key', holdBody: { showId: 'old', showSeatIds: ['old-seat'] } }));
  const attempts = [];
  Object.defineProperty(navigator, 'locks', { configurable: true, value: { request: async (name, options, callback) => {
    attempts.push(name);
    return callback(name.endsWith('cloned-tab') ? null : { name });
  } } });
  const session = { status: 'signed-in', user: { userId: 'clone-owner', authorities: ['ROLE_CUSTOMER'] } };
  try {
    await render(React.createElement(HoldPanel, { session, showId: 'new', selected: ['new-seat'], selectedSeats: [], onHoldCreated: () => {}, onRefreshSeats: () => {} }));
    assert.equal(attempts.length, 2);
    assert.equal(sessionStorage.getItem('ticketlock.hold.v1.clone-owner'), null);
    assert.ok(buttonWithText('Giữ ghế đã chọn'));
    assert.doesNotMatch(document.body.textContent, /Đang chờ xác nhận/);
    await React.act(async () => root.render(React.createElement('div')));
  } finally { Object.defineProperty(navigator, 'locks', { value: normalLocks, configurable: true }); sessionStorage.clear(); }
});

test('pending lookup 404 never creates a new reservation or changes the idempotency key', async () => {
  sessionStorage.clear();
  const intent = { holdKey: 'unchanged-key', holdBody: { showId: 'show', showSeatIds: ['seat'] } };
  sessionStorage.setItem('ticketlock.hold.v1.pending-owner', JSON.stringify(intent));
  const session = { status: 'signed-in', user: { userId: 'pending-owner', authorities: ['ROLE_CUSTOMER'] } };
  const paths = [];
  globalThis.fetch = async (path, options) => {
    paths.push(path);
    assert.equal(options.headers['Idempotency-Key'], 'unchanged-key');
    return new Response(JSON.stringify({ code: 'NOT_FOUND', message: 'Không tìm thấy' }), { status: 404, headers: { 'Content-Type': 'application/json' } });
  };
  await render(React.createElement(HoldPanel, { session, showId: 'show', selected: [], selectedSeats: [], onHoldCreated: () => {}, onRefreshSeats: () => {} }));
  await click(buttonWithText('Kiểm tra kết quả'));
  assert.deepEqual(paths, ['/api/v1/reservation-requests']);
  assert.equal(JSON.parse(sessionStorage.getItem('ticketlock.hold.v1.pending-owner')).holdKey, 'unchanged-key');
  assert.match(document.body.textContent, /chỉ thử lại với cùng yêu cầu/);
  sessionStorage.clear();
});

test('pending booking survives reload and retries the same reservation with the same key', async () => {
  sessionStorage.clear(); document.cookie = 'XSRF-TOKEN=test-token';
  const session = { status: 'signed-in', user: { userId: 'booking-owner', authorities: ['ROLE_CUSTOMER'] } };
  const props = { session, showId: 'show', selected: ['seat'], selectedSeats: [{ showSeatId: 'seat', label: 'A1' }], onHoldCreated: () => {}, onRefreshSeats: () => {} };
  const hold = { id: 'hold-booking', status: 'HELD', version: 0, expiresAt: '2099-01-01T00:00:00Z', seats: [{ showSeatId: 'seat', price: { amount: 100, currency: 'VND' } }], total: { amount: 100, currency: 'VND' } };
  const posts = [];
  globalThis.fetch = async (path, options = {}) => {
    if (path === '/api/auth/csrf') return response({ cookieName: 'XSRF-TOKEN', headerName: 'X-XSRF-TOKEN' });
    if (path === '/api/v1/reservations') return response({ id: hold.id });
    if (path === '/api/v1/reservations/hold-booking') return response(hold);
    if (path === '/api/v1/bookings') { posts.push({ key: options.headers['Idempotency-Key'], body: options.body, csrf: options.headers['X-XSRF-TOKEN'] }); if (posts.length === 1) throw new TypeError('lost response'); return response({ id: 'booking-result', reservationId: hold.id, status: 'PENDING' }); }
    if (path === '/api/v1/bookings/booking-result') return response({ id: 'booking-result', status: 'PENDING' });
    throw new Error(`Unexpected route: ${path}`);
  };
  await render(React.createElement(HoldPanel, props));
  await click(buttonWithText('Giữ ghế đã chọn'));
  await click(buttonWithText('Tạo booking'));
  await React.act(async () => root.render(React.createElement('div')));
  await render(React.createElement(HoldPanel, props));
  assert.equal(posts.length, 1);
  assert.match(document.body.textContent, /Đang chờ xác nhận booking/);
  await click(buttonWithText('Thử lại tạo booking'));
  assert.deepEqual(posts[0], posts[1]);
  assert.equal(JSON.parse(posts[1].body).reservationId, hold.id);
  assert.equal(posts[1].csrf, 'test-token');
  assert.match(document.body.textContent, /Booking: Chưa thanh toán/);
  sessionStorage.clear();
});

test('old unconfirmed request is not retried beyond safe key retention', async () => {
  sessionStorage.clear();
  sessionStorage.setItem('ticketlock.hold.v1.old-owner', JSON.stringify({ holdKey: 'old', holdCreatedAt: Date.now() - 25 * 60 * 60 * 1000, holdBody: { showId: 'show', showSeatIds: ['seat'] } }));
  const session = { status: 'signed-in', user: { userId: 'old-owner', authorities: ['ROLE_CUSTOMER'] } };
  await render(React.createElement(HoldPanel, { session, showId: 'show', selected: [], selectedSeats: [], onHoldCreated: () => {}, onRefreshSeats: () => {} }));
  assert.equal(buttonWithText('Thử lại cùng yêu cầu').disabled, true);
  assert.equal(buttonWithText('Kiểm tra kết quả').disabled, false);
  assert.match(document.body.textContent, /quá thời gian an toàn/);
  sessionStorage.clear();
});

test('seat conflict refreshes the snapshot and allows a new selection', async () => {
  sessionStorage.clear(); document.cookie = 'XSRF-TOKEN=test-token';
  const session = { status: 'signed-in', user: { userId: 'conflict-owner', authorities: ['ROLE_CUSTOMER'] } };
  let refreshes = 0;
  globalThis.fetch = async path => {
    if (path === '/api/auth/csrf') return response({ cookieName: 'XSRF-TOKEN', headerName: 'X-XSRF-TOKEN' });
    if (path === '/api/v1/reservations') return new Response(JSON.stringify({ code: 'SEAT_UNAVAILABLE', message: 'Ghế không còn khả dụng.' }), { status: 409, headers: { 'Content-Type': 'application/json' } });
    throw new Error(`Unexpected route: ${path}`);
  };
  await render(React.createElement(HoldPanel, { session, showId: 'show', selected: ['seat'], selectedSeats: [], onHoldCreated: () => {}, onRefreshSeats: () => { refreshes++; } }));
  await click(buttonWithText('Giữ ghế đã chọn'));
  assert.match(document.body.textContent, /Ghế không còn khả dụng/);
  assert.equal(refreshes, 1);
  await click(buttonWithText('Chọn lại ghế'));
  assert.equal(sessionStorage.getItem('ticketlock.hold.v1.conflict-owner'), null);
});

test('unsupported tab locking prevents unsafe hold creation', async () => {
  sessionStorage.clear(); delete navigator.locks;
  try {
    const session = { status: 'signed-in', user: { userId: 'unsupported', authorities: ['ROLE_CUSTOMER'] } };
    await render(React.createElement(HoldPanel, { session, showId: 'show', selected: ['seat'], selectedSeats: [], onHoldCreated: () => {}, onRefreshSeats: () => {} }));
    assert.match(document.body.textContent, /chưa hỗ trợ giữ ghế độc lập/);
    assert.equal(buttonWithText('Giữ ghế đã chọn'), undefined);
  } finally { Object.defineProperty(navigator, 'locks', { value: normalLocks, configurable: true }); }
});

const setInput = async (selector, value) => {
  const input = document.querySelector(selector);
  assert.ok(input);
  const setter = Object.getOwnPropertyDescriptor(dom.window.HTMLInputElement.prototype, 'value').set;
  await React.act(async () => {
    setter.call(input, value);
    input.dispatchEvent(new dom.window.Event('input', { bubbles: true }));
  });
};

const submitForm = async () => {
  const form = document.querySelector('form');
  assert.ok(form);
  await React.act(async () => form.dispatchEvent(new dom.window.Event('submit', { bubbles: true, cancelable: true })));
  await flush();
};

test('login toggles password visibility, shows 401 error, and handles session logout', async () => {
  document.cookie = 'XSRF-TOKEN=auth-csrf';
  let loggedIn = false;
  globalThis.fetch = async (path, options = {}) => {
    if (path === '/me') return loggedIn ? response({ username: 'user@ticketlock.test' }) : new Response('', { status: 401 });
    if (path === '/api/auth/csrf') return response({ cookieName: 'XSRF-TOKEN', headerName: 'X-XSRF-TOKEN' });
    if (path === '/api/auth/login') {
      assert.equal(options.headers['X-XSRF-TOKEN'], 'auth-csrf');
      return new Response('', { status: 401 });
    }
    if (path === '/api/auth/logout') {
      loggedIn = false;
      return new Response('', { status: 204 });
    }
    throw new Error(`Unexpected route: ${path}`);
  };
  await render(React.createElement(Login));
  const passwordInput = document.querySelector('#login-password');
  assert.equal(passwordInput.type, 'password');
  await click(buttonWithText('Hiện'));
  assert.equal(document.querySelector('#login-password').type, 'text');
  await setInput('#login-email', 'user@ticketlock.test');
  await setInput('#login-password', 'WrongPass123!');
  await submitForm();
  assert.match(document.querySelector('[role="alert"]').textContent, /Email hoặc mật khẩu không chính xác/);

  loggedIn = true;
  await React.act(async () => window.dispatchEvent(new dom.window.Event('focus')));
  await flush();
  assert.match(document.body.textContent, /Xin chào, user@ticketlock\.test/);
  await click(buttonWithText('Đăng xuất'));
  assert.ok(document.querySelector('#login-email'));
});

test('registration enforces 72-byte UTF-8 password limit and displays server responses', async () => {
  document.cookie = 'XSRF-TOKEN=reg-csrf';
  let registerCalls = 0;
  let serverStatus = 409;
  globalThis.fetch = async (path, options = {}) => {
    if (path === '/api/auth/csrf') return response({ cookieName: 'XSRF-TOKEN', headerName: 'X-XSRF-TOKEN' });
    if (path === '/api/auth/register') {
      registerCalls++;
      assert.equal(options.headers['X-XSRF-TOKEN'], 'reg-csrf');
      return serverStatus === 201
        ? new Response(JSON.stringify({ message: 'Đăng ký thành công.' }), { status: 201, headers: { 'Content-Type': 'application/json' } })
        : new Response(JSON.stringify({ message: 'Email này đã được đăng ký.' }), { status: 409, headers: { 'Content-Type': 'application/json' } });
    }
    throw new Error(`Unexpected route: ${path}`);
  };
  await render(React.createElement(Registration));
  await setInput('#email', 'new@ticketlock.test');
  await setInput('#password', 'ấ'.repeat(25)); // 25 ký tự nhưng 75 bytes UTF-8 (> 72 bytes)
  await submitForm();
  assert.equal(registerCalls, 0);
  assert.match(document.querySelector('[role="alert"]').textContent, /tối đa 72 ký tự/);

  await setInput('#password', 'ValidPass123!');
  await submitForm();
  assert.equal(registerCalls, 1);
  assert.match(document.querySelector('[role="alert"]').textContent, /Email này đã được đăng ký/);

  serverStatus = 201;
  await submitForm();
  assert.equal(registerCalls, 2);
  assert.match(document.querySelector('[role="status"]').textContent, /Đăng ký thành công/);
  assert.equal(document.querySelector('#password').value, '');
});

test.after(async () => {
  await React.act(async () => root.unmount());
  globalThis.fetch = originalFetch;
  await vite.close();
  dom.window.close();
});
