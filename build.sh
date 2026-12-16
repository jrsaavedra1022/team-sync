#!/bin/sh
set -eu
cd "$(dirname "$0")"
exec "${MVN:-./mvnw}" -B -ntp verify "$@"
