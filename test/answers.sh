#!/bin/bash
# Answers the installer in test VM $1 as the app does. usage: answers.sh <name> key=value...
cd "$(dirname "$0")"; n=$1; shift
until grep -q '^@@ READY' out/$n.log; do sleep 1; done
{ echo ">"; for kv in "$@"; do echo ">${kv%%=*}=$(printf %s "${kv#*=}" | base64 -w0)"; done; echo ">go"; } > out/$n.in
