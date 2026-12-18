import React from 'react';
import { Compass, Monitor, Layers, Download, Settings } from 'lucide-react';
import { useStore } from '../store/useStore';
import { NavTab } from '../types/orion';

const NAV_ITEMS: Array<{ id: NavTab; label: string; icon: React.ComponentType<{ className?: string }> }> = [
  { id: 'discover', label: 'Discover', icon: Compass },
  { id: 'windows', label: 'Windows', icon: Monitor },
  { id: 'all', label: 'All Apps', icon: Layers },
  { id: 'downloads', label: 'Downloads', icon: Download },
  { id: 'about', label: 'Settings', icon: Settings }
];

export const Sidebar: React.FC = () => {
  const { activeTab, setActiveTab, downloads, apps, systemPlatform } = useStore();
  const activeDownloadsCount = downloads.filter((d) => d.status === 'downloading').length;
  const pcCount = apps.filter((a) => a.platform === 'PC').length;
  const desktopLabel = systemPlatform === 'linux' ? 'Linux' : 'Windows';

  return (
    <aside className="w-56 shrink-0 border-r border-white/10 bg-[#12141c]/80 p-3 flex flex-col justify-between select-none">
      <nav className="space-y-1">
        {NAV_ITEMS.map((item) => {
          const Icon = item.icon;
          const active = activeTab === item.id;
          return (
            <button
              key={item.id}
              onClick={() => setActiveTab(item.id)}
              className={`w-full flex items-center justify-between px-3.5 py-2.5 rounded-2xl text-sm font-medium transition-all duration-150 ${
                active
                  ? 'bg-[#7478F8]/20 text-white border border-[#7478F8]/40 shadow-sm shadow-[#7478F8]/10'
                  : 'text-zinc-400 hover:text-zinc-100 hover:bg-white/5 border border-transparent'
              }`}
            >
              <span className="flex items-center gap-3">
                <Icon className={`w-4 h-4 ${active ? 'text-[#A3E635]' : ''}`} />
                <span>{item.id === 'windows' ? desktopLabel : item.label}</span>
              </span>
              {item.id === 'windows' && pcCount > 0 && (
                <span className="text-[11px] px-2 py-0.5 rounded-full bg-white/10 text-zinc-300">
                  {pcCount}
                </span>
              )}
              {item.id === 'downloads' && activeDownloadsCount > 0 && (
                <span className="text-[11px] px-2 py-0.5 rounded-full bg-[#A3E635] text-zinc-950 font-bold">
                  {activeDownloadsCount}
                </span>
              )}
            </button>
          );
        })}
      </nav>

      <div className="p-3 rounded-2xl bg-gradient-to-br from-[#7478F8]/15 to-[#A3E635]/10 border border-white/10">
        <p className="text-xs font-semibold text-white">Open & Inspectable</p>
        <p className="text-[11px] text-zinc-400 mt-1 leading-relaxed">
          Releases resolve directly from GitHub, GitLab & Codeberg via Orion-Data.
        </p>
      </div>
    </aside>
  );
};
