# ShareLy

ShareLy is a native Android app (`com.sharely.share`, Android 7.0/API 24 and newer). Use a desktop or mobile browser to send files, download confirmed files, and exchange clipboard text over local Wi-Fi or hotspot without internet access. Use **Online** for optional end-to-end encrypted transfers to one or more Android devices running ShareLy.

ShareLy uses the Obsidian-Emerald design from `demo/` as a visual reference. Its five tabs, Clipboard, and Scan QR use native XML layouts, Kotlin, and Vector Drawables. The mockups are not packaged or rendered in a WebView. The separate LAN portal in `app/src/main/assets/web/` runs in the other device’s browser, in a single column below 900px and a two-column layout on wider screens. Its WOFF2 fonts are served from the phone, not a CDN.

Dark is the default for new installs; **Settings → Appearance** also offers Light and System. The portal stays dark. Syne, Plus Jakarta Sans, and JetBrains Mono are bundled for offline use. Their Open Font Licenses are in `app/src/main/assets/licenses/`. **Settings → About & Legal** contains the app version, Android share sheet, and offline Privacy Policy.

## Build

Use JDK 17+ and the Android SDK Platform 36. The app targets API 36.

```sh
./gradlew assembleDebug testDebugUnitTest
```

The debug APK is at `app/build/outputs/apk/debug/app-debug.apk`. On ARM64 Termux, append `-Pandroid.aapt2FromMavenOverride=/path/to/native/aapt2` to the build command. The tests cover Local/Online queue isolation, Online device limits and expiry, concurrent Online transfers and integrity checks, confirmed-only LAN downloads, PIN authentication and revocation, streaming and upload rollback, manual review and cache cleanup, transfer history, clipboard sync, and QR validation.

## Online transfers

**Send** and **Online → Send Online** have independent drafts, including files and apps picked from either tab. Generate a six-digit code to freeze the Online selection under **Files to Send**. Choose **1 Device** (default), a custom limit from 2–10, or **Unlimited**. Each approval uses one slot for the life of the code; rejecting a request does not use a slot. Choose 5, 15, or 30 minutes, 1 hour, or **No Limit**. Expiry closes the code to new joins but lets already-approved transfers finish. If the code reaches its device limit, it stays full even when receivers disconnect. Tap **Stop Session** when you’re done. Opening the app or using the LAN portal does not initialize Firebase or WebRTC.

1. Keep `app/google-services.json` from the Firebase project for `com.sharely.share`, including its Realtime Database URL. In Firebase Authentication, enable **Anonymous** sign-in.
2. Apply [`firebase/database.rules.json`](firebase/database.rules.json) in that project's Realtime Database before live testing. The multi-receiver room format is not compatible with the older single-receiver Online client; update test devices together. Merge the `p2p_rooms` rules if the database serves other features, and remove any broad grants that would override these rules. Do not use open/test-mode rules. Only the sender and a receiver can read that receiver’s SDP and ICE. The code does not verify identity; confirm each requester before sending. Before public use, add service-side abuse controls and rate limits for code lookups and room creation.
3. For relay fallback, set `TURN_DOMAIN` (hostname only), `TURN_USERNAME`, and `TURN_CREDENTIAL` in root `local.properties`. Without them the engine uses STUN only. `BuildConfig` values can be extracted from an APK, so use restricted relay credentials and plan to issue short-lived credentials for a public release.

Firebase holds temporary signaling, never file bytes or filenames. TURN relays encrypted data if direct connectivity fails. Local and Online can run together, and the foreground notification shows which are active with separate Stop actions. Android's `dataSync` foreground-service time limit still applies. Online manual-review files use an inbox separate from LAN transfers; only completed saves enter received History.

WebRTC `1.3.10` ships 16 KiB-aligned native binaries for `arm64-v8a` and `x86_64`. The 32-bit ABIs remain available for older devices. For each publishable build, check the APK with `zipalign -c -P 16 4` and use `bundletool dump config --bundle=<release.aab>` to check for `PAGE_ALIGNMENT_16K`. Test on a 16 KiB Android device or emulator before publishing.

### Try a live Online session

1. With Anonymous sign-in and the updated rules, add different files and apps to **Send** and **Online**. Clear or remove entries in each tab and verify the other draft and any confirmed portal files are unchanged. In **Online**, generate a code and use Copy Code or Share Invite. The itemized Online selection stays visible and cannot be edited until the session ends.
2. With a custom limit of 2, have three receivers enter the code. Confirm two while transfers are active and check device counts and verified progress; the remaining and any new requests should see the device-limit message. Test rejection without consuming a slot, timed expiry during a large transfer, **No Limit**, invalid codes, stopping a session, and switching Send/Receive while waiting. With **No Limit**, closing the sender connection should remove the room.
3. Transfer on different networks to test TURN fallback, and lock the screen during a large transfer. With both modes running, try both Stop actions independently and verify the other transfer and its foreground notification stay active.
4. Check Auto-save with **Open** and History. With Auto-save off, check **Review** in the incoming alert and **Incoming Files Pending** in Online. Save selected files and decline the others; declined files must not enter Downloads or History. On Android 7–9, grant storage access in **Settings → Transfers** before saving.

## Signed release

Put `keystore.properties` and `keystore.jks` in the project root for release builds. Set `storePassword` (or `keyStorePassword`), `keyAlias`, and `keyPassword`. `storeFile` (or `keyStore`) defaults to `keystore.jks` and resolves relative to the project root. Keep these files private and out of version control. Debug builds do not need the release key.

```sh
./gradlew lintRelease testDebugUnitTest
./gradlew assembleRelease bundleRelease
```

R8 and resource shrinking are enabled. The signed APK is at `app/build/outputs/apk/release/app-release.apk`; the signed App Bundle is at `app/build/outputs/bundle/release/app-release.aab`. Keep `app/build/outputs/mapping/release/mapping.txt` for crash deobfuscation.

The signed APK can update ShareLy 1.0.0 in place when the existing installation uses the same signing key. An older app with a different application ID is a separate install; its private settings and History don’t carry over.

Before publishing on Google Play, provide a public privacy policy URL with the developer’s privacy contact, and complete the permissions and Data safety declarations. App Transfer uses `QUERY_ALL_PACKAGES` for the installed-app picker and `REQUEST_INSTALL_PACKAGES` for user-initiated installs of received APKs. Declare the `dataSync` foreground service used for active transfers. If Play App Signing is enabled, use the upload key registered in Play Console to sign the bundle. The **Share ShareLy App** link needs a live listing to resolve.

## Try a live session

1. Connect both devices to the same trusted Wi-Fi network, or connect the other device to the Android phone’s hotspot. The phone needs a private IPv4 address and the network must allow devices to reach each other.
2. On first launch, read the privacy and permission overview, check **I agree and understand**, and tap **Continue**. Tap the power button on **Home** to start the portal. Open the displayed `http://` URL on the other device, or tap **QR** and scan the code. On a second Android phone running ShareLy, use **Home → Scan QR**, grant camera access, and try the flashlight if available. Allow notifications if you want to stop sharing from the notification drawer.
3. PIN lock is off by default. Turn it on in **Settings → Server & Security** and find the current PIN there or in **Home → QR**. Enter that PIN in the browser’s **Unlock** dialog. Regenerating the PIN revokes earlier pairings. HTTP is not encrypted, even with a PIN; only share on trusted networks. **Connected Browsers** lists recently active tabs. Device and browser labels come from the browser and are not verified identities.
4. In **Send**, queue two or more files. Verify they don’t appear on the portal yet. Tap **Share queued files → Confirm & Share**; the app starts the portal if needed, then shows a disabled **Sent · Live on Portal** button. Adding or removing a file should enable confirmation again; removed files should disappear from the portal immediately. Under **Shared from Phone**, use **Download** on a Unicode filename, then open the archive from **Download All (.zip)**. On iOS Safari, check the Files app’s download location. Use **Manage** to review or clear the queue; stopping sharing takes all files offline and resets the button.
5. Drag files to **Send to Phone** or tap **Choose Files**. Remove a file from the preview and check that nothing uploads until **Confirm & Send**. Check upload progress and **Sent in This Session**, which clears on refresh. With Auto-save on, the phone saves to `Downloads/ShareLy` and shows an **Open** alert. On Android 7–9, grant storage access under **Settings → Transfers** before saving. Each upload accepts up to 100 files and 8 GiB total.
6. Turn off **Settings → Transfers → Auto-save incoming files** and send another batch. The portal reports delivery for review instead of claiming it was saved. On the phone, tap **Review** in the incoming alert, or wait for it to dismiss and tap **Incoming Files Pending** on Home. Save some entries and decline others; only saved files appear in Downloads and History. Stop sharing to discard any remaining pending files.
7. Open **History** and check **Sent**, **Received**, and the browser labels. A ZIP download records its individual source files because the app does not save a local copy of the ZIP. Test **Open** after restarting the app, and check that **Clear History** removes records without deleting files.
8. Restart sharing, then send a note from **Home → Clipboard** and check the browser’s **Quick Clipboard Sync** panel. Try **Copy** there, then send different text back and tap **Copy** under **Incoming** on the phone. Tap the power button again to close the portal and clear session clipboard messages.

Run the live checks on Wi-Fi and hotspot, including Safari attachments on iOS and storage permissions on Android 7–9. Browser screen wake lock is best effort and usually unavailable on ordinary LAN HTTP.

In **Settings → About & Legal**, check that the About version matches the build, the **How It Works** cards are readable at 360dp, the share action opens the Android share sheet, and the Privacy Policy is readable offline. Check that both screens return to Settings with the back button.

## Try App Transfer

1. In **Send → App Transfer**, search for and select one or more installed apps. At 360dp, verify the list still scrolls and **Add Apps to Queue** stays tappable with the keyboard open. A **SPLIT** badge marks apps made up of multiple APKs. Tap **Add Apps to Queue**, then **Share queued files → Confirm & Share**.
2. On the receiving device, open the portal. Tap **Download** next to the **APK** or **APKS** badge. **Download All (.zip)** keeps each split app as a separate `.apks` file inside the ZIP.
3. On Android, open a downloaded `.apk` from the browser’s downloads to launch the system installer. If you received it via **Send to Phone**, use **History → Received → Open** in ShareLy instead. Android may ask you to allow installs from the browser or ShareLy before you can confirm.
4. Open `.apks` bundles with a split installer such as SAI or ZArchiver. Only the splits installed on the sending phone are transferred, so a different Android version, CPU architecture, or screen configuration may not be compatible. App data and settings are not transferred.
