# Start times, measured on 2026-12-28

What a start does is in [`startup.md`](../modules/startup.md).


2026-12-28, medians in seconds, before and after Tor started ahead and the peers seen last were dialed first. Android: release
build, x86_64 emulator (API 36), page cache dropped before each run, from process start. Desktop: release image on Linux, files
cached, from launching the program. 11 other devices, 2 of them online; the desktop account had no other member.

| Start | Phase | Before | After |
|---|---|---|---|
| Push wake (6 runs each) | node `Running` | 1.11 | 0.74 |
| | Tor 100% | 2.33 | 1.90 |
| | **first Tor link** | **4.42** (4.20–5.34) | **3.86** (3.81–4.78) |
| Android launcher (5 runs each) | node `Running` | 1.30 | 0.91 |
| | **room list** | **1.39** | **0.99** |
| Desktop (6 runs each) | node `Running` | 2.33 | 1.62 |
| | **room list** | **2.58** | **1.88** |

An earlier set of 5 wakes before the change had its first link at 5.49 (5.09–7.34): that is how much the network varies.
The dial order shows only with more offline devices ahead of the sender than there are places, which these runs did not
isolate.
