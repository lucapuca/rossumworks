#include <err.h>
#include <fcntl.h>
#include <inttypes.h>
#include <stddef.h>
#include <stdio.h>
#include <string.h>
#include <sys/acl.h>
#include <sys/mount.h>
#include <sys/stat.h>
#include <unistd.h>

static const char *classify_acl(acl_t actual)
{
    /* Compare the serialized ACL so extra rights and flags cannot be lost in text formatting. */
    acl_t expected = acl_from_text("!#acl 1\ngroup:ABCDEFAB-CDEF-ABCD-EFAB-CDEF0000000C:::deny:delete\n");
    if (expected == NULL)
        err(1, "acl_from_text");

    ssize_t expected_size = acl_size(expected);
    ssize_t actual_size = acl_size(actual);
    if (expected_size <= 0 || actual_size <= 0)
        err(1, "acl_size");

    const char *result = "OTHER";
    if (expected_size == actual_size) {
        _Alignas(max_align_t) unsigned char expected_bytes[256], actual_bytes[256];
        if (acl_copy_ext(expected_bytes, expected, sizeof(expected_bytes)) != expected_size
                || acl_copy_ext(actual_bytes, actual, sizeof(actual_bytes)) != actual_size)
            err(1, "acl_copy_ext");
        if (memcmp(expected_bytes, actual_bytes, (size_t) actual_size) == 0)
            result = "PROTECTIVE";
    }
    acl_free(expected);
    return result;
}

static void inspect_directory(const char *path)
{
    if (path[0] != '/')
        errx(1, "expected an absolute directory path");

    int directory = open(path, O_SEARCH | O_NOFOLLOW | O_CLOEXEC);
    if (directory == -1)
        err(1, "open directory");

    struct statfs volume;
    if (fstatfs(directory, &volume) == -1)
        err(1, "fstatfs");
    if (strcmp(volume.f_fstypename, "apfs") != 0 || (volume.f_flags & MNT_IGNORE_OWNERSHIP) != 0)
        errx(1, "expected APFS with ownership enabled");
    if (fpathconf(directory, _PC_EXTENDED_SECURITY_NP) != 1)
        errx(1, "extended security capability unavailable");

    filesec_t security = filesec_init();
    if (security == NULL)
        err(1, "filesec_init");
    struct stat attributes;
    if (fstatx_np(directory, &attributes, security) != 0)
        err(1, "fstatx_np");
    close(directory);

    /* Libc can return success after a buffer resize fails, before populating filesec. */
    mode_t security_mode;
    if (filesec_get_property(security, FILESEC_MODE, &security_mode) != 0)
        err(1, "incomplete file security metadata");
    if (security_mode != attributes.st_mode)
        errx(1, "inconsistent file security metadata");

    int acl_present;
    if (filesec_query_property(security, FILESEC_ACL, &acl_present) == -1)
        err(1, "filesec_query_property");
    const char *result = "ACL_FREE";
    if (acl_present) {
        acl_t acl;
        if (filesec_get_property(security, FILESEC_ACL, &acl) == -1)
            err(1, "filesec_get_property");
        result = classify_acl(acl);
        acl_free(acl);
    }
    filesec_free(security);
    printf("%" PRId64 " %" PRIu64 " %s\n", (int64_t) attributes.st_dev, (uint64_t) attributes.st_ino, result);
}

int main(int argc, char **argv)
{
    if (argc < 2)
        errx(1, "expected at least one directory path");
    for (int i = 1; i < argc; i++)
        inspect_directory(argv[i]);
    return fflush(stdout) == 0 ? 0 : 1;
}
