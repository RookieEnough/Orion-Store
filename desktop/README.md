# Orion Store Desktop (Windows & Linux)

Desktop client for **Orion Store**, built with Electron, React, TypeScript, and Tailwind CSS.

## Features

- **Live Orion-Data Catalog**: Fetches `config.json`, `apps.json`, and `stars.json` with automatic fallback across GitHub, GitLab, Codeberg, and JSDelivr mirrors.
- **OS-Aware Release Resolution**: Queries upstream GitHub/Codeberg releases on demand and highlights `.msix`/`.msi`/`.exe` on Windows or `.AppImage`/`.deb`/`.rpm` on Linux matching your host architecture (`x64` / `ARM64`).
- **Native Download & Installer Manager**: Streams packages directly to `Downloads/Orion Store` with live progress, cancellation, one-click installer/AppImage launch, and "Show in Folder".
- **Material 3 Expressive Desktop UI**: Custom frameless titlebar, Dark / OLED / Light themes, `Ctrl+K` quick search, category chips, and release notes viewer.

## Development

```bash
cd desktop
npm install
npm run build
npm test
```

To run the Vite renderer dev server:

```bash
npm run dev
```

To package installers:

```bash
# Windows (.exe NSIS installer + portable)
npm run package:win

# Linux (.AppImage + .deb)
npm run package:linux
```
