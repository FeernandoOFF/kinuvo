---
title: "Codex"
description: "Run an Agent on the Codex CLI installed on your Server."
---

Add **Codex** under Settings › Harnesses to run an Agent on the `codex` command installed on your Server's computer. Kinuvo checks that it is installed, a version Kinuvo supports (0.178 to 0.180), and signed in, without sending a prompt, and lists the models your account can use. Keep **Default** or pick one. If the command has another name or location, set it under **Advanced**.

Sign in with the Codex CLI on that computer (`codex login`). Kinuvo reuses that login but keeps its own Codex settings for each Session, so your own `~/.codex` configuration, plugins and Skills are not used. A login kept only in the system keychain isn't shared; sign in again so Codex stores it in a file.

Kinuvo decides every shell command and file edit Codex makes, using the Session's Risk tolerance and your Trust rules. When they say to ask, you answer from any Device. Codex's own approval settings are not used. Codex can use Kinuvo's tools too, and can search the web only while the Session's rules allow network access without asking.

A project's own `.codex` settings are read, except ones that would add tools or hooks Kinuvo doesn't control; Codex then refuses to start in that folder and says why. Outside Full risk tolerance, each turn asks again before starting a project's local MCP servers, because every turn is a fresh Codex process.

Each Agent has a working folder where Codex reads and edits files. Codex is only available on desktop and CLI Servers, not on Windows or a phone yet.
