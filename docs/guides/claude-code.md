---
title: "Claude Code"
description: "Run an Agent on the Claude Code CLI installed on your Server."
---

Add **Claude Code** under Settings › Harnesses to run an Agent on the `claude` command installed on your Server's computer. Kinuvo checks that it is installed, a version Kinuvo supports (2.1.341 or a later 2.1), and signed in, without sending a prompt, and lists the models your account can use. Keep **Default** or pick one. If the command has another name or location, set it under **Advanced**.

Sign in with Claude Code itself on that computer. Kinuvo never sees your Claude account.

Kinuvo decides every tool call Claude Code makes, using the Session's Risk tolerance and your Trust rules. When they say to ask, you answer from any Device. Claude Code's own settings, hooks, plugins and Skills are not used. Claude Code can use Kinuvo's tools too.

Each Agent has a working folder where Claude Code reads and edits files. Claude Code is only available on desktop and CLI Servers, not on a phone.
