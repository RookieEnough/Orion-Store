import React from 'react';
import { Download, FolderOpen, Play, XCircle, CheckCircle2, AlertCircle } from 'lucide-react';
import { useStore } from '../store/useStore';
import { formatBytes } from '../services/catalog';

export const DownloadsView: React.FC = () => {
  const { downloads, downloadsDir, cancelDownload } = useStore();

  return (
    <div className="space-y-6">
      <div className="flex items-center justify-between flex-wrap gap-3">
        <div>
          <h1 className="text-2xl font-bold text-white">Downloads</h1>
          <p className="text-sm text-zinc-400 mt-1">
            {downloadsDir ? `Saved to ${downloadsDir}` : 'Manage your Windows installers and packages'}
          </p>
        </div>
      </div>

      {downloads.length === 0 ? (
        <div className="rounded-3xl border border-white/10 bg-[#161923]/60 p-12 text-center space-y-3">
          <Download className="w-10 h-10 text-[#7478F8] mx-auto" />
          <h2 className="text-lg font-semibold text-white">No downloads yet</h2>
          <p className="text-sm text-zinc-400 max-w-md mx-auto">
            Browse the Windows catalog and click Download on any app to fetch its installer directly.
          </p>
        </div>
      ) : (
        <div className="space-y-3">
          {downloads.map((task) => {
            const pct =
              task.totalBytes > 0
                ? Math.min(100, Math.round((task.receivedBytes / task.totalBytes) * 100))
                : 0;

            return (
              <div
                key={task.id}
                className="p-4 rounded-2xl bg-[#181b26] border border-white/10 flex items-center justify-between gap-4"
              >
                <div className="flex items-center gap-3.5 min-w-0 flex-1">
                  {task.appIcon ? (
                    <img
                      src={task.appIcon}
                      alt={task.appName}
                      className="w-12 h-12 rounded-2xl object-cover shrink-0"
                    />
                  ) : (
                    <div className="w-12 h-12 rounded-2xl bg-[#7478F8]/20 flex items-center justify-center text-white font-bold">
                      {task.appName.slice(0, 2).toUpperCase()}
                    </div>
                  )}

                  <div className="min-w-0 flex-1">
                    <div className="flex items-center gap-2">
                      <p className="font-semibold text-sm text-white truncate">{task.appName}</p>
                      <span className="text-[11px] text-zinc-400">v{task.version}</span>
                    </div>
                    <p className="text-xs text-zinc-400 truncate mt-0.5">{task.fileName}</p>

                    {task.status === 'downloading' && (
                      <div className="mt-2 space-y-1">
                        <div className="h-1.5 rounded-full bg-white/10 overflow-hidden">
                          <div
                            className="h-full bg-gradient-to-r from-[#7478F8] to-[#A3E635] transition-all"
                            style={{ width: `${pct || 25}%` }}
                          />
                        </div>
                        <p className="text-[11px] text-zinc-400">
                          {formatBytes(task.receivedBytes)}
                          {task.totalBytes ? ` / ${formatBytes(task.totalBytes)} (${pct}%)` : ''}
                        </p>
                      </div>
                    )}

                    {task.status === 'completed' && (
                      <p className="text-xs text-[#A3E635] flex items-center gap-1 mt-1">
                        <CheckCircle2 className="w-3.5 h-3.5" />
                        Ready · {formatBytes(task.totalBytes || task.receivedBytes)}
                      </p>
                    )}

                    {(task.status === 'failed' || task.status === 'cancelled') && (
                      <p className="text-xs text-rose-400 flex items-center gap-1 mt-1">
                        <AlertCircle className="w-3.5 h-3.5" />
                        {task.error || task.status}
                      </p>
                    )}
                  </div>
                </div>

                <div className="flex items-center gap-2 shrink-0">
                  {task.status === 'downloading' && (
                    <button
                      onClick={() => void cancelDownload(task.id)}
                      className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded-xl bg-rose-500/15 hover:bg-rose-500/25 text-rose-300 text-xs transition"
                    >
                      <XCircle className="w-3.5 h-3.5" />
                      Cancel
                    </button>
                  )}

                  {task.status === 'completed' && task.filePath && (
                    <>
                      <button
                        onClick={() => void window.orionDesktop?.openPath(task.filePath!)}
                        className="inline-flex items-center gap-1.5 px-3.5 py-2 rounded-xl bg-[#A3E635] hover:bg-[#b5f050] text-zinc-950 font-semibold text-xs transition"
                      >
                        <Play className="w-3.5 h-3.5" />
                        Install
                      </button>
                      <button
                        onClick={() => void window.orionDesktop?.showInFolder(task.filePath!)}
                        className="p-2 rounded-xl bg-white/10 hover:bg-white/15 text-zinc-200 transition"
                        title="Show in Folder"
                      >
                        <FolderOpen className="w-4 h-4" />
                      </button>
                    </>
                  )}
                </div>
              </div>
            );
          })}
        </div>
      )}
    </div>
  );
};
