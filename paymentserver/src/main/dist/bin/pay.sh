#!/usr/bin/env sh
set -eu
PAY_HOME=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
JAVA=${JAVA_HOME:+$JAVA_HOME/bin/java}
JAVA=${JAVA:-java}
exec "$JAVA" -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
  -jar "$PAY_HOME/payment.jar" \
  --spring.config.additional-location="file:$PAY_HOME/conf/application.yml" "$@"
