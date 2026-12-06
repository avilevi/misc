#!/usr/bin/env bash
# Install the SessionStart hook that surfaces pending watch installs.
#
#   ./scripts/install-hook.sh            # ~/.claude/settings.json
#   CLAUDE_SETTINGS=/path/settings.json ./scripts/install-hook.sh
#
# Idempotent: running it twice leaves one hook. Backs the file up first.
set -euo pipefail
SETTINGS="${CLAUDE_SETTINGS:-$HOME/.claude/settings.json}"
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
CMD="out=\$($ROOT/watchctl brief --hook 2>/dev/null); [ -z \"\$out\" ] || jq -n --arg c \"\$out\" '{systemMessage:\$c,hookSpecificOutput:{hookEventName:\"SessionStart\",additionalContext:\$c}}'"

command -v jq >/dev/null || { echo "!! jq is required" >&2; exit 1; }
[ -f "$SETTINGS" ] || { mkdir -p "$(dirname "$SETTINGS")"; echo '{}' > "$SETTINGS"; }

if jq -e --arg cmd "$CMD" '.hooks.SessionStart[]?.hooks[]? | select(.command == $cmd)' \
        "$SETTINGS" >/dev/null 2>&1; then
    echo "already installed in $SETTINGS"
    exit 0
fi

backup="$SETTINGS.bak.$(date +%Y%m%d%H%M%S)"
cp "$SETTINGS" "$backup"
tmp="$(mktemp)"
jq --arg cmd "$CMD" '
  .hooks = (.hooks // {})
  | .hooks.SessionStart = ((.hooks.SessionStart // [])
      + [{hooks: [{type: "command", command: $cmd, timeout: 15}]}])
' "$SETTINGS" > "$tmp"
mv "$tmp" "$SETTINGS"
echo "installed in $SETTINGS (backup: $backup)"
echo "Test it: echo '{}' | bash -c \"\$(jq -r '.hooks.SessionStart[0].hooks[0].command' $SETTINGS)\""
