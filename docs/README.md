# Documentation

## Install and use

- [Project README](../README.md): CLI quick start, supported hardware, known limitations, rolling downloads.
- [foobar2000 user guide](../foobar/README.md): install, settings, controls, updates, **physical M5 acceptance checklist**.
- [Android adapter](../mobile/README.md): mobile setup, renderer behavior, released features.
- [PyPI publishing](PUBLISHING.md): Python CLI distribution, Trusted Publishing, release recovery. Python, foobar and Android share one release workflow; PyPI runs only for fixed versioned releases.

## Development and maintenance

- [foobar2000 implementation notes](FOOBAR_PLUGIN.md): output pipeline, configuration semantics, design decisions; not another install guide.
- [Android vNext](ANDROID_VNEXT.md): **maintained Android hardware-check backlog**. Shipped UI features and pending M5 tests marked separately.
- [Mobile design](../mobile/DESIGN.md): UI design decisions, ownership of visual tokens.
- [Testing](TESTING.md): automated checks versus manual speaker validation.
- [Integrations](INTEGRATIONS.md): external systems, persistence, trust boundaries.
- [Codebase concerns](CONCERNS.md): risks and accepted limitations.
- [Third-party notices](THIRD_PARTY_NOTICES.md): attribution and licensing boundaries.

## Protocol evidence and historical reference

- [Samsung WAM protocol](WAM_PROTOCOL.md): preserved command observations on the physical M5; different playback paths must not be conflated.
- [Development status / lab journal](DEVELOPMENT_STATUS.md): dated experiments, decisions, failed approaches, **not** the live task queue.
- [Event listener](EVENT_LISTENER.md): isolated TCP `55001` diagnostics and event interpretation.
- [One-shot probes](../tools/wam-probes/README.md): research scripts behind protocol measurements, not ordinary user commands.

A merged change, a green CI build, a diagnostic smoke test and a physically heard full track are **different levels of evidence**. Label the date, branch and kind of test; prefer the latest measurement when older notes conflict. Keep hardware checklists in their owner documents instead of duplicating them in the historical journals.
