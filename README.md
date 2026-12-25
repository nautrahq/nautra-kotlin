# nautra-kotlin

Run Linux programs (arm64) inside an Android app with [Nautra](https://github.com/nautrahq/nautra), with exactly what you grant them. The same box as [NautraKit](https://github.com/nautrahq/nautra-swift) for iPhone apps and [@nautra/sdk](https://github.com/nautrahq/nautra-ts) for JavaScript.

**Pre-release.** It is not on Maven Central yet: put it beside your app, and add `includeBuild("../nautra-kotlin")` to your `settings.gradle.kts` and `implementation("nautra-kotlin:nautra")` to your app.

```kotlin
import io.github.nautrahq.*

val box = NautraBox(
    context,
    Image(tar),                                          // an uncompressed tar, read where it is
    network = Network.hosts("api.example.com"),          // nothing else can be reached
    storage = Storage(kept, guestPath = "/data"),        // the one directory that outlives it
    memoryMiB = 256,
)

val result = box.run(listOf("/bin/hello"))               // to the end

val process = box.start(listOf("/bin/shell"))            // or talk to it
process.write("ls\n".toByteArray())
process.output.collect { print(it.text) }
```

Cancelling `run` ends the program, and so does `terminate()`.

## What it needs

- **Android 10**, and **WebView 137** or newer, which has the JavaScript Promise Integration the kernel waits by. WebView is updated from the Play Store, apart from Android. Without it a process ends with `NautraException.Unsupported`.
- **Memory.** `memoryMiB` bounds what the programs use, and is taken as they use it. Translated code comes on top.

It has been run on the emulator with Android 37.2 and WebView 149, and not on a phone yet.

Each process runs in a web view that nobody sees, in a worker of its own, so a program that never waits does not hold up the others. All web views of an app share one renderer: if the system ends it, every running process ends with `NautraException.EndedBySystem`.

## Where a name may lead

A name you allow is refused if it leads to this device, a private network or any other address that is not public, and `onRefusal` says which address that was. To reach such a host, write its address out: `Network.Endpoint("db.internal", 5432, address = "10.0.0.7")`. In the box, `localhost` is the box.

## When the app leaves the screen

A process goes on while Android still counts the app among those in use. Once other apps have come in between, Android freezes it: on the emulator, after 15 seconds or so. The program then goes on from where it was when the app is back, and `onInterruption` says how long that took. Whoever it was talking to may have given up on it.

For work that has to go on, run a foreground service of your own while the process runs, of the type that fits the work. With one, a program that wrote a line every 200 ms did so without a pause while other apps were in front.

To keep a storage out of backups, put it under `context.noBackupFilesDir`.

## Development

`./gradlew :nautra:connectedAndroidTest` runs the tests on a connected device or emulator. `fixtures/build.sh` rebuilds their image (needs Go).

`nautra/src/main/assets/nautra` holds Nautra's kernel and its JavaScript host, built from the commit in `COMMIT` there and otherwise unchanged; `scripts/update-host.sh [COMMIT]` makes them again. `box.mjs` is NautraKit's.

Licensed under Apache-2.0, see `LICENSE` and `NOTICE`.
