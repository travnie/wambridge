from unittest import TestCase
from unittest.mock import patch

from wambridge import control_session
from wambridge.control_cli import Target, build_parser, run, standby
from wambridge.control_session import SharedSession, shared_session
from wambridge.samsung import WamApiError, get_volume, set_volume
from wambridge.wam_events import WamEventConnection, WamEventError, parse_event

SPEAKER = "10.0.0.118"


def reply(method: str, result: str = "ok", sender: str = "client", **values: str):
    values["user_identifier"] = sender
    leaves = "".join(f"<{name}>{value}</{name}>" for name, value in values.items())
    return parse_event(
        f"<UIC><method>{method}</method>"
        f'<response result="{result}">{leaves}</response></UIC>'
    )


class FakeConnection:
    """Answers each sent command with the next scripted batch of events."""

    def __init__(self, *script) -> None:
        self.script = list(script)
        self.sent: list[str] = []
        self.opened = 0
        self.closed = 0
        self.batch: list = []

    def __call__(self, *_args, **_kwargs):
        return self

    def __enter__(self):
        self.opened += 1
        return self

    def __exit__(self, *_exc) -> None:
        self.closed += 1

    def send(self, *, method, **_kwargs) -> None:
        self.sent.append(method)
        self.batch = self.script.pop(0)

    def discard_pending(self) -> None:
        """Nothing queues up here: each batch belongs to the send before it."""

    def events(self, *, duration):
        if isinstance(self.batch, Exception):
            raise self.batch
        yield from self.batch


class SharedSessionTests(TestCase):
    def setUp(self) -> None:
        self.attached = self.patch("attached_connections_to", return_value=0)
        self.patch("load_client_uuid", return_value="client")
        plain = patch("wambridge.samsung.LOCAL_OPENER.open", side_effect=OSError("x"))
        self.plain = plain.start()
        self.addCleanup(plain.stop)

    def patch(self, name: str, **kwargs):
        patcher = patch.object(control_session, name, **kwargs)
        self.addCleanup(patcher.stop)
        return patcher.start()

    def connect(self, *script) -> FakeConnection:
        fake = FakeConnection(*script)
        self.patch("WamEventConnection", new=fake)
        return fake

    def test_several_requests_share_one_connection(self) -> None:
        fake = self.connect(
            [reply("VolumeLevel", volume="3")],
            [reply("VolumeLevel", volume="4")],
        )

        with shared_session(SPEAKER, 55001):
            self.assertEqual(get_volume(SPEAKER), 3)
            set_volume(SPEAKER, 4)

        self.assertEqual((fake.opened, fake.closed), (1, 1))
        self.assertEqual(fake.sent, ["GetVolume", "SetVolume"])
        self.plain.assert_not_called()

    def test_skips_greeting_broadcasts_and_foreign_levels(self) -> None:
        fake = self.connect(
            [
                reply("CurrentFunc"),
                reply("VolumeLevel", volume="9"),
                reply("VolumeLevel", result="ng", volume="4"),
            ]
        )

        with (
            shared_session(SPEAKER, 55001),
            self.assertRaisesRegex(WamApiError, "rejected VolumeLevel"),
        ):
            set_volume(SPEAKER, 4)

        self.assertEqual(fake.sent, ["SetVolume"])

    def test_broadcast_does_not_confirm_a_write(self) -> None:
        self.connect(
            [
                reply("VolumeLevel", sender="public", volume="4"),
                reply("VolumeLevel", sender="someone-else", volume="4"),
            ]
        )

        with (
            shared_session(SPEAKER, 55001),
            self.assertRaisesRegex(WamApiError, "no reply to SetVolume"),
        ):
            set_volume(SPEAKER, 4)

    def test_other_address_stays_plain(self) -> None:
        fake = self.connect()

        with (
            shared_session(SPEAKER, 55001),
            self.assertRaises(WamApiError),
        ):
            get_volume("10.0.0.7")

        self.assertEqual(fake.opened, 0)
        self.plain.assert_called_once()

    def test_attached_or_unknown_speaker_stays_plain(self) -> None:
        for held in (1, None):
            with self.subTest(held=held):
                self.attached.return_value = held
                self.plain.reset_mock()
                fake = self.connect()

                with (
                    shared_session(SPEAKER, 55001),
                    self.assertRaises(WamApiError),
                ):
                    get_volume(SPEAKER)

                self.assertEqual(fake.opened, 0)
                self.plain.assert_called_once()

    def test_silent_read_is_repeated_plainly(self) -> None:
        fake = self.connect([reply("CurrentFunc")])

        with (
            shared_session(SPEAKER, 55001),
            self.assertRaises(WamApiError),
        ):
            get_volume(SPEAKER)

        self.assertEqual(fake.closed, 1)
        self.plain.assert_called_once()

    def test_silent_write_fails_and_later_requests_go_plain(self) -> None:
        fake = self.connect([])

        with shared_session(SPEAKER, 55001):
            with self.assertRaisesRegex(WamApiError, "no reply to SetVolume"):
                set_volume(SPEAKER, 4)
            self.plain.assert_not_called()
            with self.assertRaises(WamApiError):
                set_volume(SPEAKER, 4)

        self.assertEqual((fake.opened, fake.closed), (1, 1))
        self.plain.assert_called_once()

    def test_broken_connection_resends_plainly(self) -> None:
        fake = self.connect(WamEventError("closed"))

        with (
            shared_session(SPEAKER, 55001),
            self.assertRaises(WamApiError),
        ):
            set_volume(SPEAKER, 4)

        self.assertEqual(fake.closed, 1)
        self.plain.assert_called_once()

    def test_requests_after_the_context_are_plain(self) -> None:
        fake = self.connect()

        with shared_session(SPEAKER, 55001):
            pass
        with self.assertRaises(WamApiError):
            get_volume(SPEAKER)

        self.assertEqual(fake.opened, 0)

    def test_standby_lets_go_before_counting_holds(self) -> None:
        fake = self.connect(
            [reply("PlayStatus", function="wifi", submode="dlna")],
            [reply("PlaybackStatus")],
            [reply("MuteStatus", mute="on")],
            [reply("MuteStatus", mute="on")],
            [reply("MuteStatus", mute="on")],
        )
        closed_at_count: list[int] = []

        def count(*_args, **_kwargs) -> int:
            closed_at_count.append(fake.closed)
            return 0

        with (
            patch("wambridge.control_cli.wait_until_released", side_effect=count),
            shared_session(SPEAKER, 55001),
        ):
            lines = standby(Target(SPEAKER, 55001), retries=1, retry_delay=0)

        self.assertIn("holding=0", lines)
        self.assertEqual(closed_at_count, [1])
        self.assertEqual(fake.opened, 1)
        self.plain.assert_not_called()

    def test_control_action_uses_one_connection(self) -> None:
        fake = self.connect([reply("VolumeLevel", volume="3")])
        args = build_parser().parse_args(
            ["set-volume", "--level", "3", "--speaker", SPEAKER]
        )

        lines = run(args)

        self.assertIn("volume=3", lines)
        self.assertEqual((fake.opened, fake.closed), (1, 1))


class DiscardPendingTests(TestCase):
    def test_drops_whatever_already_arrived(self) -> None:
        body = b"<UIC/>"
        message = b"HTTP/1.1 200 OK\r\nContent-Length: 6\r\n\r\n" + body

        class Socket:
            chunks = [message, message[:-3]]
            timeouts: list[float] = []

            def settimeout(self, value: float) -> None:
                self.timeouts.append(value)

            def recv(self, _size: int) -> bytes:
                if not self.chunks:
                    raise BlockingIOError
                return self.chunks.pop(0)

        connection = WamEventConnection(SPEAKER, "client")
        connection._socket = fake = Socket()

        connection.discard_pending()

        self.assertEqual(fake.chunks, [])
        self.assertEqual(fake.timeouts, [0.0, 1.0])

        # The half message left behind must not complete into a later reply.
        fake.chunks = [message[-3:], message]
        self.assertEqual(len(connection._parser.feed(fake.recv(0))), 0)


class SessionOpenTests(TestCase):
    @patch.object(control_session, "load_client_uuid", return_value="client")
    @patch.object(control_session, "attached_connections_to", return_value=0)
    def test_connect_timeout_is_not_waited_twice(self, _attached, _uuid) -> None:
        session = SharedSession(SPEAKER, 55001)
        with (
            patch("socket.create_connection", side_effect=TimeoutError("slow")) as dial,
            self.assertRaisesRegex(WamApiError, "Cannot reach"),
        ):
            session.exchange(
                SPEAKER,
                "GetVolume",
                None,
                port=55001,
                timeout=1.0,
                api_type="UIC",
                power_on=False,
            )
        dial.assert_called_once_with((SPEAKER, 55001), timeout=1.0)

    @patch.object(control_session, "load_client_uuid", return_value="client")
    @patch.object(control_session, "attached_connections_to", return_value=0)
    def test_refused_connect_goes_plain(self, _attached, _uuid) -> None:
        session = SharedSession(SPEAKER, 55001)
        with patch("socket.create_connection", side_effect=ConnectionRefusedError()):
            self.assertIsNone(
                session.exchange(
                    SPEAKER,
                    "GetVolume",
                    None,
                    port=55001,
                    timeout=1.0,
                    api_type="UIC",
                    power_on=False,
                )
            )
