# SDK inventory

An analyst can add support for a new SDK or library version through [blocker-catalog](https://github.com/lihenggui/blocker-catalog). Blocker reads reviewed declarations and matches them against installed applications locally. The catalog contains no executable instructions. This core change provides data for consumers and makes no changes to apps.

## One analysis, two outputs

The catalog takes one reviewed module with verified artifact declarations and localized component information. Its offline build produces two compatible outputs.

| Output | Contents | Consumer |
| --- | --- | --- |
| Existing v2 catalog | Localized component descriptions, effects, optional general rule links and recommendations | Existing component detail and general rule repositories |
| Independent SDK catalog | Stable module IDs, variants, initialization declarations and owned component names | `SdkCodeRepository` |

A numeric general rule link is optional. The class name and type of an observed component determine the `ComponentKey` and `ComponentType` for the selected installation. A caller can use the existing component repositories to look up details and status. Component recommendations never grant authority over initialization.

## Refresh and recovery

Each catalog update checks the selected provider's `sdk-v1` branch even if v2 has no changes. GitHub and GitLab mirror the same commit. A small manifest identifies the immutable `rules/<sha256>.json` payload. This channel trusts the selected host and its reviewed publisher over HTTPS. The digest checks consistency and integrity, without a separate signing key.

The reader enforces byte limits, validates the entire snapshot and replaces the private file atomically. It rejects lower sequences and changed content at the same sequence. Republishing a previous payload requires a higher sequence. A failed refresh leaves the last usable inventory marked stale. Cancellation propagates. The normal v2 update result remains independent. No available SDK catalog produces `Unavailable`. A successfully scanned empty catalog returns no matches.

## Interpretation

- Scan the base APK and installed splits off the main thread for the selected user. Check package metadata, signing identity and the catalog snapshot again after the scan. Discard a result if either changed.
- Require exact code declarations. A direct call, common provider, namespace or keyword alone is insufficient. The system supplies merged declarations and resolved AndroidX Startup metadata for the selected profile.
- Return one match per module. Preserve each matched variant and its typed initialization evidence. Compatible declarations do not establish the exact SDK version, actual execution or complete initialization coverage. Obfuscated, dynamically loaded or unsupported code can escape static identification.
- A dedicated initializer, provider or public static API is a structural observation. A future execution mechanism must independently prove support for the current installation, obtain user intent and provide verified restoration. Adding a new observation kind or execution mechanism requires client support.

The cross-repository fixture in `core/data/src/test/resources/sdk/v1` represents a synthetic analyzed AAR. It exercises introduction, failed refresh, process restart and withdrawal against a single APK. No production SDK list is bundled.
