#!/usr/bin/env bash
# Installs a git pre-commit hook that runs gitleaks on the staged changes and blocks the commit on a finding.
# Usage: scripts/install-hooks.sh   (once per clone)
set -euo pipefail
root=$(git rev-parse --show-toplevel)
hook="$root/.git/hooks/pre-commit"
cat > "$hook" <<'HOOK'
#!/usr/bin/env bash
# installed by scripts/install-hooks.sh
set -euo pipefail
if ! command -v gitleaks >/dev/null 2>&1; then
  echo "pre-commit: gitleaks is not installed - install it (https://github.com/gitleaks/gitleaks#installing) or commit with care" >&2
  exit 1
fi
root=$(git rev-parse --show-toplevel)
exec gitleaks git --pre-commit --staged --redact --no-banner --config "$root/.gitleaks.toml" "$root"
HOOK
chmod +x "$hook"
echo "Installed $hook (gitleaks on staged files)"
