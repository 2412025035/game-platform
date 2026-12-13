#!/usr/bin/env sh
set -eu
LOGIN_HOME=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
JAVA=${JAVA_HOME:+$JAVA_HOME/bin/java}
JAVA=${JAVA:-java}
exec "$JAVA" -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
  -jar "$LOGIN_HOME/login.jar" \
  --spring.config.additional-location="file:$LOGIN_HOME/conf/application.yml" "$@"
