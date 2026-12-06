#!/bin/sh
set -eu

helper=$1
fixture=$(mktemp -d "$(pwd -P)/target/codex-macos-acl-test.XXXXXXXX")
cleanup() {
    /bin/chmod -N "$fixture/directory" 2>/dev/null || :
    rm -rf "$fixture"
}
trap cleanup EXIT

mkdir "$fixture/directory"
/bin/chmod -N "$fixture/directory"

# Replace the extended stat call only in the test build, using a real stat and filesec_t.
cat > "$fixture/stat-fixture.c" <<'C'
#include <fcntl.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>

static int fixture_fstatx(int descriptor, struct stat *attributes, filesec_t security)
{
    if (fstat(descriptor, attributes) != 0)
        return -1;
    const char *scenario = getenv("CODEX_ACL_TEST_STAT");
    if (scenario != NULL && strcmp(scenario, "inconsistent") == 0) {
        mode_t other_mode = attributes->st_mode ^ S_IWUSR;
        return filesec_set_property(security, FILESEC_MODE, &other_mode);
    }
    return 0;
}

#define fstatx_np fixture_fstatx
#include "codex-macos-acl.c"
C
/usr/bin/cc -O2 -Wall -Wextra -Werror -I tools -o "$fixture/stat-fixture" "$fixture/stat-fixture.c"

reject() {
    if CODEX_ACL_TEST_STAT=$1 "$fixture/stat-fixture" "$fixture/directory" \
            > "$fixture/stdout" 2> "$fixture/stderr"; then
        printf 'Unexpected success for %s security metadata\n' "$1" >&2
        return 1
    fi
    test ! -s "$fixture/stdout"
    grep -F "$1 file security metadata" "$fixture/stderr"
}

reject incomplete
reject inconsistent

result=$("$helper" "$fixture/directory")
test "${result##* }" = ACL_FREE
printf 'Populated security metadata without an ACL passed\n'
/bin/chmod +a 'group:everyone deny delete' "$fixture/directory"
result=$("$helper" "$fixture/directory")
test "${result##* }" = PROTECTIVE
printf 'Populated security metadata with the protective ACL passed\n'
