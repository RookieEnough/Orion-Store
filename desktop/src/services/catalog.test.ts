import { describe, expect, it } from 'vitest';
import {
  determineWindowsArch,
  isLikelyLinuxAsset,
  isLikelyWindowsAsset,
  matchesPcOsFilter,
  normalizePlatform,
  pickBestDesktopVariant,
  pickBestWindowsVariant,
  sanitizeAppItem
} from './catalog';

describe('Windows catalog utilities', () => {
  it('normalizes PC/Windows platforms and tags', () => {
    expect(normalizePlatform('windows')).toBe('PC');
    expect(normalizePlatform('Desktop')).toBe('PC');
    expect(normalizePlatform('Android', ['win64'])).toBe('PC');
    expect(normalizePlatform('Android', ['utility'])).toBe('Android');
  });

  it('detects Windows architectures from asset filenames', () => {
    expect(determineWindowsArch('App-Setup-x64.exe')).toBe('x64');
    expect(determineWindowsArch('App-win32-arm64.msi')).toBe('ARM64');
    expect(determineWindowsArch('App-x86-portable.zip')).toBe('x86');
    expect(determineWindowsArch('App-Installer.exe')).toBe('Universal');
  });

  it('filters Windows assets and excludes macOS/Linux/Android packages', () => {
    expect(isLikelyWindowsAsset('Orion-Setup-1.0.0.exe')).toBe(true);
    expect(isLikelyWindowsAsset('Orion-1.0.0.msi')).toBe(true);
    expect(isLikelyWindowsAsset('Orion-1.0.0.dmg')).toBe(false);
    expect(isLikelyWindowsAsset('Orion-1.0.0.AppImage')).toBe(false);
    expect(isLikelyWindowsAsset('Orion-1.0.0.apk')).toBe(false);
  });

  it('picks the best Windows variant for the host architecture', () => {
    const variants = [
      { name: 'app-x64.zip', url: 'https://example.com/x64.zip', arch: 'x64' },
      { name: 'app-arm64.exe', url: 'https://example.com/arm64.exe', arch: 'ARM64' },
      { name: 'app-x64.msi', url: 'https://example.com/x64.msi', arch: 'x64' }
    ];

    expect(pickBestWindowsVariant(variants, 'x64')?.name).toBe('app-x64.msi');
    expect(pickBestWindowsVariant(variants, 'arm64')?.name).toBe('app-arm64.exe');
  });

  it('filters Linux assets and picks the best Linux variant', () => {
    expect(isLikelyLinuxAsset('Orion-1.0.0.AppImage')).toBe(true);
    expect(isLikelyLinuxAsset('Orion-1.0.0.deb')).toBe(true);
    expect(isLikelyLinuxAsset('Orion-Setup-1.0.0.exe')).toBe(false);

    const linuxVariants = [
      { name: 'app-x64.tar.gz', url: 'https://example.com/x64.tar.gz', arch: 'x64' },
      { name: 'app-x64.deb', url: 'https://example.com/x64.deb', arch: 'x64' },
      { name: 'app-x64.AppImage', url: 'https://example.com/x64.AppImage', arch: 'x64' }
    ];
    expect(pickBestDesktopVariant(linuxVariants, 'x64', 'linux')?.name).toBe('app-x64.AppImage');
  });

  it('sanitizes raw app entries and applies PC OS filter', () => {
    const app = sanitizeAppItem(
      {
        id: 'test-win-app',
        name: 'Test Win App',
        platform: 'PC',
        githubRepo: 'Owner/Repo',
        downloadUrl: 'https://example.com/TestApp-win64.exe',
        tags: ['windows', 'utility']
      },
      { 'owner/repo': 420 }
    );

    expect(app).not.toBeNull();
    expect(app?.stars).toBe(420);
    expect(app?.platform).toBe('PC');
    expect(matchesPcOsFilter(app!, 'Windows')).toBe(true);
    expect(matchesPcOsFilter(app!, 'macOS')).toBe(false);
  });
});
