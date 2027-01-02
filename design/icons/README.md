# Icons

One family for every self-updating part of the repository, in the apps' "Blueprint soft" look: a tile with the faint
grid and corner ticks, and a flat glyph in the theme's colours.

| Icon | For | Used by |
| --- | --- | --- |
| <img src="png/benchyard-android.png" width="64"> | Benchyard on Android | adaptive launcher icon with a themed (monochrome) layer, `android/app/src/main/res` |
| <img src="png/benchyard-windows.png" width="64"> | Benchyard on Windows | MSI, Start menu and `Benchyard.exe` (`windows/packaging/icons/Benchyard.ico`), window and tray |
| <img src="png/benchyard-linux.png" width="64"> | Benchyard on Ubuntu | app image `lib/DellServerTools.png` (the menu entry's icon), window and tray |
| <img src="png/benchyard-agent.png" width="64"> | Benchyard Agent | `linux-agent/README.md` |
| <img src="png/pve-runners.png" width="64"> | pve-runners on Proxmox | the setup page's browser tab (`pve-runners/internal/setup/favicon.go`), its README |
| <img src="png/runner-manager.png" width="64"> | GitHub runner manager (pve-runners on a Linux PC) | spare, for where the PC runner manager needs its own |

`icons.py` holds the drawings (plain shapes on a 512 grid) and writes the SVG masters, Android's vector drawables and
the Go favicon. `build.sh` runs it and renders the PNGs and the `.ico` with Playwright's Chromium. Edit `icons.py`,
then run `./build.sh` and commit what it changed; no build runs it.
