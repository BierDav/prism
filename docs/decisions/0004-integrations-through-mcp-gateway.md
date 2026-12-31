# ADR 0004: The owner's accounts go through the CLIProxy MCP gateway

- **Status:** accepted (`prism.messages.send` retired by [ADR 0005](0005-prism-mcp-replaces-sdk.md); Google Home's confirmation card superseded by [ADR 0006](0006-home-changes-without-confirmation.md))
- **Date:** 2026-12-06

## Context

Prism had its own integrations with the owner's accounts:

- **QuickMe:** a sign-in at auth.example.org, with the session refreshed by the leading worker. It handed out Gmail and Microsoft tokens from Logto's Secret Vault.
- **Mail:** IMAP, SMTP and JMAP accounts, used by the phone's mail tools, the SDK's `mail.search` and new-mail waits and subscriptions.
- **Google Contacts:** read and written through the People API, by the worker (`prism contacts`) and by the phone.
- **Moodle:** connected through the mobile app's sign-in, with its own assistant tools.
- **Google Home:** the phone used Google's Home APIs for Android SDK (not on a Maven server; `android/home_sdk.py` put it into the local Maven repository for every build) with the Google account signed in on the phone, after the owner let Prism in on Google's consent screen, which needed an OAuth client in a Google Cloud project. It never worked reliably.
- **Matrix:** the phone signed in through MAS (OAuth with PKCE in a Custom Tab), kept its own session and device, and used the Matrix Rust SDK for end-to-end encrypted rooms (device verification, key backup recovery). The assistant's Matrix tools, the lookup of a contact's chats, the fast local router's replies and the SDK's `prism.messages.send` all sent through that session.

Each needed its own sign-in, token handling, settings and UI, and each was written again for every client.

The owner's CLIProxyAPI gateway (https://ai.example.org) now serves an MCP gateway at `/mcp`. It brings together the MCP servers of the owner's accounts behind the same client API keys as inference:

- Google Workspace: Gmail, Calendar and Contacts.
- mailbox-mcp for the other mail accounts.
- Matrix.
- Moodle.
- Google Home (the `googlehome` upstream: ghome, github.com/piekstra/google-home-cli, over the Google Home app's own API).

## Decision

Prism no longer owns these integrations. QuickMe, mail, Google Contacts' People API code and Moodle are removed from the worker, the FFI, the CLI, the SDK and the apps. So are the phone's Matrix sign-in, its session and the Matrix Rust SDK (with Custom Tabs, which only that sign-in used), and the Home APIs SDK with its consent screen, its build step and the local Maven repository it needed.

The phone's assistant reaches the owner's accounts through the gateway:

- **Calls:** it uses the key it already uses for inference (`assistant_api_key`) and speaks MCP 2026-07-28 (stateless).
- **Tools:** it has two of them. `integration_tools` searches the gateway's tools; `integration_call` runs one. The gateway can list more than a hundred tools, and these two keep that list out of every request.
- **Contacts:** the phone's copy of the owner's Google Contacts, used by the lookup, dictation cleanup and `contact_save`, is read and written through the Google server's `list_contacts`, `get_contact` and `manage_contact`.

- **Matrix:** everything Matrix does on the phone goes through the gateway's Matrix server (matrix-mcp, tools `matrix__*`), as the account and device signed in there (`assistant/core/GatewayMatrix.kt`, `MatrixClient`):
  - the assistant's `matrix_rooms`, `matrix_read`, `matrix_send` and `matrix_edit` (and the edit by hand on a message's card) use `list_joined_rooms`, `list_recent_activity`, `room_members`, `read_recent_messages`, `send_text_message` and `message_edit`, under the same names and cards as before;
  - the lookup ahead of a turn keeps the rooms in a file, with who each chat is with from `room_members` (read once a room, in the background), so a contact's bridged chats are still found by number and network;
  - the fast local router reads candidate rooms' recent messages and sends its replies the same way;
  - the SDK's `prism.messages.send` keeps its whole approval flow on the phone (recipient resolution, the phone-local resolution and sent records, pre-claim verification against `whoami` and the joined rooms, at most one send, the late `/done` replay). Only the transport changed: the room is resolved from the gateway's rooms and the text goes out with `send_text_message`.

  The gateway's device decrypts end-to-end encrypted rooms when it is cross-signed (`matrix__verify_status`); keys and verification are managed there, not on the phone.

- **Google Home:** the assistant's home tools go through the gateway's `googlehome` server (ghome's `ghome mcp`, tools `googlehome__*`; `assistant/core/GatewayHome.kt`, `HomeClient`):
  - `home_devices` lists the devices room by room with `ghome_devices` and reads a device's or a room's state with `ghome_device_state`;
  - `home_control` switches one device or sets a light's brightness, color or color temperature with `ghome_device_set`, and a room's lights with `ghome_room_lights`; "all lights" or the whole home is `ghome_room_lights` for each room that has lights. It still needs the owner's tap on a trusted confirmation card (HomeGuard), and a device card's switch sets that device; *superseded by [ADR 0006](0006-home-changes-without-confirmation.md): a change runs at once and leaves a card with each device's switch, a brightness slider and Undo;*
  - the fast local router switches and dims through the same client.

  ghome changes only lights, outlets and switches, so the thermostat, speaker volume and mute, scenes and "Ok Google" commands (`home_command`, routines) are gone, and locks are never changed. Without googlehome tools on the gateway the assistant says that Google Home isn't connected there; nothing falls back to the phone.

## Consequences

- One place connects an account, and every MCP client gets it: T3 agents, the phone and others.
- New-mail waits and subscriptions are gone until the gateway offers new-mail events. That contract is being designed on the CLIProxy side; Prism adds the triggers back against it. *The gateway's `mail_changes` feed is that contract; [ADR 0017](0017-chats-go-on-by-themselves.md) brings the waits back.*
- The gateway's Google server must fill in the owner's address (`user_google_email`) itself. The phone doesn't know it.
- Prism depends on the gateway's tool names (`<upstream>__<tool>`). Contacts match by suffix (`__list_contacts`), Matrix by `matrix__<tool>`, Google Home by `googlehome__<tool>`, and all rely on the JSON or text their tools answer with. Everything else goes through the model, which searches the tools before each use.
- Matrix's send takes no transaction ID, so at most one send of an approved SDK message rests on the phone's own sent record (as it already did for encrypted rooms). A room list that comes back empty is treated as the gateway still syncing, never as "no such recipient".
- The gateway's Matrix server renders a text it sends as Markdown (`formatted_body`); the plain `body` stays as written.
- Supersedes the `mail.*` and `moodle.*` names of ADR 0003's `prism_run` surface; `integrations.tools` and `integrations.call` replace them.
