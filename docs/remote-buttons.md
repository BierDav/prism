# A TV's remote buttons

The TV button, Netflix and the other app buttons of an Android TV's remote
can open an app of the owner's choice. The setting `remote_buttons` maps a
button's Linux scan code to an app's package:

```json
{"377": "io.github.bierdav.quay"}
```

fleet sets it (`hosts/demo-tv/remote-buttons.nix`) and writes it over adb,
because the TV has no replica to read published settings from. Unset or `{}`,
nothing is remapped and the service below is off.

## How it works

Android hands these buttons (its "global keys") to the maker's app after the
accessibility key filter. `RemoteButtonsService`
(`android/src/at/quickme/prism/remote/RemoteButtons.kt`) is an accessibility
service with that filter, no events and no window content. It
keeps a mapped button's press and opens the app. A button whose app isn't
installed, and every other button, goes on to the TV. Prism switches
the service on itself with `WRITE_SECURE_SETTINGS`, which enrollment grants.

While such a filter is bound, Android no longer repeats a held volume key.
The service has Prism Shell repeat it instead
([TV volume keys](../android/shizuku/README.md#tv-volume-keys)).

From standby a button does what the maker made it do: Android's filter
doesn't see keys while the TV sleeps.

## Learning a button

Over adb, while someone presses the buttons:

```sh
adb -s demo-tv exec-out getevent -lt
```

Each press is an `EV_KEY` line with the button's name or its scan code in
hexadecimal (`KEY_TV` or `0179` is 377); `getevent -t` shows only the numbers.
`adb shell input keyevent` can't test a mapping: injected keys skip the filter.
