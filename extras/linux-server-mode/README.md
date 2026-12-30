# `agent-idea-linux-server-mode` (Optional Linux Extras)

Optional Linux-only Rust utilities for running IntelliJ IDEA in persistent headless/remote `serverMode` on shared development machines.

## Included Binaries

- **`idea-server-mode-supervisor`**: Monitors an IntelliJ IDEA `serverMode` process and coordinates clean restarts.
- **`idea-server-mode-lock-guard`**: Detects and quarantines stale `.lock` files left behind by crashed IDE instances before startup.
- **`idea-install-pending-plugin`**: Verifies SHA-256 checksums and atomically swaps a staged IDEA plugin ZIP while the IDE is stopped (preventing live JAR corruption).

## Build & Test (Linux)

```bash
cargo fmt --check
cargo clippy --all-targets -- -D warnings
cargo test
cargo build --release
```
