#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

MAX_FILE_LINES=800
FAIL=0

echo "Running Inkvault code-quality & design-hygiene checks..."

# 1. File size cap: prevent god-files from creeping back into app/src/main/java
OVERSIZED=$(find app/src/main/java -name '*.kt' -exec wc -l {} + | awk -v max="$MAX_FILE_LINES" '$2 != "total" && $1 > max { print $1 " " $2 }')
if [ -n "$OVERSIZED" ]; then
  echo "::error::Kotlin files exceeding $MAX_FILE_LINES lines:"
  echo "$OVERSIZED"
  FAIL=1
else
  LARGEST=$(find app/src/main/java -name '*.kt' -exec wc -l {} + | awk '$2 != "total"' | sort -rn | head -n 1)
  echo "  [OK] Max Kotlin file size <= $MAX_FILE_LINES lines (largest: $LARGEST)"
fi

# 2. Zero raw printStackTrace() calls in production code
STACKTRACES=$(grep -rn 'printStackTrace()' app/src/main/java || true)
if [ -n "$STACKTRACES" ]; then
  echo "::error::Found raw printStackTrace() calls:"
  echo "$STACKTRACES"
  FAIL=1
else
  echo "  [OK] Zero printStackTrace() calls"
fi

# 3. Zero direct UI -> repository access (all DB mutations must go through ViewModel/Managers so sync tracks them)
UI_REPO=$(grep -rn '\.repository\.' app/src/main/java/com/example/ui || true)
if [ -n "$UI_REPO" ]; then
  echo "::error::Found UI code reaching directly into .repository.:"
  echo "$UI_REPO"
  FAIL=1
else
  echo "  [OK] Zero direct UI -> repository calls"
fi

# 4. Zero tiny unreadable explicit font sizes (<13.sp) in UI
TINY_FONTS=$(grep -rnE 'fontSize\s*=\s*([0-9]|1[0-2])\.sp\b' app/src/main/java/com/example/ui || true)
if [ -n "$TINY_FONTS" ]; then
  echo "::error::Found UI text smaller than 13.sp:"
  echo "$TINY_FONTS"
  FAIL=1
else
  echo "  [OK] Zero explicit UI fontSize < 13.sp"
fi

# 5. Zero generic "<Tag> error" log catches
GENERIC_LOGS=$(python3 - <<'PY'
from pathlib import Path
import re
for p in sorted(Path("app/src/main/java").rglob("*.kt")):
    for i, line in enumerate(p.read_text().splitlines(), 1):
        m = re.search(r'Log\.[we]\("([^"]+)",\s*"([^"]*error)"', line)
        if m and m.group(2).lower() == f"{m.group(1).lower()} error":
            print(f"{p}:{i}: {line.strip()}")
PY
)
if [ -n "$GENERIC_LOGS" ]; then
  echo "::error::Found generic '<Tag> error' log catches (use contextual messages):"
  echo "$GENERIC_LOGS"
  FAIL=1
else
  echo "  [OK] Zero generic '<Tag> error' log messages"
fi

# 6. Zero deprecated Material2 Divider( calls in UI
OLD_DIVIDERS=$(grep -rnE '\bDivider\(' app/src/main/java/com/example/ui || true)
if [ -n "$OLD_DIVIDERS" ]; then
  echo "::error::Found deprecated Divider( calls (use HorizontalDivider):"
  echo "$OLD_DIVIDERS"
  FAIL=1
else
  echo "  [OK] Zero deprecated Divider( calls"
fi

python3 "$(dirname "$0")/regex-check.py" || FAIL=1

if [ "$FAIL" -ne 0 ]; then
  echo "Quality check FAILED."
  exit 1
fi
echo "All quality checks PASSED."
