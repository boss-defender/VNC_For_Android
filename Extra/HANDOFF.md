# HANDOFF — read `Progress/` first

This project (`VNC_For_Android`) is a from-scratch parental-control / remote
support system for Android: an Android agent (`vnc_client.apk`) plus a
single-file Python controller (`vnc_controll.py`).

**If you are a new AI agent or human taking over, open these in order:**

1. `Progress/00-START-HERE.md` — what the project is, current state, quick start.
2. `Progress/06-FUTURE-AGENTS.md` — **where it left off**: P0/P1/P2 tasks,
   known bugs, Android audit checklist, test-harness plan, first-30-minute steps.
3. `Progress/02-ARCHITECTURE.md`, `Progress/03-PROTOCOL.md`,
   `Progress/04-BUILD.md` as needed.
4. `Progress/05-WORKLOG.md` — everything done so far, newest first.

**Current status in one line:** release **1.3.0 / code 31** builds, is signed
and runs on the owner's vivo V2338A (Android 16); the full feature set
(screen, camera, mic, **MP4 camera + mic recording**, files, search, SMS,
**real PTY shell with interactive prompts, Ctrl+Z stop and Ctrl+B background**,
stealth, **full-volume find siren with stop + duration**, **device owner
on/off**), was verified end-to-end through the Funnel, and
`Work/tests/run_all.py` passes 87/87.

**Hard rules:** work only inside this directory; `NEED_help/` and
`Parental_Control/` are read-only references; keep `Progress/` updated.

Deliverables live in `Our_version/` (`Apps/`, `Source_code/`).