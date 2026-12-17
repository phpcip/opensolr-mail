# Building from source

You need JDK 17 or newer and the Android SDK (platform 36). Point Gradle at the SDK with `ANDROID_HOME`, or with a
`local.properties` file containing `sdk.dir=/path/to/Android/sdk`.

## Debug build

```bash
./gradlew assembleGithubDebug
```

The APK is in `app/build/outputs/apk/github/debug/`.

## Push

For instant push, create a Firebase project, add an Android app with the package `com.opensolr.mail`, and put its
`google-services.json` in `app/`. Without the file the app builds and runs with push off, and new mail is checked every 15
minutes.

## Release build

Create `signing.properties` in the project root (it is git-ignored). Debug builds are then signed with the same key and
install over a release without losing the app's data.

```properties
storeFile=/absolute/path/to/release.jks
storePassword=…
keyAlias=…
keyPassword=…
```

```bash
./gradlew assembleGithubRelease      # the APK for GitHub and sideloading
./gradlew bundlePlayRelease          # the app bundle for Google Play
```

The APK is `app/build/outputs/apk/github/release/app-github-release.apk`, the bundle
`app/build/outputs/bundle/playRelease/app-play-release.aab`. Without `signing.properties` they are built unsigned.

The `github` build updates itself from GitHub releases; the `play` build leaves updates to Google Play.
