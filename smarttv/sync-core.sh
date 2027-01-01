#!/usr/bin/env bash
# Copies the shared web app (core/index.html, app.js, style.css) into the Tizen and webOS project
# folders, which each need their own self-contained copy to be zipped into a .wgt / .ipk.
# Run this after any edit to smarttv/core/ and before packaging either platform.
set -euo pipefail
cd "$(dirname "$0")"
for dest in tizen webos; do
  cp core/index.html core/app.js core/style.css "$dest/"
done
echo "Synced core/ into tizen/ and webos/."
