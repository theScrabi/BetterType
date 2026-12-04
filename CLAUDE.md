# CLAUDE.md

## Gradle
Run gradle --offline, you don't have network access.

## Containers and signing
- The user creates and runs containers (distrobox) themselves. Don't create or start containers. Give the user the commands instead.
- Never read the release keystore (`~/Schreibtisch/schabi_android_keystore.jks`, alias `schabi_key`) or handle its passwords. The user signs releases.
- For your own signing experiments, use a throwaway keystore in your scratchpad.

## Open task: make BetterType reproducible on F-Droid

F-Droid builds the APK unsigned. It then copies the v2/v3 signature block from the APK published on Codeberg onto its own build (apksigcopier), and verifies the result. That signature covers the **raw zip bytes**: entry order, local headers, extra fields, compressed data and the central directory. Identical file *contents* are not enough. The bytes must match exactly.

### What was proven on NewPlayer (`../NewPlayer`, standalone app, Dec 2026, now passes F-Droid)

Each of these broke the F-Droid check and was confirmed by byte comparison:

1. **ART baseline profile (`assets/dexopt/baseline.prof` / `.profm`).** It is not deterministic across machines. Fix in the app module's `build.gradle.kts`:
   ```kotlin
   tasks.matching { it.name.contains("ArtProfile") }.configureEach { enabled = false }
   ```
2. **zlib-ng instead of classic zlib.** Fedora's `libz.so.1` is zlib-ng. Any JDK that links the system zlib compresses differently from F-Droid's Debian server, even though the content is the same.
   - The culprit was a Gradle-downloaded JetBrains 21 JDK.
   - JDKs with classic zlib built into `libzip.so`: Android Studio's JBR 25 and Fedora's `java-25-openjdk` (classic zlib 1.3.2).
   - The user now builds releases in a Debian trixie distrobox, which is the safe route.
3. **Poisoned Gradle transform cache.** The zlib-ng JDK had left recompressed jars in `~/.gradle/caches/<gradle-version>/transforms`, which survives `clean`.
   - Moving the cache aside fixed it. For NewPlayer that was `9.8.2/transforms` → `transforms.zlibng-bak`.
   - When in doubt, build with a fresh `GRADLE_USER_HOME` or remove that `transforms` dir. Removing it is the user's call; ask first.
4. **v1 (JAR) signature.** It adds `META-INF/*.SF/.RSA/MANIFEST.MF` entries, which breaks the copy. Don't produce v1.
5. **apksigner realigning.** By default apksigner rewrites local-header extra fields: it replaces AGP's zero padding with alignment extra `0xD935` (16 KiB alignment for `.so`). That changes the bytes. `--alignment-preserved true` prevents it.
   - apksigner's zero padding before the APK Signing Block (aligning it to 4096) is fine. The copied signature verified.

Release signing command that worked (the user runs it):
```
apksigner sign --ks <keystore> --ks-key-alias <alias> \
  --v1-signing-enabled false --v2-signing-enabled true \
  --v3-signing-enabled true --v4-signing-enabled false \
  --alignment-preserved true \
  --out <signed.apk> <app-release-unsigned.apk>
```

Other gotchas seen on NewPlayer:
- **Codeberg kept serving the old APK.** The user had uploaded the new APK but hadn't saved the release edit. Always download the Codeberg asset and compare its sha256 before rerunning F-Droid.
- **apksigner on Fedora JDK 25 in the sandbox** fails with `AccessDeniedException` on `java.security`. Run it with `PATH=/home/schabi/.local/lib/android-studio/jbr/bin:$PATH`.
- **fdroiddata `checkupdates` CI job.** `AutoName` must equal the app label from the manifest, otherwise that job fails.

How to verify locally:
1. Take F-Droid's unsigned APK, or rebuild it.
2. Strip the signing block plus the padding before it from the signed APK.
3. Compare sha256 and every local header with the unsigned APK.
4. Simulate the signature copy and run `apksigner verify`.

### Verdict for BetterType (checked read-only, not yet built or compared)

Not proven either way. No F-Droid log for BetterType has been analysed yet. Findings so far:

- **baseline.prof / profm: likely problem.** They are present in the APK and there is no ArtProfile workaround in `app/build.gradle.kts`. Add the line from item 1.
- **JDK / zlib: probably OK.**
  - `gradle/gradle-daemon-jvm.properties` pins `toolchainVersion=25` with no vendor.
  - JBR 25 and Fedora's OpenJDK 25 both have classic zlib built in, and `~/.gradle/jdks` doesn't exist.
  - Still build the release in the trixie distrobox, like NewPlayer.
- **Gradle cache: check it.** BetterType uses Gradle 9.6.0, but `~/.gradle/caches/9.6.0` doesn't exist on the host. Either it was built elsewhere (the box) or that cache was cleaned. Make sure no stale transforms built by a zlib-ng JDK are used.
- **Native lib (hunspell-android): reasonably prepared.**
  - The CMake build already uses `-ffile-prefix-map=${CMAKE_SOURCE_DIR}=.` and `LINKER:--build-id=none`.
  - The NDK is pinned to `30.0.16248370` in both `app` and `lt/hunspell-android`.
  - The fdroiddata recipe must use the same NDK.
  - ABIs are `arm64-v8a`, `x86_64`.
  - This is a remaining risk that only a byte comparison against F-Droid's build can settle.
- **Signing.** `minSdk` is 31, so v1 isn't needed. Still pass `--v1-signing-enabled false --alignment-preserved true` explicitly, using the command above.

Suggested order:
1. Add the ArtProfile line and commit; the user tags it.
2. The user builds `assembleRelease` in the trixie box, signs it with the command above, and uploads to Codeberg (and **saves** the release).
3. Verify the Codeberg asset's sha256.
4. If F-Droid still fails, get the F-Droid unsigned APK and the log, and compare the APKs entry by entry (local headers, compressed bytes, `.so` files).
