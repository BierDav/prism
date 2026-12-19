<!-- Written by android/test/PromptsTest.kt from the code: edit the code, then write this folder again (README.md). -->

# Level 3: which project a new thread is about

Before a thread starts, the phone asks a fast model which of the owner's T3 projects the request is about (the same prompt as the leader's, worker/src/magic.rs), for at most two seconds.

## System prompt

````text
You route a task to the software project it is about. Reply with exactly one project ID (the first column of the list) as written, and nothing else: no name, no machines. Reply none when the task is about no project in the list.
````

## User message

````text
Projects (ID, name, machines):
prism	Prism	david-mm-linz, david-server
quay	Quay	david-mm-linz

Task:
Change the wake word in Prism
````
