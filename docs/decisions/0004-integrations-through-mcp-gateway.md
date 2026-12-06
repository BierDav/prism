# ADR 0004: The owner's accounts go through the CLIProxy MCP gateway

- **Status:** accepted
- **Date:** 2026-12-06

## Context

Prism had its own integrations with the owner's accounts:

- **QuickMe:** a sign-in at auth.quickme.at, with the session refreshed by the leading worker. It handed out Gmail and Microsoft tokens from Logto's Secret Vault.
- **Mail:** IMAP, SMTP and JMAP accounts, used by the phone's mail tools, the SDK's `mail.search` and new-mail waits and subscriptions.
- **Google Contacts:** read and written through the People API, by the worker (`prism contacts`) and by the phone.
- **FH OÖ Moodle:** connected through the mobile app's sign-in, with its own assistant tools.

Each needed its own sign-in, token handling, settings and UI, and each was written again for every client.

The owner's CLIProxyAPI gateway (https://ai.quickme.at) now serves an MCP gateway at `/mcp`. It brings together the MCP servers of the owner's accounts behind the same client API keys as inference:

- Google Workspace: Gmail, Calendar and Contacts.
- mailbox-mcp for the other mail accounts.
- Matrix.
- Moodle.

## Decision

Prism no longer owns these integrations. QuickMe, mail, Google Contacts' People API code and Moodle are removed from the worker, the FFI, the CLI, the SDK and the apps.

The phone's assistant reaches the owner's accounts through the gateway:

- **Calls:** it uses the key it already uses for inference (`assistant_api_key`) and speaks MCP 2026-07-28 (stateless).
- **Tools:** it has two of them. `integration_tools` searches the gateway's tools; `integration_call` runs one. The gateway can list more than a hundred tools, and these two keep that list out of every request.
- **Contacts:** the phone's copy of the owner's Google Contacts, used by the lookup, dictation cleanup and `contact_save`, is read and written through the Google server's `list_contacts`, `get_contact` and `manage_contact`.

Matrix sign-in stays in the app. The app's own Matrix client, Rocky, and the encrypted chats depend on it.

## Consequences

- One place connects an account, and every MCP client gets it: T3 agents, the phone and others.
- New-mail waits and subscriptions are gone until the gateway offers new-mail events. That contract is being designed on the CLIProxy side; Prism adds the triggers back against it.
- The gateway's Google server must fill in the owner's address (`user_google_email`) itself. The phone doesn't know it.
- Prism depends on the gateway's tool names (`<upstream>__<tool>`). Contacts match by suffix (`__list_contacts`). Everything else goes through the model, which searches the tools before each use.
- Supersedes the `mail.*` and `moodle.*` names of ADR 0003's `prism_run` surface; `integrations.tools` and `integrations.call` replace them.
