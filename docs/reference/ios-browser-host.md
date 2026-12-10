---
title: "iOS Browser"
description: "Contributor reference for iOS WKWebView hosting, isolation and control."
---

The iOS embedded Server offers Browser through the same plugin, tools, Risk
levels and Approvals as the other Servers. Enable **Browser** per Agent under
**Tools & MCP → Built-in tools**.

## Design

`IosBrowserRuntime` (`apps/ios/src/IosBrowser.kt`) is the `BrowserService`: tab
records, `ScreenGate`, ref revisions and the semantic DOM scripts
(`BrowserDom`) are Kotlin, shared with Android. `AppleBrowserHost.swift`
implements `IosBrowserHost` and only owns WKWebViews. It is passed to
`startKinuvoWithEmbeddedServer` like the other Swift services. Every call hops
to the main thread and replies through a completion as `ok:<value>` or
`error:<message>`.

Each Agent has its own `WKWebsiteDataStore(forIdentifier:)`, derived from the
Agent id, so cookies and local storage persist across launches and are shared by
that Agent's Sessions. Deleting an Agent removes its tabs and store. Clear browsing data (`browser.clearData`) closes the
Agent's tabs and removes the store through `IosBrowserHost.clearData`, retrying while WebKit releases
it, then wipes every data type if removal still fails. The Server
allows eight tabs; tabs are in memory and close when the Server stops.

## Rendering and Live view

Tabs are 1280×800 desktop-mode web views inside a near-transparent window kept
behind the app, so WebKit keeps rendering without showing anything. Capture and
Live view use `WKWebView.takeSnapshot`, re-encoded as JPEG within the 700 KB
budget, at up to three frames per second while watched. Takeover input is
delivered as DOM events through script (tap, text, Enter, Backspace, Tab,
Escape, arrows, scroll), not native touches.

HTTP(S) and `about:blank` are allowed; embedded credentials and other schemes
are blocked for main-frame navigation. JavaScript alerts, confirms and prompts
are shown to the person while they hold Takeover and declined otherwise. Pop-ups
open as new tabs, up to eight per Agent; past that they are blocked.

## Limits

Cross-origin iframe and shadow-root controls, file transfers, downloads and
native dialogs are unsupported. Script-driven Takeover input is untrusted by
some pages. Browser is not promised while the app is suspended; WebKit pauses
with the app. Verify rendering behind the app window, memory pressure and
sign-in providers on a real device.
