# Testing

`harness-testing` provides scripted models. `server-testing` runs a real in-process Server (`TestServer`, `Scenario` seeding, fakes, a request spy) and holds `HarnessContractTest` and `ModuleEdgesTest`, which enforces module layering. `fixture-server` launches a seeded Server for Maestro.

- Tests use TestBalloon; kotlin-test supplies assertions only.
- Tests are deterministic: inject the clock and dispatchers, drive time virtually, and wait on events or state, not on `delay`, sleeps or polling intervals. Real network and real time belong in live suites, which report skipped unless their environment gate is set. [ADR 0050](../docs/adr/0050-target-architecture.md) makes this a Konsist rule.
- `DeterminismTest` enforces that rule across every module; today's exceptions are frozen in `server-testing/test/determinism-baseline.txt`, which only shrinks, and a genuine exception needs `@RealTime` from `kinuvo.testing`.
- Add regression coverage through `Scenario` and the fakes before reaching for a real Server or a device.
- Tests: `./gradlew :testing:server-testing:test --tests '<suite>*'`.
- `LiveServerTest` boots the real Server as a separate process (`testing/fixture-server`'s installed distribution) and talks to it over a real WebSocket: pairing, a chat round trip, and persistence across a restart. Opt-in only (`@RealTime`, gated on `KINUVO_LIVE_SERVER`): run `mise run test:live-server`, or `./gradlew :testing:fixture-server:installDist` then `KINUVO_LIVE_SERVER=1 ./gradlew :testing:server-testing:test --tests 'kinuvo.testing.server.LiveServerTest*'`.
