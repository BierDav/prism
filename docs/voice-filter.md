# Only the owner's voice in Live

Live can leave out everyone but the owner: other people, a television, music,
noise and what is left of Prism's own voice.
[ADR 0018](decisions/0018-live-hears-only-the-owner.md) says why it works this
way. **Phone → Voice recordings → Only my voice** switches it off or on for the
next Live. The switch shows only on a phone that has the network.

| Part | Where |
|---|---|
| Rates, level, frames, delay, stepping aside | `assistant/core/VoiceFilter.kt` |
| The network in LiteRT, its file and the switch | `assistant/LiveVoiceFilter.kt` |
| In front of GPT-Live: WebRTC's capture, after its processing | `LiveCatchUp` in `assistant/LiveBacklog.kt` |
| In front of gpt-realtime, and before a session is up | `record()` and `hear()` in `assistant/LiveConversation.kt` |

The network takes 160 ms at a time on a thread of its own. The microphone's
thread takes what is ready, always 227 ms behind. If one step is late,
Live hears a gap and what follows comes later, until the next silence makes up
for it. After an error, or five steps in a row that took longer than 160 ms,
Live hears the microphone as it is; the log says so (`PrismLive`).

What the owner sees move and what stops a reply on the speaker still comes from the microphone itself.
A mute waits those 227 ms longer, so the last word is not lost. The
[recordings](recordings.md) keep the unfiltered microphone, where the phone
gives Live a second recorder.

## The file

It is trained on the owner's voice, so it is in no repository, release or
backup of Prism's. The private Voice Lab repository makes it
(`separation/README.md` there) and copies it:

```sh
adb push voice.tflite /sdcard/Android/data/at.quickme.prism/files/voice-filter/voice.tflite
```

Other apps can't read that folder. Prism takes the file at the next Live.
Removing it, or uninstalling Prism, removes the filter.

LiteRT, 32-bit floats, fixed sizes, the owner's voice samples baked in:

| Tensor | Shape | What |
|---|---|---|
| in `wav` | 1 × 2816 | 16 kHz, −1 to 1: the last 256 samples and 2560 new ones, speech at about 0.05 |
| in `memory` | 8 × 32 × 128 | zeros at first, then the last step's |
| out | 1 × 10 × 512 | frames every 256 samples, windowed (Hann, twice), at −2 times the level |
| out | 8 × 32 × 128 | the memory for the next step |
