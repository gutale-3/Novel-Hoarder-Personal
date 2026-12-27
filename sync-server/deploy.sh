#!/usr/bin/env bash
# Publishes the sync service to Cloudflare Workers and prints its address.
#
# Required env var:
#   CLOUDFLARE_API_TOKEN  - Cloudflare API token ("Edit Cloudflare Workers" template)
#
# Optional env vars:
#   ALLOWED_SPACES        - Comma-separated 32-hex Sync Space IDs allowed to access this Worker
#                           (copy your Space ID from Inkvault -> Settings -> Sync between phones).
#                           If omitted on re-deploy, any existing ALLOWED_SPACES binding on the
#                           Worker is preserved automatically so re-running deploy.sh never wipes it.
#                           Set ALLOWED_SPACES=none to explicitly open access to all passwords.
#   MAX_ACCOUNTS          - Accounts that can be created besides ALLOWED_SPACES (default 3)
#   MAX_SPACE_KEYS        - Override max chapter text bundles per space (default 2500)
#   MAX_META_KEYS         - Override max metadata files per space (default 1000)
#   MAX_SPACE_BYTES       - Override max total bytes per space (default 262144000 = 250 MB)
set -euo pipefail
cd "$(dirname "$0")"
API="${CLOUDFLARE_API_BASE:-https://api.cloudflare.com/client/v4}"
AUTH="Authorization: Bearer ${CLOUDFLARE_API_TOKEN:?set CLOUDFLARE_API_TOKEN}"
KV_ID=65ac7c9b8b8e4bf48b26293a63a152bf   # the "inkvault-sync" KV namespace

ACCOUNT=$(curl -fsS "$API/accounts" -H "$AUTH" | python3 -c 'import json,sys; print(json.load(sys.stdin)["result"][0]["id"])')

# Preserve existing ALLOWED_SPACES binding unless explicitly passed in the environment.
# Fail closed if settings cannot be read (so a transient API/network error NEVER unlocks the server!).
EXISTING_ALLOWED=""
if [ -z "${ALLOWED_SPACES+x}" ]; then
  SETTINGS_RESP=$(curl -sS -w '\n%{http_code}' "$API/accounts/$ACCOUNT/workers/scripts/inkvault-sync/settings" -H "$AUTH")
  SETTINGS_CODE=$(printf '%s' "$SETTINGS_RESP" | tail -n 1)
  SETTINGS_BODY=$(printf '%s' "$SETTINGS_RESP" | sed '$d')
  if [ "$SETTINGS_CODE" = "200" ]; then
    EXISTING_ALLOWED=$(printf '%s' "$SETTINGS_BODY" | python3 -c '
import json, sys
data = json.load(sys.stdin)
if not data.get("success"):
    sys.stderr.write("ERROR: Cloudflare settings response had success=false.\n")
    sys.exit(1)
for b in (data.get("result") or {}).get("bindings") or []:
    if b.get("name") == "ALLOWED_SPACES" and b.get("text"):
        print(b["text"])
        break
')
  elif [ "$SETTINGS_CODE" = "404" ]; then
    EXISTING_ALLOWED=""
  else
    echo "ERROR: Could not read existing Worker settings (HTTP $SETTINGS_CODE). Aborting to avoid accidentally removing ALLOWED_SPACES." >&2
    exit 1
  fi
fi

FINAL_ALLOWED="${ALLOWED_SPACES:-$EXISTING_ALLOWED}"
if [ "$FINAL_ALLOWED" = "none" ]; then
  FINAL_ALLOWED=""
elif [ -z "$FINAL_ALLOWED" ]; then
  echo "ERROR: Refusing to deploy without ALLOWED_SPACES (that would leave your sync server open to strangers)." >&2
  echo "Copy your Sync Space ID from Settings -> Sync between phones -> Advanced: Server lock ID and run:" >&2
  echo "  ALLOWED_SPACES=<your-32-hex-space-id> ./sync-server/deploy.sh" >&2
  echo "Or pass ALLOWED_SPACES=none if you intentionally want public access." >&2
  exit 1
fi

METADATA=$(KV_ID="$KV_ID" FINAL_ALLOWED="$FINAL_ALLOWED" python3 -c '
import json, os
bindings = [{"type": "kv_namespace", "name": "SYNC", "namespace_id": os.environ["KV_ID"]}]
for name, val in [
    ("ALLOWED_SPACES", os.environ.get("FINAL_ALLOWED", "")),
    ("MAX_ACCOUNTS", os.environ.get("MAX_ACCOUNTS", "")),
    ("MAX_SPACE_KEYS", os.environ.get("MAX_SPACE_KEYS", "")),
    ("MAX_META_KEYS", os.environ.get("MAX_META_KEYS", "")),
    ("MAX_SPACE_BYTES", os.environ.get("MAX_SPACE_BYTES", "")),
]:
    if val:
        bindings.append({"type": "plain_text", "name": name, "text": val})
print(json.dumps({
    "main_module": "worker.js",
    "compatibility_date": "2024-11-01",
    "bindings": bindings,
}))
')

curl -fsS -X PUT "$API/accounts/$ACCOUNT/workers/scripts/inkvault-sync" -H "$AUTH" \
  -F "metadata=${METADATA};type=application/json" \
  -F "worker.js=@worker.js;type=application/javascript+module" > /dev/null
curl -fsS -X POST "$API/accounts/$ACCOUNT/workers/scripts/inkvault-sync/subdomain" -H "$AUTH" \
  -H "Content-Type: application/json" -d '{"enabled":true}' > /dev/null
SUB=$(curl -fsS "$API/accounts/$ACCOUNT/workers/subdomain" -H "$AUTH" | python3 -c 'import json,sys; print(json.load(sys.stdin)["result"]["subdomain"])')
echo "https://inkvault-sync.$SUB.workers.dev"
if [ -n "$FINAL_ALLOWED" ]; then
  echo "Access locked to ALLOWED_SPACES=$FINAL_ALLOWED"
else
  echo "WARNING: ALLOWED_SPACES is not set (any password can use this Worker)."
  echo "To lock it to your phone(s), copy your Sync Space ID from Settings -> Sync between phones and run:"
  echo "  ALLOWED_SPACES=<your-32-hex-space-id> ./deploy.sh"
fi
