"""One control connection shared by a short run of requests.

A plain request is answered with ``Connection: close``, so an idle button press
used to leave one ``TIME_WAIT`` socket per command on port 55001: three for a
volume change, about thirteen for standby or emergency stop. The mobile-client
request shape with ``keep-alive`` carries all of them on one connection.

Used by control actions and by the PCM helper's startup, before the helper opens
its own persistent connection. Strictly for an idle speaker. Anything already
attached to it - a playing PCM helper above all, which must stay the only owner of
its persistent connection - leaves every request on the plain path.
"""

from __future__ import annotations

import logging
from collections.abc import Iterator
from contextlib import AbstractContextManager, contextmanager, nullcontext, suppress
from pathlib import Path

from .connections import attached_connections_to
from .identity import load_client_uuid
from .profiles import ProfileError, ProfileStore
from .samsung import WamApiError, methods_agree, use_transport
from .wam_events import WamEvent, WamEventConnection, WamEventError

LOGGER = logging.getLogger(__name__)


def _answers(
    event: WamEvent,
    method: str,
    arguments: list[tuple[str, str | int, str]] | None,
    client_uuid: str,
) -> bool:
    """Tell this command's reply apart from whatever else the speaker says."""
    if not event.method or event.result is None:
        return False
    # Measured: every reply on this connection carries the asking client's
    # identifier. Broadcasts say `public` or name another client.
    if (event.user_identifier or "").casefold() != client_uuid.casefold():
        return False
    if not methods_agree(method, event.method):
        return False
    if method == "SetVolume" and event.result.casefold() == "ok":
        # A reply still in flight for another level must not confirm this one.
        requested = next(
            (str(value) for name, value, _ in arguments or () if name == "volume"),
            None,
        )
        reported = event.values.get("volume")
        return reported is None or requested is None or reported == requested
    return True


class SharedSession:
    """Carry requests for one speaker over one lazily opened connection.

    ``exchange`` returns ``None`` whenever the caller should send the request on
    a connection of its own. Once anything goes wrong the session stays closed:
    a late reply must never be read as the answer to a later command.
    """

    def __init__(
        self, speaker_ip: str, port: int, *, ignore_closing: bool = False
    ) -> None:
        self._speaker_ip = speaker_ip
        self._port = port
        # A caller replacing its own predecessor would otherwise be turned away
        # by sockets that are already on their way out.
        self._ignore_closing = ignore_closing
        self._connection: WamEventConnection | None = None
        self._client_uuid = ""
        self._closed = False

    def exchange(
        self,
        speaker_ip: str,
        method: str,
        arguments: list[tuple[str, str | int, str]] | None,
        *,
        port: int,
        timeout: float,
        api_type: str,
        power_on: bool,
    ) -> str | None:
        """Return the reply body for one command, or ``None`` to go plain."""
        if self._closed or (speaker_ip, port) != (self._speaker_ip, self._port):
            return None
        if timeout <= 0:
            # Zero means "no deadline" to the event reader.
            return None
        if self._connection is None and not self._open(timeout):
            return None
        assert self._connection is not None
        try:
            self._connection.discard_pending()
            self._connection.send(
                method=method,
                arguments=arguments,
                api_type=api_type,
                power_on=power_on,
            )
            for event in self._connection.events(duration=timeout):
                if _answers(event, method, arguments, self._client_uuid):
                    return event.body
        except (OSError, WamEventError) as error:
            # The connection broke, which costs no waiting. Every command a
            # control action sends is absolute, so sending it again is safe.
            LOGGER.debug("Shared control connection failed on %s: %s", method, error)
            self.close()
            return None
        self.close()
        if method.startswith("Get"):
            return None
        # A silent write has already spent its timeout and may have been
        # applied. Fail it as a plain request would and let the caller's retry,
        # now on its own connection, decide.
        raise WamApiError(
            f"Cannot reach Samsung WAM at {speaker_ip}:{port}: "
            f"no reply to {method} within {timeout:g} s"
        )

    def _open(self, timeout: float) -> bool:
        # `None` (table unreadable) is not zero: without proof that the speaker
        # is free, do not hold a connection to it.
        held = attached_connections_to(
            self._speaker_ip, unclosed_only=self._ignore_closing
        )
        if held != 0:
            LOGGER.info(
                "Using separate control connections: %s attached to the speaker",
                "unknown" if held is None else held,
            )
            self._closed = True
            return False
        connection: WamEventConnection | None = None
        try:
            self._client_uuid = load_client_uuid()
            connection = WamEventConnection(
                self._speaker_ip,
                self._client_uuid,
                port=self._port,
                timeout=timeout,
            )
            connection.__enter__()
        except (OSError, ValueError, WamEventError) as error:
            if connection is not None:
                connection.__exit__(None, None, None)
            self._closed = True
            if isinstance(error, TimeoutError):
                # Waiting a second time on a plain connect would only double
                # the delay before discovery or the caller's retry.
                raise WamApiError(
                    f"Cannot reach Samsung WAM at "
                    f"{self._speaker_ip}:{self._port}: {error}"
                ) from error
            LOGGER.debug("Could not open a shared control connection: %s", error)
            return False
        self._connection = connection
        return True

    def close(self) -> None:
        """Release the connection; later requests use their own."""
        self._closed = True
        connection, self._connection = self._connection, None
        if connection is None:
            return
        # Closing with unread data resets the connection instead of ending it.
        with suppress(OSError, WamEventError):
            connection.discard_pending()
        connection.__exit__(None, None, None)


@contextmanager
def shared_session(
    speaker_ip: str, port: int, *, ignore_closing: bool = False
) -> Iterator[SharedSession]:
    """Route this context's requests for one speaker over one connection."""
    session = SharedSession(speaker_ip, port, ignore_closing=ignore_closing)
    try:
        with use_transport(session):
            yield session
    finally:
        session.close()


def profile_session(
    config: Path | None, alias: str, *, ignore_closing: bool = False
) -> AbstractContextManager[object]:
    """Share one connection to a saved speaker's last known address.

    Confirming the speaker's identity rides it too; discovery of a moved speaker
    stays on plain requests. An unreadable profile is left for whoever resolves
    it to report.
    """
    try:
        profile = ProfileStore(config).get(alias)
    except (OSError, ProfileError, ValueError):
        return nullcontext()
    return shared_session(profile.last_ip, profile.port, ignore_closing=ignore_closing)
