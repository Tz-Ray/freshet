#!/bin/sh
# Starts freshet in a container. Add JVM flags with JAVA_TOOL_OPTIONS.
set -eu

# Containers have unique host names, which is all an id needs.
export FRESHET_ID="${FRESHET_ID:-$(hostname)}"

# A replaced node comes back under the same name with a new address, so names must not be remembered for long.
exec java \
    -XX:MaxRAMPercentage=75 \
    -XX:+ExitOnOutOfMemoryError \
    -XX:-UsePerfData \
    -Dsun.net.inetaddr.ttl=2 \
    -Dsun.net.inetaddr.negative.ttl=1 \
    -jar /app/freshet.jar "$@"
