#pragma once

#include <optional>

// Narrow bridge from the output adapter to the control-helper dispatcher.
// Everything in wam_menu.cpp lives in an anonymous namespace, so routing the
// volume slider to the speaker needs this one declaration rather than an
// include of that translation unit.

namespace wam {

// Ask the speaker for a raw 0..30 level over the 55001 control path.
//
// Calls are coalesced and rate limited by the dispatcher: dragging the slider
// produces one request per pixel, and each request that survived would spawn
// its own control-helper process. Only the newest level matters, so older
// pending ones are dropped rather than queued.
void request_volume_step(int step);

// The same for foobar's routed slider, whose level the next helper launch
// carries anyway: never sent by a standalone process while no helper exists.
void request_routed_volume_step(int step);

// Deliver a level over the running helper's control channel, returning false
// when there is no helper to deliver it through.
//
// This is the whole point of routing the slider this way. The helper already
// holds a persistent connection to port 55001; spawning `wambridge-control.exe`
// opens a second one beside it, which is the documented way to make playback
// time out. Counted on hardware 2026-08-08: four connections per single menu
// press, two of them re-verifying the identity of a speaker the helper is
// mid-conversation with.
//
// False is normal, not an error: nothing is playing, so there is no helper, and
// the caller falls back to the process it would have spawned anyway.
bool send_volume_over_helper(int step);

// Route foobar pause/resume through the active helper. The helper temporarily
// writes raw speaker volume 0 and restores the previous level while the output
// continues feeding paced silence. False leaves the PCM pause fallback intact.
bool send_pause_over_helper(bool paused);

// Arm or cancel the M5 sleep timer over the active helper. nullopt means there
// is no helper, true means the helper accepted the request, false means its
// local control channel rejected or lost the request.
std::optional<bool> send_sleep_timer_over_helper(int seconds);

// Record a menu-owned timer after the speaker accepts it. Zero clears menu
// ownership and lets the configured after-stop timer take over again.
void note_menu_sleep_timer(int seconds);

// Report whether a persisted menu-owned sleep deadline is still active. The
// output uses this only to mark replacement helpers as inheriting menu timer
// ownership while still passing the configured after-stop duration separately.
bool menu_sleep_timer_active();

// Tell the active helper this is a real stop, so its own release() (pause,
// then conditionally arm the sleep timer) runs immediately over the control
// channel rather than waiting for the helper's own exit path - which an
// encoder that never exits could otherwise delay well past when the process
// is already being torn down. Send this before killing the helper, while its
// control socket is still open; best effort, like every other call here.
bool send_release_over_helper();

// Tell the active helper it is being replaced (a seek or format change), not
// ended - the same release as above minus arming a sleep timer, since a
// replacement is about to keep the speaker awake on its own and arming one
// here is exactly the race cancel_sleep_timer() exists to clear after the
// fact today.
bool send_discard_over_helper();

// Tell the output that the speaker is now at this raw step because something
// other than the slider moved it.
//
// With the slider routed there are two ways to change one level, and a menu
// action that moved the speaker without moving the slider left them disagreeing
// until the next drag yanked the speaker back. Reported by a listener: "volume
// to safe level went quiet but the slider did not move". The output puts the
// slider where the speaker actually is, so there is one visible truth again.
//
// Does nothing when the slider is not routed: the menu is then the only way to
// reach the speaker's own level and foobar's slider means something else.
void note_speaker_step(int step);

// The rest serves the control panel (wam_panel.cpp). All main thread unless
// noted otherwise.

// Playback -> WAM Bridge menu entries the panel runs.
enum class Command {
    emergency_stop,
    stop_and_mute,
    volume_up,
    volume_down,
};

// Exactly what the matching menu entry does.
void run_command(Command command);

// Counts what voids a level chosen earlier: a stop from any entry point (menu,
// shortcut, panel, sleep timer) or another speaker being configured.
unsigned stop_count();

// Arm the speaker's sleep timer for this long, 0 cancels. Independent of the
// sleep_after_stop preference.
void set_sleep_timer(int seconds);

// Time left on a timer armed that way or from the menu, 0 when none is known.
int sleep_seconds_left();

// The configured speaker is another one now: the known level and any waiting
// one belong to the previous speaker. Main thread only.
void forget_speaker_level();

// The raw level "Volume to safe level" would set.
int safe_volume_step();

// Last speaker level this component set or was told about, -1 when unknown.
// Display only: a change made on the speaker itself is not seen. Any thread.
void publish_speaker_step(int step);
int known_speaker_step();

// idle: no PCM helper. starting: a helper without its control channel yet.
// connected: levels travel over the helper. lost: a send or reply over the
// channel failed and the helper is still there. Reads local state only.
enum class HelperState { idle, starting, connected, lost };
HelperState helper_state();

// Put foobar's slider on a level set from the panel. Does nothing unless a WAM
// output is alive with the slider routed - otherwise that slider is the volume
// of whatever other output is selected.
void follow_panel_step(int step);

}  // namespace wam
