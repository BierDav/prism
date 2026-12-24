# App actions

The Android assistant can find and run the actions other apps offer through
Android's [AppFunctions](https://developer.android.com/ai/appfunctions):
search a media app's library, play a film on the TV, add a note. Nothing here
knows a particular app; everything comes from the metadata an app declares.
Why it works this way is in [ADR 0008](decisions/0008-app-actions.md).

## Switching it on

On the **Phone** tab, **App actions** (Android 17 and later):

1. **Go around Android's agent list**: off by default. Android lets only the
   assistants on its own list use other apps' actions, and Prism isn't on it.
   With this on, Prism uses them through its shell access, which Android
   doesn't check against that list. Prism's shell access must be running
   (**Shell** on the same tab). With it off, Prism asks Android itself, which
   today shows it nothing, or refuses to run what it shows.
2. **Apps**: every app that offers actions, with a switch each. Only the apps
   switched on are used. Switching one off takes effect at once.

An app can also be allowed from the chat: when the assistant wants to use one
that isn't, the chat shows a card with its switch. After flipping it, tell the
assistant to go on.

While neither route reaches any action, the assistant has no tools for them
and its prompt doesn't mention them.

## What the model gets

| Tool | In `prism_run` | What it does |
| --- | --- | --- |
| `app_actions` | `apps.actions` | Finds actions by words, app or name. Several matches: a line each. One match, or `action`: its arguments (JSON Schema) and what it returns |
| `app_action_run` | `apps.run` | Runs one: `action`, `arguments`, `playback` (`none`, `phone`, `other_device`), `open_screen` |
| `app_<app>_<action>` | (a tool of its own) | An allowed app's action, with its own parameters, and `prism_playback` and `prism_open_screen` |

The quick tier, the background tier and Live's delegate
(`AssistantSession.liveDelegate`) have the same ones. The tools of their own
are limited to 12 and 12,000 characters of descriptions and parameters:
the model has 13 tools in a turn the owner starts, 22 in the background and
about 24 when it works for Live, plus the calls in `prism_run`. An app's
actions are offered all or none, the apps with the fewest first; what doesn't
fit is found with `app_actions` (`DirectActions` in
`core/AppActionCatalog.kt`).

What was read is kept for ten minutes, and read again when an action isn't in
it or one failed.

## Running one

`AppActionRunner` (`assistant/AppActionTools.kt`) does, in this order:

1. The owner allowed the app, else its card and nothing runs. This is checked
   once more just before the app is asked.
2. The arguments fit the declared parameters, else the model gets every
   problem at once (`AppActionArgs`). Numbers keep the kind the app declared:
   Android tells a whole number from a decimal one by its decimal point.
3. If it starts playback: during a phone call it needs the owner's tap
   (`CallGuard`, for exactly this action with these arguments); then it goes
   through `MediaPlaybacks.play`.
4. The route runs it, for at most 60 seconds. It goes on if the turn ends
   meanwhile.
5. The model gets what the app returned in the declared shape (at most 12,000
   characters), or the app's error as it is. After a timeout it is told that
   the outcome is unknown.

A returned `PendingIntent` (a screen of the app) is found through the declared
return type. It is opened when it is all the action returns, when the action
starts playback, or when the model asks (`open_screen`); of several, none is.

### Playback

Whether an action plays is known before it runs: the model says so
(`playback`), and an action whose name says so (`play`, `resumePlayback`,
`continueWatching`) counts even if the model says it doesn't. A description
that speaks of media (`resume`: "Resumes the last episode") counts only while
the model says nothing.

Such a call goes through `MediaPlaybacks.play` (`assistant/MediaPlaybacks.kt`),
as `media_control`'s play does: Live makes way before the app is asked, and
comes back when the owner pauses, or when nothing plays in time
([assistant-audio.md](assistant-audio.md), "Media from Live"). For another
device Live stays, unless the app shows that playback on this phone too.

Any other action may pause what the app plays here (`pausePlayback`, a move to
the TV), unless its name says that it only looks something up (`get…`, `list…`,
`search…`). An app that pauses while one runs, or within 10 seconds after it,
did it for the assistant: only the owner's own pause brings Live back
(`MediaPlaybacks.stopping`).

If the model leaves `playback` out, this phone is assumed. A film that goes to
the TV then keeps Prism, and a Live, waiting for 12 seconds. So the parameter is
required in the tool of an action that starts playback.

"Known to have started" is said only when the app's media session on this phone
plays something it didn't before (Prism's notification listener reads it). When
nothing began in time, the model is told to say so, whatever the app returned. For
another device there may be no session, so only the app's own result counts, and
the model is told so.

## Making an app work well with it

- Give each function and parameter a description: search and the model go by
  them. Say which function an ID comes from.
- Offer a search that returns IDs with titles, a function that lists devices
  if one takes a device, and one that continues what was being watched without
  needing a title.
- Name playback functions with a verb first: `play…`, `resume…`, `continue…`.
- Return what happened ("playing on Living room TV", the title), above all for
  playback on another device. Fail with a message the owner would understand.
- Keep it to 12 functions or fewer, or the model has to search for them.

## Checking on a phone

These only read:

```sh
adb shell cmd app_function list-app-functions --package <package>
adb shell cmd app_function list-agents
adb logcat -s PrismAppActions
```

## Tests

`android/test/AppFunctionsTest.kt` reads metadata from a phone
(`android/test/app-functions.json`, a few of Google's functions, shortened).
`android/test/AppActionsTest.kt` covers search, arguments, consent, results,
screens, playback and its seam, and the chain web search, app search, play on
a TV through the harness, with a made-up media app.
