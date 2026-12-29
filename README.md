# MicroG RE

Supporting Google authentication and Play Games companion for the game modules. The default package is `app.revanced.android.gms`, with account type `app.revanced`. Stable LSPatch 1.2 build 487 is the supported host baseline.

This fork incorporates [Morphe MicroG](https://github.com/MorpheApp/morphe-microg) through [8.0.2-dev.11](https://github.com/MorpheApp/morphe-microg/commit/6ec6efb3e5fd91466b1c1fe207569e57c25be93d) and [the following translations](https://github.com/MorpheApp/morphe-microg/commit/dd82cdd5bc1406295880f3bbcc7d7bad50b65639). It keeps the 7.x Android package, account type, signing key and host compatibility. Install [the matching fork release](https://github.com/Jordan231111/MicroG-RE/releases/latest) over an existing installation. The official 8.x app uses a different package and signing certificate.

Keep upstream attribution and [NOTICE](NOTICE) when syncing. Import the redistributable changes only, excluding the proprietary `libpot.so` binaries, private token API and associated services from Git history and APKs. Retain the fork artwork and name. The release workflow updates both `app-release.json` for existing installs and `microg-release.json` for 8.x from the same six signed APKs.

Build with JDK 17 or 21, the pinned Gradle wrapper and Android SDK:

```sh
./gradlew :play-services-core:assembleDefaultDebug :play-services-core:assembleDefaultRelease -Pabi=arm64-v8a
python3 -m unittest discover -s tests -v
```

Local distributable builds use `/Users/jordan/.android/signing/jordan-modules.json` and `/Users/jordan/.android/signing/jordan-modules.p12`. Alias: `jordan-modules`. The PKCS12 identity uses RSA 4096 / SHA256withRSA and expires on 2036-11-25. Certificate SHA-256: `5486b776291d98b9bc5a70586b9af89afce8674fd462889238c0ebd99786a1c1`. Private material stays outside Git. CI uses the same identity through `TEMPLATE_*` secrets and the `TEMPLATE_CERT_SHA256` repository variable. Signing rechecks the live key even when Gradle reuses its configuration cache.

The release workflow supports universal, ARM64 and ARMv7 APKs, with a visible or hidden launcher icon. `-Pabi=arm64-v8a` selects ARM64; `-PnoIcon=true` hides the launcher icon. APK manifest metadata records the source commit and whether the checkout was dirty.

See [host authentication contracts](LSPATCH_COMPAT.md) and [Play Games integration](ROGUE_COMPAT.md). On Android 14 and newer, enable **Sign in with Google via MicroG RE** in the system credential-provider settings. Self-Check links to that setting.

Native 16 KB support is incomplete: the bundled Conscrypt and Cronet libraries still require 4 KB ELF segments. Their upstream published artifacts do not provide an aligned replacement. The other ARM64 libraries have compatible LOAD segments. Android may run the companion in page-size compatibility mode; ZIP alignment alone cannot establish native compatibility.

This fork builds on the [microG project](https://github.com/microg/GmsCore) and the MicroG RE redesign. Source licenses and attribution remain with their files. The project is distributed under [Apache License 2.0](LICENSE).
