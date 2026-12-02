#!/usr/bin/env bash

set -euo pipefail

repository_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$repository_root"

if [[ -e .github/dependabot.yml || -e .github/dependabot.yaml ]]; then
    echo "Dependabot update automation must remain disabled." >&2
    exit 1
fi

for manifest in gradle/libs.versions.toml Gemfile; do
    if [[ ! -f "$manifest" ]]; then
        echo "Missing dependency manifest: $manifest" >&2
        exit 1
    fi
done
