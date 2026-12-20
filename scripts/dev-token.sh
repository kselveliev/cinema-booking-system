#!/usr/bin/env bash
# Prints a 1h HS256 dev JWT. Usage: ./scripts/dev-token.sh [user-N|admin-1] [USER|ADMIN]
source "$(dirname "$0")/lib.sh"
dev_token "${1:-user-1}" "${2:-USER}"
