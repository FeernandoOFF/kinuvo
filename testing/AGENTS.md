# Testing

`harness-testing` provides scripted models. `server-testing` runs a real in-process Server (`TestServer`, `Scenario` seeding, fakes, a request spy) and holds `HarnessContractTest` and `ModuleEdgesTest`, which enforces module layering. `fixture-server` launches a seeded Server for Maestro.

- Tests use TestBalloon; kotlin-test supplies assertions only.
- Tests are deterministic: inject the clock and dispatchers, drive time virtually, and wait on events or state, not on `delay`, sleeps or polling intervals. Real network and real time belong in live suites, which report skipped unless their environment gate is set. [ADR 0050](../docs/adr/0050-target-architecture.md) makes this a Konsist rule.
- Add regression coverage through `Scenario` and the fakes before reaching for a real Server or a device.
- Tests: `./gradlew :testing:server-testing:test --tests '<suite>*'`.
