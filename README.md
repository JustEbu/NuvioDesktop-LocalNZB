<div align="center">

  <img src="https://nuvio.tv/assets/nuvio-app-logo-wordmark.webp" alt="Nuvio" width="320" />

  <h1>NuvioDesktop-LocalNZB</h1>

  <p>
    Desktop fork of <a href="https://github.com/NuvioMedia/NuvioDesktop">NuvioDesktop</a> with direct local <code>.nzb</code> import and streaming — <strong>no indexer required</strong>.
  </p>

  <a href="https://github.com/JustEbu/NuvioDesktop-LocalNZB/releases/tag/latest-local-nzb">Latest Windows MSI</a> ·
  <a href="https://github.com/JustEbu/NuvioDesktop-LocalNZB/actions">GitHub Actions</a> ·
  <a href="https://github.com/NuvioMedia/NuvioDesktop">Upstream NuvioDesktop</a>

</div>

## What's different in this fork

- **Open local `.nzb` files directly** from the **Search** screen (and as a fallback inside **Settings → Usenet**).
- **No indexer needed:** uses the built-in `nuvio-usenet` engine together with your locally configured NNTP provider(s).
- **Recent NZBs list:** keeps recently opened `.nzb` files locally (max. 30 entries / 50 MB per file / 150 MB total) for quick replay or deletion.
- **Native Windows file picker:** uses the modern Windows Explorer file dialog via `comdlg32` / JNA (with AWT fallback on other desktop platforms).
- **Safe & lightweight:** serves the selected NZB via an ephemeral `127.0.0.1` token URL with streaming I/O, atomic imports, magic-byte format hints (`.gz`/`.zip`/`.rar`/`.7z`/`.pdf`), and XXE-safe XML validation with external DTD loading disabled.

## Get the Windows installer

- Download the latest Windows x64 `.msi` from **[Releases → `latest-local-nzb`](https://github.com/JustEbu/NuvioDesktop-LocalNZB/releases/tag/latest-local-nzb)** *(never expires, built and updated automatically via GitHub Actions)*.
- In the app, go to **Settings → Usenet** and add at least one **NNTP provider** (no indexer required).
- Open the **Search** tab and click **Open NZB file**.
- *(Note: Unsigned fork builds may be blocked on Windows 11 if Smart App Control is enabled.)*

For the original unmodified app (Windows, macOS, and Linux), please use the official **[NuvioMedia/NuvioDesktop](https://github.com/NuvioMedia/NuvioDesktop)** repository.

## Credits & License

Built on Kotlin Multiplatform and Compose Multiplatform based on **[NuvioMedia/NuvioDesktop](https://github.com/NuvioMedia/NuvioDesktop)**.

[GNU General Public License v3.0](./LICENSE)
