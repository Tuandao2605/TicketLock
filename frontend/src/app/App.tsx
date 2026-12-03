import React from 'react';
import { CosmicAtmosphere, GravityStars, ShootingStarTrail } from '../shared/components/CosmicBackground';
import Login from '../features/auth/Login';
import Registration from '../features/auth/Registration';
import Profile from '../features/profile/Profile';
import Dashboard from '../features/home/Dashboard';
import EventsPage from '../features/events/EventsPage';
import BookingsPage from '../features/booking/BookingsPage';
import { resolvePage } from './routes';

export default function App() {
  const pathname = resolvePage(window.location.pathname);
  return <><CosmicAtmosphere /><GravityStars /><ShootingStarTrail />{pathname === '/register' ? <Registration /> : pathname === '/login' ? <Login /> : pathname === '/profile' ? <Profile /> : pathname === '/events' ? <EventsPage /> : pathname === '/bookings' ? <BookingsPage /> : pathname === '/' ? <Dashboard /> : <main><p className="brand">ORBIT TICKETS</p><h1>Không tìm thấy trang</h1><p>Đường dẫn này không tồn tại hoặc đã thay đổi.</p><a href="/">Về trang chủ</a></main>}</>;
}
