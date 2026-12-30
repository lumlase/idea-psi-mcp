# IDEA PostgreSQL Operations Contract

## Default Workflow

1. Discover live IDEA MCP tools and schemas. Since `idea-psi-mcp` `0.1.40`, `list_database_connections`, `list_database_schemas`, `list_schema_object_kinds`, `list_schema_objects`, `get_database_object_description`, `execute_sql_query`, and `fetch_query_result` are exposed as **DIRECT** tools on `idea` (`64342/stream`). Remaining database tools (such as `test_database_connection`, `introspect_schema`, and `agent_idea_database_refresh`) are invoked via `execute_tool`. Never guess parameters, interpolate unescaped SQL, or print credentials into logs/prompts.
2. Pick an already-open project from the live project list and call `list_database_connections` (or run CLI `idea-psi-database-discover --database <db> --schema <schema>`). If no open project holds the datasource, report `DATABASE_CONNECTION_UNAVAILABLE` rather than opening unrelated aggregate roots or waiting on code indexing.
3. Confirm target environment identity via `test_database_connection` and a read-only identity query (`SELECT current_database(), current_schema()`), and verify objects with `list_database_schemas` / `introspect_schema` when needed. Never rely solely on datasource display names.
4. For newly created local datasources whose schemas have not yet been introspected, call router tool `agent_idea_database_refresh --connectionId <UUID>` first (`NAMESPACE_REFRESH_STARTED`), then poll `list_database_schemas` before calling `introspect_schema`.
5. Run queries and authorized writes via `execute_sql_query` and read async result sets via `fetch_query_result`.

## Recovering From Streamable HTTP Session Expiry

IntelliJ IDEA 2026.3's Streamable HTTP MCP server recycles idle sessions after 5 minutes by default:

- **HTTP 404 (`Streamable HTTP session not found`)**: Re-initialize the MCP session once, verify the open `projectPath` and datasource ID, and retry read-only metadata/fetch calls once. Existing `resultSetId` handles often remain readable across a fresh MCP session.
- **Always schema-qualify table names**: Passing `schemaName` routes IDEA's namespace resolver, while PostgreSQL's session `current_schema()` may still be `public`. Always write fully qualified identifiers like `app_schema.orders` instead of relying on implicit search paths.

## Write Safety & Verification

- Tool write capability does **not** imply business authorization. Restrict writes to explicitly authorized tables, primary keys, and expected row counts, and prepare rollback/backup plans beforehand.
- Do not assume separate MCP tool calls share a database transaction (`BEGIN`/`COMMIT`).
- After any write timeout, disconnect, or dropped response, inspect live rows by primary key / idempotency key via a read-only query before retrying — never blindly replay `INSERT`/`UPDATE`/`DELETE`.
- Record the exact tool, datasource ID, database/schema, affected row count, and readback verification without exposing secrets.
