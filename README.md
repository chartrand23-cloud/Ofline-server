# Offline TV Server

A small native Android app that turns an old phone into a local DLNA media server
and lets another phone upload videos over the same Wi-Fi. Internet access is not
required after installation.

## Use

1. Install `app-debug.apk` on the old Android phone (Android 5.0 or newer).
2. Connect it and the TV to the same home Wi-Fi, open **Offline TV Server**, and
   tap **Start server**.
3. Keep the phone plugged in. The persistent notification shows that the
   foreground service is running; the app holds a partial wake lock while it is
   serving. Starting it once enables restart after a reboot.
4. On the new phone, open the upload address shown in the app and choose videos.
   The TV should find **Offline TV Server** in its DLNA/media-server menu.
5. To add files already on the old phone, use **Add videos from this phone**.

The app stores uploaded/imported videos in its private app storage. Use a
trusted home Wi-Fi network: the upload page and DLNA media are available to
devices on that network without a password. Android battery-management
settings can still affect long-running services on some manufacturers; set the
app's battery use to unrestricted if the server stops unexpectedly.

## Get the APK

The **Build Android APK** GitHub Actions workflow builds a debug APK on every
push and uploads it as the `offline-tv-server-debug-apk` artifact. Open the
repository's **Actions** tab, choose a successful run, and download that
artifact. The debug APK is directly installable; Android may ask you to allow
installation from the browser or file manager used to open it.

To build locally, use Android Studio or Gradle 8.9 with JDK 17 and Android SDK
platform 35, then run `gradle assembleDebug`.