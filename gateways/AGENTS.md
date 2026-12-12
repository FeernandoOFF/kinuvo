# Gateways

Ways to reach a Server from outside its own clients. `acp-agent` serves an Agent as an ACP agent over stdio (`kinuvo.gateways.acp`), for editors such as Zed. `kinuvo-mcp` is the Kinuvo MCP endpoint that external harnesses get, one lease and token per binding. `http` is the HTTP gateway of [ADR 0053](../docs/adr/0053-http-gateway.md) (`kinuvo.gateways.http`), which reaches the Server only through `protocol/runtime`.

- A gateway is a client of the Server's public surface: it uses `protocol` and the client SDK, never `server/core` internals.
- Under [ADR 0050](../docs/adr/0050-target-architecture.md) every gateway, including the HTTP/AG-UI one that replaces the WebSocket RPC, is generated from the operation catalog instead of hand-written routes.
- Tests: `./gradlew :gateways:<module>:jvmTest` (`:test` for JVM-only modules).
