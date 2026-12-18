import { app, BrowserWindow, ipcMain, shell } from 'electron';
import * as fs from 'node:fs';
import * as os from 'node:os';
import * as path from 'node:path';
import { Readable } from 'node:stream';
import { pipeline } from 'node:stream/promises';

let mainWindow: BrowserWindow | null = null;
const activeDownloads = new Map<string, AbortController>();

if (process.platform === 'linux') {
  app.commandLine.appendSwitch('ozone-platform-hint', 'auto');
}

function getDownloadsDir(): string {
  const dir = path.join(app.getPath('downloads'), 'Orion Store');
  fs.mkdirSync(dir, { recursive: true });
  return dir;
}

function sanitizeFileName(name: string): string {
  const cleaned = name.replace(/[<>:"/\\|?*\x00-\x1f]/g, '_').trim();
  return cleaned || 'orion-download.bin';
}

function deriveFileName(url: string, fallbackName?: string): string {
  if (fallbackName && fallbackName.trim()) {
    return sanitizeFileName(fallbackName);
  }
  try {
    const parsed = new URL(url);
    const base = path.basename(parsed.pathname);
    if (base && base !== '/') {
      return sanitizeFileName(decodeURIComponent(base));
    }
  } catch {
    // ignore invalid URL
  }
  return 'orion-installer.exe';
}

function createWindow(): void {
  const isDev = !app.isPackaged && Boolean(process.env.VITE_DEV_SERVER_URL);
  const iconPath = path.join(__dirname, '..', 'assets', 'icon.png');

  mainWindow = new BrowserWindow({
    width: 1280,
    height: 840,
    minWidth: 960,
    minHeight: 640,
    backgroundColor: '#0e0f14',
    title: 'Orion Store',
    icon: fs.existsSync(iconPath) ? iconPath : undefined,
    frame: false,
    titleBarStyle: 'hidden',
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: true
    }
  });

  mainWindow.on('maximize', () => {
    mainWindow?.webContents.send('window:maximized-changed', true);
  });
  mainWindow.on('unmaximize', () => {
    mainWindow?.webContents.send('window:maximized-changed', false);
  });

  if (isDev && process.env.VITE_DEV_SERVER_URL) {
    void mainWindow.loadURL(process.env.VITE_DEV_SERVER_URL);
  } else {
    void mainWindow.loadFile(path.join(__dirname, '..', 'dist', 'index.html'));
  }

  mainWindow.webContents.setWindowOpenHandler(({ url }) => {
    if (/^https?:\/\//i.test(url)) {
      void shell.openExternal(url);
    }
    return { action: 'deny' };
  });
}

const gotLock = app.requestSingleInstanceLock();
if (!gotLock) {
  app.quit();
} else {
  app.on('second-instance', () => {
    if (mainWindow) {
      if (mainWindow.isMinimized()) mainWindow.restore();
      mainWindow.focus();
    }
  });

  app.whenReady().then(() => {
    createWindow();
    app.on('activate', () => {
      if (BrowserWindow.getAllWindows().length === 0) createWindow();
    });
  });

  app.on('window-all-closed', () => {
    if (process.platform !== 'darwin') app.quit();
  });
}

// --- Window controls ---
ipcMain.handle('window:minimize', () => mainWindow?.minimize());
ipcMain.handle('window:maximize-toggle', () => {
  if (!mainWindow) return false;
  if (mainWindow.isMaximized()) mainWindow.unmaximize();
  else mainWindow.maximize();
  return mainWindow.isMaximized();
});
ipcMain.handle('window:close', () => mainWindow?.close());
ipcMain.handle('window:is-maximized', () => mainWindow?.isMaximized() ?? false);

// --- System & external ---
ipcMain.handle('system:info', () => ({
  platform: process.platform,
  arch: process.arch,
  osRelease: os.release(),
  downloadsDir: getDownloadsDir()
}));

ipcMain.handle('shell:open-external', async (_event, url: string) => {
  if (/^https?:\/\//i.test(url)) {
    await shell.openExternal(url);
    return true;
  }
  return false;
});

ipcMain.handle('shell:open-path', async (_event, filePath: string) => {
  if (!filePath || !fs.existsSync(filePath)) return 'File not found';
  if (process.platform === 'linux' && filePath.toLowerCase().endsWith('.appimage')) {
    fs.chmodSync(filePath, 0o755);
  }
  return shell.openPath(filePath);
});

ipcMain.handle('shell:show-in-folder', (_event, filePath: string) => {
  if (filePath && fs.existsSync(filePath)) {
    shell.showItemInFolder(filePath);
    return true;
  }
  return false;
});

// --- Network JSON fetch (bypasses renderer CORS) ---
ipcMain.handle('net:fetch-json', async (_event, url: string, timeoutMs = 10000) => {
  if (!/^https?:\/\//i.test(url)) {
    throw new Error('Only HTTP(S) URLs are supported');
  }
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  try {
    const res = await fetch(url, {
      signal: controller.signal,
      headers: {
        'User-Agent': 'OrionStore-Windows/1.0',
        Accept: 'application/json'
      }
    });
    if (!res.ok) {
      throw new Error(`HTTP ${res.status} ${res.statusText}`);
    }
    return await res.json();
  } finally {
    clearTimeout(timer);
  }
});

// --- Streaming download manager ---
ipcMain.handle(
  'download:start',
  async (
    _event,
    payload: { id: string; url: string; fileName?: string }
  ): Promise<{ filePath: string; totalBytes: number }> => {
    const { id, url, fileName } = payload;
    if (!/^https?:\/\//i.test(url)) {
      throw new Error('Invalid download URL');
    }

    const controller = new AbortController();
    activeDownloads.set(id, controller);

    const targetDir = getDownloadsDir();
    const resolvedName = deriveFileName(url, fileName);
    const destPath = path.join(targetDir, resolvedName);
    const tempPath = `${destPath}.part`;

    const sendProgress = (data: {
      id: string;
      status: 'downloading' | 'completed' | 'failed' | 'cancelled';
      receivedBytes: number;
      totalBytes: number;
      filePath?: string;
      error?: string;
    }) => {
      mainWindow?.webContents.send('download:progress', data);
    };

    try {
      const response = await fetch(url, {
        signal: controller.signal,
        headers: { 'User-Agent': 'OrionStore-Windows/1.0' }
      });

      if (!response.ok || !response.body) {
        throw new Error(`Download failed with HTTP ${response.status}`);
      }

      const totalBytes = Number(response.headers.get('content-length') || 0);
      let receivedBytes = 0;
      let lastEmit = 0;

      const bodyStream = Readable.fromWeb(response.body as never);
      bodyStream.on('data', (chunk: Buffer) => {
        receivedBytes += chunk.length;
        const now = Date.now();
        if (now - lastEmit > 120) {
          lastEmit = now;
          sendProgress({
            id,
            status: 'downloading',
            receivedBytes,
            totalBytes
          });
        }
      });

      const fileStream = fs.createWriteStream(tempPath);
      await pipeline(bodyStream, fileStream);
      fs.renameSync(tempPath, destPath);

      sendProgress({
        id,
        status: 'completed',
        receivedBytes,
        totalBytes: totalBytes || receivedBytes,
        filePath: destPath
      });

      return { filePath: destPath, totalBytes: totalBytes || receivedBytes };
    } catch (err) {
      if (fs.existsSync(tempPath)) {
        fs.rmSync(tempPath, { force: true });
      }
      const isAbort = controller.signal.aborted;
      const message = err instanceof Error ? err.message : String(err);
      sendProgress({
        id,
        status: isAbort ? 'cancelled' : 'failed',
        receivedBytes: 0,
        totalBytes: 0,
        error: isAbort ? 'Cancelled' : message
      });
      throw err;
    } finally {
      activeDownloads.delete(id);
    }
  }
);

ipcMain.handle('download:cancel', (_event, id: string) => {
  const controller = activeDownloads.get(id);
  if (controller) {
    controller.abort();
    activeDownloads.delete(id);
    return true;
  }
  return false;
});
