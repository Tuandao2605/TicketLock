const pages = new Set(['/', '/events', '/bookings', '/profile', '/login', '/register']);

export function resolvePage(pathname) {
  const normalized = pathname.replace(/\/+$/, '') || '/';
  return pages.has(normalized) ? normalized : 'not-found';
}
