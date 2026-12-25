import React from 'react';
import { Server, Cpu, Palette, HelpCircle, ExternalLink } from 'lucide-react';
import { useStore } from '../store/useStore';
import { MIRROR_LABELS } from '../services/catalog';
import { ThemeMode } from '../types/orion';

export const AboutView: React.FC = () => {
  const { mirrorIndex, setMirrorIndex, theme, setTheme, systemArch, downloadsDir, config } =
    useStore();

  const themes: Array<{ id: ThemeMode; label: string }> = [
    { id: 'dark', label: 'Dark' },
    { id: 'oled', label: 'OLED Black' },
    { id: 'light', label: 'Light' }
  ];

  const openExternal = (url: string) => {
    if (window.orionDesktop?.openExternal) {
      void window.orionDesktop.openExternal(url);
    } else {
      window.open(url, '_blank', 'noopener,noreferrer');
    }
  };

  return (
    <div className="max-w-3xl space-y-6">
      <div>
        <h1 className="text-2xl font-bold text-white">Settings & About</h1>
        <p className="text-sm text-zinc-400 mt-1">
          Configure Orion Store mirrors, appearance, and inspect system details.
        </p>
      </div>

      {/* Mirror & Appearance */}
      <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
        <div className="p-5 rounded-3xl bg-[#181b26] border border-white/10 space-y-3">
          <div className="flex items-center gap-2 text-white font-semibold text-sm">
            <Server className="w-4 h-4 text-[#7478F8]" />
            <span>Catalog Mirror</span>
          </div>
          <p className="text-xs text-zinc-400">
            Choose the primary upstream source for Orion-Data.
          </p>
          <div className="grid grid-cols-2 gap-2 pt-1">
            {MIRROR_LABELS.map((label, idx) => (
              <button
                key={label}
                onClick={() => setMirrorIndex(idx)}
                className={`px-3 py-2 rounded-xl text-xs font-medium border transition ${
                  mirrorIndex === idx
                    ? 'bg-[#7478F8]/20 border-[#7478F8] text-white'
                    : 'bg-[#0e0f14]/60 border-white/10 text-zinc-300 hover:border-white/25'
                }`}
              >
                {label}
              </button>
            ))}
          </div>
        </div>

        <div className="p-5 rounded-3xl bg-[#181b26] border border-white/10 space-y-3">
          <div className="flex items-center gap-2 text-white font-semibold text-sm">
            <Palette className="w-4 h-4 text-[#A3E635]" />
            <span>Appearance</span>
          </div>
          <p className="text-xs text-zinc-400">Switch between Dark, OLED, and Light surfaces.</p>
          <div className="grid grid-cols-3 gap-2 pt-1">
            {themes.map((t) => (
              <button
                key={t.id}
                onClick={() => setTheme(t.id)}
                className={`px-3 py-2 rounded-xl text-xs font-medium border transition ${
                  theme === t.id
                    ? 'bg-[#A3E635]/20 border-[#A3E635] text-[#A3E635]'
                    : 'bg-[#0e0f14]/60 border-white/10 text-zinc-300 hover:border-white/25'
                }`}
              >
                {t.label}
              </button>
            ))}
          </div>
        </div>
      </div>

      {/* System Info */}
      <div className="p-5 rounded-3xl bg-[#181b26] border border-white/10 space-y-3">
        <div className="flex items-center gap-2 text-white font-semibold text-sm">
          <Cpu className="w-4 h-4 text-[#7478F8]" />
          <span>System Environment</span>
        </div>
        <div className="grid grid-cols-1 sm:grid-cols-2 gap-3 text-xs">
          <div className="p-3 rounded-2xl bg-[#0e0f14]/60 border border-white/5">
            <span className="text-zinc-400 block">Architecture</span>
            <span className="text-white font-semibold mt-0.5 block">{systemArch}</span>
          </div>
          <div className="p-3 rounded-2xl bg-[#0e0f14]/60 border border-white/5">
            <span className="text-zinc-400 block">Downloads Folder</span>
            <span className="text-white font-semibold mt-0.5 block truncate">
              {downloadsDir || 'System Downloads/Orion Store'}
            </span>
          </div>
        </div>
      </div>

      {/* FAQs */}
      {config.faqs && config.faqs.length > 0 && (
        <div className="p-5 rounded-3xl bg-[#181b26] border border-white/10 space-y-3">
          <div className="flex items-center gap-2 text-white font-semibold text-sm">
            <HelpCircle className="w-4 h-4 text-[#A3E635]" />
            <span>Frequently Asked Questions</span>
          </div>
          <div className="space-y-3">
            {config.faqs.slice(0, 5).map((faq, idx) => (
              <div key={idx} className="p-3.5 rounded-2xl bg-[#0e0f14]/60 border border-white/5">
                <p className="text-xs font-semibold text-white">{faq.question}</p>
                <p className="text-xs text-zinc-400 mt-1 leading-relaxed">{faq.answer}</p>
              </div>
            ))}
          </div>
        </div>
      )}

      {/* Links */}
      <div className="flex items-center gap-3 flex-wrap">
        <button
          onClick={() => openExternal('https://github.com/RookieEnough/Orion-Store')}
          className="inline-flex items-center gap-2 px-4 py-2 rounded-2xl bg-white/5 hover:bg-white/10 text-xs text-zinc-200 border border-white/10 transition"
        >
          <ExternalLink className="w-3.5 h-3.5" />
          Orion Store GitHub
        </button>
        <button
          onClick={() => openExternal('https://github.com/RookieEnough/Orion-Data')}
          className="inline-flex items-center gap-2 px-4 py-2 rounded-2xl bg-white/5 hover:bg-white/10 text-xs text-zinc-200 border border-white/10 transition"
        >
          <ExternalLink className="w-3.5 h-3.5" />
          Orion-Data Catalog
        </button>
      </div>
    </div>
  );
};
