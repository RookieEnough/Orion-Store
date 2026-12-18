import { create } from 'zustand';
import {
  AppItem,
  DownloadTask,
  NavTab,
  PcOsFilter,
  SortOption,
  StoreConfig,
  ThemeMode
} from '../types/orion';
import { loadCatalog } from '../services/catalog';

interface OrionState {
  apps: AppItem[];
  config: StoreConfig;
  mirrorLabel: string;
  mirrorIndex: number;
  loading: boolean;
  error: string | null;

  activeTab: NavTab;
  searchQuery: string;
  selectedCategory: string;
  pcOsFilter: PcOsFilter;
  sortBy: SortOption;
  theme: ThemeMode;
  selectedApp: AppItem | null;

  systemPlatform: string;
  systemArch: string;
  downloadsDir: string;
  downloads: DownloadTask[];

  setActiveTab: (tab: NavTab) => void;
  setSearchQuery: (q: string) => void;
  setSelectedCategory: (cat: string) => void;
  setPcOsFilter: (os: PcOsFilter) => void;
  setSortBy: (sort: SortOption) => void;
  setTheme: (theme: ThemeMode) => void;
  setMirrorIndex: (idx: number) => void;
  setSelectedApp: (app: AppItem | null) => void;
  setSystemInfo: (info: { platform: string; arch: string; downloadsDir: string }) => void;

  fetchCatalog: () => Promise<void>;
  startDownload: (app: AppItem, url: string, fileName?: string, version?: string) => Promise<void>;
  cancelDownload: (id: string) => Promise<void>;
  updateDownloadProgress: (payload: {
    id: string;
    status: DownloadTask['status'];
    receivedBytes: number;
    totalBytes: number;
    filePath?: string;
    error?: string;
  }) => void;
}

export const useStore = create<OrionState>((set, get) => ({
  apps: [],
  config: {},
  mirrorLabel: 'GitHub',
  mirrorIndex: 0,
  loading: true,
  error: null,

  activeTab: 'discover',
  searchQuery: '',
  selectedCategory: 'All',
  pcOsFilter: 'Windows',
  sortBy: 'home',
  theme: 'dark',
  selectedApp: null,

  systemPlatform: 'win32',
  systemArch: 'x64',
  downloadsDir: '',
  downloads: [],

  setActiveTab: (activeTab) => set({ activeTab }),
  setSearchQuery: (searchQuery) => set({ searchQuery }),
  setSelectedCategory: (selectedCategory) => set({ selectedCategory }),
  setPcOsFilter: (pcOsFilter) => set({ pcOsFilter }),
  setSortBy: (sortBy) => set({ sortBy }),
  setTheme: (theme) => set({ theme }),
  setMirrorIndex: (mirrorIndex) => {
    set({ mirrorIndex });
    void get().fetchCatalog();
  },
  setSelectedApp: (selectedApp) => set({ selectedApp }),
  setSystemInfo: ({ platform, arch, downloadsDir }) =>
    set({
      systemPlatform: platform,
      systemArch: arch,
      downloadsDir,
      pcOsFilter: platform === 'linux' ? 'Linux' : 'Windows'
    }),

  fetchCatalog: async () => {
    set({ loading: true, error: null });
    try {
      const { config, apps, mirrorLabel } = await loadCatalog(get().mirrorIndex);
      set({ config, apps, mirrorLabel, loading: false });
    } catch (err) {
      set({
        loading: false,
        error: err instanceof Error ? err.message : 'Failed to load Orion catalog'
      });
    }
  },

  startDownload: async (app, url, fileName, version) => {
    const id = `${app.id}-${Date.now()}`;
    const resolvedName =
      fileName || url.split('/').pop()?.split('?')[0] || `${app.name}-setup.exe`;

    const task: DownloadTask = {
      id,
      appId: app.id,
      appName: app.name,
      appIcon: app.icon,
      version: version || app.latestVersion,
      fileName: resolvedName,
      url,
      status: 'downloading',
      receivedBytes: 0,
      totalBytes: 0,
      startedAt: Date.now()
    };

    set((state) => ({ downloads: [task, ...state.downloads] }));

    if (window.orionDesktop?.startDownload) {
      try {
        const res = await window.orionDesktop.startDownload({
          id,
          url,
          fileName: resolvedName
        });
        set((state) => ({
          downloads: state.downloads.map((d) =>
            d.id === id
              ? {
                  ...d,
                  status: 'completed',
                  receivedBytes: res.totalBytes,
                  totalBytes: res.totalBytes,
                  filePath: res.filePath
                }
              : d
          )
        }));
      } catch (err) {
        set((state) => ({
          downloads: state.downloads.map((d) =>
            d.id === id && d.status === 'downloading'
              ? {
                  ...d,
                  status: 'failed',
                  error: err instanceof Error ? err.message : 'Download failed'
                }
              : d
          )
        }));
      }
    } else if (window.orionDesktop?.openExternal) {
      await window.orionDesktop.openExternal(url);
    } else {
      window.open(url, '_blank', 'noopener,noreferrer');
    }
  },

  cancelDownload: async (id) => {
    if (window.orionDesktop?.cancelDownload) {
      await window.orionDesktop.cancelDownload(id);
    }
    set((state) => ({
      downloads: state.downloads.map((d) =>
        d.id === id ? { ...d, status: 'cancelled' } : d
      )
    }));
  },

  updateDownloadProgress: (payload) => {
    set((state) => ({
      downloads: state.downloads.map((d) =>
        d.id === payload.id
          ? {
              ...d,
              status: payload.status,
              receivedBytes: payload.receivedBytes,
              totalBytes: payload.totalBytes,
              filePath: payload.filePath ?? d.filePath,
              error: payload.error ?? d.error
            }
          : d
      )
    }));
  }
}));
