# ADR 0006: Smart-home changes run at once and leave a card to adjust or undo them

- **Status:** accepted
- **Date:** 2026-12-15
- **Supersedes:** the confirmation card for `home_control` in [ADR 0004](0004-integrations-through-mcp-gateway.md)

## Context

[ADR 0004](0004-integrations-through-mcp-gateway.md) routes the assistant's Google Home changes through the gateway's `googlehome` server. A change the model made (`home_control`, `home.control` in `prism_run`) waited for the owner's tap on a trusted "Confirm Google Home change" card (`HomeGuard`, `TurnGuard.authorizeHome`). The reason: the LLM tier also reads untrusted mail, web pages and screens, and text in them could ask for a change.

The gateway's ghome changes only lights, plugs (outlets) and switches. Locks, thermostats, speakers, scenes and routines are out of its reach, and `GatewayHome.target` refuses a lock by name. In daily use the card meant two steps for "turn the bedroom light on", and the owner often couldn't see what the model had understood until it was done.

The owner decided (2026-12-15): "we don't need a confirmation card, but I always want a card to be visible after such changes in a smart compact way; they should allow me to quickly fine adjust or revert if the assistant got me wrong."

## Decision

- **No confirmation.** `home_control` changes lights, plugs and switches at once, from the model's tiers as from the fast local router. `HomeGuard`'s confirmation card, its `confirm_home_action` and `cancel_home_action` events and `TurnGuard.authorizeHome` are removed. What `home_control` is asked is still checked before anything is sent (`core/HomeWrite.kt`). An unknown or ambiguous target still goes back to the model, and a lock is never changed. Google Home's tools still go only through `home_devices` and `home_control`, never `integration_call`. A tap on a confirmation card stored in an older conversation does nothing.
- **Every change leaves a card.** It is the catalog's own component `HomeDevices` (`core/HomeCard.kt`, drawn by `a2ui/CardViews.kt`). It is always shown in the conversation, unlike other tools' cards, which the model has to place. The card has one rounded tile per device the change touched, two to a row, as in a phone's quick settings. Each tile shows the device's name (and room when the devices are in several rooms) and its state as Google Home reads it back: on or off, brightness, color temperature, or offline, not confirmed, failed, or can't take it. Its glyph takes the light's color while it is on, and the tile fills with the brightness (fully for a device that only switches). A tap does the device's main action (on or off); a swipe across sets the brightness, off at the far left. A tap shows its result at once and goes out without waiting: nothing on the card spins or is disabled meanwhile. Each device's changes are sent in order, and a newer tap supersedes one still waiting. The tile then shows what Google Home confirms. Undo is offered only while it would change something, and it puts every touched device back to the state before the change. Before Undo acts, it reads each device's state again, so an old card reopened from history still works.
- **The card's taps act at once.** They are the owner's own hand, through the same gateway calls (`ghome_device_set`). The card then shows what Google confirms, and the model hears of it at the start of its next turn (HandNotes). Only devices on the card can be changed from it, and only with settings they take. The same component in a surface the model composes with show_ui only ever makes a turn.
- **Honest text stays.** The model's `home_control` result still lists every device (PR #202's outcomes). It is told the owner sees the card, so it answers in a sentence. The local router's answer shrinks to one line beside the card ("Done: Table Led on. Not changed: Bedroom Light (not confirmed)."). The model's history keeps the whole result.

## Consequences

- Text in a mail, a web page or a screen that the model obeys can switch a light, plug or switch without asking. The system prompt still says that only the owner's request can authorize a smart-home change. The card shows the change at once, and Undo reverts it. This is the risk the owner accepted. A kind of device ghome learns to change later (a lock, a thermostat) is outside this decision and needs a decision of its own.
- A change first needs the state of each device it touches. It takes a state Google Home reported less than a minute ago (`HomeStates`: reads and every change's read-back), else reads it, in parallel and up to 1.5 s (`HomeClient.STATE_MS`). A device whose state can't be read in that time is undone by switching it the other way. A device changed by hand elsewhere within that minute is undone to the state reported before.
- A model change where Google confirms nothing is still an error for the model (PR #202) and shows no card. The local router shows its card in that case too.
- Other guards are unchanged: during a phone call, placing a call and starting playback still wait for the owner's tap (CallGuard).
