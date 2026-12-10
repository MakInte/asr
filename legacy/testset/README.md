# Phase 1 test set

20 clips from your recordings, used to choose the transcription and translation models.

```
testset/
├── clips/            the 20 clips (5-15 s each), numbered 01-20
├── references.txt    Whisper's draft for each clip: correct these
├── work/             all clips from the 5 recordings they came from
└── tools/            the script that made this
```

## Your job: correct `references.txt`

Open `references.txt` in PyCharm. For each `### NN_...wav` heading, play that clip from
`clips/` (select it in Finder and press Space), then fix the text under the heading so it says
exactly what was spoken:

- Kannada in Kannada script, English words in English: `ನಲವತ್ತು bags Friday ಒಳಗೆ ಬೇಕು`.
- Amounts exactly as spoken, in words or digits: `ಹನ್ನೆರಡು ನೂರ ಐವತ್ತು` or `1250`.
- Can't make out a part: `[unclear]`. No real speech in the clip: `[none]`.
- Don't add punctuation you didn't hear; it isn't scored.

Some drafts are badly wrong (for example lines that repeat one syllable over and over); just
replace them. That's what the test is meant to catch.

## Clips you can swap in

The best test clips contain prices, quantities and other numbers. If a recording with those
comes in, replace any clip here: copy a clip from `work/` (or any 5-15 s WAV) into `clips/`
with the next free number, and add a `### <file name>` heading with its text.
