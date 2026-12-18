import React, { useEffect, useState } from 'react';
import { Minus, Square, X, Sun, Moon, Sparkles, RefreshCw, Copy } from 'lucide-react';
import { useStore } from '../store/useStore';
import { ThemeMode } from '../types/orion';

export const TitleBar: React.FC = () => {
  const { theme, setTheme, mirrorLabel, loading, fetchCatalog, systemPlatform } = useStore();
  const [maximized, setMaximized] = useState(false);
  const osLabel = systemPlatform === 'linux' ? 'Linux' : 'Windows';

  useEffect(() => {
    window.orionDesktop?.isMaximized().then(setMaximized).catch(() => undefined);
    const unsub = window.orionDesktop?.onMaximizedChanged(setMaximized);
    return () => unsub?.();
  }, []);

  const nextTheme = (): ThemeMode => {
    if (theme === 'dark') return 'oled';
    if (theme === 'oled') return 'light';
    return 'dark';
  };

  return (
    <header className="app-drag-region h-12 shrink-0 flex items-center justify-between px-4 border-b border-white/10 dark:border-white/10 bg-[#14161f]/90 backdrop-blur-md select-none">
      <div className="flex items-center gap-3">
        <div className="w-7 h-7 rounded-xl bg-gradient-to-br from-[#7478F8] to-[#3F40C0] flex items-center justify-center shadow-md shadow-[#7478F8]/30">
          <Sparkles className="w-4 h-4 text-[#A3E635]" />
        </div>
        <div className="flex items-baseline gap-2">
          <span className="font-bold tracking-tight text-sm text-white">Orion Store</span>
          <span className="text-[11px] font-medium px-2 py-0.5 rounded-full bg-[#7478F8]/20 text-[#9da0ff] border border-[#7478F8]/30">
            {osLabel}
          </span>
        </div>
      </div>

      <div className="app-no-drag flex items-center gap-2">
        <button
          onClick={() => void fetchCatalog()}
          title={`Mirror: ${mirrorLabel} (Click to refresh)`}
          className="flex items-center gap-1.5 text-xs px-2.5 py-1 rounded-full bg-white/5 hover:bg-white/10 text-zinc-300 border border-white/10 transition"
        >
          <RefreshCw className={`w-3 h-3 ${loading ? 'animate-spin text-[#A3E635]' : 'text-[#7478F8]'}`} />
          <span>{mirrorLabel}</span>
        </button>

        <button
          onClick={() => setTheme(nextTheme())}
          title={`Theme: ${theme.toUpperCase()} (Click to cycle)`}
          className="p-1.5 rounded-lg hover:bg-white/10 text-zinc-300 transition"
        >
          {theme === 'light' ? <Sun className="w-4 h-4 text-amber-400" /> : <Moon className="w-4 h-4 text-[#7478F8]" />}
        </button>

        <div className="w-px h-4 bg-white/10 mx-1" />

        <button
          onClick={() => void window.orionDesktop?.minimize()}
          aria-label="Minimize"
          className="p-1.5 rounded-lg hover:bg-white/10 text-zinc-400 hover:text-white transition"
        >
          <Minus className="w-4 h-4" />
        </button>
        <button
          onClick={() => void window.orionDesktop?.toggleMaximize()}
          aria-label="Maximize"
          className="p-1.5 rounded-lg hover:bg-white/10 text-zinc-400 hover:text-white transition"
        >
          {maximized ? <Copy className="w-3.5 h-3.5" /> : <Square className="w-3.5 h-3.5" />}
        </button>
        <button
          onClick={() => void window.orionDesktop?.close()}
          aria-label="Close"
          className="p-1.5 rounded-lg hover:bg-rose-500/80 text-zinc-400 hover:text-white transition"
        >
          <X className="w-4 h-4" />
        </button>
      </div>
    </header>
  );
};
