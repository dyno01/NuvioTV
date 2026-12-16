<div align="center">

# LUMORA TV

**Your library. Your sources. Your way to watch.**

An independent, community-modified edition of [Nuvio TV](https://github.com/NuvioMedia/NuvioTV), focused on faster access to saved content, smarter source selection and a more flexible Android TV experience.

[![Download APK](https://img.shields.io/badge/Download-Lumora%20TV-6254D8?style=for-the-badge&logo=android&logoColor=white)](https://github.com/dyno01/NuvioTV/releases)
[![License](https://img.shields.io/badge/License-GPL--3.0-353945?style=for-the-badge)](./LICENSE)

[Releases](https://github.com/dyno01/NuvioTV/releases) · [What's changed](#whats-different-in-lumora) · [Getting started](#getting-started) · [Original Nuvio project](https://github.com/NuvioMedia/NuvioTV)

</div>

> **About this fork:** Lumora TV is an unofficial, modified build of Nuvio TV. It is not developed, endorsed or supported by the official Nuvio team. The original Nuvio experience remains the foundation; Lumora adds its own convenience features and experiments.

## What's different in Lumora

| Feature | What it does |
| :--- | :--- |
| **Quick Switch** | Switch between saved channels, movies and series directly from the player, without manually returning to your library. |
| **Android TV home integration** | Publishes supported saved-library and favorite-channel rows, with artwork, to compatible TV launchers. |
| **Voice playback** | Searches enabled providers for spoken titles and can automatically start playback when a unique match is found. |
| **Provider priority** | Pin providers and arrange their search priority, including individual live TV catalogs within supported bridge add-ons. |
| **Preferred servers** | Remember a preferred named stream/server for a provider in the active profile and prioritize it when available. |
| **Flexible interface** | Choose Auto, Mobile or TV navigation mode, with touch and remote input improvements. |
| **Navigation customization** | Customize supported navigation tabs and startup preferences. |
| **Independent updates** | Check for compatible Lumora releases from this fork instead of installing official Nuvio releases through the Lumora updater. |
| **Performance and reliability** | Memory-policy adjustments, artwork handling, playback navigation fixes and automated regression tests. |

## A closer look

### 01 — Quick Switch

Open the saved-library panel directly inside the player. On supported live playback screens, press **Right** on the remote when the controls are hidden, or open **Quick Switch** from the player controls.

- Browse saved titles using All, TV, Movies and Series filters.
- Select a title to start playback automatically.
- Select **Sources** to choose a stream manually.
- See artwork and the currently playing title.

The switching logic clears the previous playback navigation chain before loading the selected title, helping prevent the old channel from being replayed while preserving the user's library and navigation history.

### 02 — A more connected TV home screen

Access supported saved content through Android TV launcher rows without opening the app first. Launcher artwork and profile-aware publishing are designed to make saved content easier to discover.

Launcher visibility and voice routing depend on your Android TV version, launcher, permissions and device capabilities.

### 03 — Voice search and playback

Use the in-app Search microphone to try commands such as:

- `Play Zee Talkies`
- `Play Zee Talkies from Crown TV`

These are illustrative commands; the requested channel and provider must be available through an installed, enabled source that you are authorized to use. Configure provider and catalog order in Voice playback settings. When a unique match cannot be resolved, use the search results to select the content manually.

System-wide voice assistant integration is device-dependent and is not guaranteed.

### 04 — Your sources, your priorities

Prefer one provider over another, pin important providers, reorder supported live TV catalogs and remember preferred named servers per profile. Available streams depend on the installed add-ons; a preferred server may not always be available.

### 05 — One app, flexible navigation

Lumora includes Auto, Mobile and TV interface modes, with a mobile-oriented bottom navigation option and a TV-oriented sidebar and focus navigation option. Touch and remote input are intended to remain usable independently of the selected mode.

The app is based on the Nuvio TV codebase. Mobile mode is an evolving adaptation, not a complete replacement for the separate official [Nuvio Mobile](https://github.com/NuvioMedia/NuvioMobile) app.

## Getting started

1. Open the [Lumora TV releases page](https://github.com/dyno01/NuvioTV/releases).
2. Download `lumora-universal.apk` from a published Lumora release.
3. Install it on a compatible Android or Android TV device. Android may ask for permission to install from your chosen source.
4. Open the app and configure your interface, profile and authorized add-ons.
5. Save content to your library to use Quick Switch and supported launcher features.

For subsequent compatible releases, use Lumora's in-app update mechanism. Android's package installer may require confirmation. Only install builds you trust, and do not install an official Nuvio APK as an update to Lumora.

## Development status

Lumora is an evolving fork. The features listed above are implemented in the custom source branch; this does not mean that every feature has been validated on every physical device.

- TV launcher rows, system voice routing, touch behavior and OTA installation can vary across devices.
- The Quick Switch navigation fix includes regression test coverage; real-device playback verification remains important.
- Provider availability, playback quality, DRM compatibility and stream reliability depend on the source and device.
- No guarantee is made that any particular channel or third-party service will be available.

Report issues through this fork's [GitHub Issues](https://github.com/dyno01/NuvioTV/issues), including the Lumora version, device model and steps to reproduce. Avoid posting credentials, stream tokens or other private information.

## Source and development

The Lumora-specific changes live on the [`lumora/launcher-library`](https://github.com/dyno01/NuvioTV/tree/lumora/launcher-library) branch. The `dev` branch is retained as the upstream-oriented baseline.

```bash
git clone --branch lumora/launcher-library https://github.com/dyno01/NuvioTV.git
cd NuvioTV
./gradlew :app:assembleFullDebug
```

The inherited technology stack includes Kotlin, Jetpack Compose, TV Material 3 and Media3. Building requires Android Studio, a compatible JDK and the Android SDK. Published APKs use the fork's release signing configuration; a local debug build is not necessarily update-compatible with a published APK.

## Content and privacy

Lumora is a media client, not a streaming service. It does not grant access rights to channels, movies or shows. Use only sources and services you have permission to access. Third-party add-ons and services are governed by their own terms and privacy practices.

## Credits & license

All credit for the original application, architecture, media playback foundation and upstream features belongs to the [Nuvio Media team and its contributors](https://github.com/NuvioMedia/NuvioTV).

- **Original project:** [NuvioMedia/NuvioTV](https://github.com/NuvioMedia/NuvioTV)
- **Official website:** [nuvio.tv](https://nuvio.tv)
- **Support the original creators:** [nuvio.tv/support](https://nuvio.tv/support)
- **Custom fork and modifications:** [dyno01/NuvioTV](https://github.com/dyno01/NuvioTV/tree/lumora/launcher-library)

Lumora TV is distributed under the inherited [GNU General Public License v3.0](./LICENSE). Original copyright and license notices remain applicable.

---

<div align="center">

**Built on Nuvio. Extended with Lumora.**

</div>
