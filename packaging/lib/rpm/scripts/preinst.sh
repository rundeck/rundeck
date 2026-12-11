#!/bin/sh

# Rundeck requires Java 21 or newer: the war is compiled to Java 21 bytecode
# (class file 65). Fail before any file is replaced, so an upgrade on a host
# still running Java 17 leaves the previous version installed and working.
# Resolve java the same way /etc/rundeck/profile does at service start:
# JAVA_CMD, then $JAVA_HOME/bin/java, then java on the PATH.
RUNDECK_MIN_JAVA=21
RUNDECK_JAVA_BIN=$(
  [ -e /etc/sysconfig/rundeckd ] && . /etc/sysconfig/rundeckd >/dev/null 2>&1
  [ -e /etc/default/rundeckd ] && . /etc/default/rundeckd >/dev/null 2>&1
  if [ -n "$JAVA_CMD" ]; then echo "$JAVA_CMD"
  elif [ -n "$JAVA_HOME" ] && [ -x "$JAVA_HOME/bin/java" ]; then echo "$JAVA_HOME/bin/java"
  else echo java
  fi
)
RUNDECK_JAVA_VERSION=$("$RUNDECK_JAVA_BIN" -version 2>&1 | awk -F '"' '/version/ {print $2; exit}')
RUNDECK_JAVA_MAJOR=$(echo "$RUNDECK_JAVA_VERSION" | cut -d. -f1)
if [ "$RUNDECK_JAVA_MAJOR" = "1" ]; then
  RUNDECK_JAVA_MAJOR=$(echo "$RUNDECK_JAVA_VERSION" | cut -d. -f2)
fi
case "$RUNDECK_JAVA_MAJOR" in
  ''|*[!0-9]*) RUNDECK_JAVA_MAJOR= ;;
esac
if [ -z "$RUNDECK_JAVA_MAJOR" ]; then
  # No usable java yet. On a fresh install the package dependency pulls in a
  # Java 21+ runtime, which may not be configured until after this script runs.
  echo "Warning: could not determine the Java version of '$RUNDECK_JAVA_BIN'. Rundeck requires Java $RUNDECK_MIN_JAVA or newer." >&2
elif [ "$RUNDECK_JAVA_MAJOR" -lt "$RUNDECK_MIN_JAVA" ]; then
  echo "Rundeck requires Java $RUNDECK_MIN_JAVA or newer, but '$RUNDECK_JAVA_BIN' reports version '${RUNDECK_JAVA_VERSION:-not found}'." >&2
  echo "Install Java $RUNDECK_MIN_JAVA+ and make it the default java, or set JAVA_HOME in /etc/sysconfig/rundeckd (RPM) or /etc/default/rundeckd (DEB), then retry." >&2
  exit 1
fi

HOME_DIR="${RPM_INSTALL_PREFIX0:-/var/lib/rundeck}"

HOME_DIRNAME=$(dirname "${HOME_DIR}")

# Create the home parent directory in case it does not exist(it was relocated)
if [ ! -d "$HOME_DIRNAME" ] ; then
    mkdir -p "${HOME_DIRNAME}"
fi

getent group rundeck >/dev/null || groupadd rundeck
getent passwd rundeck >/dev/null || useradd -d "${HOME_DIR}" -m -g rundeck rundeck
