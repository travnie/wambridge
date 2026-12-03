# Development status

Last full status cross-check: 2026-10-14 (main branch, PR #213 and 2026-10-10 Build).
Additional physical foobar URL/PCM measurements from 2026-10-21 are recorded below; the
older dated validation and investigations remain historical evidence.

Historical lab journal. Measurement dates inside entries are retained. The numbered
investigation log is **not the current task queue**. Read [the documentation index](README.md),
[Android vNext](ANDROID_VNEXT.md) and `WAM_PROTOCOL.md` before playback work.

## Current status pointers

- **Open: audible control latency (pause/resume/stop/skip).** Still unmeasured; #234 only
  ships `WAMBRIDGE CONTROL_TIMING` (helper callback time, not click-to-sound). Needs a phone or
  USB microphone recording next to the speaker (the Legion's built-in mic has AGC) plus
  timestamped beefweb commands, baseline vs candidate, at least five trials per command,
  raw volume 3 or below, one control socket only. Method: `tools/wam-probes/README.md`.
- **foobar URL/PCM full-track runs (2026-12-03, #305 and #307 builds):** on each, a
  220-second track ran into the next with the seekbar at 1.00x (Beefweb position, raw
  volume 3); pause/resume, track change, stop and exit during playback left no helper
  behind. Not a listening test. Gate runs:
  [#305](https://github.com/travnie/wambridge/pull/305#issuecomment-7385979311),
  [#307](https://github.com/travnie/wambridge/pull/307#issuecomment-7386478971).
- **foobar URL/PCM full-track recheck (2026-11-22, #234 build `7e6bae2`):** Three
  241-second runs at M5 volume 2-3 (foobar -52 dB) took 245 s (0.98x), about 244 s (read
  from the log; the runner then advanced to the next track) and 245 s, with no position
  stall over 6 s and no `MEDIA_BUFFER_ERROR`. Idle ping to the M5 beforehand: avg 56 ms,
  max 261 ms, 0 of 30 lost (2026-10-21: avg 72 ms, max 355 ms, 5 % lost); during the runs
  avg 8-10 ms, max 98 ms. `GetApInfo` showed the M5 on the same 2.4 GHz link as before
  (ch 1, rssi 3); the Legion has since moved to 5 GHz. That fits the earlier stalls involving
  the PC's own Wi-Fi, but it is **not proven** (`CLOCK` diagnostics were off, three runs on
  one day). Pause, resume, next, stop and play-another all worked; no `ffmpeg`/helper was
  left behind and the M5 still answered. Nobody listened.
- **foobar URL/PCM full-track recheck (2026-10-21, unchanged `main`):** Three
  249-second source runs failed wall-clock acceptance (reported wall durations include
  305 and 310 seconds). Instrument logs showed 20–50-second gaps with full host buffering
  while the M5 stopped pulling the HTTP stream, plus `MEDIA_BUFFER_ERROR`. The speaker's
  2.4 GHz Wi-Fi link showed packet loss, but a network root cause is **not proven**.
  Nobody listened and acoustic control latency was not measured. The shorter start,
  pause/resume, next, seek and cleanup smoke succeeded; the full-track gate remains open.
  See the [short smoke](https://github.com/travnie/wambridge/pull/234#issuecomment-6320693289)
  and [full-track correction](https://github.com/travnie/wambridge/pull/234#issuecomment-6321793511).
  The dated 2026-08-02 checklist under “Stable on `main`” below was a valid earlier run,
  **not proof of current reliability**. The protocol summary links to this latest observation.
- **Android:** remaining hardware tests live in [Android vNext](ANDROID_VNEXT.md).
  PR #213 records that cold start 0 -> 3, Stop -> Play 3 and audible station-switch
  volume retention passed on the M5 (2026-10-02). Muted/paused switching and
  BBC 6 Music/Fallout FM 5 stability still need physical checks.
- **foobar:** universal PCM remains the default output. The separate
  `Send to WAM (Share)` context-menu command compiles and packages in the
  [2026-10-10 Build](https://github.com/travnie/wambridge/actions/runs/38056249154),
  but that foobar-to-M5 Share action has not been marked hardware-validated.
- **Other physical checks:** timed Android sleep presets and risky TuneIn writes.

## Historical investigations

## Stable on `main`

- SSDP discovery with subnet fallback and saved devices resolved by stable device ID.
- Raw volume, mute, pause, play, stop and standby control. The `status` action reads
  `GetPowerStatus` best-effort, capped at one second: the command does not exist on this
  firmware and answers with silence, and until 2026-08-15 letting that timeout propagate
  made the whole snapshot fail and reported a healthy speaker as unreachable. `power=` is
  therefore always `unknown` here. The front LED is the visible indicator, but it is no longer
  the only one: `GetMute` tracks it — `on` while dark, `off` while lit — so the power state can
  be read without a person in the room. It reads the mute flag rather than the lamp, though, and
  this component mutes deliberately in places, so it is an idle-state detector rather than a
  check to run right after one of our own actions.
- Direct `SetUrlPlayback`, custom radio stations and native TuneIn preset playback.
- Windows builds for bundled helpers and foobar2000 2.x x64.
- Restricted helper handle inheritance from merged PR #2.
- Persistent event listener from merged PR #9.
- `Playback -> WAM Bridge` submenu with emergency stop, standby and physical volume actions
  from merged PR #23.
- PCM HTTP server keeps the first FFmpeg and refuses duplicate stream requests, so one
  encoder owns stdin.
- `cp` is documented as normal for the URL path; no URL startup gate or power-cycle advice
  may depend on that submode. That rule was broken once by a gate in `cli.py` and is now held
  by `tests/test_docs_match_code.py`. Re-measured 2026-08-19: an internet stream played
  audibly for its whole run with `GetFunc` reporting `cp`, and leaving `cp` is `SetFunc` to
  another source and back to `wifi` - not a power cycle. In `cp`, `GetPlayStatus` omits
  `playstatus` and `GetMusicInfo` answers `errCode: Wifi Sub Mode is CP`; neither means the
  playback failed.
- Speaker-facing output profiles `flac` (default), `wav`, `wav24` and `mp3`, selected by
  `format` in the INI or `--format` on the helper. `flac` passed the full M5
  playback checklist; `wav` passed transport checks, but audible artifacts remain
  unverified. `wav24` was accepted by the M5 on 2026-08-15 but dropped the stream twice at
  thirteen minutes. See `FOOBAR_PLUGIN.md` for what each one costs.
- A bounded helper restart loop from merged PR #55, measured on hardware. A spawn that never
  reaches `PLAYING` is charged and the next one waits 0.5 s, then 1 s, 2 s, 4 s, up to an 8 s
  ceiling; the budget is forgotten after a minute with nothing failing. A helper that reached
  `PLAYING` and then died restarts immediately, which is the recovery that works.
- An Android adapter under `mobile/`, exposing the speaker to phone players over UPnP.
  Physical Neutron playback to the M5 is confirmed. As of PR #97, renderer starts from the
  app, Quick Settings tile and widget all auto-resolve/discover the WAM target; the native
  TuneIn screen exposes station artwork/metadata plus play/pause, mute, raw-volume and Stop.
  **Root UI 2026-09-22:** the launcher is now a persistent Home · Radio · Settings shell.
  Home consumes the shared runtime speaker snapshot for Now Playing and direct controls, and
  Radio owns the three `kind=speaker` presets read from the M5, while Home
  displays shared Now Playing state. They are the physical Radio-button slots; no
  local duplicate is persisted. Preset editing is deliberately not shipped yet: `SetSavePreset` /
  `SetMovePreset` remain behind the existing hardware-validation gate. **Rolling-release
  hardware pass 2026-09-23:** cold-start autodiscovery found and connected the M5 automatically;
  Czwórka and BBC Radio 1 started from the three Home presets. Trójka still did not start, which
  matches the already measured dead preset-0 station endpoint rather than an Android preset-call
  regression.

  **Radio MediaSession 2026-09-22:** RadioService now owns one framework MediaSession while
  radio is starting/recovering/playing. It mirrors the existing runtime state into Android
  BUFFERING/PLAYING/PAUSED/STOPPED, attaches the session token to the MediaStyle notification,
  and routes system play/pause/stop callbacks through the existing RadioService actions.
  RendererService creates no MediaSession, so DLNA ownership remains with the external player.
  Physical follow-up: verify notification, lock-screen and headset/Bluetooth actions on the M5.

  **Sleep timer / standby 2026-09-22:** Android now models timer state in the shared speaker
  snapshot and exposes 15/30/45/60 minute presets plus Off. The measured
  `SetSleepTimer(option=start|off,sleeptime=<seconds>)` / `GetSleepTimer` path is used without
  `pwron`. Requests stay on RadioService/RendererService when either owns the control plane;
  idle requests go through the normal speaker gate/resolver. Standby now stops app-owned
  playback and then arms a one-second speaker timer without restarting the prior owner.
  **Rolling-release hardware pass 2026-09-23:** Standby now turned the M5 front lamp dark, so
  the one-second Standby-now path is hardware-confirmed on this speaker. The normal 15/30/45/60
  countdown path was exercised from Android but still needs a duration/readback pass before the
  timed presets are called fully hardware-validated.

The stable universal transport is local HTTP started through `SetUrlPlayback`. The speaker
paces the HTTP side through TCP backpressure. Finite share/DLNA playback is proven as a
separate optional path but is not integrated into the foobar output.

## Merged: the foobar output clock (PR #21, `9b12d44`)

Merged 2026-08-02 after the full physical M5 checklist passed.

### What actually caused the runaway start

Not the clock. `process_samples` returns void, so a partial write cannot be reported and
the caller counts the whole chunk as delivered. The output took `min(free, chunk)` and
dropped the rest, so foobar advanced over audio that was never sent.

The per-second `CLOCK` line settled it in one run: `target` and `played` advanced at
exactly 1000 ms per second, `submitted` at about 1035 ms, `buffered` sat between 3.8 and
4.0 s of a 4.0 s capacity and `free` hovered near 100 ms — while foobar ran a 220 s track
out in 22 s. Every clock term was behaving. About nine tenths of each chunk was going in
the bin.

**Rule that follows: the void `process_samples` must accept every frame it is offered,
blocking until there is room.** Only give up when the stream is shutting down, flushing or
has been replaced. `process_samples_v2` keeps reporting partial writes; that is what its
return value is for.

After the fix, measured over a complete track: median 1.00x, 100% of samples between 0.9x
and 1.1x, natural transition into the next track, no leaked encoder.

Every hypothesis that preceded this — clock anchoring, refresh ordering, capacity —
described terms that measurement showed to be correct. None of them was the fault.

### What else the branch carries

- matched shared-socket responses: a rejected `SetUrlPlayback` fails the attempt and a
  rejected unmute fails startup, so `WAMBRIDGE PLAYING` cannot be printed over a speaker
  that was muted for startup and never unmuted,
- a `CLOCK` counter line behind `diagnostics=1`, in two phases: one a second for the first
  240 lines of each stream, then one every thirty seconds for as long as that stream lasts.
  It used to stop dead at 240 — four minutes in — which made it blind to anything that is
  not a startup problem, and a run that logged 240 healthy samples then went quiet read
  exactly like a healthy one,
- a write probe that prints its numbers again,

- counts queued, in-progress and submitted PCM in latency and capacity,
- starts one cumulative host clock at `WAMBRIDGE AUDIO_STARTED`,
- shifts that anchor only for pause and never re-anchors it to pipe-write completion,
- caps played frames by submitted frames,
- keeps `force_play()` as a transient drain request,
- keeps one TCP `55001` connection for commands and events,
- leaves `StartPlaybackEvent` diagnostic on URL/PCM instead of a 45-second hard gate,
- mirrors helper logs and errors into the foobar console,
- keeps FFmpeg free of `-re` and refuses duplicate stream encoders.

Physical measurements behind the design:

- gating capacity on `StartPlaybackEvent` filled the minimum four-second buffer and froze
  foobar after four seconds,
- releasing capacity from a clock repeatedly reset to `now` let foobar advance at about 94x,
- short `f32le -> FLAC -> M5` runs produced audible sound,
- the audibly playing URL path did not emit a matching start event before the old timeout,
- `NETWORK_TIMEOUT_ERROR` disappeared after stream starvation was fixed.

## Measured: about six seconds of audio delay

Re-measured 2026-08-08 on the physical M5 from the build of PR #41 (`78da8b2`, installed
and verified 69/69 by hash), with `startup_silence=0`. Method unchanged: the foobar volume
is changed through beefweb, the playback position at the moment of the change is recorded,
and the listener reads the position off the seekbar when the change is heard. Four changes
per run instead of two, over the same passages of the same 19-minute 44.1 kHz source, so
the two formats are compared on identical material.

| passage | FLAC | WAV |
|---|---|---|
| 192 s | 7.94 s | 5.97 s |
| 217 s | 5.91 s | 4.95 s |
| 242 s | 6.90 s | 5.91 s |
| 267 s | 5.91 s | 5.89 s |
| mean | **6.67 s** | **5.68 s** |
| spread | 2.0 s | 1.0 s |

**End-to-end delay is about 6.7 s on FLAC and 5.7 s on WAV.** The listener reads whole
seconds off the seekbar, so a single pair carries about a second of quantisation; the mean
difference of 1.0 s is at that limit and rests on the pattern - four passages out of four
in the same direction, and half the spread - rather than on the average alone.

Pause and resume agree from two other directions, same session: after a pause the sound
stopped about 5 s later, and after resuming from 51.98 s it came back at 58 s, so 6.0 s.
Three methods, one answer.

**The previously recorded 13.4 s is superseded.** It was measured 2026-08-02 on a much
older build with `startup_silence=1500`, from two data points, on unrecorded material.
The silence accounts for 1.5 s of the difference and nothing here accounts for the rest,
so treat the older figure as history rather than as a term to subtract from.

### The `wav` profile passed the physical checklist

Same session, same 19-minute source, sampled at 1 Hz with the process tree and socket table
beside beefweb. Every criterion in `AGENTS.md` measured rather than judged:

| criterion | result |
|---|---|
| track at wall-clock speed | 300 samples, `rate` median **0.999**, min 0.966, max 1.037, **100% within 0.9-1.1x** |
| stable seekbar | no excursion outside that band at any point |
| second track | index 3 to 4 seamless: 1140.69 s to 0.99 s, tempo back at once, **no restart** |
| seek | encoder retired and replaced in **under a second** while the helper's count never dropped; tempo back within ~2 s |
| pause/resume | 18 s paused, both sockets stayed `Established`, helper and FFmpeg alive, resumed from the same position |
| stop | 0 FFmpeg, 0 helper, no `Established` socket left |
| leaks | FFmpeg and helper never above 1; free RAM 2.2-2.4 GB throughout |

One honest gap: nobody was listening during these runs. The transport is proven; the absence
of audible artefacts is not. `flac` therefore stays the default and `wav` stays opt-in until
somebody has listened to a full track on it.

The 2026-08-27 `buffer_extra` sweep removed the unmeasured 2 s pad. At the new default
of 0, a three-minute M5 run logged 153 `CLOCK` samples with a 2.0 s capacity:
`buffered` 1.832-1.999 s (1.918 s average) and `free` 0-167 ms (81 ms average),
with no helper error or restart. The audible end-to-end total has not yet been re-measured.

| term | share | ours to change |
|---|---|---|
| host `buffered` | ~1.9 s | floored at 2.0 s by `clamp(bufferLength, 2.0, 30.0)` |
| `adelay` startup silence | 0 s by default; configurable up to 10 s | yes |
| FFmpeg and the HTTP socket | under a second | barely |
| the speaker itself | ~2 s on FLAC, less on WAV | partly, through bitrate |

Consequences, none of them optional to know:

- The host queue is no longer a four-second term; at about 1.9 s it is now in the same
  order as the speaker prebuffer. The remaining 2.0 s floor is the next buffer question.
- The volume slider applies a gain where PCM leaves the queue, and `queued` is 0-61 ms.
  Everything else is already past that point, so the slider cannot be responsive by
  construction. Route it to the speaker's own volume, which answers in about 1.3 s.
- Pause takes about 5 s to fall silent and resume about 6 s to come back, measured
  2026-08-08. Both are far above the 1.3 s a `55001` command costs, so routing them is still
  worth it - the prize is just five seconds rather than thirteen.
- **The prebuffer is partly bounded by bytes, confirmed twice.** A thinner stream is slower:
  `mp3` at 320 kbps measured 16.9 s against FLAC's 13.4 s on the old build. A fatter one is
  faster: `wav` at a constant 1411 kbps beat FLAC on every passage of the same source and
  halved the spread. The variance is the tell - FLAC's bitrate rides the material, so on an
  uneven mix the delay breathes with it, while WAV's constant rate does not. The gain is
  about a second, not the several the bitrate ratio alone would predict, which agrees with
  the mp3 ratio of 1.26x where 2.4x was expected: something else is bounded too.

## Closed investigations retained as evidence

### PR #4: manual PCM pacing

Closed without merge. It correctly proved that the M5 paces the speaker-facing HTTP stream
through TCP backpressure, but the original conclusion was too broad. Backpressure does not
pace foobar's own output accounting. Do not restore FFmpeg `-re` or HTTP throttling; fix
host latency and capacity instead.

### PR #7: finite share/DLNA playback

Closed without merge after the experiment became too large and its early assumptions were
invalidated. The useful result remains proven:

- `SetSharePlaybackControl` works,
- `device_udn` is the raw registered client UUID,
- media is served at `/DLNA/<objectid>` on port `49200`,
- `StartPlaybackEvent` confirms this path,
- finite playback can expose duration, pause and seek state.

A future implementation should be rebuilt as a small optional layer with one known-good
attempt, not resurrect the old fallback ladder.

## Current conclusions

### Universal URL/PCM transport

Status: validated on the physical M5. Pacing is correct; responsiveness is not.

- Works for files, radio and endless sources.
- Uses local HTTP without fake `Content-Length`.
- Uses one control connection and one encoder.
- Relies on speaker TCP backpressure for HTTP pacing.
- Requires separate bounded host accounting for accepted-but-not-heard PCM.
- Accepts every offered frame in `process_samples`, blocking until it fits. That entry point
  returns void, so a partial write is invisible and the caller counts the dropped remainder as
  played. Measured on the M5 (2026-08-02): foobar advanced 220 s of track in 22 s at a median
  11x while `submitted` grew at 1.04x, `buffered` sat at 3.8-4.0 s of a 4.0 s capacity and
  `free` hovered near 100 ms. The transport was never fast; the surplus was discarded.
- Matches shared-socket responses to the command that was sent. A matched `ng` fails startup
  for `SetUrlPlayback` and for the `SetVolume` that undoes the startup mute; an unanswered
  command still counts as success, and unmatched bodies stay diagnostics.

### Finite share/DLNA transport

Status: protocol proven, product integration deferred.

Use it later for local files that benefit from native duration, pause and seek. It cannot be
the universal foundation because it does not cover endless sources.

### Generic UPnP AVTransport

Status: rejected for the tested `SPK-WAM550`. The service is not exposed.

## Settled, do not re-litigate

Each of these cost real time and each is closed by measurement, not by argument.

| Question | Answer | Where |
|---|---|---|
| What caused the runaway start | `process_samples` returns void; taking `min(free, chunk)` binned ~9/10 of every chunk | this file, above |
| Does a lower bitrate shorten the delay | **No, it lengthens it.** MP3 320k = 16.9 s against FLAC's 13.4 s; and a fatter WAV beat FLAC on every passage | `WAM_PROTOCOL.md` |
| Is `cp` submode a fault | No. It is the normal submode for `SetUrlPlayback` and also the idle one | `WAM_PROTOCOL.md` |
| Does the SDK offer a hardware volume interface | `output_entry_v2::get_volume_control` exists but no public component implements it; not a foundation to build on | PR #30 |
| Does `flag_needs_shims` affect volume | No. It means regular `update()` calls and end-of-stream padding | SDK `output.h` |
| Can a command clear `cp` | Not observed. `SetPlaybackControl stop` is accepted and does not clear it | `WAM_PROTOCOL.md` |
| Does the M5 auto-power-down | **Yes, but only once every program lets go.** Then it goes dark after under 17 minutes idle. A session nobody ended keeps it lit indefinitely: measured 2026-08-16, 33 minutes and still lit after a foobar shutdown on a build that sent no release, against 17 min 4 s to dark on one that did. The interval itself has no knob - `GetPowerSaving` and `GetAutoPowerDown` do not exist - so `SetSleepTimer` (seconds) remains the only way to reach standby *on demand* | `WAM_PROTOCOL.md` |
| Does closing the stream end playback for the speaker | It does **since PR #48**. Before that nothing on the PCM path ever told it, so every session left a URL session whose source had vanished - and that is exactly what stopped the idle countdown from starting | `WAM_PROTOCOL.md` |
| How to tell whether the LED is lit | `GetMute`: `on` = dark, `off` = lit. Read-only commands do not wake a dark speaker; whether they reset the idle countdown on a lit one is unknown, so measure with one late reading, not a poll loop. Caveat: this component **also mutes deliberately** - `standby` sends `set_mute(True)` - so `mute=on` proves dark only when nothing has just muted it | `WAM_PROTOCOL.md` |
| Do hard-killed sessions wedge the speaker | No. 78 killed helpers left 29 sockets in `TIME_WAIT`, then one normal stop and it went dark unaided within ten minutes | `WAM_PROTOCOL.md` |

## Measured: the helper restart loop, and why a counter could not stop it

Killing one `wambridge-pcm.exe` while foobar played produced **77 restarts in 90 seconds**,
about one a second, and after the killing stopped the loop carried on by itself at one death
every 25 seconds (2026-08-16). No FFmpeg process ever appeared - the helper died before
encoding. Only stopping playback in foobar ended it.

The damage was not confined to this side. Each death left a socket in `TIME_WAIT` to port
55001, 29 of them at the peak, and at that point **the speaker stopped answering commands
altogether** for the first time we have seen; it came back slower than usual, 0.14-0.26 s
against the normal 0.02-0.12 s. The front LED was still lit four minutes after the last death.

What kept it going is worth stating plainly, because it defeats the obvious fix: reporting a
failure throws `exception_output_invalidated`, and foobar answers that by **constructing a new
output object**. A retry counter held in that object is therefore zero again on every attempt,
which is why the retries never slowed down. The budget has to outlive the rebuild, so it lives
at file scope.

The discriminator is `PLAYING`. A helper that reached it and then exited is the speaker ending
a stream, and restarting immediately is the recovery that works - about two and a half seconds
of silence and audio is back. Only spawns that never got there are counted, and each one pushes
the next attempt further out: 0.5 s, 1 s, 2 s, 4 s, up to an 8 s ceiling, with the whole budget
forgotten after a minute in which nothing failed.

**Where the count is taken decided whether any of this worked, and two placements failed on
hardware before the third held.** Both failures share a shape worth remembering: the accounting
leaned on state that the failure itself resets.

- *At the point of death.* A dead helper surfaces in three places, and the protocol reader
  usually wins the race - it sets `m_failure` and the worker never reaches the `exited` branch
  that held the counter. The brake never engaged at all.
- *At a verdict settled later.* A flag armed on spawn, cleared by `PLAYING`, charged by the next
  `start_child`, with deliberate teardowns exempted. Two separate leaks: `flush()` clears
  `m_failure` and raises `m_restart`, and foobar calls it after a failure is reported and before
  it destroys the output object, so every "this teardown was deliberate" test fired on the
  failure path; and `flush()` also calls `retire_stream_locked()`, which bumps the generation and
  zeroes the format, so the attempt holding the pending verdict was routinely abandoned and took
  the charge with it. Measured: relaunches 0.76, 0.73, 0.74, 1.25, 1.23 s apart where the
  schedule calls for 0.5, 1, 2, 4, 8 - roughly two charges in three lost.
- *At the spawn.* Charged the moment `CreateProcessW` succeeds, refunded by `PLAYING`. Nothing
  has to survive in between, so nothing can erase it.

Measured on the physical M5 on 2026-08-19, killing each helper before it could play: gaps of
0.5, 0.5, 1, 2 and 4 s, doubling as designed. Killing a helper that *had* played gave a restart
0.22 s later, so stream-end recovery is untouched. Beware the measurement itself: a kill loop
that timestamps its own `Stop-Process` calls reports its own polling period - the first run
showed a flat 0.33 s that was the loop, not the component. Use the process `StartTime` the
operating system records.

## Investigation ledger (historical numbering, not priority)

The completed and uncompleted numbered entries below are retained as evidence.
Use [Android vNext](ANDROID_VNEXT.md) for current Android work.

1. ~~**Physical checklist for PR #30**~~ (routed volume slider). PR #30 is closed; the routed
   slider is in `Stable on main` above. Struck 2026-08-19 during a claim-by-claim audit.
2. ~~**Find how small the extra host buffer can get.**~~ **Done 2026-08-27.** The physical
   M5 passed 1500, 1000, 500 and 0 ms without a transport sign of starvation. At 0, a
   three-minute run held the 2.0 s capacity 1.832-1.999 s full across 153 `CLOCK` samples,
   then a ~24-minute Andor session stayed stable and sounded clean to the owner. The full
   checklist also passed, driven through the local authenticated Beefweb API and checked in
   foobar's console-*.txt: pause/resume froze and resumed the same clock, seek and manual
   next restarted cleanly with one helper/FFmpeg pair, a complete 3:23 track transitioned
   naturally into the next track without restarting the transport, and Stop left no helper
   or FFmpeg behind. `buffer_extra` now defaults to 0; the remaining 2.0 s
   `clamp(bufferLength, 2.0, 30.0)` floor is a separate experiment.
3. ~~**Decide whether `startup_silence` should default to 0.**~~ **Done 2026-08-27.** The
   default is now 0 in both the helper and foobar settings. Hardware had already passed a full
   session at 0; a fresh short check on the physical M5 also held the seekbar at 1.00x and
   stopped with no helper or FFmpeg left behind.
4. ~~**Route pause onto `55001`.**~~ **Done and hardware-validated 2026-08-28 in PR #112.** Two
   tempting speaker controls were rejected first: UIC `SetPlaybackControl pause` answers cleanly on
   URL/PCM but does nothing, while `SetMute` silences promptly but closes the M5 HTTP pull and can
   hand the speaker back muted. The accepted route uses raw speaker volume on the helper's existing
   `55001` connection: pause stores the active level, writes 0, keeps paced PCM silence flowing, and
   resume/teardown restores the saved or externally updated level. `VolumeLevel` broadcasts refresh
   that target; a nonzero external change during pause is immediately countered with raw 0 while
   remaining the resume target, and the helper ignores its own pause-generated zero for restore
   purposes. A matched teardown restore rejection is retried once and then reported as
   `restore=rejected` rather than being hidden behind an otherwise clean Stop.

   The final artifact `75daa1a` passed the physical M5 checklist through authenticated Beefweb:
   an external raw-volume change to 3 survived a **40 s pause** at 0 and resumed to exactly 3 with
   the same helper and FFmpeg PIDs and no timeout; Stop during pause restored 3, left `muted=off`,
   `holding=0`, and 0 helper/FFmpeg processes; Next during pause cleanly retired Starburster and
   started Andor at volume 3 with one fresh helper/FFmpeg pair. Final Stop again ended at volume 3,
   `muted=off`, `holding=0`, with foobar closed and no helper/FFmpeg left. The old ~5 s pause / ~6 s
   resume figures remain historical measurements of the PCM-only path; routed audible latency was
   not re-timed acoustically in this pass.
5. ~~**Stop the helper respawn storm.**~~ **Merged and measured 2026-08-19**, PR #55. The
   backoff is charged at the spawn and refunded by `PLAYING`; see the section above for the two
   placements that failed first and why. Nothing is left open here.
6. ~~**Rename the misnamed standby menu item.**~~ **Done 2026-08-29.** The foobar menu now
   says `Stop & mute`, which is exactly what the existing action does: it stops playback and
   mutes the speaker without claiming to enter network standby. The legacy helper action name
   remains `standby` for compatibility. A real on-demand sleep control stays separate as item 7.
7. ~~**Offer the sleep timer as a menu command, not only as an automatic fallback.**~~ **Done and hardware-validated 2026-08-29.**
   `Playback -> WAM Bridge` now exposes `Start sleep timer` and `Cancel sleep timer`, reusing
   the configured `sleep_after_stop` duration. During PCM playback the command travels over
   the helper's existing control connection. The absolute deadline survives helper replacement
   and foobar restart, and release/discard preserves a menu-armed timer. Foobar stops two seconds
   before the M5 deadline so standby does not look like a failed helper exit and respawn it. A
   30 s physical M5 pass confirmed the timer fired with no helper respawn. Persistence is
   best-effort: if the INI write fails, the live coordinator still follows the timer accepted
   by the speaker.

8. ~~**Move release onto the helper's control channel.**~~ **Done.** The component now
   sends `release` (a real stop) or `discard` (replacing this helper for a seek or format
   change) over the existing `WAMBRIDGE CONTROL_PORT` channel, from `~WamOutput()`,
   `flush()` and `submit_chunk()`'s format-change branch respectively - before it starts
   killing the helper, while the control socket is still open. `PlaybackWatcher.release()`
   and the new `discard()` (release minus arming the sleep timer only) share one body,
   idempotent under a lock so a concurrent call from the control channel's dispatch thread
   and the helper's own unconditional exit-path fallback cannot both run the teardown.

   Corrected while landing this: the fix does not make the helper survive an encoder that
   never exits *unconditionally* - `kActiveShutdownGraceMs` (6 s) still ends in
   `TerminateProcess` regardless. What changes is that a real stop no longer *waits on* the
   encoder reaching that point before telling the speaker to stop: `release` reaches the
   speaker immediately over the still-open control socket, decoupled from whether `_run`
   or the FFmpeg pipe it reads from ever return.

   `discard` closes the race `cancel_sleep_timer()` exists to patch after the fact (a
   replacement helper clearing a timer the *old* helper's exit just armed) rather than
   removing the need for it - a timer armed by an older build or the Samsung app itself is
   still possible, so `cancel_sleep_timer()` / `--clear-sleep-timer` stay as defense in
   depth. `discard` still runs the stop and the paused-volume restore, only the sleep timer
   is skipped: `flush()` can run before the component has fully committed to ending the
   process rather than replacing it, and skipping the stop entirely there would risk the
   exact "still lit the next morning" failure `release()` exists to prevent.
9. ~~**Tighten the window on a released speaker going dark.**~~ **Answered 2026-08-16.** A
   session ended `WAMBRIDGE STOPPED stop=sent sleep=off holding=0` at 20:57:15 and `GetMute`
   reported dark at 21:14:19: **17 min 4 s**, with no timer armed. The controlled comparison
   is what makes it conclusive rather than suggestive - the same speaker the same evening, on
   a build that sent no release, was still lit 33 minutes after its last audio. So the idle
   interval is roughly a quarter of an hour and it starts when the last program lets go, not
   when the audio stops.
10. Reduce and reimplement the finite share path from its measured working form.
    **The reimplementation happened 2026-08-05** (`src/wambridge/share.py`,
    `share_cli.py`, console script `wambridge-share`) - a small optional layer with one
    known-good attempt, no fallback ladder, exactly what PR #7's postmortem above asked for.
    37 unit tests, hardened for security in PR #35.

    **Hardware-validated end to end 2026-09-13**: `wambridge-share` served a local `.wav` over
    HTTP to the physical M5, `SetSharePlaybackControl` started it, and `StartPlaybackEvent`
    confirmed playback - the tool printed `Playing tone.wav. Press Ctrl+C to stop.` and kept
    running until stopped. Two false negatives happened first and are worth recording as a
    testing trap, not a speaker problem: `share_cli.main()`'s success path blocks forever on
    `Ctrl+C`, but `print()` is fully block-buffered when stdout is not a TTY, so a harness
    piping output saw nothing after `MediaBufferEndEvent` and looked hung; sending `SIGTERM`
    (e.g. via a wrapping `timeout` command) instead of `SIGINT` skips the `KeyboardInterrupt`
    handler and its cleanup entirely. Confirmed by rerunning with `PYTHONUNBUFFERED=1` piped to
    a file and stopping the real `python.exe` PID directly.

    **The foobar output device itself still offers only universal PCM playback**:
    `foobar/foo_out_wam.cpp` has no `SetSharePlaybackControl`/DLNA handling.
    A separate context-menu Share action was added later (below), not a second
    output-device transport. `WamOutput` is an `output_v6` - it receives already-decoded PCM in `process_samples`
    and has no access to `playable_location`/file path anywhere in the file (confirmed by
    grep). The share/DLNA path instead needs the speaker to fetch the *original file* over
    HTTP, which means the output component must not be in the signal path for those tracks at
    all - a different foobar component type (a `play_callback`/`playback_control` integration
    this codebase has never had), not a branch inside `WamOutput`. There is also no existing
    transport abstraction to extend (everything is hardcoded in one file) and no measured seek
    command on this path (`docs/WAM_PROTOCOL.md`'s share/DLNA section), so pause/seek there
    needs new design, not a copy of the PCM path's wall-clock model.

    A position/duration read was attempted 2026-09-13 as a request/response `MusicPlayTime`
    call and caught in review before merge (PR #154, Devin): `docs/EVENT_LISTENER.md` lists
    `MusicPlayTime` alongside `StartPlaybackEvent`/`MediaBufferStartEvent` as an **unsolicited
    event**, and it is absent from `WAM_PROTOCOL.md`'s marked command vocabulary - sending its
    method name as a one-shot request only times out. If position is wanted here it has to be
    consumed off the persistent event connection (`wam_events.listen_events`), not polled, and
    whether the share path actually emits it at all - the one capture of it sits next to
    `ShuffleMode`/`MultiQueueList`, which reads like an official-app multi-queue session, not
    the single-file share flow - is itself unmeasured. Leaving this as an open question for the
    hardware session rather than shipping an unverified getter.

    **The SDK design call was made 2026-09-13, with the owner**: not an output device at all.
    `foobar/wam_menu.cpp` gained a new `contextmenu_item`, "Send to WAM (Share)" - right-click a
    local file, it spawns `wambridge-share` (now packaged as its own bundled helper, mirroring
    `wambridge-control`) as a detached subprocess against the file's path, entirely outside
    `WamOutput`/foobar's own transport. Control stays inside foobar rather than depending on
    Samsung's own apps (the phone app is dead, the desktop app is unreliable and MP3-only, and
    the speaker has no remote) - the existing `Emergency stop`/`Stop & mute` menu actions now
    also reap the tracked share subprocess, so there is one obvious "stop everything" command
    instead of a second one to remember. `share_cli.py` picked up the same `--device`/`--speaker`
    resolution every other CLI here already uses (it previously took a raw positional IP, the one
    tool out of step with the rest of the project). Pause, seek and a progress display are still
    out of scope, per the unmeasured-seek finding above.

    **Build verified on 2026-10-10:** the native `contextmenu_item` compiles with
    the foobar SDK and MSBuild, and `wambridge-share.exe` is packaged in the
    successful [Build workflow](https://github.com/travnie/wambridge/actions/runs/38056249154).
    Python tests pass. **The foobar context-menu Share action itself has not
    been recorded as tested end to end on the M5.** Its CLI transport was tested
    separately on 2026-09-13; pause, seek and progress are outside this path's scope.
11. ~~Add a proper foobar preferences page while retaining legacy INI compatibility.~~
    **Done** - `foobar/wam_preferences.cpp` implements `preferences_page_instance` in 524
    lines, and the INI keys still load. Struck 2026-08-19 during a claim-by-claim audit; it had
    been false since the page landed.
12. Extend the radio side. **This item was wrong and stayed wrong for a while:** it claimed
    nothing lists what the speaker holds and a preset can only be recalled by a known number.
    `wambridge --tunein-list` has listed them all along, paginated and with the service
    selected first, in `src/wambridge/tunein.py`. Two things were genuinely missing:
    **writing presets** (`SetSavePreset`, `SetRemovePreset`, `SetMovePreset` - implemented,
    see below) and **browsing the catalogue** for stations not already saved
    (`GetUpperRadioList`, `GetCurrentRadioList`, `SetSelectRadio`, `GetGenreStations`,
    `SearchQuery` - also done, see the read-only paragraph below). ~~A dockable panel still
    waits on output transport.~~ A volume and control panel shipped 2026-12-03 (#302),
    without radio controls.

    Order agreed for the mobile side, largest gain first: ~~read-only browsing
    (`GetUpperRadioList`, `GetCurrentRadioList`), then search, then a browsing UI once the
    structure is understood~~, and only then writing or removing presets. That is a bigger step
    than further cosmetic work on the renderer.

    **The read-only three-quarters of that order are done and hardware-validated 2026-08-28.**
    `CatalogueActivity`, reached from `MainActivity`, walks the tree, pages through long lists
    and searches, and plays a station through the relay. Driven on the physical M5 over adb:
    root `Browse — 12 of 12`, `Local Radio — 30 of 90` needing **two** *Load more* taps before
    the button went away, a search followed by *Up* landing back on the root rather than
    stranding in the search tree, and audible playback from `Favorites 12 of 12`. That last
    step is also a third independent confirmation that the relayed path reports
    `play_status=stop` with an empty `title` while audio is really flowing.

    **Write side implemented and unit-tested 2026-09-12** (`tunein.save_tunein_preset`,
    `remove_tunein_preset`, `move_tunein_preset`; CLI as `--tunein-save`, `--tunein-remove`,
    `--tunein-move` in `radio_cli.py`), merged in PR #153.

    **`SetMovePreset` hardware-validated 2026-09-13.** `--tunein-move 10 11 0` on the physical
    M5 swapped two adjacent `my` entries cleanly (no timeout, no wedge), moved back with the
    same command, diffed clean against a `--tunein-list` backup taken first. **`movedirection=0`
    swaps the two named indices** - confirmed for adjacent indices; still open whether a
    non-adjacent pair shifts rather than swaps. **Still untried: a move crossing into the
    `speaker` slots 0-2, `SetRemovePreset` (no undo) and `SetSavePreset`** (needs a station
    already selected/browsed to) - deliberately left for a session with the user present, not
    solo, given `SetRemovePreset` has no undo. That hardware pass is the same write-side probing
    as item 14. No Android equivalent exists yet (`SamsungTuneIn.kt` has no matching commands) -
    the browsing screen is the natural place to call it from once it lands there too.

    ~~**Open, small, and asked for while testing on 2026-08-19: the mobile radio screen has no
    stop button.**~~ **Wired up 2026-08-19 and refined from the 2026-08-20 measurements.**
    `TuneInActivity` now has a confirmed Stop control. The measured silent source detour is
    `SetFunc aux`, a two-second pause, then `SetFunc wifi`; `bt` was retired because the speaker
    announces Bluetooth readiness aloud. Neither `SetPlaybackControl stop` variant moves the
    native TuneIn stream - see the `cp` section of `WAM_PROTOCOL.md`. Because the SetFunc sends
    are fire-and-forget, the screen polls `GetFunc` and reports the returned `function` and
    `submode` rather than assuming the stop worked.

    ~~**Next concrete step, agreed 2026-08-19: a TuneIn id in the station store.**~~
    **Done on desktop and mobile by 2026-08-20.** Saved stations can carry an id such as
    `s15984`; it is resolved at play time so a broadcaster can move its endpoint without
    invalidating the station. The resolved HTTP stream is tried before the saved static URLs,
    while timeouts, empty/HLS-only answers and failed resolution fall through to those saved
    URLs. Mobile also expands TuneIn `.pls` answers before handing candidates to the relay.

    Both halves are measured. `s15984` resolves to `http://stream3.polskieradio.pl:8954/`, and
    the `czworka` pack entry plays on its primary `http://stream3.polskieradio.pl:8906/;stream`
    and on its fallback `http://mp3.polskieradio.pl:8956/;` alike, both confirmed by ear.
    Note the resolution has to happen on the PC: the speaker cannot fetch `Tune.ashx` itself in
    any useful way, and the resolved URL is what `SetUrlPlayback` receives.

    **Browsing is measured as of 2026-08-19** and the first rung is done: the catalogue is a
    tree, descended with `GetSelectRadioList` and a `contentid`, and `GetStationData` hands
    back a `stationurl`. **That URL is not playable** - it is a `Tune.ashx` playlist and
    `SetUrlPlayback` refuses it, corrected 2026-08-28 after this paragraph had claimed the
    opposite since 19.08. Writing presets may still never be needed, but the route is browse,
    resolve the `mediaid`, relay. Browsing also costs nothing: it does not move the submode, a
    claim this file and `WAM_PROTOCOL.md` briefly carried in the opposite direction. What is
    **Search is measured as of 2026-08-20** and works: `SearchQuery` is paginated and returned
    66 hits for `Trojka`, with the owner's own preset station `s15984` among them. So finding a
    station by name needs neither the browse tree nor a preset write. `GetGenreStations` refuses
    cleanly with "API not implemented for current service"; `GlobalSearch` answers but returns
    nothing on this speaker - it searches signed-in content providers and there are none, so the
    `str_arr` support it would need is not worth adding. What is left is the UI.

    **Browsing and search stopped being probe-only on 2026-08-27.** They now live in
    `src/wambridge/catalogue.py` with a unit suite over redacted real answers, and the CLI
    exposes them as `--tunein-browse [PATH]`, `--tunein-search QUERY` and `--tunein-start N`.
    The module carries the three firmware traps the probes turned up: a search leaves the
    cursor in a second tree whose root is `Search` and which also reports `isroot="1"` (only
    `BrowseMain` crosses back, and `open_catalogue` sends it automatically); `contentid` is a
    page-local index while `mediaid` is the stable id; and a `totallistcount=0` on a level that
    has content means the CPM subsystem is recovering, so an empty page is retried before it is
    believed. Verified against the physical M5 the same day. Still left is the UI, desktop and
    mobile alike.

    **What is left is more than the UI, measured 2026-08-28.** The step from a browsed station to
    audio does not work the way `WAM_PROTOCOL.md` said it did: the `stationurl` from
    `GetStationData` is a `Tune.ashx` playlist, not a stream, and `SetUrlPlayback` refuses it with
    `ErrorEvent` `ng`. Resolving the playlist client-side is half of it; the resolved URL then
    drew no answer of any kind, which read as a second protocol puzzle at the time and was not
    one - the speaker was wedged, see `GetStationData` in the protocol file. So a browsed station
    should reach the speaker the way every other radio here does - resolved, then relayed from
    the client. Confirmed end to end on the physical M5, 2026-08-28, on a station taken straight
    out of the speaker's own listing: `SetUrlPlayback` accepted, and the speaker held a
    connection back to the relay port while it played.

    The concrete want behind this is the **physical Radio button**, which cycles the three
    presets of kind `speaker` - today `PR3 Trójka`, `Czwórka` and `BBC Radio 1`. They are
    already readable with `--tunein-list`; what is missing is putting a different station
    there without Samsung's app. `WAM_PROTOCOL.md` has the three write commands, the shape of
    `SetSavePreset` (no arguments - it stores whatever is selected), and an ordered way to
    find out whether `SetMovePreset` can simply promote a `my` entry into slots 0-2.
13. ~~**Take the Samsung Android app apart.**~~ **Done 2026-08-19.** 242 commands recovered
    and written up in `WAM_PROTOCOL.md`; 26 of them were already in use here. What follows from
    it is spread across items 7, 12 and the new item 15 rather than kept as one lump.
    Unresolved side question: the mirrored APKs are signed with a self-signed personal key, not
    a Samsung corporate one, and two independent mirrors agree on the fingerprint.
14. **Probe the recovered commands against the physical M5, cheapest first.** They are
    inferred from a decompiled app, so each one is a hypothesis until the speaker answers.
    First round done 2026-08-19: `GetNetworkStandByMode`, `GetCpList`, `GetPresetList` and
    `GetRadioInfo` all answered and are written up. Second round the same day: the whole rung-1
    read sweep plus the radio tree, by `tools/wam-probes/probe_rung1_reads.py` and
    `probe_radio_browse.py`. Silent on this firmware: `GetWooferLevel`, `GetRearLevel`,
    `GetAudioQuality`, `SpkInGroup`. The read-only follow-up is also done: `SearchQuery`
    works and `GetGenreStations` cleanly reports that the API is not implemented for the
    current service. Anything further here is now write-side probing, not another read sweep.

    **Settled 2026-08-25, and neither side of the old question was right.** `SetPlayPreset`
    works; `--tunein-play "Radio Paradise (Alternative Rock)"` printed `Playing TuneIn preset
    10` after `_wait_for_tunein_playback` confirmed it, and presets 2, 3 and 10 all started on
    the physical M5. What made it look broken was the observation method:

    - **`StopPlaybackEvent` is the acknowledgement `SetPlayPreset` always returns**, including
      on the calls that then played. It reports that the previous playback was torn down, not
      that the new one failed. Reading it as an error is where "nothing plays" came from.
    - **Start latency is 2-5 s and varies for the same preset** - measured 2.2 s and 4.5 s on
      two consecutive attempts at preset 3. Any fixed short check returns contradictory
      results, which is exactly what two sweeps here did before the latency was measured.
      `GetRadioInfo` polled to `playstatus=play` is the only honest test, and
      `radio_cli._wait_for_tunein_playback` already does it with a 25 s budget.

    Two arguments were suspected and both are correct as they stand: `contentid` in
    `GetPresetList` **is** the list position 0..N-1, so `WamPreset.preset_index` returning
    `int(content_id)` is right, and the `kind`-to-`presettype` mapping (`speaker` 1, `my` 0)
    matches what the speaker accepts. `signinstatus` is `0` and the `my` presets still play, so
    playback needs no signed-in account.

    What does not play is **preset 0 specifically**, on every attempt - which confirms the
    suspicion already recorded in `WAM_PROTOCOL.md`: its station is Trójka `s15984`, whose
    resolved address answers `200 text/html` rather than audio. That is a broken station, not a
    broken command.
    Record each as measured or as silent in `WAM_PROTOCOL.md`, the same way the rest of that
    file distinguishes them - a command that exists in the app and dies on this firmware is
    worth writing down exactly once.
15. Finish the mobile adapter's own list. The renderer path now has automatic discovery from
    every start surface, an AVTransport facade, WAV/LPCM/MP3/FLAC proxying, a Quick Settings
    tile, compact and expanded widgets, native TuneIn controls with artwork, and saved direct
    radio stations.

    **Extended on 2026-09-21:** Android still consumes the shared
    `src/wambridge/station_packs.json`, but a fresh install now starts with the focused `top3`
    pack: BBC Radio 1 (`s24939`), Trójka (`s15984`) and Czwórka (`s118200`), each with its
    ordered fallback URLs. User edits override bundled entries and deletions stay deleted. At
    the time, HLS/Ogg used TuneIn or a fallback; PR #187 subsequently merged
    the isolated phone-side Media3 transcoder on 2026-09-28, exposing
    `bbc6` / `falloutfm5` for further physical checks.

    Renderer startup is also an explicit `STARTING/RUNNING/STOPPING/STOPPED` lifecycle now.
    Discovery can be cancelled by Stop, saved speakers are re-found by stable `GetDeviceId` after
    DHCP moves them, and the UPnP facade sends SSDP `alive`/`byebye` announcements instead of
    relying only on a control point to issue a fresh `M-SEARCH`.

    **Unified 2026-09-22:** automatic discovery, manual Discover and renderer startup now share
    one saved-IP -> SSDP -> bounded-LAN-scan resolver. Widget and Quick Settings continue to
    delegate renderer start to `RendererService`, so they inherit the same recovery path
    without owning network discovery themselves. A shared in-process speaker snapshot now
    carries owner/discovery/status for later Home and MediaSession work.

    JVM/CI coverage is complete. Real-device validation is still required: start DLNA from the
    widget and Quick Settings after clearing or staling the saved target, and repeat across a
    real Wi-Fi/DHCP move on the physical M5.

    **HLS/Ogg transport merged 2026-09-28:** PR #187 implements an isolated Media3
    HLS/Ogg/Opus -> PCM16/WAV path while leaving MP3/AAC/FLAC on the lightweight relay. The
    first physical M5 pass played BBC Radio 1 (HLS), Trójka (Ogg, with `StreamTitle`) and
    Czwórka (direct MP3), switched HLS -> Ogg and restarted after Stop. Follow-up
    hardware checks closed quick Stop, cold-start 0 -> 3 and audible
    station-switch volume retention (PR #213, 2026-10-02). BBC6/Fallout
    stability and muted/paused switches remain in `docs/ANDROID_VNEXT.md` section 8. Missing BBC HLS titles are expected: the stream carries no timed metadata
    (checked 2026-10-01).

    **Home/Radio navigation updated 2026-09-23:** Home consumes the shared speaker snapshot for
    Now Playing and direct controls, including the stateful DLNA toggle. Radio owns station
    selection and renders the full M5 TuneIn preset list, including the three `kind=speaker`
    entries cycled by the physical Radio button, followed by the app-side station library.
    Physical presets are no longer duplicated on Home or Settings. Playback reuses the measured
    `SetPlayPreset` path. Editing remains deliberately absent until the write-side preset
    commands are hardware-validated.

    **Settings/Diagnostics 2026-09-22:** normal Settings now keeps speaker discovery/testing,
    renderer/system controls and Radio entry points visible while manual IPv4 and dedicated
    low-level troubleshooting move under Advanced. Diagnostics reads the existing shared
    runtime/network state into one copyable report and provides a controlled Fix connection
    flow: stop active owners, force the shared discovery path, then refresh. No parallel
    diagnostics state store or background polling loop was added.

    ~~The renderer serves its stream to any host on the Wi-Fi that guesses the per-session
    path.~~ **False, and it had been false for six days when this file repeated it on
    2026-08-25.** `ef2d273` ("Harden Android mobile adapter", 2026-08-19) put two rules on the
    HTTP port: the stream path answers the speaker's address and nothing else, and every other
    path answers this phone and nothing else. Re-read against the code on 2026-08-26. The claim
    survived because it was carried forward by hand instead of re-checked.

    What was genuinely missing is that nothing tested those two rules. They lived inside
    `handleClient`, tangled with sockets, so no unit test could reach them.
    `RendererRouting.route` is now a pure function of (method, path, peer) and
    `RendererRoutingTest` pins the order that carries the property: the stream to the speaker
    only - not even to the phone, which is the source and never a consumer - everything else to
    the phone only, and a stranger refused before the path is looked at, so an unknown path
    cannot be used to map the surface.

    ~~Left open here: the richer TuneIn catalogue/search UI from item 12.~~ **Shipped
    2026-08-28** — see item 12 for what the screen does and what it was measured doing. The
    first run on a phone also found a bug no unit test could: `parseXml` asked for
    `disallow-doctype-decl` outside its `try`, Android's `DocumentBuilderFactory` does not
    implement it, and the resulting `ParserConfigurationException` message was what the screen
    displayed instead of a catalogue. The desktop JVM implements it, so 53 green tests over the
    same parser said nothing. Hardening features are now requested one at a time and a refusal
    is tolerated (PR #121).

    The LAN-scan half is done. It never went quiet, which is what this item used to claim: past
    `MAX_SCAN_HOSTS` (1024 usable, so anything wider than a /22) `subnetPlan` narrows to the /24
    window around the phone rather than spraying a /16. What was wrong is what it then said —
    an empty result reported "No WAM speaker found. Enter the IP manually if discovery is blocked
    by the network", which sends the reader after a firewall when the app had checked 254 of
    65 534 addresses. `discover` now returns the coverage alongside the speakers
    (`Scan.Full` / `Narrowed` / `NoAddresses` / `NotRun`), and only a full sweep is allowed to
    say "not found".

16. **Get the speaker out of the three states it can be abandoned in.** All three come from
    the same asymmetry: on the relayed path the speaker holds a session that only this side
    can end, so anything that kills this side without a `stop` strands it. Nothing here is
    hypothetical - two were measured, the third is documented above.

    - *The source vanished mid-stream.* A PC that loses power, a helper killed outright.
      The speaker falls silent, keeps the session, and **never idles** - the standby
      countdown only starts once every program has let go (`WAM_PROTOCOL.md`, measured
      2026-08-16: 33 minutes still lit after a session that sent no release, against 17
      minutes to dark after one that did). Recovery is one command, `emergency-stop` or
      `standby`; nothing sent it because the side that would is gone.

      **Coded and unit-tested 2026-08-30. The same-speaker path is now
      hardware-validated too (2026-08-30).** `arm()` writes a small lease file
      (`src/wambridge/lease.py`) naming the speaker and this process's pid before
      offering the stream; `_release()` removes it once teardown confirms the speaker
      is actually clear (`stop=sent`/`stop=skipped`) - not on
      `stop=unreachable`/`stop=rejected`, where the abandoned session may still be held.
      A background thread on every new PCM session, started right after its own
      `probe()` succeeds, sweeps the lease directory: a stale lease naming *this*
      session's own target is skipped, not deleted (`run()` calls
      `discard_superseded` for it once `offer_stream()` has actually succeeded - a
      startup that fails first must not lose the only record of the abandoned
      speaker over a promise that was never kept, found in review), and every
      other stale lease is claimed (renamed so a concurrent sweep skips it),
      re-checked with `has_live_lease` in case some other session has since taken
      it over, and sent `standby(require_stop_confirmed=True)` - stricter than the
      interactive command, since nothing here can notice a wrong "recovered". A
      claim `standby` cannot yet resolve is left in place; a claim past a 60 s
      timeout - own recovering process died, or the attempt failed - is retried by a
      later sweep.

      On the physical M5: `wambridge-pcm.exe` killed outright while playing, foobar's
      own output-invalidation path relaunched a fresh session against the *same*
      speaker within about a second, and the crashed session's lease was found
      deleted outright (not renamed to a `.recovering-*` claim) with no `standby` or
      audible interruption sent in between - the discard branch, exactly as designed.
      Still open: the *different*-speaker claim-and-`standby` branch has no physical
      coverage, since exercising it needs a second WAM speaker abandoned by a crashed
      session while a new session targets a different one - out of reach with the
      single physical M5 this project has. Unit-tested with mocks only.

      **2026-10-25: leases also carry the speaker's `device_id`** (additive field,
      from `--device` runs; `--speaker IP` runs and older helpers write none). The M5
      moved `.104` -> `.103` -> `.102` in four days, and a failed teardown left a
      `.recovering` claim naming `.103` that every later sweep retried against a dead
      address and nothing ever superseded. A lease with the same `device_id` as the
      current session is now treated like a same-address one: skipped by the sweep,
      removed by `discard_superseded` (claims included). Branch `fix/lease-device-id`;
      the M5 address moves are physical observations, the `device_id` behaviour is
      verified by unit tests only, not on hardware.

      Known limitations, accepted rather than fixed:
      - For a lease *without* a matching `device_id` recovery still trusts the
        `(ip, port)` without re-verifying the speaker's identity, so a DHCP
        reassignment could in theory point `standby` at a different device that
        took over the address, or at an address the speaker has left (it then times
        out on every sweep). Low-probability on this
        project's single-physical-M5 scope, and the identity check available
        (`samsung.identify`) costs an extra round trip on every session start to
        guard an edge case - a worse trade against this project's documented
        startup-latency sensitivity than leaving it noted here.
      - A lease is trusted alive purely by its pid existing; an ordinary pid-reuse
        window (reboot, or the next session recycling the same number) can read an
        abandoned lease as live, and a helper that reuses a crashed one's pid
        overwrites its file outright. Distinguishing a reused pid from its
        original owner needs a process-creation-time check this module does not
        make; the failure mode is a missed or delayed recovery, not a wrong
        `standby`, so it is left as a documented gap rather than fixed here.
      - `has_live_lease`'s recheck before `standby` narrows, but does not close, a
        race between two sessions recovering two different abandoned speakers at
        once: a session whose own `arm()` lands in the gap between that check and
        the `standby` call is still exposed. Closing it fully needs a lock shared
        across processes, out of proportion to a scenario that needs two speakers
        crashing close together, on a project with one physical M5 to test either
        half of it against.
    - ~~*The phone walked out of Wi-Fi.* Same end state, plus a second wrong one: nothing in
      `RadioService` watches for the network going away, so the foreground notification goes
      on claiming playback that stopped minutes ago, and coming back into range recovers
      neither side.~~ **Fixed in PR #146 (2026-09-05).** Android now treats the selected
      `Network` handle plus IPv4 address as one endpoint identity. Renderer/radio local HTTP
      listeners and WAM control reuse that same target; the radio's outbound internet-source
      fetch still selects from the currently available Wi-Fi targets independently. Endpoint
      movement rebuilds the renderer and reconnects radio, while temporary loss leaves the foreground
      lifecycle waiting and retries when Wi-Fi returns. Radio recovery preserves the requested
      station, pause/mute/target-volume state and playback ownership, uses bounded exponential
      retry once an endpoint exists, and ignores callbacks from retired proxy instances.

      The implementation is deliberately SSID/frequency agnostic: a 2.4 → 5 GHz move matters
      when Android presents a new `Network`/IPv4 endpoint, not because the app parses a band
      name. JVM coverage pins endpoint classification and radio recovery ownership/backoff.
      Physical Xiaomi + M5 testing also caught and fixed a real `RadioProxyServer` crash caused
      by the local reachability preflight connecting and closing before HTTP headers. A complete
      post-handoff playback observation was not obtained in that session because wireless ADB
      disappeared after the phone switched networks, so do not turn that run into a stronger
      hardware claim than it was.
    - *The playback path wedged.* Measured 2026-08-28: after a `SetUrlPlayback` aimed at a
      URL the speaker cannot pull, `SetUrlPlayback` and `SetStopPlayback` stop answering
      entirely - the full timeout, no reply - while `GetFunc`, `GetVolume` and `SetVolume`
      keep answering in 0.1 s. **Only a power cycle clears this one**, so the commands that
      would recover the first two states are exactly the ones unavailable here. ~~Worth a
      cheap guard on the way in: refuse to hand the speaker a URL that has not been shown
      to be fetchable.~~ **Guarded 2026-08-28.** `assert_stream_reachable` in `samsung.py`
      and its twin in `SamsungWamChannel.kt` run on every path that sends the command -
      `play_url`, the PCM session's `offer_stream`, and the phone's `offerStream` - and
      refuse a URL whose host and port accept no connection.

      Two deliberate limits, both about the same fact. It **connects and closes without
      sending a request**, because every URL offered here is served by our own local HTTP
      server and those serve one consumer: a probe that asked for the body would be the
      second, which `AGENTS.md` already lists among the traps that have broken a working
      stream. And it is therefore a check on the address, not on the audio - a server that
      accepts the connection and then answers 404 still gets through. That is the right
      trade while nothing hands the speaker a remote URL: the desktop relays radio through
      FFmpeg and both mobile call sites offer the phone's own proxy, so a dead port is the
      failure that actually happens, and it is the one that cost two power cycles.

    Presets are the counter-example that shows what "abandoned" is really about: they play
    from the speaker's own connection to the internet, so none of this applies to them.
    Verified 2026-08-28 - a preset kept playing with no established TCP connection between
    this machine and the speaker at all.

17. ~~**Bring `catalogue.py` back in step with its mobile twin.**~~ **Done 2026-08-28**, the
    same day the two fell out of step. `RadioEntry.is_station` now requires the `s…` station
    shape, because a podcast episode is `type="2"` as well and carries a `t…` id nothing here
    can resolve - measured by descending into a programme found through a search, 50 of them
    in one level. And `open_catalogue` no longer breaks out of its retry loop on `is_root`
    alone: a recovering CPM answering `totallistcount=0` used to yield an empty catalogue root
    that the caller believed, and the root is never genuinely empty, so that case keeps
    retrying like `_fetch_page` does. Neither had bitten on the desktop, which was the point
    of doing it before they drifted further.

## What the 7-8 s speaker figure was

A subtraction remainder, not a measurement: total delay minus the terms that could be
counted, so it absorbed every error in the others. The 2026-08-08 re-measurement retired it.
With the whole path down to 6.7 s and the host's own buffer accounting for about 3.9 s of
that, there is no seven-second speaker to point at.

The owner's report that Samsung's own PC and Android clients felt clearly faster than 13 s
on this same speaker turned out to be the right instinct: most of the difference was ours,
not the speaker's. Do not reintroduce a large fixed speaker term into any budget without
measuring it directly.

## Rules for continuing

- Check `main`, open PRs and recent commits first.
- One logical stage per PR; no unrelated refactors or long changelogs.
- Do not merge transport work without the physical M5 checklist.
- Do not reopen AVTransport without new device evidence.
- Do not reintroduce `-re`, socket throttling, fake `Content-Length`, competing 55001
  listeners or multiple FFmpeg readers for one PCM stdin.
- Keep raw test volume at step `3` or lower.
