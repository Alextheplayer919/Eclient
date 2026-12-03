# Eclient

A packet-level **proxy client for Minecraft: Bedrock Edition** (Android). The app runs as a local
client ↔ server relay: it sits on the wire between your game and the server, reads and writes real
Bedrock protocol packets, and hosts an in-game **ClickGUI** plus a local-only chat command system.

Release builds ship as `OxClient-*.apk` (internal app name).

![Modules](https://img.shields.io/badge/modules-0-lightyellow)
![Platform](https://img.shields.io/badge/platform-Android-green)
![Protocol](https://img.shields.io/badge/Bedrock-packet%20proxy-orange)

---

## 🧹 Module rework (current state)

Every shipped module implementation was **removed** — combat, movement, visual, player, world and
misc alike. What stays:

| Kept | Where |
|---|---|
| **Client core** — relay, session, codec negotiation, auth, config profiles, friends/enemies, chat commands, trackers, schematic loader | `core/`, `auth/`, `config/`, `session/`, `events/`, `utils/` |
| **Module framework** — `BaseModule`, settings types, categories, `ModuleManager` (now registers nothing) | `module/BaseModule.kt`, `module/ModuleManager.kt` |
| **ClickGUI** — Classic side panel + CS:GO window, pastel yellow, JetBrains Mono | `ui/overlay/OverlayService.kt` |
| **Dashboard** — relay / configs / schematics / accounts / settings, same theme | `ui/dashboard/DashboardActivity.kt` |

The LeHu fly (**MotionFly**) was saved unchanged in
[`archive/lehu-fly/`](archive/lehu-fly/) — outside the Gradle source set, so it is not compiled or
shipped. `archive/lehu-fly/README.md` says how to drop it back in.

**Adding a module** is the same as before: extend `BaseModule`, then list it in the `init` block of
`ModuleManager`. The ClickGUI picks it up with no further work.

---

## 🎯 Target version (1.21.111 / protocol 844)

This build targets **Minecraft Bedrock 1.21.111, protocol 844** — the same build
the attach runtime is pinned to, so the proxy and the in-game runtime describe the
same game version. One file owns the target: `core/relay/TargetVersion.kt`.

What that means in practice:

* **The relay introduces itself as 1.21.111.** The RakNet advertisement, the LAN
  pong and the session's pre-negotiation default all come from `TargetVersion`.
  They used to come from `CodecRegistry.getLatestCodec()` — the newest codec the
  vendored library contains — which made a 1.21.111 client ping a server that
  claimed to be 1.26.50.
* **Every client still negotiates its own codec.** `AutoCodecListener` reads the
  client's `RequestNetworkSettings` and picks the matching codec, item
  definitions and block palette for that protocol, so 1.21.111, 1.21.130 or 1.26.x
  clients all work against the same relay. The target only decides what the relay
  claims before it has seen a client.
* **Support is checkable, not assumed.** On every capture the log gets
  `target=1.21.111(protocol 844) resolved=…(protocol …) exact=true/false`, the
  definitions files actually chosen, and — per session — the negotiated result
  `client=<n> -> codec <n> <version>`. If the vendored library ever lacks 844, the
  fallback is logged as a warning instead of showing up later as packet errors.

---

## 🎮 Features

### 🖥 ClickGUI (in-game overlay)
- Two layouts, switchable in **Settings → Overlay UI**: **Classic** (side panel) and
  **CS:GO** (centred window with a category sidebar and module search).
- Pastel-yellow theme with **JetBrains Mono** throughout (bundled under the OFL 1.1 licence).
- Category tabs, module cards with inline settings, a service-safe settings popup, draggable
  floating module shortcuts, and a draggable FAB that opens/closes the menu.
- Config profiles and the friends list live inside the GUI as their own tabs.

### ⌨️ In-game command system (prefix `.`)
Type commands straight into the chat box. Replies are **local-only** — nothing ever leaks into
public chat — and anything that isn't an exact registered command passes through as normal message.

| | |
|---|---|
| `.help [command]` | list commands / usage for one |
| `.coords [copy]` | show coords · copy to clipboard |
| `.toggle <module>` | partial, case-insensitive match |
| `.panic` | disable ALL modules instantly |
| `.list` | all modules + on/off state |
| `.config list/save/load/current` | settings management |
| `.friend add/remove/list · notify · msg` | social |
| `.enemy add/remove/list` | social |

### 🤝 Friends & Enemies (global, cross-server)
- **FriendGuard:** friends are physically un-attackable — enforced at the outgoing
  attack-packet choke point, so no module can bypass it. Ever.
- Global JSON lists, friend/enemy mutual exclusion, online-name canonicalization.
- Optional `/w` whisper on add/remove, toggleable with a customizable message.
- Rate-limited batch adds; offline players are skipped silently.

### 📐 Schematics
- Loads **`.litematic` and legacy `.schematic`** (multi-region merge, tight bit-packing fixed).
- Dashboard tab to import, list and delete schematic files; the loader and build planner in
  `core/schem` are intact for new modules to drive.

### 💬 Community
Join the Discord: <https://discord.gg/AxxufgTdsx> — announcements, release notes, support.

---

## 📚 Documentation

Full internals live in [`docs/`](docs/) — packet-level notes on every sweep:

| File | What's inside |
|---|---|
| [`CHAT-COMMANDS.md`](docs/CHAT-COMMANDS.md) | command registry & dispatch contract |
| [`FRIENDS.md`](docs/FRIENDS.md) | friend system, FriendGuard choke, whisper pipeline, diagnostics log |
| [`CORE-ARCHITECTURE.md`](docs/CORE-ARCHITECTURE.md) | relay/session/session-tracking model |
| [`PROTOCOL.md`](docs/PROTOCOL.md) | Cloudburst packet usage inventory |
| [`SCHEMATICA.md`](docs/SCHEMATICA.md) / [`AUTOBUILD.md`](docs/AUTOBUILD.md) | schematic loader, build planner |
| [`MODULES.md`](docs/MODULES.md) | **historical** catalog of the removed modules |

`docs/AUTOSIGN.md`, `docs/AUTOTORCH.md` and `docs/NO_LAGBACK_V3*.md` describe modules that were
removed in the rework; they are kept for reference only.

---

## 🗺 Progress / roadmap

**🚧 In progress**
- Module rework: the core and the ClickGUI are in place, new modules are next.

---

## ⚠️ Disclaimer
For educational and private use. Using third-party client features on public servers likely
violate those servers' rules — you are responsible for how you use it.
