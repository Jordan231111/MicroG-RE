# Host authentication contracts

Use stable LSPatch 1.2 release build 487 and the selected signed companion APK. Each game retains its own publisher identity, OAuth client configuration, account choice and consent.

Patch the unchanged publisher-signed base and include every required split. The host preparation helper verifies the selected companion package and APK signature, derives its certificate, and records that identity in host metadata. The module verifies the currently installed, enabled companion against that identity. The original game certificate comes from the unchanged signed `origin.apk`. Build receipts must identify the source, module, companion and final bundle digests.

The shared signing profile and local build paths are in [README.md](README.md). Install the original game plus the standalone module on MuMu 0. Use the final LSPatched bundles on MuMu 1 and RedMagic.

Google ID requests preserve server client ID, nonce, account selection, authorization filtering and auto-selection policy. Independent One Tap requests have separate pending intents and activity instances. The platform provider uses the final authenticated caller and full request data. Both legacy Identity service connections validate the supplied package against the real Binder caller before creating a request. Android 14+ hosts route compatible Google ID requests to the trusted companion while preserving caller-specified provider restrictions.

A host that explicitly selects an allowed provider must declare [android.permission.CREDENTIAL_MANAGER_SET_ALLOWED_PROVIDERS](https://developer.android.com/reference/android/Manifest.permission#CREDENTIAL_MANAGER_SET_ALLOWED_PROVIDERS) in its own manifest. The companion cannot grant this to the host. On an empty test profile, an authorized-only query should return no credentials. An unfiltered query should offer account setup and report cancellation when dismissed. For Another Eden Global, stop before confirming a data transfer.

Hosted-domain filtering, linked-account token deposition, verified phone numbers and delegated credential origins are unsupported on the Google ID transport and return errors before requesting a token. Cancellation, unavailable credentials, malformed results and provider failures remain distinct. An incomplete account/token result cannot become a successful Google credential. Both transports return profile-picture URIs as Parcelable values.

Recreation restores the active child request. The consent sheet uses measured layout changes and scrollable content, with the cancel control accessible outside the scrolling body. Explicit account selection starts sign-in immediately; automatic selection retains its cancellation window.

Authentication diagnostics omit token, nonce, account and credential payload values. Synthetic regression checks run against the built debug APK without signing in or accessing an account:

```sh
tools/test_google_id_options.sh SERIAL DEBUG_COMPANION.apk ANDROID_PLATFORM.jar D8
python3 tools/test_auth_diagnostics.py SERIAL DEBUG_COMPANION.apk ANDROID_PLATFORM.jar D8
```

The request checks create and cancel pending intents without launching consent. The logging check blocks account-service access and requires observing the real diagnostic sink. Devices that suppress debug logs must enable `log.tag.GmsAuthManagerSvc=D` for this check and restore the previous value afterward.

Synthetic checks establish local protocol behavior. A visible account chooser establishes UI routing. Authenticated game-backend acceptance requires completing the corresponding game flow with the exact final production bundle and companion; neither of the first two checks establishes that result.

Games and Games Connect now allocate independent pending intents for each account/scope
request. Cancellation stays canceled, failed Games authentication cannot produce a successful
activity result, and lifecycle cancellation stops the request. Interactive and automatic Games
authentication use the same normalized scope key. Real service handlers take priority over the
generic disabled-service fallback. Unsupported APIs still return their existing errors.

The welcome prompt uses the authenticated player's name and avatar and the SDK's supplied
window token. It is an application panel, requires no system overlay grant, respects headless
and skip-popup flags, and is removed on dismissal, parent removal or explicit cancellation.
Standard Google bundle keys and the companion's renamed aliases are accepted.

On MuMu 1, Android 12/API 32, the final release passed 79 Google ID checks, 14 isolated
pending requests, 33 player-event checks, 194 player/popup checks and the diagnostic-privacy
test. Archero's Java Play Games SDK and original managed Google login callback both reported
successful authentication with a real player result. The welcome appeared on cold launch and
disappeared when the game was backgrounded. These observations cover the tested integration.

## Play Games player events

The Games service advertises `games_player_game_events` version 1 on a signed-in Games connection with a player and a Games grant. This implements the buffered [GameStatsClient](https://developers.google.com/android/reference/com/google/android/gms/games/GameStatsClient) contract. It does not advertise the immediate variant. Legacy event counters and achievement unlocks are separate APIs.

For SDK 22.0.0, record-one, record-many and request-upload use wire IDs 27014 through 27016. The AIDL identifiers are one lower because Android adds FIRST_CALL_TRANSACTION. PlayerGameEvent parcels contain elapsed realtime in milliseconds, an event name and a property bundle in fields 1 through 3. Recheck the public SDK contract before adding features or changing parcel fields.

The per-connection queue uses the [batchRecordEvents contract](https://developer.android.com/games/services/web/api/rest/v1/gameStats/batchRecordEvents). Only pending work starts a worker. Pending events live in memory and can be lost on process death. Retries preserve client-generated event IDs. The synthetic checks in `tools/test_google_id_options.sh` cover field decoding, time conversion, typed properties, batch boundaries, partial failures and repeat submission. For device acceptance, verify real sign-in and a completed game event request after entering the game. A quiet notification channel alone cannot prove support.

ELF LOAD-segment alignment and APK ZIP alignment are independent checks. The current Conscrypt and Cronet artifacts require page-size compatibility mode on 16 KB systems; see README for the supported native limits.
