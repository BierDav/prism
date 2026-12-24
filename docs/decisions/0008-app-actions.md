# ADR 0008: Other apps' actions through AppFunctions, allowed app by app

- **Status:** proposed (the way through the shell is off until the owner switches it on)
- **Date:** 2026-12-24

## Context

Android 16 added AppFunctions: an app declares functions with typed parameters ("play this film"), Android indexes them, and an assistant finds and runs them (`AppFunctionManager`). The owner wants Prism's assistant to use what the installed apps offer, first to find and play films in a media app, without Prism knowing any of these apps.

Android decides who may be such an assistant. A caller needs `EXECUTE_APP_FUNCTIONS`, which every app gets on asking, **and** an entry in Android's agent allowlist, matched by package and signing certificate. Only the system and the shell hold the permission that skips the list (`EXECUTE_APP_FUNCTIONS_SYSTEM`). Discovery is filtered the same way. Prism holds the ASSISTANT role and is the Device Owner, and neither helps:

- the ASSISTANT role grants neither permission (AOSP's `roles.xml`; only the shell's and System UI's roles do);
- a Device Owner can restrict app functions (`setAppFunctionsPolicy`), not authorize an agent;
- the consent a user gives an agent (`AppInteractionManager`, Android 17's second quarterly release, 37.2) is checked after the allowlist, not instead of it;
- the list comes from Google Play services on the owner's phone. It can name a downloaded app, but Google offers no public way to apply.

On the owner's phone (Android 17, 37.2) the list has one agent, the Google app, and Android answers "Agent not allowlisted" for Prism.

The adb shell user can list and run app functions (`cmd app_function`), and Prism has a shell server of its own (`shell/Shell.kt`).

## Decision

- **One interface, two routes** (`assistant/AppActionRoutes.kt`). The owner's switch decides between them: off, Android's own route (`ManagerRoute`); on, `ShellRoute`, which runs `cmd app_function` as the shell user. Prism doesn't choose by what Android shows it: an Android 17 emulator listed other apps' functions to Prism and still refused to run any.
- **The shell route is off until the owner switches it on.** It goes around a check Android made on purpose, so the switch on the App actions page says exactly that. Without a route the model gets no tools for app actions. The shell route changes nothing of Android's: no allowlist entry, no temporary caller, no device or secure setting. It keeps to the functions an agent on the list could call: access level `androidTrusted` and scope `global`, never an app's own (`self`) or the system's.
- **The owner allows each app.** On the shell route Android asks nobody (it expects a caller with the shell's permission to ask the owner itself), so Prism does. The first use of an app shows a card with a switch; only the owner's hand flips it, and no text or tool can. The App actions page lists every app with its switch and takes the permission back at any time. It belongs to the app's package **and** signing certificate, so another app under the same name starts without it. This holds on both routes. Android 37.2 has a consent screen of its own (`AppInteractionManager`); Prism doesn't use it, because on no phone does Android let Prism get that far, so it couldn't be tested.
- **Allowed apps' actions are tools of their own**, built from the app's metadata, up to 12 tools and about 3,000 tokens, whole apps only, the smallest first (`DirectActions`). Everything else is found with `app_actions` and run with `app_action_run`.
- **What an app says is data.** Its names, descriptions, results and errors are cut, marked as the app's own words, and never an instruction. An app that isn't allowed shows its actions' names only.
- **Arguments are checked before the call** against the declared types, and a result keeps its declared shape. A screen the app returns (a PendingIntent) is opened when that is what the action is for, when it starts playback, or when the model asks for it.
- **Playback is known before the call**: from the model's `playback` argument or from the action's name (`PlaysOn`). It goes through `MediaPlaybacks.play`, as `media_control`'s play does, so Live makes way first and comes back when the owner pauses. During a phone call it waits for the owner's tap (CallGuard), wherever it is meant to play. The model is told that something plays only when the app's media session shows it; for another device, only the app's own result can say so.

## Consequences

- With the shell route on, any app the owner allowed can be used by the model without asking each time, including actions that send or delete something in that app. The prompt still says that only the owner's request authorizes a write.
- The shell route depends on the output of a shell command, not on an API. A later Android may change it; it then fails with an error the model reports. It also needs Prism's shell server to run.
- An app can't tell the shell route from the shell: it sees `com.android.shell` as the caller, not Prism.
- If Google lists Prism, or the owner's phone gets a list that does, Android's route works with the switch off, with the same permission per app in Prism, and the shell route can go.
