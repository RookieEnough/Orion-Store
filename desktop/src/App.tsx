import React, { useEffect, useMemo, useRef } from 'react';
import {
  Search,
  Sparkles,
  Monitor,
  AlertTriangle,
  RefreshCw,
  ArrowUpRight
} from 'lucide-react';
import { useStore } from './store/useStore';
import { matchesPcOsFilter } from './services/catalog';
import { PcOsFilter, SortOption } from './types/orion';
import { TitleBar } from './components/TitleBar';
import { Sidebar } from './components/Sidebar';
import { AppCard } from './components/AppCard';
import { AppDetailModal } from './components/AppDetailModal';
import { DownloadsView } from './components/DownloadsView';
import { AboutView } from './components/AboutView';

export const App: React.FC = () => {
  const {
    apps,
    config,
    loading,
    error,
    activeTab,
    searchQuery,
    selectedCategory,
    pcOsFilter,
    sortBy,
    theme,
    selectedApp,
    setSearchQuery,
    setSelectedCategory,
    setPcOsFilter,
    setSortBy,
    setSelectedApp,
    setSystemInfo,
    fetchCatalog,
    updateDownloadProgress
  } = useStore();

  const searchInputRef = useRef<HTMLInputElement>(null);

  useEffect(() => {
    void fetchCatalog();
    window.orionDesktop
      ?.getSystemInfo()
      .then((info) =>
        setSystemInfo({
          platform: info.platform,
          arch: info.arch,
          downloadsDir: info.downloadsDir
        })
      )
      .catch(() => undefined);

    const unsub = window.orionDesktop?.onDownloadProgress(updateDownloadProgress);
    return () => unsub?.();
  }, [fetchCatalog, setSystemInfo, updateDownloadProgress]);

  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'k') {
        e.preventDefault();
        searchInputRef.current?.focus();
      }
      if (e.key === 'Escape' && selectedApp) {
        setSelectedApp(null);
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [selectedApp, setSelectedApp]);

  const baseApps = useMemo(() => {
    if (activeTab === 'windows' || activeTab === 'discover') {
      const pcApps = apps.filter((a) => a.platform === 'PC');
      return pcApps.length > 0 ? pcApps : apps;
    }
    return apps;
  }, [apps, activeTab]);

  const categories = useMemo(() => {
    const set = new Set<string>(['All']);
    baseApps.forEach((a) => set.add(a.category));
    return Array.from(set);
  }, [baseApps]);

  const filteredApps = useMemo(() => {
    const q = searchQuery.trim().toLowerCase();
    const list = baseApps.filter((app) => {
      if (selectedCategory !== 'All' && app.category !== selectedCategory) return false;
      if (activeTab === 'windows' && !matchesPcOsFilter(app, pcOsFilter)) return false;
      if (!q) return true;
      return (
        app.name.toLowerCase().includes(q) ||
        app.description.toLowerCase().includes(q) ||
        app.author.toLowerCase().includes(q) ||
        app.tags.some((t) => t.toLowerCase().includes(q))
      );
    });

    if (sortBy === 'stars') {
      return [...list].sort((a, b) => (b.stars ?? -1) - (a.stars ?? -1));
    }
    if (sortBy === 'name') {
      return [...list].sort((a, b) => a.name.localeCompare(b.name));
    }
    if (sortBy === 'newest') {
      return [...list].reverse();
    }
    return list;
  }, [baseApps, selectedCategory, activeTab, pcOsFilter, searchQuery, sortBy]);

  const featuredApps = useMemo(() => {
    return [...baseApps]
      .sort((a, b) => (b.stars ?? 0) - (a.stars ?? 0))
      .slice(0, 3);
  }, [baseApps]);

  const surfaceClass =
    theme === 'oled'
      ? 'bg-black text-zinc-100'
      : theme === 'light'
        ? 'bg-slate-100 text-zinc-900'
        : 'bg-[#0e0f14] text-zinc-100';

  return (
    <div className={`h-screen w-screen flex flex-col overflow-hidden ${surfaceClass}`}>
      <TitleBar />

      <div className="flex flex-1 min-h-0">
        <Sidebar />

        <main className="flex-1 overflow-y-auto p-6 space-y-6">
          {/* Announcement / Maintenance */}
          {config.maintenanceMode && (
            <div className="p-4 rounded-2xl bg-amber-500/15 border border-amber-500/30 flex items-center gap-3 text-amber-200 text-sm">
              <AlertTriangle className="w-5 h-5 shrink-0" />
              <span>{config.maintenanceMessage || 'Store maintenance is currently in progress.'}</span>
            </div>
          )}

          {activeTab === 'downloads' ? (
            <DownloadsView />
          ) : activeTab === 'about' ? (
            <AboutView />
          ) : (
            <>
              {/* Search & Filter Header */}
              <div className="flex items-center justify-between gap-4 flex-wrap">
                <div className="relative flex-1 min-w-[260px] max-w-xl">
                  <Search className="w-4 h-4 text-zinc-400 absolute left-4 top-1/2 -translate-y-1/2" />
                  <input
                    ref={searchInputRef}
                    value={searchQuery}
                    onChange={(e) => setSearchQuery(e.target.value)}
                    placeholder="Search apps, tools, authors... (Ctrl+K)"
                    className="w-full pl-11 pr-4 py-2.5 rounded-2xl bg-[#181b26] border border-white/10 focus:border-[#7478F8] text-sm text-white placeholder:text-zinc-500 outline-none transition"
                  />
                </div>

                <div className="flex items-center gap-2 flex-wrap">
                  {activeTab === 'windows' && (
                    <div className="flex items-center bg-[#181b26] p-1 rounded-xl border border-white/10">
                      {(['Windows', 'All', 'macOS', 'Linux'] as PcOsFilter[]).map((os) => (
                        <button
                          key={os}
                          onClick={() => setPcOsFilter(os)}
                          className={`px-2.5 py-1 rounded-lg text-xs font-medium transition ${
                            pcOsFilter === os
                              ? 'bg-[#7478F8] text-white'
                              : 'text-zinc-400 hover:text-white'
                          }`}
                        >
                          {os}
                        </button>
                      ))}
                    </div>
                  )}

                  <select
                    value={sortBy}
                    onChange={(e) => setSortBy(e.target.value as SortOption)}
                    className="bg-[#181b26] text-xs text-zinc-200 px-3 py-2 rounded-xl border border-white/10 outline-none"
                  >
                    <option value="home">Featured Order</option>
                    <option value="stars">Most Starred</option>
                    <option value="newest">Recently Added</option>
                    <option value="name">Name (A-Z)</option>
                  </select>
                </div>
              </div>

              {/* Hero Banner on Discover */}
              {activeTab === 'discover' && !searchQuery && featuredApps.length > 0 && (
                <section className="rounded-3xl bg-gradient-to-br from-[#232645] via-[#1a1d2e] to-[#141620] border border-[#7478F8]/30 p-6 space-y-5">
                  <div className="flex items-center justify-between flex-wrap gap-3">
                    <div>
                      <span className="inline-flex items-center gap-1.5 text-xs font-semibold text-[#A3E635] uppercase tracking-wider">
                        <Sparkles className="w-3.5 h-3.5" />
                        Orion Store for Windows
                      </span>
                      <h1 className="text-2xl font-bold text-white mt-1">
                        Open-source software, straight from upstream
                      </h1>
                    </div>
                    <span className="inline-flex items-center gap-1.5 text-xs px-3 py-1.5 rounded-full bg-white/10 text-zinc-200">
                      <Monitor className="w-3.5 h-3.5 text-[#7478F8]" />
                      {baseApps.length} Desktop Apps
                    </span>
                  </div>

                  <div className="grid grid-cols-1 md:grid-cols-3 gap-3">
                    {featuredApps.map((app) => (
                      <button
                        key={app.id}
                        onClick={() => setSelectedApp(app)}
                        className="text-left p-3.5 rounded-2xl bg-black/25 hover:bg-black/40 border border-white/10 hover:border-[#A3E635]/40 transition flex items-center gap-3 group"
                      >
                        {app.icon ? (
                          <img
                            src={app.icon}
                            alt={app.name}
                            className="w-11 h-11 rounded-xl object-cover shrink-0"
                          />
                        ) : (
                          <div className="w-11 h-11 rounded-xl bg-[#7478F8] flex items-center justify-center font-bold text-white">
                            {app.name.slice(0, 2)}
                          </div>
                        )}
                        <div className="min-w-0 flex-1">
                          <p className="text-sm font-semibold text-white truncate group-hover:text-[#A3E635] transition">
                            {app.name}
                          </p>
                          <p className="text-xs text-zinc-400 truncate">{app.category}</p>
                        </div>
                        <ArrowUpRight className="w-4 h-4 text-zinc-500 group-hover:text-[#A3E635] transition shrink-0" />
                      </button>
                    ))}
                  </div>
                </section>
              )}

              {/* Category Chips */}
              <div className="flex items-center gap-2 overflow-x-auto pb-1">
                {categories.map((cat) => (
                  <button
                    key={cat}
                    onClick={() => setSelectedCategory(cat)}
                    className={`px-3.5 py-1.5 rounded-full text-xs font-medium shrink-0 transition border ${
                      selectedCategory === cat
                        ? 'bg-[#A3E635] text-zinc-950 border-[#A3E635] font-semibold'
                        : 'bg-[#181b26] text-zinc-300 border-white/10 hover:border-white/25'
                    }`}
                  >
                    {cat}
                  </button>
                ))}
              </div>

              {/* Error / Loading / Grid */}
              {error ? (
                <div className="p-8 rounded-3xl bg-rose-500/10 border border-rose-500/25 text-center space-y-3">
                  <p className="text-sm text-rose-200">{error}</p>
                  <button
                    onClick={() => void fetchCatalog()}
                    className="inline-flex items-center gap-2 px-4 py-2 rounded-xl bg-rose-500 text-white text-xs font-semibold"
                  >
                    <RefreshCw className="w-3.5 h-3.5" />
                    Retry
                  </button>
                </div>
              ) : loading && apps.length === 0 ? (
                <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-3 xl:grid-cols-4 gap-4">
                  {Array.from({ length: 8 }).map((_, i) => (
                    <div
                      key={i}
                      className="h-44 rounded-3xl bg-[#181b26]/70 border border-white/5 animate-pulse"
                    />
                  ))}
                </div>
              ) : filteredApps.length === 0 ? (
                <div className="p-12 rounded-3xl bg-[#181b26]/50 border border-white/10 text-center text-sm text-zinc-400">
                  No apps matched your current filters.
                </div>
              ) : (
                <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-3 xl:grid-cols-4 gap-4 pb-6">
                  {filteredApps.map((app) => (
                    <AppCard key={app.id} app={app} onSelect={setSelectedApp} />
                  ))}
                </div>
              )}
            </>
          )}
        </main>
      </div>

      {selectedApp && (
        <AppDetailModal app={selectedApp} onClose={() => setSelectedApp(null)} />
      )}
    </div>
  );
};

export default App;
