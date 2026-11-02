# Google Play Games setup

The profile button (top left of the home screen) shows your Google Play Games avatar, name and
level, and opens a Profile screen with your Play Games friends list.

Google only allows Play Games Services for apps registered in the **Google Play Console**, so
this feature is off in builds without a project ID (including CI builds). Everything else in
DockOS works without it.

## One-time setup

1. **Play Console account.** Sign up at <https://play.google.com/console> (one-time US$25 fee).
2. **Create the app.** *Create app*, then use the package name `io.github.beeaann.dockos`. It
   can stay a draft; it never needs to be published.
3. **Create a Play Games Services project.** In the app, go to *Grow users → Play Games
   Services → Setup and management → Configuration*, choose *No, my game doesn't use Google
   APIs*, and create the project. This also creates a linked Google Cloud project.
4. **OAuth consent screen.** Follow the Console's prompt to configure the consent screen in
   Google Cloud (External, app name "DockOS", your email).
5. **Add an Android credential.** Under *Credentials*, add an Android credential with:
   - Package name: `io.github.beeaann.dockos`
   - SHA-1 of the key you sign with. For debug builds:
     ```sh
     keytool -list -v -keystore ~/.android/debug.keystore -alias androiddebugkey -storepass android
     ```
6. **Add yourself as a tester.** *Play Games Services → Testers*: add the Google account you
   use on your phone. Unpublished projects only work for testers.
7. **Copy the project ID.** The numeric *Project ID* on the Configuration page.
8. **Build with it.** Add this line to `local.properties`, which git ignores:
   ```properties
   dockos.pgsAppId=123456789012
   ```
   Then run `./gradlew assembleDebug` and install the APK.

## What you get

- **Home screen:** your avatar and name, using Play Games' automatic sign-in.
- **Profile screen:** name, gamer title and level, plus your Play Games friends. The first time,
  DockOS asks for permission to see your friends list (Google's consent screen). Selecting a
  friend opens Play Games' profile comparison.

## Limits

- Only **Play Games friends** appear, and only after you consent. There is no universal
  online-status or invite system across Android games; each game integrates Play Games individually.
- If a signing key's SHA-1 isn't registered (e.g. a CI-built APK), sign-in fails and the
  profile shows an error.
