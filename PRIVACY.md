# Nuvio Beacon privacy policy

_Last updated: 29 November 2026_

Nuvio Beacon is a free, open-source media app for Android TV. It is a fork of [Nuvio](https://github.com/NuvioMedia/NuvioTV) made to work with the [beacon](https://github.com/antgash/BeaconHome) launcher. This page explains what the app keeps and what it sends. There is no Nuvio Beacon server: the app talks only to the services listed below, and only when you use them.

## What stays on your TV

- Your settings, profiles, library, watch progress and watched history.
- Sign-in tokens for Trakt and Simkl, and your MDBList key, if you connect them. They are used only to talk to that service on your behalf.

## What is sent, and to whom

- **Trakt** (trakt.tv), if you sign in: your watch history, playback progress, watchlist and ratings are read and updated so they stay in sync with your Trakt account. Trakt's own [privacy policy](https://trakt.tv/privacy) applies.
- **Simkl** and **MDBList**, if you connect them: the same kind of watch and list data, sent to that service.
- **Nuvio account** (api.nuvio.tv), if you sign in to a Nuvio account: your profiles, library, watch progress, watched items, add-ons and app settings are synced so they match on your other devices. Any add-on or service keys you enter (such as debrid or MDBList keys) may be synced to your account too. This is the same server official Nuvio uses, run by the Nuvio project.
- **TMDB** (themoviedb.org): title IDs are looked up to show artwork, cast, crew and other details. No personal information is sent.
- **Add-ons and streaming sources you install**: the app asks them for catalogues and streams for the titles you browse and play. What they do with that request is up to the add-on's operator.
- **Updates**: the app checks this GitHub repository for new versions.

Nuvio Beacon uses Trakt but is not endorsed or certified by Trakt.

## What the app does not do

- No ads, no analytics and no tracking.
- No crash reporting in Nuvio Beacon builds.
- Your data is never sold or shared with anyone other than the services above.

## Removing your data

Signing out of Trakt, Simkl or MDBList in the app deletes that token from your TV. You can also revoke access at any time from that service's website (for Trakt: trakt.tv/oauth/authorized_applications). Clearing the app's data or uninstalling it removes everything stored on the TV. Data synced to a Nuvio account can be deleted from within the app or by deleting the account.

## Contact

Questions or requests: open an issue at https://github.com/antgash/NuvioTVbeacon/issues.
