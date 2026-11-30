#!/bin/sh
set -eu
export LC_ALL=C
umask 077

test "$(uname -s)" = Darwin
test "$(id -u)" -ne 0
mkdir -p target
root=$(mktemp -d "$(pwd -P)/target/sprint-1a-acl-probe.XXXXXXXX")
cleanup() {
    /bin/chmod -N "$root/fixtures/inheritance/child" "$root/fixtures"/* 2>/dev/null || :
    /bin/rm -rf "$root"
}
trap cleanup EXIT
trap 'exit 1' HUP INT TERM

sw_vers
uname -m
/usr/bin/cc -Wall -Wextra -Werror -o "$root/probe" .github/sprint-1a/acl-probe.c
mkdir "$root/fixtures"
for name in clean protective xattr both grant extra inheritance unreadable; do
    mkdir "$root/fixtures/$name"
    /bin/chmod -N "$root/fixtures/$name"
done
for name in protective both extra; do
    /bin/chmod +a 'group:everyone deny delete' "$root/fixtures/$name"
done
for name in xattr both; do
    /usr/bin/xattr -w org.rossumworks.aclprobe test "$root/fixtures/$name"
done
for name in grant extra unreadable; do
    /bin/chmod +a 'group:everyone allow search' "$root/fixtures/$name"
done
/bin/chmod +a 'group:everyone deny delete,directory_inherit' "$root/fixtures/inheritance"
mkdir "$root/fixtures/inheritance/child" "$root/fixtures/protective/leaf"
ln -s clean "$root/fixtures/symlink"
/bin/chmod +a# 0 'group:everyone deny readsecurity' "$root/fixtures/unreadable"

expect() {
    actual=$("$root/probe" "$root/fixtures/$1")
    printf '%s %s\n' "$1" "$actual"
    test "$actual" = "$2"
}

expect_unavailable() {
    if actual=$("$root/probe" "$root/fixtures/$1"); then
        printf 'Expected %s to fail, got %s\n' "$1" "$actual" >&2
        exit 1
    fi
    test -z "$actual"
    printf '%s UNAVAILABLE\n' "$1"
}

expect clean ACL_FREE
expect protective PROTECTIVE
expect protective/leaf ACL_FREE
expect xattr ACL_FREE
expect both PROTECTIVE
expect grant OTHER
expect extra OTHER
expect inheritance OTHER
expect inheritance/child OTHER
expect_unavailable unreadable
expect_unavailable missing
expect_unavailable symlink
