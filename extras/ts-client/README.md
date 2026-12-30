# `@lumlase/idea-psi-mcp-client`

Zero-dependency TypeScript Streamable HTTP MCP client for **IDEA-PSI-MCP** (`127.0.0.1:64344/mcp` and `127.0.0.1:64342/stream`).

## Features

- Dual JSON & SSE (`text/event-stream`) MCP response parsing.
- Automatic `Accept-Encoding: gzip` and `X-Agent-Idea-Compact: 1` compact responses.
- 1–16 item JSON-RPC 2.0 concurrent Batch support (`callControlBatch`).
- Startup warmup (`warmupControl`) caching `health`, `projects`, `tools/list`, and plugin version negotiation.
- Session expiration recovery (`Mcp-Session-Id`) for JetBrains' native `:64342/stream` endpoint.

## Quick Usage

```ts
import { IdeaMcpClient } from "./src/index.ts";

const client = new IdeaMcpClient();
const health = await client.warmupControl();
console.log("Plugin version:", health.pluginVersion);

const outline = await client.callControlTool("file_outline_readonly", {
  projectPath: "/path/to/repo",
  filePath: "src/main/java/com/example/App.java",
});
console.log(outline.payload);
```

## Environment Variables

- `IDEA_PSI_MCP_CONTROL_URL` (default `http://127.0.0.1:64344/mcp`; also accepts `AGENT_IDEA_CONTROL_URL`)
- `IDEA_PSI_MCP_NATIVE_URL` (default `http://127.0.0.1:64342/stream`; also accepts `AGENT_IDEA_NATIVE_URL`)

## Typecheck

```bash
npx --yes -p typescript@5.8 tsc --noEmit
```
