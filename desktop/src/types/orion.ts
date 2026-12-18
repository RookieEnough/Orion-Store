export type Platform = 'Android' | 'PC' | 'TV';
export type UpdateStream = 'Stable' | 'Beta' | 'Alpha' | 'Nightly';
export type PcOsFilter = 'All' | 'Windows' | 'macOS' | 'Linux';
export type SortOption = 'home' | 'newest' | 'stars' | 'name';
export type ThemeMode = 'dark' | 'oled' | 'light';
export type NavTab = 'discover' | 'windows' | 'all' | 'downloads' | 'about';

export interface AppVariant {
  arch: string;
  url: string;
  size?: number | null;
  name: string;
  date?: string;
  isWindowsInstaller?: boolean;
}

export interface VersionOption {
  type: UpdateStream;
  version: string;
  date: string;
  variants: AppVariant[];
  tag?: string;
  notes?: string;
}

export interface AppItem {
  id: string;
  name: string;
  description: string;
  icon: string;
  version: string;
  latestVersion: string;
  downloadUrl: string;
  variants: AppVariant[];
  availableVersions: VersionOption[];
  repoUrl?: string;
  githubRepo?: string;
  gitlabRepo?: string;
  codebergRepo?: string;
  gitlabDomain?: string;
  releaseKeyword?: string;
  packageName?: string;
  category: string;
  tags: string[];
  platform: Platform;
  size: string;
  author: string;
  screenshots: string[];
  officialSite?: string;
  stars?: number | null;
  downloadCount?: number | null;
  releaseNotes?: string;
}

export interface FAQItem {
  question: string;
  answer: string;
  icon?: string;
}

export interface Notice {
  id: string;
  title: string;
  message: string;
  show: boolean;
}

export interface SocialLinks {
  github?: string;
  x?: string;
  discord?: string;
  coffee?: string;
}

export interface DonationConfig {
  kofiUrl?: string;
  upiId?: string;
  paypalUrl?: string;
}

export interface StoreConfig {
  appsJsonUrl?: string;
  mirrorJsonUrl?: string;
  maintenanceMode?: boolean;
  maintenanceMessage?: string;
  announcement?: string;
  notice?: Notice;
  socials?: SocialLinks;
  donation?: DonationConfig;
  faqs?: FAQItem[];
  supportEmail?: string;
}

export interface DownloadTask {
  id: string;
  appId: string;
  appName: string;
  appIcon: string;
  version: string;
  fileName: string;
  url: string;
  status: 'downloading' | 'completed' | 'failed' | 'cancelled';
  receivedBytes: number;
  totalBytes: number;
  filePath?: string;
  error?: string;
  startedAt: number;
}

export interface OrionDesktopAPI {
  minimize: () => Promise<void>;
  toggleMaximize: () => Promise<boolean>;
  close: () => Promise<void>;
  isMaximized: () => Promise<boolean>;
  onMaximizedChanged: (cb: (maximized: boolean) => void) => () => void;
  getSystemInfo: () => Promise<{
    platform: string;
    arch: string;
    osRelease: string;
    downloadsDir: string;
  }>;
  openExternal: (url: string) => Promise<boolean>;
  openPath: (filePath: string) => Promise<string>;
  showInFolder: (filePath: string) => Promise<boolean>;
  fetchJson: <T = unknown>(url: string, timeoutMs?: number) => Promise<T>;
  startDownload: (payload: {
    id: string;
    url: string;
    fileName?: string;
  }) => Promise<{ filePath: string; totalBytes: number }>;
  cancelDownload: (id: string) => Promise<boolean>;
  onDownloadProgress: (
    cb: (event: {
      id: string;
      status: 'downloading' | 'completed' | 'failed' | 'cancelled';
      receivedBytes: number;
      totalBytes: number;
      filePath?: string;
      error?: string;
    }) => void
  ) => () => void;
}

declare global {
  interface Window {
    orionDesktop?: OrionDesktopAPI;
  }
}
