#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BIN_DIR="${AGENT_IDEA_BIN_DIR:-$HOME/.local/bin}"
DO_SETUP=0
CLIENTS="detected"
DRY_RUN=""

usage() {
  cat <<'EOF'
Usage: ./install.sh [--bin-dir DIR] [--setup] [--clients detected|all|claude,codex,...] [--dry-run]

Builds and installs the IDEA-PSI-MCP Rust CLI binaries into ~/.local/bin (or --bin-dir).
Pass --setup to also wire MCP endpoints and install the agent-idea Skill into detected AI CLIs.
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --bin-dir) BIN_DIR="$2"; shift 2 ;;
    --setup) DO_SETUP=1; shift ;;
    --clients) CLIENTS="$2"; shift 2 ;;
    --dry-run) DRY_RUN="--dry-run"; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "Unknown option: $1" >&2; usage; exit 2 ;;
  esac
done

echo "==> Building IDEA-PSI-MCP Rust CLI (release)..."
cargo build --release --manifest-path "$ROOT_DIR/cli/Cargo.toml"

mkdir -p "$BIN_DIR"
for bin in \
  idea-psi-setup \
  idea-psi-query \
  idea-psi-shadow \
  idea-psi-discover \
  idea-psi-database-discover \
  idea-psi-binding-plan \
  idea-psi-probe \
  idea-psi-regression \
  idea-psi-prepare-sdk \
  idea-psi-build-plugin
do
  install -m 0755 "$ROOT_DIR/cli/target/release/$bin" "$BIN_DIR/$bin"
done
echo "==> Installed 10 binaries into $BIN_DIR"

if [[ "$DO_SETUP" -eq 1 ]]; then
  echo "==> Wiring MCP endpoints, agent-idea Skill, and Pi Extension (clients=$CLIENTS)..."
  # shellcheck disable=SC2086
  "$BIN_DIR/idea-psi-setup" install --clients "$CLIENTS" \
    --skills-src "$ROOT_DIR/skills/idea-psi-mcp" \
    --pi-extension-src "$ROOT_DIR/extras/pi-extension" $DRY_RUN
else
  echo "Next step: run '$BIN_DIR/idea-psi-setup status' or '$BIN_DIR/idea-psi-setup install --dry-run'"
fi
