import {
  AppItem,
  AppVariant,
  PcOsFilter,
  Platform,
  StoreConfig,
  UpdateStream,
  VersionOption
} from '../types/orion';

export const CONFIG_URLS = [
  'https://raw.githubusercontent.com/RookieEnough/Orion-Data/main/config.json',
  'https://gitlab.com/Grininja/orion-data/-/raw/main/config.json',
  'https://codeberg.org/RookieZ/Orion-Data/raw/branch/main/config.json',
  'https://cdn.jsdelivr.net/gh/RookieEnough/Orion-Data@main/config.json'
] as const;

export const APPS_URLS = [
  'https://raw.githubusercontent.com/RookieEnough/Orion-Data/data/apps.json',
  'https://gitlab.com/Grininja/orion-data/-/raw/data/apps.json',
  'https://codeberg.org/RookieZ/Orion-Data/raw/branch/data/apps.json',
  'https://cdn.jsdelivr.net/gh/RookieEnough/Orion-Data@data/apps.json'
] as const;

export const STARS_URLS = [
  'https://raw.githubusercontent.com/RookieEnough/Orion-Data/data/stars.json',
  'https://cdn.jsdelivr.net/gh/RookieEnough/Orion-Data@data/stars.json'
] as const;

export const MIRROR_LABELS = ['GitHub', 'GitLab', 'Codeberg', 'JSDelivr'] as const;

const PC_TAGS = new Set(['windows', 'pc', 'desktop', 'win32', 'win64', 'linux', 'appimage']);
const WINDOWS_EXTENSIONS = ['.exe', '.msi', '.msix', '.msixbundle', '.appx', '.zip', '.7z'];
const LINUX_EXTENSIONS = ['.appimage', '.deb', '.rpm', '.flatpak', '.snap', '.tar.gz', '.tar.xz', '.zip'];
const NON_WINDOWS_HINTS = [
  '.dmg',
  '.pkg',
  '.appimage',
  '.deb',
  '.rpm',
  '.flatpak',
  '.snap',
  '.apk',
  '.apks',
  '.xapk',
  '.ipa',
  'darwin',
  'macos',
  'linux'
];
const NON_LINUX_HINTS = [
  '.exe',
  '.msi',
  '.msix',
  '.msixbundle',
  '.appx',
  '.dmg',
  '.pkg',
  '.apk',
  '.apks',
  '.xapk',
  '.ipa',
  'darwin',
  'macos',
  'win32',
  'win64',
  'windows'
];

export async function fetchJsonWithFallback<T>(
  urls: readonly string[],
  timeoutMs = 10000
): Promise<{ data: T; sourceUrl: string }> {
  let lastError: unknown;
  for (const url of urls) {
    try {
      if (window.orionDesktop?.fetchJson) {
        const data = await window.orionDesktop.fetchJson<T>(url, timeoutMs);
        return { data, sourceUrl: url };
      }
      const controller = new AbortController();
      const timer = setTimeout(() => controller.abort(), timeoutMs);
      try {
        const res = await fetch(url, { signal: controller.signal });
        if (!res.ok) throw new Error(`HTTP ${res.status}`);
        const data = (await res.json()) as T;
        return { data, sourceUrl: url };
      } finally {
        clearTimeout(timer);
      }
    } catch (err) {
      lastError = err;
    }
  }
  throw lastError instanceof Error ? lastError : new Error('All mirrors failed');
}

export function normalizePlatform(rawPlatform?: string, tags: string[] = []): Platform {
  const lower = (rawPlatform ?? '').trim().toLowerCase();
  if (lower === 'pc' || lower === 'desktop' || lower === 'windows') return 'PC';
  if (lower === 'tv') return 'TV';
  if (tags.some((t) => PC_TAGS.has(t.trim().toLowerCase()))) return 'PC';
  return 'Android';
}

export function sanitizeUrl(url?: string): string {
  const trimmed = (url ?? '').trim();
  if (!trimmed || /^javascript:/i.test(trimmed)) return '#';
  return trimmed;
}

export function formatBytes(bytes?: number | null): string {
  if (!bytes || bytes <= 0) return 'Varies';
  const units = ['B', 'KB', 'MB', 'GB', 'TB'];
  const idx = Math.min(Math.floor(Math.log(bytes) / Math.log(1024)), units.length - 1);
  const val = bytes / Math.pow(1024, idx);
  return `${Number.isInteger(val) ? val : val.toFixed(1)} ${units[idx]}`;
}

export function determineWindowsArch(fileName: string): string {
  const lower = fileName.toLowerCase();
  if (/(?:^|[^a-z0-9])(arm64|aarch64)(?:$|[^a-z0-9])/.test(lower)) return 'ARM64';
  if (/(?:^|[^a-z0-9])(x86_64|x64|amd64|win64)(?:$|[^a-z0-9])/.test(lower)) return 'x64';
  if (/(?:^|[^a-z0-9])(x86|i386|i686|win32)(?:$|[^a-z0-9])/.test(lower)) return 'x86';
  return 'Universal';
}

export function isLikelyWindowsAsset(fileName: string, url = ''): boolean {
  const hay = `${fileName} ${url}`.toLowerCase();
  if (NON_WINDOWS_HINTS.some((hint) => hay.includes(hint))) return false;
  if (WINDOWS_EXTENSIONS.some((ext) => hay.includes(ext))) return true;
  return /win(dows|32|64)?/i.test(hay);
}

export function isLikelyLinuxAsset(fileName: string, url = ''): boolean {
  const hay = `${fileName} ${url}`.toLowerCase();
  if (NON_LINUX_HINTS.some((hint) => hay.includes(hint))) return false;
  if (LINUX_EXTENSIONS.some((ext) => hay.includes(ext))) return true;
  return /\blinux\b/i.test(hay);
}

export function isLikelyDesktopAsset(
  fileName: string,
  url = '',
  systemPlatform = 'win32'
): boolean {
  return systemPlatform === 'linux'
    ? isLikelyLinuxAsset(fileName, url)
    : isLikelyWindowsAsset(fileName, url);
}

export function matchesPcOsFilter(app: AppItem, os: PcOsFilter): boolean {
  if (os === 'All' || app.platform !== 'PC') return true;
  const hay = [
    app.name,
    app.description,
    app.downloadUrl,
    ...app.tags,
    ...app.variants.map((v) => `${v.name} ${v.url}`)
  ]
    .join(' ')
    .toLowerCase();

  switch (os) {
    case 'Windows':
      return ['.exe', '.msi', '.msix', 'win32', 'win64', 'windows'].some((k) => hay.includes(k));
    case 'macOS':
      return ['.dmg', '.pkg', 'macos', 'darwin', 'osx'].some((k) => hay.includes(k));
    case 'Linux':
      return ['.appimage', '.deb', '.rpm', '.flatpak', 'linux'].some((k) => hay.includes(k));
  }
}

export function extractRepoOwnerSlug(app: AppItem): {
  host: 'github' | 'gitlab' | 'codeberg';
  repo: string;
  domain?: string;
} | null {
  if (app.githubRepo) return { host: 'github', repo: app.githubRepo.replace(/^\/+|\/+$/g, '') };
  if (app.gitlabRepo) {
    return {
      host: 'gitlab',
      repo: app.gitlabRepo.replace(/^\/+|\/+$/g, ''),
      domain: app.gitlabDomain || 'gitlab.com'
    };
  }
  if (app.codebergRepo) return { host: 'codeberg', repo: app.codebergRepo.replace(/^\/+|\/+$/g, '') };

  const repoUrl = app.repoUrl || '';
  const ghMatch = repoUrl.match(/github\.com\/([^/]+\/[^/#?]+)/i);
  if (ghMatch) return { host: 'github', repo: ghMatch[1].replace(/\.git$/, '') };
  const glMatch = repoUrl.match(/gitlab\.com\/([^/]+\/[^/#?]+)/i);
  if (glMatch) return { host: 'gitlab', repo: glMatch[1].replace(/\.git$/, ''), domain: 'gitlab.com' };
  const cbMatch = repoUrl.match(/codeberg\.org\/([^/]+\/[^/#?]+)/i);
  if (cbMatch) return { host: 'codeberg', repo: cbMatch[1].replace(/\.git$/, '') };
  return null;
}

export function detectStream(tag: string, name: string, prerelease: boolean): UpdateStream {
  const hay = `${tag} ${name}`.toLowerCase();
  if (/\b(nightly|daily|snapshot)\b/.test(hay)) return 'Nightly';
  if (/\b(alpha|canary|debug)\b/.test(hay)) return 'Alpha';
  if (prerelease || /\b(beta|preview|pre|rc)\b/.test(hay)) return 'Beta';
  return 'Stable';
}

export function sanitizeAppItem(
  raw: Record<string, unknown>,
  starsMap?: Record<string, number>
): AppItem | null {
  const name = typeof raw.name === 'string' ? raw.name.trim() : '';
  const id =
    (typeof raw.id === 'string' && raw.id.trim()) ||
    (typeof raw.packageName === 'string' && raw.packageName.trim()) ||
    name;

  if (!id || !name) return null;

  const tags = Array.isArray(raw.tags)
    ? raw.tags.filter((t): t is string => typeof t === 'string' && t.trim().length > 0)
    : [];
  const platform = normalizePlatform(
    typeof raw.platform === 'string' ? raw.platform : undefined,
    tags
  );

  const githubRepo = typeof raw.githubRepo === 'string' ? raw.githubRepo : undefined;
  const repoKey = githubRepo?.toLowerCase();
  const stars =
    typeof raw.stars === 'number'
      ? raw.stars
      : repoKey && starsMap && typeof starsMap[repoKey] === 'number'
        ? starsMap[repoKey]
        : null;

  const rawVariants = Array.isArray(raw.variants) ? raw.variants : [];
  const variants: AppVariant[] = rawVariants
    .filter((v): v is Record<string, unknown> => Boolean(v && typeof v === 'object'))
    .map((v) => {
      const vName = typeof v.name === 'string' ? v.name : '';
      const vUrl = sanitizeUrl(typeof v.url === 'string' ? v.url : '');
      return {
        arch:
          typeof v.arch === 'string' && v.arch
            ? v.arch
            : determineWindowsArch(vName || vUrl),
        url: vUrl,
        size: typeof v.size === 'number' ? v.size : null,
        name: vName || vUrl.split('/').pop() || 'installer',
        date: typeof v.date === 'string' ? v.date : undefined,
        isWindowsInstaller: isLikelyWindowsAsset(vName, vUrl)
      };
    })
    .filter((v) => v.url !== '#');

  const latestVersion =
    (typeof raw.latestVersion === 'string' && raw.latestVersion.trim()) ||
    (typeof raw.version === 'string' && raw.version.trim()) ||
    'Latest';

  return {
    id,
    name,
    description: typeof raw.description === 'string' ? raw.description : '',
    icon: sanitizeUrl(typeof raw.icon === 'string' ? raw.icon : ''),
    version: typeof raw.version === 'string' && raw.version ? raw.version : latestVersion,
    latestVersion,
    downloadUrl: sanitizeUrl(typeof raw.downloadUrl === 'string' ? raw.downloadUrl : ''),
    variants,
    availableVersions: [],
    repoUrl: typeof raw.repoUrl === 'string' ? raw.repoUrl : undefined,
    githubRepo,
    gitlabRepo: typeof raw.gitlabRepo === 'string' ? raw.gitlabRepo : undefined,
    codebergRepo: typeof raw.codebergRepo === 'string' ? raw.codebergRepo : undefined,
    gitlabDomain: typeof raw.gitlabDomain === 'string' ? raw.gitlabDomain : undefined,
    releaseKeyword: typeof raw.releaseKeyword === 'string' ? raw.releaseKeyword : undefined,
    packageName: typeof raw.packageName === 'string' ? raw.packageName : undefined,
    category:
      typeof raw.category === 'string' && raw.category.trim() ? raw.category.trim() : 'Utility',
    tags,
    platform,
    size: typeof raw.size === 'string' && raw.size ? raw.size : 'Varies',
    author: typeof raw.author === 'string' && raw.author ? raw.author : 'Open Source',
    screenshots: Array.isArray(raw.screenshots)
      ? raw.screenshots
          .filter((s): s is string => typeof s === 'string')
          .map(sanitizeUrl)
          .filter((s) => s !== '#')
      : [],
    officialSite: typeof raw.officialSite === 'string' ? raw.officialSite : undefined,
    stars,
    downloadCount: typeof raw.downloadCount === 'number' ? raw.downloadCount : null,
    releaseNotes: typeof raw.releaseNotes === 'string' ? raw.releaseNotes : undefined
  };
}

export async function loadCatalog(mirrorIndex = 0): Promise<{
  config: StoreConfig;
  apps: AppItem[];
  mirrorLabel: string;
}> {
  const orderedConfigUrls = [
    CONFIG_URLS[mirrorIndex % CONFIG_URLS.length],
    ...CONFIG_URLS.filter((_, idx) => idx !== mirrorIndex % CONFIG_URLS.length)
  ];
  const orderedAppsUrls = [
    APPS_URLS[mirrorIndex % APPS_URLS.length],
    ...APPS_URLS.filter((_, idx) => idx !== mirrorIndex % APPS_URLS.length)
  ];

  const [configResult, appsResult, starsResult] = await Promise.all([
    fetchJsonWithFallback<StoreConfig>(orderedConfigUrls).catch(() => ({
      data: {} as StoreConfig,
      sourceUrl: orderedConfigUrls[0]
    })),
    fetchJsonWithFallback<unknown[]>(orderedAppsUrls),
    fetchJsonWithFallback<Record<string, number>>(STARS_URLS).catch(() => ({
      data: {} as Record<string, number>,
      sourceUrl: STARS_URLS[0]
    }))
  ]);

  const rawList = Array.isArray(appsResult.data) ? appsResult.data : [];
  const apps = rawList
    .filter((item): item is Record<string, unknown> => Boolean(item && typeof item === 'object'))
    .map((item) => sanitizeAppItem(item, starsResult.data))
    .filter((item): item is AppItem => item !== null);

  const usedIdx = APPS_URLS.findIndex((u) => u === appsResult.sourceUrl);
  const mirrorLabel = usedIdx >= 0 ? MIRROR_LABELS[usedIdx] : 'GitHub';

  return {
    config: configResult.data,
    apps,
    mirrorLabel
  };
}

interface GitHubRelease {
  tag_name?: string;
  name?: string;
  prerelease?: boolean;
  published_at?: string;
  body?: string;
  assets?: Array<{
    name?: string;
    browser_download_url?: string;
    size?: number;
    download_count?: number;
  }>;
}

export async function fetchAppReleases(
  app: AppItem,
  systemPlatform = 'win32'
): Promise<VersionOption[]> {
  const source = extractRepoOwnerSlug(app);
  if (!source) return [];

  if (source.host === 'github') {
    const url = `https://api.github.com/repos/${source.repo}/releases?per_page=10`;
    const { data } = await fetchJsonWithFallback<GitHubRelease[]>([url], 10000);
    if (!Array.isArray(data)) return [];

    return data
      .map((rel): VersionOption | null => {
        const assets = Array.isArray(rel.assets) ? rel.assets : [];
        const variants: AppVariant[] = assets
          .filter((a) => a.browser_download_url && a.name)
          .filter((a) =>
            app.platform === 'PC'
              ? isLikelyDesktopAsset(a.name!, a.browser_download_url!, systemPlatform)
              : true
          )
          .map((a) => ({
            name: a.name!,
            url: a.browser_download_url!,
            size: typeof a.size === 'number' ? a.size : null,
            arch: determineWindowsArch(a.name!),
            date: rel.published_at,
            isWindowsInstaller: isLikelyWindowsAsset(a.name!, a.browser_download_url!)
          }));

        if (variants.length === 0) return null;
        const tag = rel.tag_name || rel.name || 'Latest';
        return {
          type: detectStream(tag, rel.name || '', Boolean(rel.prerelease)),
          version: tag.replace(/^v/i, ''),
          tag,
          date: rel.published_at ? rel.published_at.slice(0, 10) : '',
          notes: rel.body || '',
          variants
        };
      })
      .filter((v): v is VersionOption => v !== null);
  }

  if (source.host === 'codeberg') {
    const url = `https://codeberg.org/api/v1/repos/${source.repo}/releases?limit=10`;
    const { data } = await fetchJsonWithFallback<GitHubRelease[]>([url], 10000);
    if (!Array.isArray(data)) return [];

    return data
      .map((rel): VersionOption | null => {
        const assets = Array.isArray(rel.assets) ? rel.assets : [];
        const variants: AppVariant[] = assets
          .filter((a) => a.browser_download_url && a.name)
          .map((a) => ({
            name: a.name!,
            url: a.browser_download_url!,
            size: typeof a.size === 'number' ? a.size : null,
            arch: determineWindowsArch(a.name!),
            date: rel.published_at,
            isWindowsInstaller: isLikelyWindowsAsset(a.name!, a.browser_download_url!)
          }));

        if (variants.length === 0) return null;
        const tag = rel.tag_name || rel.name || 'Latest';
        return {
          type: detectStream(tag, rel.name || '', Boolean(rel.prerelease)),
          version: tag.replace(/^v/i, ''),
          tag,
          date: rel.published_at ? rel.published_at.slice(0, 10) : '',
          notes: rel.body || '',
          variants
        };
      })
      .filter((v): v is VersionOption => v !== null);
  }

  return [];
}

export function pickBestDesktopVariant(
  variants: AppVariant[],
  systemArch: string,
  systemPlatform = 'win32'
): AppVariant | undefined {
  if (variants.length === 0) return undefined;
  const preferredArch = systemArch === 'arm64' ? 'ARM64' : 'x64';
  const extScore = (name: string) => {
    const l = name.toLowerCase();
    if (systemPlatform === 'linux') {
      if (l.endsWith('.appimage')) return 5;
      if (l.endsWith('.deb')) return 4;
      if (l.endsWith('.rpm')) return 3;
      if (l.endsWith('.flatpak') || l.endsWith('.snap')) return 2;
      if (l.endsWith('.tar.gz') || l.endsWith('.tar.xz') || l.endsWith('.zip')) return 1;
      return 0;
    }
    if (l.endsWith('.msix') || l.endsWith('.msixbundle')) return 4;
    if (l.endsWith('.msi')) return 3;
    if (l.endsWith('.exe')) return 2;
    if (l.endsWith('.zip') || l.endsWith('.7z')) return 1;
    return 0;
  };

  return [...variants].sort((a, b) => {
    const aArch = a.arch === preferredArch ? 2 : a.arch === 'Universal' ? 1 : 0;
    const bArch = b.arch === preferredArch ? 2 : b.arch === 'Universal' ? 1 : 0;
    if (aArch !== bArch) return bArch - aArch;
    return extScore(b.name) - extScore(a.name);
  })[0];
}

export function pickBestWindowsVariant(
  variants: AppVariant[],
  systemArch: string
): AppVariant | undefined {
  return pickBestDesktopVariant(variants, systemArch, 'win32');
}
