# Protocol

Wire and domain value types shared by the Server, clients, harnesses and gateways (KMP, including web). Under [ADR 0050](../docs/adr/0050-target-architecture.md) this module becomes the operation catalog that every gateway and schema is generated from.

- Types are `@Serializable` data with no IO, coroutines or Kinuvo module dependencies. Name them with the `CONTEXT.md` terms.
- Wire changes are additive. A breaking change needs a `!` commit and goes through protocol version negotiation (`ServerCapabilities`).
- Tests: `./gradlew :protocol:jvmTest`.
- After a wire change, run `./gradlew :protocol:generateSchemas` and commit `protocol/schema/`; `checkSchemas` (part of `jvmTest`) fails on drift or a break against the released baseline. See [protocol schemas](../docs/contributing/protocol-schemas.md).
