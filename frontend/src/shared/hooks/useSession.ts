import { useEffect, useState } from 'react';
import { readJson } from '../api/api';
import type { Session } from '../types';

export function useSession() {
  const [session, setSession] = useState<Session>({ status: 'loading' });
  useEffect(() => {
    const controller = new AbortController();
    fetch('/me', { credentials: 'same-origin', headers: { Accept: 'application/json' }, signal: controller.signal })
      .then(async response => {
        if (response.status === 401) return setSession({ status: 'guest' });
        if (!response.ok) throw new Error('unavailable');
        const user = await readJson(response);
        if (!controller.signal.aborted) setSession({ status: 'signed-in', user });
      })
      .catch(error => { if (!controller.signal.aborted && error.name !== 'AbortError') setSession({ status: 'offline' }); });
    return () => controller.abort();
  }, []);
  return session;
}

