#!/bin/sh
set -eu
printf '%s\n' "$@" > arguments
pwd -P > working-directory
env | sort > environment

if [ -f stale-thread ]; then
    printf 'Error: thread/resume: no rollout found for thread id %s\n' "$(cat stale-thread)" >&2
    exit 1
fi

if [ -f large-stderr ]; then
    dd if=/dev/zero bs=65536 count=96 1>&2 2>/dev/null
fi

cat events.jsonl
cat > prompt

if [ -f block ] || [ -f orphan ]; then
    sh -c '
        trap "printf stopped > child-stopped; exit 0" TERM
        printf "%s\n" "$$" > child.pid
        while :; do sleep 1; done
    ' &
    child=$!
    trap 'wait "$child"; exit 0' TERM
    while [ ! -s child.pid ]; do sleep 0.01; done
    if [ -f orphan ]; then
        exit 0
    fi
    wait "$child"
fi

if [ -f exit-code ]; then
    exit "$(cat exit-code)"
fi
