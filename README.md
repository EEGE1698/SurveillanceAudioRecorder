# SurveillanceAudioRecorder

Android (Kotlin) audio-only recording app: background long-form recording, chunked files, live streaming playback, Wi-Fi backup through the Storage Access Framework.

- Main tree: v21 (versionName 1.0.21, git-structured export, newest). v21 merges the 1.0.18 line (real-device-verified stability fixes) into the v20 line; build and verification notes are in `CLAUDE.md`.
- `archive/`: packaged releases v2 – v13 (merged), src-r5 and the fixed build.
- `docs/`: an external review note (`review-deepseek.txt`) covering a StorageManager cleanup issue — check whether it is fixed in v18 before treating it as current.
