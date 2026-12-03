export interface Money { amount: number; currency: string }
export interface Seat { showSeatId: string; label: string; status: string; price: Money }
export interface EventItem { id: string; name: string; description?: string }
export interface Show { id: string; startsAt: string; venue: string }
export interface Page<T> { items: T[]; totalElements: number }
export interface SeatSnapshot { seats: Seat[]; capturedAt: string }
export interface SessionUser { userId?: string; username: string; authorities?: string[] }
export type Session = { status: 'loading' | 'guest' | 'offline' | 'forbidden' | 'error' } | { status: 'signed-in'; user: SessionUser }
export interface Reservation { id: string; status: string; version: number; expiresAt: string; seats: Seat[]; total: Money }
export interface Booking { id: string; reservationId: string; status: string; expiresAt: string; total: Money }
export interface HoldIntent {
  holdKey: string; holdCreatedAt?: number; holdBody: { showId: string; showSeatIds: string[] };
  labels?: Record<string, string>; quotedPrices?: Record<string, Money>; reservationId?: string;
  holdFailed?: boolean; bookingKey?: string; bookingCreatedAt?: number; bookingFailed?: boolean;
  bookingId?: string; retryAfterAt?: number;
}
export type PageState<T> = { status: 'idle' | 'loading' } | { status: 'ready'; data: T } | { status: 'error'; message?: string; error?: Error & { status?: number } };
