import test from 'node:test';
import assert from 'node:assert/strict';
import { bookingRequest, countdownText, remainingTime, formatMoney } from './bookingApi.js';

test('countdown uses deadline and server clock offset, never below zero', () => {
  assert.equal(remainingTime('2030-01-01T00:01:00Z', 10000, Date.parse('2030-01-01T00:00:00Z')), 50);
  assert.equal(countdownText(50), '0:50');
  assert.equal(remainingTime('2030-01-01T00:01:00Z', 0, Date.parse('2030-01-01T00:02:00Z')), 0);
  assert.equal(remainingTime('invalid', 0), null);
  assert.match(formatMoney({ amount: 150000, currency: 'VND' }), /150\.000/);
});

test('booking API uses same-origin credentials and preserves pending state', async () => {
  const original = globalThis.fetch;
  try {
    globalThis.fetch = async (path, options) => {
      assert.equal(path, '/api/v1/booking-requests');
      assert.equal(options.headers['Idempotency-Key'], 'request-key');
      assert.equal(options.credentials, 'same-origin');
      return new Response(JSON.stringify({ status: 'PENDING' }), { status: 202, headers: { 'Content-Type': 'application/json', 'Retry-After': '1' } });
    };
    const result = await bookingRequest('/api/v1/booking-requests', { key: 'request-key' });
    assert.equal(result.status, 202);
    assert.equal(result.retryAfter, '1');
    assert.equal(result.data.status, 'PENDING');
  } finally { globalThis.fetch = original; }
});
