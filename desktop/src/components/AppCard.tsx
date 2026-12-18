import React from 'react';
import { Star, Download, Monitor, Smartphone, Tv } from 'lucide-react';
import { AppItem } from '../types/orion';

interface AppCardProps {
  app: AppItem;
  onSelect: (app: AppItem) => void;
}

export const AppCard: React.FC<AppCardProps> = ({ app, onSelect }) => {
  const PlatformIcon =
    app.platform === 'PC' ? Monitor : app.platform === 'TV' ? Tv : Smartphone;

  return (
    <button
      onClick={() => onSelect(app)}
      className="group text-left p-4 rounded-3xl bg-[#181b26]/90 hover:bg-[#1e2230] border border-white/10 hover:border-[#7478F8]/50 transition-all duration-200 flex flex-col gap-3 shadow-sm hover:shadow-lg hover:shadow-[#7478F8]/10 active:scale-[0.985]"
    >
      <div className="flex items-start gap-3.5">
        {app.icon ? (
          <img
            src={app.icon}
            alt={app.name}
            loading="lazy"
            className="w-14 h-14 rounded-2xl object-cover shrink-0 bg-white/5"
            onError={(e) => {
              (e.currentTarget as HTMLImageElement).style.display = 'none';
            }}
          />
        ) : (
          <div className="w-14 h-14 rounded-2xl shrink-0 bg-gradient-to-br from-[#7478F8] to-[#3F40C0] flex items-center justify-center text-white font-bold text-lg">
            {app.name.slice(0, 2).toUpperCase()}
          </div>
        )}

        <div className="min-w-0 flex-1">
          <div className="flex items-center justify-between gap-2">
            <h3 className="font-semibold text-sm text-white truncate group-hover:text-[#A3E635] transition-colors">
              {app.name}
            </h3>
            <PlatformIcon className="w-3.5 h-3.5 text-zinc-400 shrink-0" />
          </div>
          <p className="text-xs text-zinc-400 truncate mt-0.5">{app.author}</p>
          <div className="flex items-center gap-2 mt-2 flex-wrap">
            <span className="text-[11px] px-2 py-0.5 rounded-full bg-[#7478F8]/15 text-[#b4b7ff] border border-[#7478F8]/25">
              {app.category}
            </span>
            <span className="text-[11px] text-zinc-400 truncate max-w-[90px]">
              v{app.latestVersion.replace(/^v/i, '')}
            </span>
          </div>
        </div>
      </div>

      <p className="text-xs text-zinc-400 line-clamp-2 leading-relaxed flex-1">
        {app.description || 'Open-source application distributed via Orion Store.'}
      </p>

      <div className="flex items-center justify-between pt-2 border-t border-white/5 text-xs text-zinc-400">
        <span className="flex items-center gap-1">
          {typeof app.stars === 'number' && (
            <>
              <Star className="w-3.5 h-3.5 text-amber-400 fill-amber-400" />
              <span>{app.stars.toLocaleString()}</span>
            </>
          )}
        </span>
        <span className="flex items-center gap-1 text-[#A3E635] font-medium">
          <Download className="w-3.5 h-3.5" />
          <span>Get</span>
        </span>
      </div>
    </button>
  );
};
