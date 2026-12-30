# The assistant's prompts

Every prompt the phone's assistant sends, rendered from the code with example
inputs. `android/test/PromptsTest.kt` writes these files and fails when they
differ from the code, so what you read here is what the phone sends. Only
this README and `eval/` are written by hand.

After changing a prompt in the code, write the folder again and commit both:

```sh
PRISM_WRITE_PROMPTS=1 ./gradlew :android:testAndroidHostTest --tests '*PromptsTest'
```

Set `DECISION_URL` to your proxy origin before running the router evaluation.

## How a message is routed

Each message the owner says or types (overlay, watch, buds) goes through up
to three levels. A chat that starts a T3 thread stays the assistant's
([ADR 0007](../../docs/decisions/0007-chat-stays-the-assistants.md)): the
thread gets a card in the chat, its live status a page in the chat's status
pager when the assistant attaches it, and every later message goes through
the levels again.

1. **Level 1** (`LocalRouter`), on the phone, in about 200 ms. It decides in
   this order:
   - **The owner names T3** ("T3", "T3 thread", "Exam t3", "hand it off"):
     a new T3 thread starts at once, photos or not, without asking a model
     (`ExplicitThread` in `core/LocalWords.kt`).
   - **A smart-home request it reads itself** ("LED an", "Turn LED off and
     main light on", naming devices it knows): it switches them, without a
     model (`HomeRequest`).
   - **Otherwise it asks System One** (TypeSafe's decision model, when
     `decision_url` is set) one choice question: [`level1/router.json`](level1/router.json).
     The `state` it reads is the owner's words, after the exchange just
     before them and with the number of photos or files sent with them:
     [`level1/state.json`](level1/state.json).
     - A local action (`call`, `message`, `smarthome`, `weather`,
       `open_app`, `device_setting`, `timer`, `live_on`, `live_off`): Level 1
       does it and answers. The last two turn Live mode on and off
       ([docs/assistant-audio.md](../../docs/assistant-audio.md#live)).
       Some ask System One a second question:
       [`level1/smart-home.json`](level1/smart-home.json),
       [`level1/device-setting.json`](level1/device-setting.json). `multi`
       asks [`level1/multi.json`](level1/multi.json). A message is written by
       [`level1/message-plan.md`](level1/message-plan.md). A timer's length
       is read from the words (`TimerLength`), without a model.
     - `agent`: a new T3 thread.
     - `other`: Koog (level 2).
     - With photos or files, only `agent` counts; anything else is Koog's.
   - When a local action can't finish (no contact, no location, a length it
     can't read), the message goes on to Koog.
2. **Level 2: Koog**, the quick tier: general knowledge, cooking, lookups
   and managing the phone (calls, timers, alarms, apps, driving directions, flashlight, volume,
   the smart home, the owner's accounts). [`level2/quick.md`](level2/quick.md)
   is its prompt; it starts a T3 thread for work that needs a computer with
   `escalate_to_t3`, and decides whether the owner needs its live status
   (`status`, `show_thread_status`). `live_mode` turns Live on or off, for
   requests that Level 1 left to it, with its microphone muted from the start
   if asked ("Start Live muted"), and `set_microphone_mute` mutes or unmutes it.
   [`level2/background.md`](level2/background.md) is the prompt of a turn
   run in the background when a wait it set is met.
3. **Level 3: a new T3 thread** on one of the owner's machines, with its
   live status attached when Level 1 starts it (no model to decide).
   [`level3/project-pick.md`](level3/project-pick.md) picks its project;
   [`level3/t3-thread.md`](level3/t3-thread.md) is what it gets first.

Threads are written to in English, whatever language the owner speaks: the
prompts of level 2 and Live say so (`SystemPrompt.THREAD_ENGLISH`), and
[`level3/english.md`](level3/english.md) translates the owner's words for a
thread Level 1 starts.

[`chat-labels.md`](chat-labels.md) names each chat in the recent-chats strip.

## Which level should take what

- **Koog (`other`)**: questions from general knowledge ("Was ist der
  Mindestlohn in Österreich?", "Ab wie viel Jahreseinkommen zählt man zu den
  top 1 % auf der Welt?"), cooking and recipes, translations, quick lookups
  (web, mail, calendar, contacts, chats, call history), reminders and
  calendar entries, playing or finding something in a media app through the
  actions it offers ([docs/app-actions.md](../../docs/app-actions.md)), and
  phone settings Level 1 doesn't switch.
- **Level 1 itself**: calls, messages, the smart home, weather, opening an
  app, flashlight, Do Not Disturb, volume, mute, timers, Live mode on and off.
- **A T3 thread (`agent`)**: the owner asks for T3, a thread or a hand-off;
  coding; building, fixing or changing an app or Prism itself; repositories,
  servers, the fleet; files on a notebook; installing apps; analysing logs
  or battery drain; research over many steps; an exam or homework to solve.

## Evaluating the router

[`eval/router-cases.jsonl`](eval/router-cases.jsonl) holds labelled examples
based on routing cases from the assistant's history and decision proxy,
along with additional examples. Contact names and private exchanges in the
original cases were replaced with fictional examples.
[`eval/eval-router.py`](eval/eval-router.py) sends each to System One with
[`level1/router.json`](level1/router.json), as the phone does, and counts
the matches. It needs NetBird (the proxy admits only the owner's devices).

```sh
python3 android/prompts/eval/eval-router.py --misses
```

On 2026-12-19 the router before this folder routed 118 of 144 cases as
labelled (82 %): it sent "T3 thread", "T3", "Change the wake word in Prism"
and "Analyse my phone's battery usage" to Koog, and every timer to `other`.
On 2026-12-24 nine cases for playing something in an app joined them ("Play
The Snowman on the Apple TV", "Continue watching"): the router until then
sent six of the nine to `open_app` or `smarthome`. The same day twelve for
navigation did: "Navigate to … with Google Maps" went to `open_app`. Then 41
for Live mode did, among them live streams, scores and changes to Live itself,
which aren't it. On 2026-12-28 24 for muting did: the router until then took
"Mute the microphone" and "Enable live mode and mute it" for the phone's sound.
Then ten for news of all threads did, one of which went to a T3 agent.
The router here routes 239 or 240 of 240: "Can you start a live
conversation?" is on the edge, and goes to Koog at times, which has `live_mode`.
