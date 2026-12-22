---
title: "Claude Code"
description: "Run an Agent on the Claude Code CLI installed on your Server."
---

Add **Claude Code** under Settings › Harnesses to run an Agent on the `claude` command installed on your Server's computer. Give it the command name (or a full path) and, if you like, a model. **Check** confirms it is installed, a version Kinuvo supports, and signed in, without sending a prompt.

Sign in with Claude Code itself on that computer. Kinuvo never sees your Claude account.

Kinuvo decides every tool call Claude Code makes, using the Session's Risk tolerance and your Trust rules. When they say to ask, you answer from any Device. Claude Code's own settings, hooks, plugins and Skills are not used, and Kinuvo's tools are offered to it as one MCP server.

Each Agent has a working folder where Claude Code reads and edits files. Claude Code is only available on desktop and CLI Servers, not on a phone.
