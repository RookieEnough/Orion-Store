import React, { useEffect, useMemo, useState } from 'react';
import {
  X,
  Download,
  ExternalLink,
  Star,
  FolderOpen,
  Play,
  Loader2,
  GitBranch,
  Globe,
  CheckCircle2
} from 'lucide-react';
import { AppItem, AppVariant, VersionOption } from '../types/orion';
import {
  fetchAppReleases,
  formatBytes,
  pickBestDesktopVariant
} from '../services/catalog';
import { useStore } from '../store/useStore';

interface AppDetailModalProps {
  app: AppItem;
  onClose: () => void;
}

export const AppDetailModal: React.FC<AppDetailModalProps> = ({ app, onClose }) => {
  const { systemPlatform, systemArch, startDownload, downloads } = useStore();
  const osLabel = systemPlatform === 'linux' ? 'Linux' : 'Windows';
  const [versions, setVersions] = useState<VersionOption[]>(app.availableVersions);
  const [loadingReleases, setLoadingReleases] = useState(false);
  const [selectedVersionIdx, setSelectedVersionIdx] = useState(0);
  const [selectedVariant, setSelectedVariant] = useState<AppVariant | undefined>(() =>
    pickBestDesktopVariant(app.variants, systemArch, systemPlatform)
  );

  useEffect(() => {
    let cancelled = false;
    setLoadingReleases(true);
    fetchAppReleases(app, systemPlatform)
      .then((fetched) => {
        if (cancelled) return;
        if (fetched.length > 0) {
          setVersions(fetched);
          setSelectedVersionIdx(0);
          setSelectedVariant(
            pickBestDesktopVariant(fetched[0].variants, systemArch, systemPlatform)
          );
        }
      })
      .catch(() => undefined)
      .finally(() => {
        if (!cancelled) setLoadingReleases(false);
      });
    return () => {
      cancelled = true;
    };
  }, [app, systemArch, systemPlatform]);

  const activeVersion = versions[selectedVersionIdx];
  const variants = activeVersion?.variants ?? app.variants;

  useEffect(() => {
    if (variants.length > 0 && (!selectedVariant || !variants.some((v) => v.url === selectedVariant.url))) {
      setSelectedVariant(pickBestDesktopVariant(variants, systemArch, systemPlatform));
    }
  }, [variants, selectedVariant, systemArch, systemPlatform]);

  const downloadUrl = selectedVariant?.url || (app.downloadUrl !== '#' ? app.downloadUrl : '');
  const latestTask = useMemo(
    () => downloads.find((d) => d.appId === app.id),
    [downloads, app.id]
  );

  const handleDownload = () => {
    if (!downloadUrl) return;
    void startDownload(
      app,
      downloadUrl,
      selectedVariant?.name,
      activeVersion?.version || app.latestVersion
    );
  };

  const openExternal = (url?: string) => {
    if (!url || url === '#') return;
    if (window.orionDesktop?.openExternal) {
      void window.orionDesktop.openExternal(url);
    } else {
      window.open(url, '_blank', 'noopener,noreferrer');
    }
  };

  return (
    <div
      className="fixed inset-0 z-50 bg-black/70 backdrop-blur-sm flex items-center justify-center p-6"
      onClick={onClose}
    >
      <div
        className="w-full max-w-3xl max-h-[88vh] overflow-y-auto rounded-3xl bg-[#161923] border border-white/15 shadow-2xl p-6 space-y-6"
        onClick={(e) => e.stopPropagation()}
      >
        {/* Header */}
        <div className="flex items-start justify-between gap-4">
          <div className="flex items-center gap-4">
            {app.icon ? (
              <img
                src={app.icon}
                alt={app.name}
                className="w-20 h-20 rounded-3xl object-cover bg-white/5 shadow-lg"
              />
            ) : (
              <div className="w-20 h-20 rounded-3xl bg-gradient-to-br from-[#7478F8] to-[#3F40C0] flex items-center justify-center text-white font-bold text-2xl">
                {app.name.slice(0, 2).toUpperCase()}
              </div>
            )}
            <div>
              <h2 className="text-2xl font-bold text-white">{app.name}</h2>
              <p className="text-sm text-zinc-400 mt-0.5">{app.author}</p>
              <div className="flex items-center gap-2 mt-2 flex-wrap">
                <span className="text-xs px-2.5 py-0.5 rounded-full bg-[#7478F8]/20 text-[#b4b7ff] border border-[#7478F8]/30">
                  {app.category}
                </span>
                <span className="text-xs px-2.5 py-0.5 rounded-full bg-white/10 text-zinc-300">
                  {app.platform}
                </span>
                {typeof app.stars === 'number' && (
                  <span className="text-xs flex items-center gap-1 px-2.5 py-0.5 rounded-full bg-amber-500/10 text-amber-300 border border-amber-500/20">
                    <Star className="w-3 h-3 fill-amber-300" />
                    {app.stars.toLocaleString()}
                  </span>
                )}
              </div>
            </div>
          </div>

          <button
            onClick={onClose}
            className="p-2 rounded-full bg-white/5 hover:bg-white/10 text-zinc-400 hover:text-white transition"
          >
            <X className="w-5 h-5" />
          </button>
        </div>

        {/* Download & Variant Controls */}
        <div className="p-4 rounded-2xl bg-white/5 border border-white/10 space-y-4">
          <div className="flex items-center justify-between flex-wrap gap-3">
            <div className="flex items-center gap-2">
              <span className="text-xs font-medium text-zinc-400">Release:</span>
              {loadingReleases ? (
                <span className="inline-flex items-center gap-1.5 text-xs text-zinc-300">
                  <Loader2 className="w-3.5 h-3.5 animate-spin text-[#7478F8]" />
                  Checking upstream releases...
                </span>
              ) : versions.length > 0 ? (
                <select
                  value={selectedVersionIdx}
                  onChange={(e) => setSelectedVersionIdx(Number(e.target.value))}
                  className="bg-[#0e0f14] text-xs text-white px-3 py-1.5 rounded-xl border border-white/15 outline-none"
                >
                  {versions.map((v, idx) => (
                    <option key={`${v.tag}-${idx}`} value={idx}>
                      {v.type} · v{v.version} {v.date ? `(${v.date})` : ''}
                    </option>
                  ))}
                </select>
              ) : (
                <span className="text-xs font-semibold text-white">v{app.latestVersion}</span>
              )}
            </div>

            <div className="flex items-center gap-2">
              {app.repoUrl && (
                <button
                  onClick={() => openExternal(app.repoUrl)}
                  className="inline-flex items-center gap-1.5 text-xs px-3 py-1.5 rounded-xl bg-white/5 hover:bg-white/10 text-zinc-200 border border-white/10 transition"
                >
                  <GitBranch className="w-3.5 h-3.5" />
                  Source
                </button>
              )}
              {app.officialSite && (
                <button
                  onClick={() => openExternal(app.officialSite)}
                  className="inline-flex items-center gap-1.5 text-xs px-3 py-1.5 rounded-xl bg-white/5 hover:bg-white/10 text-zinc-200 border border-white/10 transition"
                >
                  <Globe className="w-3.5 h-3.5" />
                  Website
                </button>
              )}
            </div>
          </div>

          {variants.length > 0 && (
            <div className="space-y-2">
              <p className="text-xs font-medium text-zinc-400">
                Installer / Asset ({variants.length} available):
              </p>
              <div className="grid grid-cols-1 sm:grid-cols-2 gap-2">
                {variants.map((variant) => {
                  const isSelected = selectedVariant?.url === variant.url;
                  return (
                    <button
                      key={variant.url}
                      onClick={() => setSelectedVariant(variant)}
                      className={`text-left px-3 py-2 rounded-xl border text-xs transition flex items-center justify-between gap-2 ${
                        isSelected
                          ? 'bg-[#7478F8]/20 border-[#7478F8] text-white'
                          : 'bg-[#0e0f14]/60 border-white/10 text-zinc-300 hover:border-white/25'
                      }`}
                    >
                      <span className="truncate font-medium">{variant.name}</span>
                      <span className="shrink-0 text-[11px] text-zinc-400">
                        {variant.arch} · {formatBytes(variant.size)}
                      </span>
                    </button>
                  );
                })}
              </div>
            </div>
          )}

          {/* Action bar */}
          <div className="flex items-center gap-3 pt-1 flex-wrap">
            <button
              onClick={handleDownload}
              disabled={!downloadUrl || latestTask?.status === 'downloading'}
              className="inline-flex items-center gap-2 px-5 py-2.5 rounded-2xl bg-[#A3E635] hover:bg-[#b5f050] disabled:opacity-50 text-zinc-950 font-bold text-sm transition shadow-lg shadow-[#A3E635]/20"
            >
              <Download className="w-4 h-4" />
              {latestTask?.status === 'downloading'
                ? 'Downloading...'
                : `Download for ${osLabel}`}
            </button>

            {latestTask?.status === 'completed' && latestTask.filePath && (
              <>
                <button
                  onClick={() => void window.orionDesktop?.openPath(latestTask.filePath!)}
                  className="inline-flex items-center gap-2 px-4 py-2.5 rounded-2xl bg-[#7478F8] hover:bg-[#8589ff] text-white font-semibold text-sm transition"
                >
                  <Play className="w-4 h-4" />
                  Launch Installer
                </button>
                <button
                  onClick={() => void window.orionDesktop?.showInFolder(latestTask.filePath!)}
                  className="inline-flex items-center gap-2 px-3.5 py-2.5 rounded-2xl bg-white/10 hover:bg-white/15 text-zinc-200 text-sm transition"
                >
                  <FolderOpen className="w-4 h-4" />
                  Folder
                </button>
              </>
            )}

            {downloadUrl && (
              <button
                onClick={() => openExternal(downloadUrl)}
                className="inline-flex items-center gap-1.5 px-3 py-2.5 rounded-2xl bg-white/5 hover:bg-white/10 text-zinc-300 text-xs transition ml-auto"
              >
                <ExternalLink className="w-3.5 h-3.5" />
                Open in Browser
              </button>
            )}
          </div>

          {latestTask?.status === 'downloading' && (
            <div className="space-y-1">
              <div className="h-2 rounded-full bg-white/10 overflow-hidden">
                <div
                  className="h-full bg-gradient-to-r from-[#7478F8] to-[#A3E635] transition-all"
                  style={{
                    width: latestTask.totalBytes
                      ? `${Math.min(100, Math.round((latestTask.receivedBytes / latestTask.totalBytes) * 100))}%`
                      : '35%'
                  }}
                />
              </div>
              <p className="text-[11px] text-zinc-400">
                {formatBytes(latestTask.receivedBytes)}
                {latestTask.totalBytes ? ` / ${formatBytes(latestTask.totalBytes)}` : ''}
              </p>
            </div>
          )}

          {latestTask?.status === 'completed' && (
            <p className="text-xs text-[#A3E635] flex items-center gap-1.5">
              <CheckCircle2 className="w-4 h-4" />
              Saved to {latestTask.filePath}
            </p>
          )}
        </div>

        {/* Description */}
        <div className="space-y-2">
          <h3 className="text-sm font-semibold text-white">About</h3>
          <p className="text-sm text-zinc-300 leading-relaxed whitespace-pre-line">
            {app.description || 'No description provided.'}
          </p>
        </div>

        {/* Screenshots */}
        {app.screenshots.length > 0 && (
          <div className="space-y-2">
            <h3 className="text-sm font-semibold text-white">Screenshots</h3>
            <div className="flex gap-3 overflow-x-auto pb-2">
              {app.screenshots.map((src, idx) => (
                <img
                  key={`${src}-${idx}`}
                  src={src}
                  alt={`${app.name} screenshot ${idx + 1}`}
                  loading="lazy"
                  className="h-52 rounded-2xl object-cover border border-white/10 shrink-0"
                />
              ))}
            </div>
          </div>
        )}

        {/* Release Notes */}
        {(activeVersion?.notes || app.releaseNotes) && (
          <div className="space-y-2">
            <h3 className="text-sm font-semibold text-white">Release Notes</h3>
            <pre className="text-xs text-zinc-300 bg-[#0e0f14] p-4 rounded-2xl border border-white/10 whitespace-pre-wrap font-sans leading-relaxed max-h-60 overflow-y-auto">
              {activeVersion?.notes || app.releaseNotes}
            </pre>
          </div>
        )}
      </div>
    </div>
  );
};
