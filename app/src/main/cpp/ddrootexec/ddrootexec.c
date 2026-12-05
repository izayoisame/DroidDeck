// libddrootexec.so: runs the Linux guest session from `su` with the requested UID (0 for full
// /data/media/0 access across app-owned subdirectories) and the app's primary GID + supplementary
// groups (with umask 0002 when keeping UID 0 so newly created files stay group-writable by the
// app), keeping AT_SECURE=0 so ld.so honors LD_PRELOAD while bypassing Android MediaProvider FUSE.
//
// usage: libddrootexec.so <spec-file>
//
// Packaged as a freestanding static-PIE shared library (like libddexec.so) so Android extracts
// it to nativeLibraryDir with execute permission and the kernel runs it directly with zero
// libc/linker dependencies.

#include <stddef.h>
#include <stdint.h>

#define SYS_unlinkat   35
#define SYS_chdir      49
#define SYS_openat     56
#define SYS_close      57
#define SYS_getdents64 61
#define SYS_read       63
#define SYS_write      64
#define SYS_exit_group 94
#define SYS_setresuid  147
#define SYS_setresgid  149
#define SYS_setgroups  159
#define SYS_umask      166
#define SYS_getpid     172
#define SYS_getuid     174
#define SYS_execve     221
#define SYS_mmap       222

#define AT_FDCWD_      (-100)
#define O_RDONLY_      0
#define O_WRONLY_      0x1
#define O_CREAT_       0x40
#define O_TRUNC_       0x200
#define O_DIRECTORY_   0x4000
#define O_CLOEXEC_     0x80000

#define PROT_READ_     1
#define PROT_WRITE_    2
#define MAP_PRIVATE_   0x02
#define MAP_ANONYMOUS_ 0x20

#define SPEC_CAP       (512 * 1024)
#define MAX_GROUPS     64
#define MAX_ITEMS      4096

static long sys6(long n, long a, long b, long c, long d, long e, long f) {
    register long x8 __asm__("x8") = n;
    register long x0 __asm__("x0") = a;
    register long x1 __asm__("x1") = b;
    register long x2 __asm__("x2") = c;
    register long x3 __asm__("x3") = d;
    register long x4 __asm__("x4") = e;
    register long x5 __asm__("x5") = f;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(x5) : "memory", "cc");
    return x0;
}

static size_t slen(const char *s) {
    size_t n = 0;
    while (s[n]) n++;
    return n;
}

static int seq(const char *a, const char *b) {
    while (*a && *a == *b) a++, b++;
    return *a == *b;
}

static void write_str(int fd, const char *s) {
    sys6(SYS_write, fd, (long)s, (long)slen(s), 0, 0, 0);
}

static size_t fmt_long(long v, char *buf, size_t cap) {
    char tmp[32];
    size_t n = 0;
    unsigned long u = v < 0 ? (unsigned long)-v : (unsigned long)v;
    do {
        tmp[n++] = (char)('0' + (u % 10));
        u /= 10;
    } while (u && n < sizeof(tmp));
    size_t pos = 0;
    if (v < 0 && pos + 1 < cap) buf[pos++] = '-';
    while (n > 0 && pos + 1 < cap) buf[pos++] = tmp[--n];
    buf[pos] = '\0';
    return pos;
}

__attribute__((noreturn)) static void die(const char *what, const char *detail, long err) {
    write_str(2, "libddrootexec: ");
    write_str(2, what);
    if (detail && detail[0]) {
        write_str(2, ": ");
        write_str(2, detail);
    }
    if (err) {
        char num[32];
        fmt_long(err, num, sizeof(num));
        write_str(2, " (");
        write_str(2, num);
        write_str(2, ")");
    }
    write_str(2, "\n");
    sys6(SYS_exit_group, 127, 0, 0, 0, 0, 0);
    __builtin_unreachable();
}

static int parse_u32(const char *s, uint32_t *out) {
    if (!s || !s[0]) return 0;
    uint64_t v = 0;
    for (const char *p = s; *p; p++) {
        if (*p < '0' || *p > '9') return 0;
        v = v * 10 + (uint64_t)(*p - '0');
        if (v > 0xffffffffULL) return 0;
    }
    *out = (uint32_t)v;
    return 1;
}

static char *next_field(char **cursor, char *end) {
    char *start = *cursor;
    if (start >= end) return 0;
    char *p = start;
    while (p < end && *p != '\0') p++;
    if (p >= end) return 0;
    *cursor = p + 1;
    return start;
}

static int parse_groups(const char *s, uint32_t *gids, int max_groups) {
    int count = 0;
    const char *p = s;
    while (*p && count < max_groups) {
        while (*p == ',') p++;
        if (!*p) break;
        uint64_t v = 0;
        int digits = 0;
        while (*p >= '0' && *p <= '9') {
            v = v * 10 + (uint64_t)(*p - '0');
            if (v > 0xffffffffULL) return -1;
            digits++;
            p++;
        }
        if (digits == 0 || (*p != '\0' && *p != ',')) return -1;
        gids[count++] = (uint32_t)v;
    }
    return count;
}

__attribute__((used, noreturn)) static void ddrootexec_main(uintptr_t *sp) {
    long argc = (long)sp[0];
    char **argv = (char **)(sp + 1);
    if (argc < 2 || !argv[1] || !argv[1][0]) die("usage: libddrootexec.so <spec-file>", 0, 0);
    const char *spec_path = argv[1];

    int fd = (int)sys6(SYS_openat, AT_FDCWD_, (long)spec_path, O_RDONLY_ | O_CLOEXEC_, 0, 0, 0);
    if (fd < 0) die("cannot open spec", spec_path, fd);

    long mapped = sys6(SYS_mmap, 0, SPEC_CAP, PROT_READ_ | PROT_WRITE_, MAP_PRIVATE_ | MAP_ANONYMOUS_, -1, 0);
    if (mapped < 0 && mapped > -4096) die("mmap spec failed", 0, mapped);
    char *buf = (char *)mapped;

    size_t total = 0;
    while (total + 1 < SPEC_CAP) {
        long n = sys6(SYS_read, fd, (long)(buf + total), (long)(SPEC_CAP - 1 - total), 0, 0, 0);
        if (n < 0) die("read spec failed", spec_path, n);
        if (n == 0) break;
        total += (size_t)n;
    }
    sys6(SYS_close, fd, 0, 0, 0, 0, 0);
    sys6(SYS_unlinkat, AT_FDCWD_, (long)spec_path, 0, 0, 0, 0);
    if (total + 1 >= SPEC_CAP) die("spec too large", spec_path, 0);
    buf[total] = '\0';

    char *cur = buf;
    char *end = buf + total;

    char *magic = next_field(&cur, end);
    char *uid_s = next_field(&cur, end);
    char *gid_s = next_field(&cur, end);
    char *groups_s = next_field(&cur, end);
    char *pid_file = next_field(&cur, end);
    char *cwd = next_field(&cur, end);
    char *probe_dir = next_field(&cur, end);
    char *env_count_s = next_field(&cur, end);
    if (!magic || !seq(magic, "DDROOT1") || !uid_s || !gid_s || !groups_s || !pid_file || !cwd || !probe_dir || !env_count_s)
        die("invalid spec header", 0, 0);

    uint32_t target_uid = 0, target_gid = 0, env_count = 0, argv_count = 0;
    if (!parse_u32(uid_s, &target_uid) || !parse_u32(gid_s, &target_gid) || !parse_u32(env_count_s, &env_count) || env_count > MAX_ITEMS)
        die("invalid spec numbers", 0, 0);

    uint32_t gids[MAX_GROUPS];
    int ngroups = parse_groups(groups_s, gids, MAX_GROUPS);
    if (ngroups < 0) die("invalid groups list", groups_s, 0);

    size_t ptr_bytes = (size_t)(MAX_ITEMS * 2 + 4) * sizeof(char *);
    long ptr_mem = sys6(SYS_mmap, 0, (long)ptr_bytes, PROT_READ_ | PROT_WRITE_, MAP_PRIVATE_ | MAP_ANONYMOUS_, -1, 0);
    if (ptr_mem < 0 && ptr_mem > -4096) die("mmap ptrs failed", 0, ptr_mem);
    char **out_envp = (char **)ptr_mem;
    char **out_argv = out_envp + env_count + 1;

    for (uint32_t i = 0; i < env_count; i++) {
        char *entry = next_field(&cur, end);
        if (!entry) die("truncated envp", 0, 0);
        out_envp[i] = entry;
    }
    out_envp[env_count] = 0;

    char *argv_count_s = next_field(&cur, end);
    if (!argv_count_s || !parse_u32(argv_count_s, &argv_count) || argv_count > MAX_ITEMS)
        die("invalid argv count", 0, 0);
    for (uint32_t i = 0; i < argv_count; i++) {
        char *arg = next_field(&cur, end);
        if (!arg) die("truncated argv", 0, 0);
        out_argv[i] = arg;
    }
    out_argv[argv_count] = 0;

    long cur_uid = sys6(SYS_getuid, 0, 0, 0, 0, 0, 0);
    if (cur_uid == 0) {
        if (ngroups > 0) {
            long r = sys6(SYS_setgroups, (long)ngroups, (long)gids, 0, 0, 0, 0);
            if (r < 0) die("setgroups failed", 0, r);
        }
        long r = sys6(SYS_setresgid, (long)target_gid, (long)target_gid, (long)target_gid, 0, 0, 0);
        if (r < 0) die("setresgid failed", 0, r);
        r = sys6(SYS_setresuid, (long)target_uid, (long)target_uid, (long)target_uid, 0, 0, 0);
        if (r < 0) die("setresuid failed", 0, r);
        if (target_uid == 0 && target_gid != 0) {
            sys6(SYS_umask, 0002, 0, 0, 0, 0, 0);
        }
    } else if (cur_uid != (long)target_uid) {
        die("not running as root", 0, cur_uid);
    }

    if (cwd[0]) {
        sys6(SYS_chdir, (long)cwd, 0, 0, 0, 0, 0);
    }

    if (pid_file[0]) {
        int pfd = (int)sys6(SYS_openat, AT_FDCWD_, (long)pid_file, O_WRONLY_ | O_CREAT_ | O_TRUNC_ | O_CLOEXEC_, 0660, 0, 0);
        if (pfd >= 0) {
            long pid = sys6(SYS_getpid, 0, 0, 0, 0, 0, 0);
            char pbuf[32];
            size_t plen = fmt_long(pid, pbuf, sizeof(pbuf) - 1);
            pbuf[plen++] = '\n';
            sys6(SYS_write, pfd, (long)pbuf, (long)plen, 0, 0, 0);
            sys6(SYS_close, pfd, 0, 0, 0, 0, 0);
        }
    }

    if (argv_count == 0) {
        if (!probe_dir[0]) die("missing probe_dir", 0, 0);
        int dfd = (int)sys6(SYS_openat, AT_FDCWD_, (long)probe_dir, O_RDONLY_ | O_DIRECTORY_ | O_CLOEXEC_, 0, 0, 0);
        if (dfd < 0) die("probe open failed", probe_dir, dfd);
        char dents[1024];
        long dn = sys6(SYS_getdents64, dfd, (long)dents, sizeof(dents), 0, 0, 0);
        sys6(SYS_close, dfd, 0, 0, 0, 0, 0);
        if (dn < 0) die("probe getdents failed", probe_dir, dn);
        write_str(1, "OK\n");
        sys6(SYS_exit_group, 0, 0, 0, 0, 0, 0);
        __builtin_unreachable();
    }

    long er = sys6(SYS_execve, (long)out_argv[0], (long)out_argv, (long)out_envp, 0, 0, 0);
    die("execve failed", out_argv[0], er);
}

__attribute__((naked, noreturn)) void _start(void) {
    __asm__ volatile("mov x0, sp\n"
                     "and sp, x0, #~15\n"
                     "bl ddrootexec_main\n");
}
