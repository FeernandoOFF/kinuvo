# exec

Exec backends (host, container, SSH) and the shell and file tools.

## Android Linux environment

On Android, the host backend runs in a Debian (trixie slim) rootfs through proot (`src@android/ProotLinux.kt`). The app downloads the rootfs on first use. proot, talloc, the loader and libandroid-shmem are Termux builds shipped as `lib*.so` in `apps/android/jniLibs`, because Android only executes files from the app's native library directory.

That needs extracted native libraries, which the full app's Gradle build turns on (`packaging.jniLibs.useLegacyPackaging`), so a plain build works:

```sh
./gradlew :apps:android:installDebug
```

The Play variant (`apps/android-play`) keeps AGP's default packaging, so `prootLinux` returns null there and the phone has no Exec or ACP harnesses.

The same runtime launches ACP harnesses (`apps/android-embedded/src/ProotAcpLauncher.kt`); their commands and working folders are paths inside the rootfs.
