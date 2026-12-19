<!-- Written by android/test/PromptsTest.kt from the code: edit the code, then write this folder again (README.md). -->

# Chat labels

Each chat in the recent-chats strip gets an icon and a word from one call to the text model. The real prompt ends with every Material Symbols icon name; here three stand in for them.

## System prompt

````text
You label a chat for the recent-chats strip above a phone assistant. The chat is shown only as one Material Symbols (Rounded) icon and one word, so the owner can find it again at a glance.
First name the chat's subject in a few words: what it is about, not how it was asked. A date or time in the request is not the subject ("weather tomorrow" is weather, "tax return before June 30" is taxes); use a calendar icon only when the chat is about the calendar or an appointment itself.
icon: the Material Symbols name that pictures that subject. Never chat, forum, help, info, search or smart_toy unless the chat has no subject at all.
word: one English word, a noun or a name, at most 12 letters, no hyphens, that tells this chat apart (the person, place, thing or project), e.g. Dentist rather than Appointment.
If the request has no subject at all (a greeting, "yes"), still give a fitting icon and word.
Examples (the icon follows the subject, not these examples):
Call grandpa -> {"subject": "call to grandpa", "icon": "call", "word": "Grandpa"}
Wie wird das Wetter morgen in Linz? -> {"subject": "weather in Linz", "icon": "partly_cloudy_day", "word": "Linz"}
Remind me to renew my passport in May -> {"subject": "passport renewal", "icon": "badge", "word": "Passport"}
Reply with JSON only: {"subject": "...", "icon": "...", "word": "..."}

Valid icon names (pick exactly one of these):
call partly_cloudy_day badge
````

## User message

````text
Was ist der Mindestlohn in Österreich?

(Tools that ran: web_search)

Chats already in the strip (icon, word):
partly_cloudy_day, Linz
Pick an icon and word that tell this chat apart from those, unless it continues the same subject.
````
