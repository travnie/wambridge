from pathlib import Path
from unittest import TestCase

FOOBAR = Path(__file__).parents[1] / "foobar"
PANEL = FOOBAR / "wam_panel.cpp"
MENU = FOOBAR / "wam_menu.cpp"
OUTPUT = FOOBAR / "foo_out_wam.cpp"
PROJECT = FOOBAR / "foo_out_wam.vcxproj"


class FoobarPanelSourceTests(TestCase):
    def test_panel_is_built_and_registered(self) -> None:
        panel = PANEL.read_text(encoding="utf-8")

        self.assertIn("service_factory_single_t<WamPanelElement>", panel)
        self.assertIn('out = "WAM Bridge";', panel)
        project = PROJECT.read_text(encoding="utf-8")
        self.assertIn('<ClCompile Include="wam_panel.cpp" />', project)
        self.assertIn("comctl32.lib", project)

    def test_panel_never_reaches_the_speaker_on_its_own(self) -> None:
        # A second connection to 55001 can starve a playing stream, and the
        # panel refreshes on a timer.
        panel = PANEL.read_text(encoding="utf-8")

        for forbidden in (
            "socket(", "connect(", "recv(", "WSAStartup", "winhttp",
            "winsock", "CreateProcess",
        ):
            self.assertNotIn(forbidden, panel)
        self.assertIn("wam::request_volume_step(step);", panel)
        self.assertIn("wam::run_command(", panel)

    def test_levels_never_open_a_connection_beside_a_helper(self) -> None:
        panel = PANEL.read_text(encoding="utf-8")
        menu = MENU.read_text(encoding="utf-8")

        self.assertIn("if (!accepts_levels(state)) return;", panel)
        # A level meeting a starting helper is dropped, not held: delivered
        # after the capped start it could exceed start_volume_max.
        self.assertIn("if (state == wam::HelperState::starting ||", menu)
        self.assertNotIn("defer_volume", menu)

    def test_idle_levels_commit_by_timer_and_stops_cancel_them(self) -> None:
        panel = PANEL.read_text(encoding="utf-8")

        self.assertIn("SetTimer(m_window, kCommitTimer", panel)
        self.assertIn("if (wParam == kCommitTimer && m_pending >= 0) {", panel)
        self.assertIn("if (!accepts_levels(wam::helper_state())) {", panel)
        self.assertIn("cancel_pending();\n        wam::run_command(command);", panel)

    def test_no_waiting_level_survives_a_stop_from_anywhere(self) -> None:
        panel = PANEL.read_text(encoding="utf-8")
        menu = MENU.read_text(encoding="utf-8")

        self.assertIn("if (m_pendingStops != wam::stop_count() ||", panel)
        self.assertIn("control_dispatcher().drop_pending_level();", menu)
        # Menu items and the sleep timer's own stop.
        self.assertEqual(menu.count("        invalidate_waiting_levels();"), 2)
        self.assertIn(
            "if (m_pendingVolume.has_value()) wam::publish_speaker_step(-1);",
            menu,
        )

    def test_a_level_never_follows_to_another_speaker(self) -> None:
        # "-" from the previous speaker's level could turn the new one up.
        for name in ("wam_panel.cpp", "wam_preferences.cpp"):
            with self.subTest(source=name):
                source = (FOOBAR / name).read_text(encoding="utf-8")
                self.assertIn("wam::forget_speaker_level();", source)

    def test_a_voided_or_foreign_level_is_not_reused(self) -> None:
        panel = PANEL.read_text(encoding="utf-8")
        menu = MENU.read_text(encoding="utf-8")

        self.assertIn(
            "return m_pending >= 0 && m_pendingStops == wam::stop_count()", panel
        )
        self.assertIn("if (m_actionSpeaker != m_speaker) return false;", menu)

    def test_zero_can_be_chosen_while_the_level_is_unknown(self) -> None:
        panel = PANEL.read_text(encoding="utf-8")

        self.assertIn("(position != 0 || current_step() >= 0)) {", panel)

    def test_a_waiting_level_does_not_outlive_idle(self) -> None:
        panel = PANEL.read_text(encoding="utf-8")

        self.assertIn("wam::helper_state() != wam::HelperState::idle) {", panel)

    def test_the_stored_sleep_deadline_is_not_reported_as_unknown(self) -> None:
        settings = (FOOBAR / "wam_settings.cpp").read_text(encoding="utf-8")
        known = settings.split("kKnownIniKeys[] = {", 1)[1].split("};", 1)[0]

        self.assertIn('L"menu_sleep_timer_deadline",', known)

    def test_an_unreachable_control_channel_is_not_waited_for(self) -> None:
        output = OUTPUT.read_text(encoding="utf-8")

        self.assertIn(
            "if (!connected && generation_is_current(generation)) {", output
        )

    def test_sources_are_ascii(self) -> None:
        # MSVC reads these without /utf-8: a raw U+2212 shipped as mojibake.
        for source in [*FOOBAR.glob("*.cpp"), *FOOBAR.glob("*.h")]:
            with self.subTest(source=source.name):
                source.read_bytes().decode("ascii")

    def test_panel_shows_the_speaker_scale(self) -> None:
        panel = PANEL.read_text(encoding="utf-8")

        self.assertIn(
            "m_max = values.hardwareVolume ? values.volumeMax", panel
        )
        self.assertIn(": wam_settings::kMaximumRawVolume;", panel)

    def test_sleep_presets_do_not_depend_on_sleep_after_stop(self) -> None:
        panel = PANEL.read_text(encoding="utf-8")

        self.assertIn("wam::set_sleep_timer(15 * 60);", panel)
        self.assertIn("wam::set_sleep_timer(0);", panel)

    def test_louder_never_turns_a_speaker_down(self) -> None:
        panel = PANEL.read_text(encoding="utf-8")

        self.assertIn("(std::max)(step, (std::min)(step + delta, m_max))", panel)

    def test_menu_and_panel_share_one_execution_path(self) -> None:
        menu = MENU.read_text(encoding="utf-8")

        self.assertIn("execute_menu_item(index);", menu)
        # By GUID, so reordering the menu cannot rewire the panel.
        self.assertIn("if (kMenuItems[index].guid == guid) execute_menu_item(index);", menu)

    def test_foobar_slider_is_only_moved_while_a_wam_output_exists(self) -> None:
        # With another output selected that slider is the PC's volume.
        output = OUTPUT.read_text(encoding="utf-8")

        self.assertIn(
            "if (g_liveOutputs.load() == 0 || !g_hardwareVolume.load()) return;",
            output,
        )

    def test_an_older_report_does_not_override_a_waiting_level(self) -> None:
        menu = MENU.read_text(encoding="utf-8")

        self.assertIn("if (m_pendingVolume.has_value()) return false;", menu)
        self.assertIn("settle_level(step, !action.level.has_value())", menu)
