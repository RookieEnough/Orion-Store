import { contextBridge, ipcRenderer } from 'electron';

export interface DownloadProgressEvent {
  id: string;
  status: 'downloading' | 'completed' | 'failed' | 'cancelled';
  receivedBytes: number;
  totalBytes: number;
  filePath?: string;
  error?: string;
}

export interface SystemInfo {
  platform: string;
  arch: string;
  osRelease: string;
  downloadsDir: string;
}

const orionDesktop = {
  minimize: () => ipcRenderer.invoke('window:minimize') as Promise<void>,
  toggleMaximize: () => ipcRenderer.invoke('window:maximize-toggle') as Promise<boolean>,
  close: () => ipcRenderer.invoke('window:close') as Promise<void>,
  isMaximized: () => ipcRenderer.invoke('window:is-maximized') as Promise<boolean>,
  onMaximizedChanged: (cb: (maximized: boolean) => void) => {
    const handler = (_event: Electron.IpcRendererEvent, maximized: boolean) => cb(maximized);
    ipcRenderer.on('window:maximized-changed', handler);
    return () => ipcRenderer.removeListener('window:maximized-changed', handler);
  },

  getSystemInfo: () => ipcRenderer.invoke('system:info') as Promise<SystemInfo>,
  openExternal: (url: string) => ipcRenderer.invoke('shell:open-external', url) as Promise<boolean>,
  openPath: (filePath: string) => ipcRenderer.invoke('shell:open-path', filePath) as Promise<string>,
  showInFolder: (filePath: string) => ipcRenderer.invoke('shell:show-in-folder', filePath) as Promise<boolean>,
  fetchJson: <T = unknown>(url: string, timeoutMs?: number) =>
    ipcRenderer.invoke('net:fetch-json', url, timeoutMs) as Promise<T>,

  startDownload: (payload: { id: string; url: string; fileName?: string }) =>
    ipcRenderer.invoke('download:start', payload) as Promise<{ filePath: string; totalBytes: number }>,
  cancelDownload: (id: string) => ipcRenderer.invoke('download:cancel', id) as Promise<boolean>,
  onDownloadProgress: (cb: (event: DownloadProgressEvent) => void) => {
    const handler = (_event: Electron.IpcRendererEvent, data: DownloadProgressEvent) => cb(data);
    ipcRenderer.on('download:progress', handler);
    return () => ipcRenderer.removeListener('download:progress', handler);
  }
};

contextBridge.exposeInMainWorld('orionDesktop', orionDesktop);
