-- Read-only recovery check. Run with psql -v reservation_id=<uuid> -f scripts/inspect-reservation.sql.
SELECT r.id AS reservation_id,
       r.show_id,
       r.owner_id,
       r.status AS reservation_status,
       r.version,
       r.created_at,
       r.expires_at,
       (r.status = 'HELD' AND r.expires_at <= CURRENT_TIMESTAMP) AS expiry_due,
       b.id AS booking_id,
       b.created_at AS booking_created_at
FROM reservations r
LEFT JOIN bookings b ON b.reservation_id = r.id
WHERE r.id = :'reservation_id'::uuid;

SELECT rs.show_seat_id,
       ss.status AS seat_status,
       ss.reservation_id AS current_reservation_id,
       ss.hold_expires_at,
       rs.price_amount,
       rs.currency
FROM reservation_seats rs
JOIN show_seats ss ON ss.id = rs.show_seat_id AND ss.show_id = rs.show_id
WHERE rs.reservation_id = :'reservation_id'::uuid
ORDER BY rs.show_seat_id;
