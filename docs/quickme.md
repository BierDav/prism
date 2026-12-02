# QuickMe: Prism's account

QuickMe is the owner's account at `https://auth.quickme.at` (Logto 1.46,
`manifests/auth-pilot` in selfhosted-platform). Signing in to Prism with it
once connects what the account links:

- **Gmail** and **Microsoft mail** (Outlook.com, Microsoft 365): Prism adds
  them as mail accounts that sign in over IMAP and SMTP with XOAUTH2, with
  access tokens from QuickMe's Secret Vault. No app passwords.
- **Matrix**: the app signs in to MAS (`https://auth.matrix.quickme.at`),
  whose upstream is QuickMe, so the browser already has the session.
- **Moodle** (`https://elearning.fh-ooe.at`): Moodle's mobile-app
  sign-in ("university Login", Microsoft) gives a web-service token for the
  assistant's Moodle tools. university's Microsoft tenant doesn't let students
  consent to QuickMe's Microsoft app, so this one goes through Moodle's own
  sign-in, not QuickMe.

## QuickMe's side

| What | Where |
|---|---|
| Prism's client | Logto application `quickmeprism`, type Native (public, PKCE), redirect `at.quickme.prism://quickme/callback`, `alwaysIssueRefreshToken`; refresh tokens rotate on every use (14 days sliding, at most a year) |
| Gmail | social connector `quickmegmail` (OAuth 2.0, target `gmail`, scope `openid email profile https://mail.google.com/ https://www.googleapis.com/auth/contacts`, offline, token storage; the contacts scope since December 2026, for `prism contacts` and the assistant: a Gmail linked before needs linking again, and the People API enabled in the client's Google Cloud project), link-only: linked in the Account Center, not a sign-in button |
| Microsoft | social connector `quickmemicrosoft` (OIDC, target `microsoft`, authority `common`, scope `openid email profile offline_access https://outlook.office.com/IMAP.AccessAsUser.All https://outlook.office.com/SMTP.Send`, token storage), also a sign-in button; Entra app "QuickMe" `c53b20ed-1f03-44ab-9c83-1c9e2e004c8c` in the owner's directory |
| Linking | `https://auth.quickme.at/account/security` (Logto's Account Center) |
| A linked account's current token | `GET https://auth.quickme.at/api/my-account/identities/{target}/access-token` with a QuickMe access token of `quickmeprism` that has the `identities` scope: `{access_token, expires_in, scope, token_type}`. Logto refreshes the provider's token itself when it has expired. 404: not linked or no token stored |

## The session

Only the leading worker refreshes the QuickMe session, because every refresh
rotates the refresh token: two holders would log each other out.

1. The app signs in: authorization code with PKCE in a Custom Tab,
   `client_id=quickmeprism`, `scope=openid profile email offline_access identities`,
   `prompt=consent`, redirect `at.quickme.prism://quickme/callback`. It
   exchanges the code at `https://auth.quickme.at/oidc/token` itself.
2. It hands the tokens over with `PUT /v1/quickme/session` and forgets the
   refresh token.
3. The leader keeps the QuickMe access token fresh (refreshes when less than
   20 minutes are left, checks every minute) and publishes it with the
   account's linked identities in the setting `quickme.access`.
4. Whoever needs a Gmail or Microsoft token (the worker's `mail.search`, the
   phone's mail tools) asks the Account API with that access token, right
   before it connects.

Settings (Rocky `settings`, replicated to the apps like `mail.accounts`):

| Key | Written by | Value |
|---|---|---|
| `quickme.session` | the app (`PUT /v1/quickme/session`), then the leader on every refresh | `{"refreshToken", "subject", "username", "email", "name", "signedInAt", "device"}` |
| `quickme.access` | the leader | `{"accessToken", "expiresAt", "subject", "username", "email", "name", "identities": [{"target", "email", "name"}], "updatedAt", "error"}`; `error` set (and the token empty) when the session is gone: refresh refused, signed out at QuickMe |

When the leader first sees a session, and whenever `identities` change, it
adds a mail account for each linked `gmail` and `microsoft` identity that
`mail.accounts` doesn't have yet (matched by address), with `auth:
"quickme"`. It never removes accounts on its own.

## API

| Call | Answer |
|---|---|
| `GET /v1/quickme` | `{"signedIn", "username", "email", "name", "identities": [{"target", "email", "name"}], "expiresAt", "error"}`, no tokens |
| `PUT /v1/quickme/session` | body `{"refreshToken", "accessToken", "expiresIn", "idToken"}`; stores `quickme.session` (claims from the ID token) and a first `quickme.access` from the given access token, so the apps work before the leader's first refresh. Answers like `GET /v1/quickme` |
| `DELETE /v1/quickme` | removes both settings and the mail accounts with `auth: "quickme"`; answers like `GET /v1/quickme` |
| `GET /v1/quickme/access-token` | `{"accessToken", "expiresAt"}` from `quickme.access`; 404 when signed out (also when QuickMe refused the session: `error` is set), 409 (`code: "expired"`) when it has expired |

## Mail accounts

`MailAccount` (shared/, the `mail.accounts` setting) gains:

| Field | Values |
|---|---|
| `auth` | `"password"` (default; `password` is the IMAP/SMTP password or the JMAP bearer token) or `"quickme"` |
| `quickmeTarget` | for `auth: "quickme"`: `"gmail"` or `"microsoft"` |

The accounts the leader adds:

| Target | IMAP | SMTP |
|---|---|---|
| `gmail` | `imap.gmail.com:993` implicit TLS | `smtp.gmail.com:465` implicit TLS |
| `microsoft` | `outlook.office365.com:993` implicit TLS | `smtp-mail.outlook.com:587` STARTTLS |

IMAP signs in with `AUTHENTICATE XOAUTH2 <base64("user=" email "\x01auth=Bearer " token "\x01\x01")>`
instead of `LOGIN`; SMTP with Kotlinmailer's `SmtpAuth.OAuth2(email) { token }`.

## Matrix

The app registers itself with MAS once (dynamic client registration,
`https://auth.matrix.quickme.at/oauth2/registration`, native client,
`client_uri` `https://prism.quickme.at/`, redirect
`at.quickme.prism:/matrix/callback`), then signs in with PKCE, scope
`openid urn:matrix:org.matrix.msc2967.client:api:* urn:matrix:org.matrix.msc2967.client:device:<new id>`.
It keeps the tokens in its own storage and refreshes them (MAS access tokens
last minutes). The assistant's Matrix tools use them; there is no other way
in. MAS signs in only through QuickMe and takes the Matrix username from the
Logto username, so the QuickMe sign-in chains straight into Matrix's.

## Moodle

`https://elearning.fh-ooe.at/admin/tool/mobile/launch.php?service=moodle_mobile_app&passport=<random>&urlscheme=moodlemobile`
in a Custom Tab; after "university Login" Moodle redirects to
`moodlemobile://token=<base64("md5(site url + passport):::token[:::private token]")>`,
which Prism takes (intent filter on the scheme `moodlemobile`) after it checks
the md5. The token is kept in the setting `moodle.sites`
(`[{"url", "token", "userId", "fullName", "siteName"}]`, `GET/PUT
/v1/settings/moodle`) and used with
`{site}/webservice/rest/server.php?wstoken=…&wsfunction=…&moodlewsrestformat=json`.
