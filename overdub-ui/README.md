# Overdub's page for a Compose app

What an app shows about its [Overdub](https://github.com/BierDav/overdub)
updates: a page, a bar on top of the app, and the state behind both. Android,
macOS and the JVM (for tests). It knows nothing about Prism and will move to
Overdub.

| File | What |
|---|---|
| `OverdubState.kt` | Checks for updates, remembers what is ready, follows computers. The only thing an app has to make |
| `OverdubPage.kt` | The page. `OverdubPage` is a whole screen, `OverdubSettings` only its content |
| `OverdubBar.kt` | The bar, and `OverdubFrame`, which puts the bar, the page and live previews around an app |
| `Summary.kt` | The state in a few words, for the bar, the page and an app's own settings |
| `LivePreview.kt` | Shows what `overdub dev` or a snapshot of it brings |

## In an app

```kotlin
val updates = OverdubState(
    OverdubApp, PUBLIC_KEY, version = "1.3", AndroidPreferences(this),
    restart = { restartApp(this) },
    fetch = { download("https://example.org/${OverdubApp.hostId}.ovd") }, // null if there is none
)

updates.start(filesDir.path)      // before anything else in the app
updates.worked()                  // once the UI has been there for five seconds
updates.check()                   // from time to time, or keepCurrent() in an app that runs for days

OverdubFrame(updates, isPageOpen, { isPageOpen = it }) { App() }
```

An app with a frame of its own, such as Prism's popout on the Mac, uses
`OverdubLive`, `OverdubBar` while `showsBar`, and `OverdubSettings` instead.

The bar is there for a preview, an update that is ready and a problem, or
always if that is switched on.

The module doesn't have Overdub's plugin, so no update can change it. A bad
update can't break the page that says so.

## Live previews

`-Pprism.live=true` builds the app with `overdub-dev`. It then follows
`overdub dev` on the computer that built it, and others that are added on the
page. It runs any code that such a computer sends, so release tasks refuse
the property. Snapshots keep what a computer showed until the app ends.

```sh
./gradlew :overdub-ui:jvmTest
```
