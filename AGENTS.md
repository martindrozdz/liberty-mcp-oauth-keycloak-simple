# AGENTS.md

This file provides guidance to agents when working with code in this repository.

## Goal

Get OAuth to work end-to-end with **IBM Bob GUI**

## Project

Jakarta EE 10 / Open Liberty MCP demo. Compiled with **Java 25** (`maven.compiler.release=25`). Packaged as a WAR and run via the Liberty Maven plugin. No test sources exist.

## Commands (in order)

Certificates, `.env`, Keycloak configuration and `server.env` are created by hand (see the blog post "Securing an Open Liberty MCP server with OAuth and Keycloak"). There are no setup scripts.

```bash
podman compose up -d        # Start Keycloak (also accepts docker compose)
./mvnw liberty:dev          # Start Liberty in dev mode (hot reload)

# Once finished
podman compose down         # Remove the Keycloak container
```

## Architecture

MCP tools are plain CDI `@ApplicationScoped` beans. Any method annotated with `@Tool` (from `org.mcpjava.server.tools`) is automatically exposed as an MCP tool — no registration, no routing code needed.

Packages:
- `com.example.tasks` — `TaskTools` (tool bean) + `TaskService` (`@ApplicationScoped`, in-memory store) + `Task` (entity, with nested `Status` enum)

Task data is **in-memory only** — all tasks are lost on server restart. Only `taskadmin` may delete tasks.

## MCP / Liberty-specific patterns

- `@ToolArg(name, description)` on each parameter. For non-string types (dates, datetimes), add `@Schema(jsonSchemaString)` to tell the MCP layer the expected format.
- Use `ToolCallException` (from `io.openliberty.mcp.tools`) to signal tool-level failures; do not throw generic exceptions.
- Display `displayName` as a column/field in tool results where it makes sense (e.g. `listTasks` showing `owner: <displayName>`), while keeping underlying security and ACL checks anchored to the immutable `sub` / `userId`.

## Secrets

`src/main/liberty/config/server.env` holds `OAUTH_CLIENT_SECRET` and `keystore_password`. This file is gitignored, as are `.env`, `*.p12` and `*.crt` — do not commit real secrets.