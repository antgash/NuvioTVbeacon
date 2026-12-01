<p align="center"><img src="beacon-docs/header.png" alt="nuvio beacon — Nuvio for Android TV, built for beacon" width="100%" /></p>

<div align="center">

# Nuvio Beacon

**A fork of [Nuvio TV](https://github.com/NuvioMedia/NuvioTV) built to work hand in hand with the beacon launcher.**

</div>

Nuvio Beacon is the official Nuvio TV app with a small set of patches on top. Everything else (playback, add-ons, library, settings) is Nuvio, unchanged. The patches exist so that the app and the [beacon launcher](https://github.com/antgash/BeaconHome) feel like one product on an Android TV.

> The images marked "illustration" below are mock-ups made for this document, not real screenshots.

## What's different from official Nuvio

| | Official Nuvio TV | Nuvio Beacon |
|---|---|---|
| Works with beacon (profile switching, Continue Watching) | No | **Yes** |
| App id | `com.nuvio.tv` | `com.nuvio.tv.beacon`, installs **side by side** with official Nuvio |
| Updates | Official releases | Two channels, **stable** (the default) and **beta**, built automatically from official releases with the patches re-applied |
| In-app updater | Official repo | This fork's releases |
| Trakt sign-in | Needs your own client secret | PKCE sign-in, client ID only |
| Branding | Nuvio | Nuvio's triangle in beacon's pulse rings: new icon, banner, About logo and five colour variants |
| Update progress bar | Can stall at 0 % | Fixed |
| Pause screen cast | Name-only buttons | **Round headshots** with name and role, scrolling text |

## Integration with beacon

### Profiles from the launcher

Nuvio Beacon exposes its profiles to the launcher through a read-only content provider (`content://com.nuvio.tv.beacon.launcher/profiles`). beacon shows a profile button on Home, and picking a profile there opens Nuvio Beacon already signed into it.

<div align="center"><img src="beacon-docs/mockup-profiles.png" alt="Illustration of switching profiles from beacon" width="800" /></div>

- **Only names, colours and avatars are shared.** Nothing else about a profile leaves the app.
- **PIN-protected profiles stay protected.** The launcher can't bypass a PIN. Nuvio opens on its profile screen so the PIN is asked there.
- **No profile picker after a launcher switch.** The launcher's choice is remembered, so Nuvio skips "Who's watching?". This also applies when you open Nuvio from a Continue Watching item. Picking a profile inside Nuvio ends the launcher override.
- The profile button in beacon is hidden when no compatible Nuvio is installed.

### Continue Watching on the launcher

Nuvio publishes Continue Watching and Play Next entries to the Android TV home channels, and beacon reads them. When you switch profile from the launcher, Nuvio Beacon immediately publishes **that profile's** cached Continue Watching list, so the row on beacon's Home changes at once instead of after the next background sync.

## Pause screen

When you pause, Nuvio Beacon shows who's in what you're watching with photos instead of name-only buttons.

<div align="center"><img src="beacon-docs/pause-screen-cast.jpg" alt="Nuvio Beacon pause screen with round cast headshots" width="800" /></div>

- **Round headshots** with the person's name and their role or character underneath. Anyone without a photo gets a plain silhouette. Selecting a face opens that person's details, as before.
- **One photo per person.** Someone credited more than once (for example as writer, director and a character) appears once, with every role under their photo, such as "Writer/Director/Character". Crew roles come first, then characters.
- **Long names wrap** onto a second line, first name above last name, instead of being cut off with "…".
- **Roles that don't fit scroll.** A role too long for its space slides left to show the rest, then resets. Long episode titles do the same.
- **Synopsis shows 3 lines.** If it's longer, it slowly scrolls up to the end, pauses, and returns to the top.
- **Titles without logo art** are shown as one line of text so the cast row always fits.

## Automatic updates

A scheduled GitHub Actions workflow (`.github/workflows/beacon-build.yml`, every 6 hours) does the following:

1. Finds the newest official stable release and the newest official beta.
2. Applies this fork's patch commits on top of each upstream tag: the `beacon` branch, or for a stable release older than the Nuvio those patches are written against, the `beacon-stable` branch (the same patches adapted to that stable release).
3. Builds and signs the APKs and publishes a release named `<nuvio version>+beacon.<n>`. Stable builds are this repo's *latest* release; betas are marked as pre-releases.
4. Keeps the newest 3 stable releases and the newest 6 betas.
5. If the patches no longer apply cleanly to a new upstream version, it opens an issue instead of publishing a broken build.

The in-app updater follows this fork's releases, so a new official version arrives as a normal update in Nuvio Beacon. The Android version code is the upstream code × 100 + `n`, so builds always upgrade correctly.

### Stable and beta

A first install gets the **stable** build. To switch, open Nuvio Beacon's **Settings → About → Update channel**:

- **Stable → Beta** updates in place straight away, keeping profiles, sign-ins and settings.
- **Beta → Stable** takes effect when the next stable release is newer than the installed beta. Android doesn't let an app go back to an older version without uninstalling it, so until then the beta stays installed and simply stops updating.

While Nuvio's newest stable is older than its betas, a change made to the `beacon` branch also needs to go on `beacon-stable` to reach stable users. When Nuvio ships a stable release that contains the `beacon` branch's base, both channels use `beacon` again and `beacon-stable` can be deleted.

Repository secrets used by the workflow: `BEACON_KEYSTORE_BASE64` and `BEACON_KEYSTORE_PASSWORD` (required), and optionally `TRAKT_CLIENT_ID`, `TRAKT_CLIENT_SECRET`, `SIMKL_CLIENT_ID` and `MDBLIST_CLIENT_ID`.

## Branding

Choose an icon and banner in Nuvio Beacon's settings under **Choose App Icon & Banner**.

<div align="center"><img src="beacon-docs/icon-variants.png" alt="Icon colour variants" width="800" /></div>

## Install

**From beacon (easiest):** install the [beacon home app](https://github.com/antgash/BeaconHome), then open its menu and go to *Updates & downloads → Download Nuvio Beacon*. beacon downloads and installs it from this repo's Releases, and after that Nuvio Beacon updates itself.

**By hand:**
1. Download the APK for your device from the [latest release](../../releases/latest) (stable). Betas are the releases marked *Pre-release*.
2. Install it. It does not replace official Nuvio, so you can keep both.
3. Install [beacon](https://github.com/antgash/BeaconHome), then open its profile button on Home.

## Credits and licence

Nuvio TV is by the [NuvioMedia](https://github.com/NuvioMedia/NuvioTV) team, and this fork keeps its GPL-3.0 licence (see `LICENSE`). Nuvio Beacon is an unofficial fork and isn't affiliated with the Nuvio project.

Nuvio Beacon uses Trakt but is not endorsed or certified by Trakt.
