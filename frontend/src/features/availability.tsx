import { createContext, useContext, useEffect, useState, type ReactNode } from 'react';
import { request } from '../api/client';
import { useMounted } from '../ui/useMounted';

// Отдельный экран можно переиспользовать вне оболочки; рабочий кабинет всегда
// получает состояние из Provider и закрывает возможность до ответа сервера.
// Пока ответ неизвестен, действия по перемещениям закрыты. Розничная
// продажа тоже ждёт ответа, чтобы не потерять настроенный склад выдачи.
const MovesContext = createContext<boolean | null>(false);
export const useMovesAvailability = () => useContext(MovesContext);
export const useMovesEnabled = () => useMovesAvailability() === true;
const ReturnsContext = createContext(true);
export const ReturnsAvailability = ReturnsContext.Provider;
export const useReturnsEnabled = () => useContext(ReturnsContext);

export function FeatureAvailability({ children }: { children: ReactNode }) {
  const [moves, setMoves] = useState<boolean | null>(null);
  const [enabled, setEnabled] = useState(false);
  const [error, setError] = useState(false);
  const mounted = useMounted();
  useEffect(() => {
    let pending = false;
    async function refresh() {
      if (pending) return;
      pending = true;
      try {
        const found = await request<{ returns: boolean; stagedMoves: boolean }>('/api/features');
        if (mounted.current) {
          setMoves(found.stagedMoves === true);
          setEnabled(found.returns === true);
          setError(false);
        }
      } catch {
        if (mounted.current) { setMoves(null); setEnabled(false); setError(true); }
      } finally { pending = false; }
    }
    void refresh();
    const reload = () => { void refresh(); };
    window.addEventListener('focus', reload);
    const timer = window.setInterval(reload, 5000);
    return () => { window.removeEventListener('focus', reload); window.clearInterval(timer); };
  }, [mounted]);
  return <ReturnsContext.Provider value={enabled}>
    {error && <p className="note note--error">Не удалось узнать доступность возможностей. Проверьте связь.</p>}
    <MovesContext.Provider value={moves}>{children}</MovesContext.Provider>
  </ReturnsContext.Provider>;
}
