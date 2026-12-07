![foobar2000](https://img.shields.io/badge/foobar2000-000?logo=foobar2000&logoColor=fff&style=for-the-badge) ![C++](https://img.shields.io/badge/C%2B%2B-00599C?logo=cplusplus&logoColor=fff&style=for-the-badge)
# Foobar2000 output

`foo_out_wam` exposes `Samsung M5 (Wi-Fi)` as a foobar2000 2.x x64 output. It sends
foobar's decoded `f32le` PCM to the bundled helper, encodes FLAC and offers the stream to
the M5 through local HTTP and `SetUrlPlayback`.

The component is merged on `main` and validated on the physical M5. PR #21 passed the full
normal-speed track and transition checklist on 2026-08-02; later measurements kept FLAC as
the default, validated WAV transport, and reduced the default extra host buffer to zero.
Support outside the measured physical M5 (`SPK-WAM550`) remains experimental. WAM551 is
an intended M5-family target, but is not yet hardware-validated.

This is the **user and hardware-acceptance guide**. Implementation decisions and timing
experiments belong in [the component design notes](../docs/FOOBAR_PLUGIN.md) and the
[dated lab journal](../docs/DEVELOPMENT_STATUS.md).

## Requirements

- foobar2000 2.x x64
- a saved WAM device profile, normally `M5`
- speaker and PC in the same LAN

FFmpeg is bundled inside the component helper artifact; a source checkout and Python virtual
environment are not required after installation.

[![Download rolling release](https://img.shields.io/badge/Download%20rolling%20release-238636?style=for-the-badge&logo=foobar2000&logoColor=white)](https://github.com/travnie/wambridge/releases/tag/latest)

## Install a development build

Download `foo_out_wam-x64` from a successful Build workflow, extract it and open
`foo_out_wam.fb2k-component` with foobar2000. Then select:

```text
Preferences -> Playback -> Output -> Samsung M5 (Wi-Fi)
```

Prefer an artifact whose name or accompanying workflow identifies the tested commit SHA.
ZIP member timestamps are UTC; installed Windows timestamps on the test machine are UTC+2.

## Configure

Open:

```text
Preferences -> Playback -> Output -> WAM Bridge
```

The page edits the existing `%LOCALAPPDATA%\WAMBridge\foobar.ini`, so existing manual
configuration stays compatible. It exposes the device profile, stream format, startup
volume, hardware volume routing and limits, startup silence, extra buffer, sleep-after-stop,
diagnostics and the optional PCM helper override, and follows foobar2000's dark mode.
Runtime and UI share the same validation rules. If an existing known INI value is invalid,
the page shows its effective fallback and enables Apply; saving normalizes that stale entry.
Reset returns the page to component defaults and removes redundant default-valued keys.

The file can still be edited directly:

```ini
[wambridge]
device=M5
volume=3
```

`WAMBRIDGE_*` environment overrides still take precedence over values saved by the page;
the page calls this out when one is active. Changes take effect on the next playback
session.

The M5 uses raw volume steps `0..30`; `3` is roughly 10 percent. Model-aware percentage
conversion is not implemented.

## WAM controls

The installed component adds:

```text
Playback -> WAM Bridge -> Emergency stop
Playback -> WAM Bridge -> Stop & mute
Playback -> WAM Bridge -> Start sleep timer
Playback -> WAM Bridge -> Cancel sleep timer
Playback -> WAM Bridge -> Volume up
Playback -> WAM Bridge -> Volume down
Playback -> WAM Bridge -> Volume to safe level
```

The track context menu also offers **Send to WAM (Share)** for a single local
file. It launches the bundled `wambridge-share.exe` independently of foobar's
PCM output device. The share CLI plays on the M5; hardware validation of the
foobar context-menu handoff is still pending. It does not provide native foobar
seek, pause or playback progress.

Commands run through a serialized bundled control helper and report completion or errors in
the foobar console. `Start sleep timer` uses the existing `sleep_after_stop` preference as its
delay; when playback is active it is routed through the running PCM helper instead of opening a
second control connection. `Cancel sleep timer` clears the pending timer.

### Control panel

The component also registers a Default UI element, **WAM Bridge**: a speaker volume slider
(the speaker's raw steps `0..30`), `-` / `+`, safe level, stop & mute, emergency stop and
sleep timer presets (15 / 30 / 60 minutes, off; independent of `sleep_after_stop`). Add it with `View -> Layout -> Enable layout editing`, then right-click a tab strip or a
panel and add or replace with **WAM Bridge**. A short panel collapses into a single strip. Once
the level is known, the mouse wheel moves it one step.

- The slider talks to the speaker whether or not `hardware_volume` is on. During playback levels
  travel over the running helper; while idle a change is sent through `wambridge-control` once
  wheel, `-` / `+` or drag settles.
- The level shows `–` until the component has set or been told one. Changes made on the speaker
  itself or from another app are not shown.
- While a helper is starting, or after its control channel fails, the level controls are
  disabled.
- With `hardware_volume=1` the panel stops at `volume_max` (default `10`), like the routed
  slider; with it off, the panel covers the whole `0..30` range.
- With `hardware_volume=0` foobar's own slider still attenuates the audio on top of the
  speaker level.
- With `hardware_volume=1`, foobar's slider follows the panel during playback. Set while idle, the
  panel level is replaced by foobar's slider at the next start.

Without the panel, every menu command above can be bound under
`Preferences -> Keyboard Shortcuts` (optionally as a global hotkey) or added as a toolbar button
via the toolbar's `Customize Buttons...`.

## Component updates

Open `Preferences -> Playback -> Output -> WAM Bridge` and click
**Check for updates** under **Component updates** to compare the installed
component build against the published [rolling release](https://github.com/travnie/wambridge/releases/tag/latest).
The check is manual, runs in a background thread, requires GitHub access and
does not mark the preferences as changed or require pressing Apply.
It compares commit IDs, not the display version (`0.0.5` can stay unchanged
across rolling releases). Official CI builds embed their source commit; locally
compiled and older components without an ID show **unknown**, never an
unverified "up to date" result.

If a newer/different build is available, the menu can open the GitHub Release
page. It does not download, install or replace a running DLL. Install the
`.fb2k-component` through foobar2000 and restart when prompted. The checker
does not modify the speaker, playback or existing configuration.

## Current output behavior

- One helper session owns one PCM stream.
- The first speaker HTTP request owns FFmpeg; duplicate requests are refused.
- PCM queued locally, in the pipe write and submitted to the helper is included in output
  capacity and latency.
- Pause keeps the stream alive with paced silence and shifts the host clock anchor.
- Seek, stop and format change restart the helper so stale PCM cannot enter the next stream.
- Helper logs and protocol errors are mirrored to the foobar console.
- A helper crash invalidates the output instead of silently respawning forever.

## Timing findings

The speaker-facing HTTP stream needs no FFmpeg `-re`: TCP backpressure converges toward
real time.

Foobar's position is separate. Two measured failures were:

- a hard `StartPlaybackEvent` gate filled the four-second capacity and froze the seekbar,
- resetting the real-time anchor to each pipe-write catch-up let foobar advance at about
  94x and open later tracks immediately.

The merged output starts one cumulative clock at `WAMBRIDGE AUDIO_STARTED`, shifts it only
for pause and caps played frames by submitted frames. URL/PCM does not abort because a matching
`StartPlaybackEvent` is absent; the event listener remains active for diagnostics.

`AUDIO_STARTED` is a transport anchor, not proof of audible sound. New timing or transport
changes still require physical M5 validation.

## Expected helper markers

```text
WAMBRIDGE STREAM_REQUESTED
WAMBRIDGE ENCODER_STARTED
WAMBRIDGE READY
WAMBRIDGE AUDIO_STARTED
WAMBRIDGE PLAYING volume=3
```

## Physical M5 checklist

**Latest rechecks:** on 2026-11-22 three 241-second runs at raw volume 2-3 (#234 build)
finished at 0.98x with no stall over 6 s. On 2026-12-03 a 220-second track ran into the
next one at 1.00x on each of the #305 and #307 builds. Both days are position readings,
not a listening test, and neither explains the failure below, so long-term full-track
reliability is not established. See the
[dated observations](../docs/DEVELOPMENT_STATUS.md#current-status-pointers).

**Earlier failure (2026-10-21):** A short instrument-only smoke passed
start, pause/resume, next, seek and cleanup at raw volume 3. But three full-track
runs of a 249-second source took about **305–310 seconds**: the M5 intermittently
stopped pulling the stream for 20–50 seconds and reported `MEDIA_BUFFER_ERROR`.
The Wi-Fi link showed packet loss; its role has not been isolated, and no one
listened or measured acoustic control latency. These tests used the unchanged
`main` component, not the proposed SDK upgrade. See the
[smoke](https://github.com/travnie/wambridge/pull/234#issuecomment-6320693289)
and [corrected full-track report](https://github.com/travnie/wambridge/pull/234#issuecomment-6321793511).

Before merging an output candidate:

1. Start at raw volume step `3` or lower.
2. Play one complete 3-5 minute track at wall-clock speed.
3. Keep the seekbar aligned with audible playback.
4. Play a second same-format track without instant skip or stale audio.
5. Test early and normal pause/resume.
6. Test stop, seek and track change.
7. Confirm no extra FFmpeg/helper processes or abandoned speaker sockets remain.
8. Confirm errors are visible in the foobar console.

## Manual helper test

```powershell
cmd /d /c "ffmpeg -hide_banner -loglevel error -i C:\Music\test.opus -f f32le -acodec pcm_f32le -ar 48000 -ac 2 - | wambridge-pcm --device M5 --sample-rate 48000 --channels 2 --sample-format f32le --format flac --volume 3"
```

Do not run a separate `wambridge-events` or `wamtap` listener during this test.
