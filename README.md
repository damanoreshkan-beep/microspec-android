<div align="center">

# microspec android

**The Android shell for apps written as a spec.**

[![build](https://github.com/damanoreshkan-beep/microspec-android/actions/workflows/build.yml/badge.svg)](https://github.com/damanoreshkan-beep/microspec-android/actions/workflows/build.yml)
[![core](https://img.shields.io/badge/core-%40microspec%2Fcore-F2B84B)](https://jsr.io/@microspec/core)
[![example](https://img.shields.io/badge/example-Mriia-5CE4DC)](https://mriia.si/)
[![license](https://img.shields.io/badge/license-MIT-a39e94)](LICENSE)

</div>

A [microspec](https://github.com/damanoreshkan-beep/microspec) app is a `spec.json` and a `view.js`. The core on JSR turns that
description into an installable web app: routing, offline, languages, accessibility, the honeycomb. This repository is
the other half. It is a small WebView APK that wraps such an app and hands the page the phone itself, one catalogued
action at a time: vibration, the torch, files, Bluetooth, a full-screen overlay above the lock screen.

<picture>
  <source media="(prefers-color-scheme: light)" srcset="docs/flow-light.svg">
  <img src="docs/flow-dark.svg" width="100%" alt="spec.json and view.js are rendered by @microspec/core into a page; the page calls actions on the microspec shell APK, which runs them through Android. The same core catalogue generates the Java action table. A terminal reaches the bridge over MCP on 127.0.0.1:8765, and another phone reaches it over BLE mesh.">
</picture>

<table>
<tr>
<td width="50%" align="center"><img src="docs/os-bridge.jpg" width="300" alt="The OS app: the control bridge on, the MCP address, BLE mesh on, the token hidden"><br><sub><b>The bridge</b> · MCP on the phone and BLE mesh, switched on from the page</sub></td>
<td width="50%" align="center"><img src="docs/call-demo.jpg" width="300" alt="A full-screen call screen drawn by the bridge with two real touch zones"><br><sub><b>An overlay</b> · <code>control.image</code> plus <code>control.zones</code>, above the lock screen</sub></td>
</tr>
</table>

## What a page can ask for

Every action lives in one public catalogue, [`packages/shell/actions.json`](https://github.com/damanoreshkan-beep/microspec/blob/main/packages/shell/actions.json)
in the core. `tools/java-gen.mjs` turns it into `Catalogue.java`, so the Java side cannot quietly disagree with the
runtime about what exists. The map below is drawn from that file: actions round the edge, the capability each belongs to
in the middle, and the Android permission it needs in red.

<picture>
  <source media="(prefers-color-scheme: light)" srcset="docs/bridge-map-light.svg">
  <img src="docs/bridge-map-dark.svg" width="100%" alt="A radial map of the bridge actions grouped by capability, with lines from each action to its capability and to the Android permissions it needs.">
</picture>

## Flavours

| Flavour | What it adds |
|---|---|
| `lite` | Web parity only: camera, microphone, location. No bridge. Safe to wrap any URL. |
| `full` | The origin-locked bridge with system power, for origins you control. |
| `godot` | `full` plus the Godot engine rendered under the WebView. |
| `mesh` | `full` plus the vendored bitchat BLE mesh transport: phones talk with no internet and no pairing. |
| `flash` | `full` plus a native ESP32 ROM loader over USB-OTG. |

The build produces unsigned templates. The service that hands an APK to a user patches in the app's URL, name and icon
and signs it; the signing key never lives in this repository.

## Build

```sh
deno run -A tools/java-gen.mjs --check      # Catalogue.java matches the public catalogue
deno run -A tools/validate-js-in-java.mjs   # the JavaScript the bridge builds as strings parses
gradle :app:assembleFullRelease :app:assembleMeshRelease
```

JDK 17 and Gradle 8.7. Every push to `main` builds all five flavours in Actions and publishes them as a release.

## Talk to it from the phone

With the bridge on, a process on the same phone (Termux, a model runner) gets the actions as MCP tools:

```sh
curl -s -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"vibrate","arguments":{"ms":400}}}' \
  http://127.0.0.1:8765/mcp
```

With the mesh bridge on two phones, `mesh_call` runs the same tool on the other phone over Bluetooth. Large payloads ride
bitchat's encrypted file transfer.

Files of any kind live in an asset store on the phone, keyed by their sha256. `assets_has` says which ones are missing,
`assets_put` sends each of those once, and from then on every action that takes bytes (`data` or `base64`) takes
`ref` instead. A scene becomes a list of hashes, and replaying it moves only commands, over Wi-Fi or the mesh alike.

```sh
call assets_has '{"hashes":["9f2c…"]}'                      # {"have":[],"missing":["9f2c…"]}
call assets_put '{"hash":"9f2c…","data":"<base64>"}'         # once
call image      '{"ref":"9f2c…","fit":"cover","lock":true}'  # every time after
```

## A farm built this way

[Mriia](https://mriia.si/) is about a hundred apps on this stack, each one a spec and a view
([source](https://github.com/damanoreshkan-beep/mriia)). Any of them can be packed into an APK.

## Licence

MIT for this code. Vendored parts keep their own licences: bitchat (Unlicense) under `app/src/mesh/java/com/bitchat`,
EspToolbox (MIT) and Physicaloid under the `flash` flavour, Godot (MIT) for the `godot` flavour.
