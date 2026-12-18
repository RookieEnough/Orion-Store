# Orion Store for Windows

Desktop Windows client for **Orion Store**, built with Electron, React, TypeScript, and Tailwind CSS.

## Features

- **Live Orion-Data Catalog**: Fetches `config.json`, `apps.json`, and `stars.json` with automatic fallback across GitHub, GitLab, Codeberg, and JSDelivr mirrors.
- **Windows Release Resolution**: Queries upstream GitHub/Codeberg releases on demand and highlights `.msix`, `.msi`, `.exe`, and `.zip` assets matching your PC architecture (`x64` / `ARM64`).
- **Native Download & Installer Manager**: Streams installers directly to `Downloads\Orion Store` with live progress, cancellation, one-click installer launch, and "Show in Folder".
- **Material 3 Expressive Desktop UI**: Custom frameless titlebar, Dark / OLED / Light themes, `Ctrl+K` quick search, category chips, and release notes viewer.

## Development

```bash
cd windows
npm install
npm run build
npm test
```

To run the Vite renderer dev server:

```bash
npm run dev
```

To package Windows installers (`.exe` NSIS installer + portable executable) on Windows or via Wine:

```bash
npm run package:win
```
