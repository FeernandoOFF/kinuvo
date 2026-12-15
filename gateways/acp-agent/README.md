# ACP gateway

The gateway exposes a Kinuvo Agent over ACP stdio. Its Server connection uses the
HTTP/SSE client SDK; ACP messages stay on stdio.

Start a Server, then expose an existing native Agent:

```sh
kinuvo serve --host 127.0.0.1 --port 8787
kinuvo acp --agent default
```

The CLI finds the running Server through its normal local connection settings.
The SDK takes an HTTP(S) base URL, such as `http://127.0.0.1:8787`, bootstraps the
Device and keeps an SSE stream for updates. Commands use HTTP POSTs.

Run `./gradlew :gateways:acp-agent:test` for gateway tests.
