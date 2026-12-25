# E-ink Todos

E-ink Todos is an Android app shell for e-ink devices. It opens to a static title screen built with Kotlin, Jetpack Compose, and the Riso theme.

- Application ID: `me.haroldmartin.einktodos`
- Minimum Android version: Android 10 (API 29)

## Build and check

Use JDK 21 and Android SDK 37.1. Open the project in Android Studio or run the Gradle wrapper.

```sh
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:detektMain :app:lintDebug
```

With an emulator or Android device connected, run `./gradlew :app:connectedDebugAndroidTest` to verify that the app opens to the title screen.

## License

Copyright Harold Martin. Licensed under the [GNU General Public License v3.0](LICENSE.txt).
