<!-- Written by android/test/PromptsTest.kt from the code: edit the code, then write this folder again (README.md). -->

# Level 1: writing a message

A message Level 1 sends itself ("Schreib Papa, dass ich morgen komme") is written by one tool-less call to the text model picked on the Phone tab (else dictation's), with the rooms Level 1 found and their last 8 messages. It answers with JSON only.

## User message

````text
User request: Schreib Papa, dass ich morgen komme

Candidate rooms and recent messages:
- roomId: !papa:example.org | name: Papa (WA)
  Papa: Kommst du morgen?
  Me: Weiß ich noch nicht

Return ONLY a JSON array of messages to send: [{"roomId": "!...", "body": "..."}]. Write each message as the owner would, in the language and tone they used, without a signature; send only to the rooms the request names.
````
