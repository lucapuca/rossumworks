#!/bin/sh
set -eu
printf '%s\n' "$@" > arguments
printf '%s\n' "$$" > cli.pid
pwd -P > working-directory
env | sort > environment

if [ -f late-launch-block ]; then
    trap 'printf stopped > late-stopped; exit 0' TERM INT
    printf 'ready\n'
    while :; do sleep 1; done
fi

if [ -f large-stderr ]; then
    dd if=/dev/zero bs=65536 count=96 1>&2 2>/dev/null
    printf '\n' >&2
fi

if [ ! -f pipe-pressure ]; then
    cat > prompt
fi

if [ -f stale-thread ]; then
    printf 'Error: thread/resume: thread/resume failed: no rollout found for thread id %s (code -32600)\n' \
        "$(cat stale-thread)" >&2
    exit 1
fi

if [ -f other-stderr ]; then
    cat other-stderr >&2
fi
cat events.jsonl

if [ -f pipe-pressure ]; then
    cat > prompt
fi

if [ -f block ] || [ -f orphan ] || [ -f detached ]; then
    child_script='
        trap "printf stopped > child-stopped; exit 0" TERM
        printf "%s\n" "$$" > child.pid
        while :; do sleep 1; done'
    if [ -f detached ]; then
        perl -MPOSIX -e 'defined(POSIX::setsid()) or die; exec("/bin/sh", "-c", $ARGV[0]) or die' \
            'trap "" TERM INT; printf "%s\n" "$$" > child.pid; exec sleep 300' &
    else
        sh -c "$child_script" &
    fi
    child=$!
    trap 'printf interrupted > cli-interrupted; wait "$child"; exit 0' INT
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
