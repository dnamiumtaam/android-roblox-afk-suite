/*
 * bgkeeperd — Native C Magisk / KernelSU Background Keeper Daemon (aarch64)
 *
 * Replaces the shell polling loop in service.sh with zero-fork /proc & cgroup v2
 * scanning to lock oom_score_adj=-900 and thaw frozen Roblox processes with
 * near-zero CPU and < 1 MB RAM overhead.
 */

#define _GNU_SOURCE
#include <ctype.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <time.h>
#include <unistd.h>

#define BGK_VERSION "1.1.0"
#define MAX_PATTERNS 64
#define MAX_PAT_LEN 128
#define MAX_LOG_BYTES (64 * 1024)
#define DEFAULT_INTERVAL_SEC 15
#define WHITELIST_EVERY_CYCLES 20

static volatile sig_atomic_t g_running = 1;

typedef struct {
    char items[MAX_PATTERNS][MAX_PAT_LEN];
    size_t lens[MAX_PATTERNS];
    int count;
    time_t mtime;
} PatternList;

static void on_signal(int sig) {
    (void)sig;
    g_running = 0;
}

static void log_msg(const char *log_path, const char *fmt, ...) {
    if (!log_path || !log_path[0]) return;

    struct stat st;
    const char *mode = "a";
    if (stat(log_path, &st) == 0 && st.st_size >= MAX_LOG_BYTES) {
        mode = "w";
    }

    FILE *fp = fopen(log_path, mode);
    if (!fp) return;

    time_t now = time(NULL);
    struct tm tm_now;
    localtime_r(&now, &tm_now);
    char tbuf[32];
    strftime(tbuf, sizeof(tbuf), "%Y-%m-%d %H:%M:%S", &tm_now);

    fprintf(fp, "[%s] ", tbuf);
    va_list ap;
    va_start(ap, fmt);
    vfprintf(fp, fmt, ap);
    va_end(ap);
    fputc('\n', fp);
    fclose(fp);
}

static bool is_valid_pkg_prefix(const char *s) {
    if (!s || !s[0]) return false;
    for (const char *p = s; *p; p++) {
        unsigned char c = (unsigned char)*p;
        if (!(isalnum(c) || c == '.' || c == '_' || c == '-')) {
            return false;
        }
    }
    return true;
}

static void load_patterns(const char *conf_path, PatternList *pl, const char *log_path) {
    struct stat st;
    if (stat(conf_path, &st) != 0) {
        if (pl->count == 0) {
            strncpy(pl->items[0], "com.roblox.", MAX_PAT_LEN - 1);
            pl->items[0][MAX_PAT_LEN - 1] = '\0';
            pl->lens[0] = strlen(pl->items[0]);
            pl->count = 1;
            pl->mtime = 0;
        }
        return;
    }

    if (pl->count > 0 && st.st_mtime == pl->mtime) {
        return;
    }

    FILE *fp = fopen(conf_path, "r");
    if (!fp) return;

    PatternList next;
    memset(&next, 0, sizeof(next));
    next.mtime = st.st_mtime;

    char line[256];
    while (fgets(line, sizeof(line), fp) != NULL && next.count < MAX_PATTERNS) {
        char *s = line;
        while (*s && isspace((unsigned char)*s)) s++;
        size_t len = strlen(s);
        while (len > 0 && isspace((unsigned char)s[len - 1])) {
            s[--len] = '\0';
        }
        if (len == 0 || s[0] == '#') continue;
        if (len >= MAX_PAT_LEN) len = MAX_PAT_LEN - 1;
        s[len] = '\0';
        if (!is_valid_pkg_prefix(s)) continue;

        memcpy(next.items[next.count], s, len + 1);
        next.lens[next.count] = len;
        next.count++;
    }
    fclose(fp);

    if (next.count == 0) {
        strncpy(next.items[0], "com.roblox.", MAX_PAT_LEN - 1);
        next.items[0][MAX_PAT_LEN - 1] = '\0';
        next.lens[0] = strlen(next.items[0]);
        next.count = 1;
    }

    *pl = next;
    log_msg(log_path, "Loaded %d package pattern(s) from %s", pl->count, conf_path);
}

static bool matches_pattern(const PatternList *pl, const char *proc_name) {
    if (!proc_name || !proc_name[0]) return false;
    for (int i = 0; i < pl->count; i++) {
        if (strncmp(proc_name, pl->items[i], pl->lens[i]) == 0) {
            return true;
        }
    }
    return false;
}

static bool read_small_file(const char *path, char *buf, size_t cap, ssize_t *out_len) {
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    ssize_t n = read(fd, buf, cap - 1);
    close(fd);
    if (n <= 0) return false;
    buf[n] = '\0';
    if (out_len) *out_len = n;
    return true;
}

static bool write_small_file(const char *path, const char *data, size_t len) {
    int fd = open(path, O_WRONLY | O_CLOEXEC);
    if (fd < 0) return false;
    ssize_t n = write(fd, data, len);
    close(fd);
    return (n == (ssize_t)len);
}

static bool is_all_digits(const char *s) {
    if (!s || !s[0]) return false;
    for (const char *p = s; *p; p++) {
        if (*p < '0' || *p > '9') return false;
    }
    return true;
}

static void unfreeze_if_frozen(const char *path) {
    char val[16];
    if (!read_small_file(path, val, sizeof(val), NULL)) {
        return;
    }
    if (val[0] == '1') {
        write_small_file(path, "0\n", 2);
    }
}

static int protect_matching_processes(const PatternList *pl) {
    DIR *proc = opendir("/proc");
    if (!proc) return 0;

    int protected_count = 0;
    struct dirent *ent;
    char path[256];
    char cmdline[256];
    char oom_buf[32];

    while ((ent = readdir(proc)) != NULL) {
        if (!is_all_digits(ent->d_name)) continue;

        int n = snprintf(path, sizeof(path), "/proc/%s/cmdline", ent->d_name);
        if (n <= 0 || (size_t)n >= sizeof(path)) continue;

        ssize_t cmd_len = 0;
        if (!read_small_file(path, cmdline, sizeof(cmdline), &cmd_len)) continue;
        if (cmdline[0] == '\0') continue;

        /* First argv element ends at first NUL or whitespace */
        for (ssize_t i = 0; i < cmd_len; i++) {
            if (cmdline[i] == '\0' || cmdline[i] == ' ' || cmdline[i] == '\n') {
                cmdline[i] = '\0';
                break;
            }
        }

        if (!matches_pattern(pl, cmdline)) continue;
        protected_count++;

        /* Lock oom_score_adj to -900 only when not already -900 */
        snprintf(path, sizeof(path), "/proc/%s/oom_score_adj", ent->d_name);
        bool need_oom = true;
        if (read_small_file(path, oom_buf, sizeof(oom_buf), NULL)) {
            if (atoi(oom_buf) <= -900) {
                need_oom = false;
            }
        }
        if (need_oom) {
            write_small_file(path, "-900\n", 5);
        }

        /* Unfreeze cgroup v2 freezer if OEM ROM froze this UID/PID */
        snprintf(path, sizeof(path), "/proc/%s", ent->d_name);
        struct stat pst;
        if (stat(path, &pst) == 0) {
            unsigned int uid = (unsigned int)pst.st_uid;
            snprintf(path, sizeof(path), "/sys/fs/cgroup/uid_%u/pid_%s/cgroup.freeze", uid, ent->d_name);
            unfreeze_if_frozen(path);

            snprintf(path, sizeof(path), "/sys/fs/cgroup/uid_%u/cgroup.freeze", uid);
            unfreeze_if_frozen(path);
        }
    }

    closedir(proc);
    return protected_count;
}

static void whitelist_matching_packages(const PatternList *pl, const char *log_path) {
    FILE *pipe = popen("/system/bin/pm list packages 2>/dev/null", "r");
    if (!pipe) return;

    /* Batch all matched packages into a single sh invocation to minimize fork overhead */
    size_t cmd_cap = 16384;
    char *cmd = (char *)malloc(cmd_cap);
    if (!cmd) {
        pclose(pipe);
        return;
    }
    size_t cmd_len = 0;
    int matched = 0;
    char line[256];

    while (fgets(line, sizeof(line), pipe) != NULL) {
        char *pkg = line;
        if (strncmp(pkg, "package:", 8) == 0) {
            pkg += 8;
        }
        size_t len = strlen(pkg);
        while (len > 0 && isspace((unsigned char)pkg[len - 1])) {
            pkg[--len] = '\0';
        }
        if (len == 0 || !is_valid_pkg_prefix(pkg)) continue;
        if (!matches_pattern(pl, pkg)) continue;

        char snippet[512];
        int sn = snprintf(
            snippet, sizeof(snippet),
            "dumpsys deviceidle whitelist +%s >/dev/null 2>&1; "
            "cmd appops set %s RUN_IN_BACKGROUND allow >/dev/null 2>&1; "
            "cmd appops set %s RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1; "
            "cmd appops set %s WAKE_LOCK allow >/dev/null 2>&1; ",
            pkg, pkg, pkg, pkg
        );
        if (sn <= 0 || (size_t)sn >= sizeof(snippet)) continue;

        if (cmd_len + (size_t)sn + 16 > cmd_cap) {
            size_t new_cap = cmd_cap * 2;
            char *tmp = (char *)realloc(cmd, new_cap);
            if (!tmp) break;
            cmd = tmp;
            cmd_cap = new_cap;
        }
        memcpy(cmd + cmd_len, snippet, (size_t)sn);
        cmd_len += (size_t)sn;
        cmd[cmd_len] = '\0';
        matched++;
    }
    pclose(pipe);

    if (matched > 0 && cmd_len > 0) {
        int rc = system(cmd);
        (void)rc;
        log_msg(log_path, "Whitelisted %d matched package(s) (Doze + AppOps)", matched);
    }
    free(cmd);
}

static void sleep_interruptible(int sec) {
    struct timespec req;
    req.tv_sec = sec;
    req.tv_nsec = 0;
    while (g_running && nanosleep(&req, &req) == -1 && errno == EINTR) {
        /* continue if signal was not fatal */
    }
}

static void print_usage(void) {
    printf("bgkeeperd v%s (native aarch64 Magisk/KernelSU OOM & Freezer daemon)\n", BGK_VERSION);
    printf("Usage: bgkeeperd <moddir> [--interval <sec>] [--once]\n");
}

int main(int argc, char **argv) {
    const char *moddir = ".";
    int interval_sec = DEFAULT_INTERVAL_SEC;
    bool run_once = false;

    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--version") == 0 || strcmp(argv[i], "-v") == 0) {
            printf("bgkeeperd %s\n", BGK_VERSION);
            return 0;
        } else if (strcmp(argv[i], "--help") == 0 || strcmp(argv[i], "-h") == 0) {
            print_usage();
            return 0;
        } else if (strcmp(argv[i], "--once") == 0) {
            run_once = true;
        } else if (strcmp(argv[i], "--interval") == 0 && i + 1 < argc) {
            interval_sec = atoi(argv[++i]);
            if (interval_sec < 3) interval_sec = 3;
            if (interval_sec > 300) interval_sec = 300;
        } else if (argv[i][0] != '-') {
            moddir = argv[i];
        }
    }

    signal(SIGTERM, on_signal);
    signal(SIGINT, on_signal);
    signal(SIGHUP, SIG_IGN);

    char conf_path[512];
    char log_path[512];
    snprintf(conf_path, sizeof(conf_path), "%s/packages.conf", moddir);
    snprintf(log_path, sizeof(log_path), "%s/daemon.log", moddir);

    PatternList patterns;
    memset(&patterns, 0, sizeof(patterns));
    load_patterns(conf_path, &patterns, log_path);

    if (run_once) {
        int n = protect_matching_processes(&patterns);
        printf("protected=%d\n", n);
        return 0;
    }

    log_msg(log_path, "Started native bgkeeperd v%s (pid=%d, interval=%ds)", BGK_VERSION, (int)getpid(), interval_sec);
    whitelist_matching_packages(&patterns, log_path);

    int cycle = 0;
    while (g_running) {
        load_patterns(conf_path, &patterns, log_path);
        protect_matching_processes(&patterns);

        cycle++;
        if (cycle >= WHITELIST_EVERY_CYCLES) {
            whitelist_matching_packages(&patterns, log_path);
            cycle = 0;
        }
        sleep_interruptible(interval_sec);
    }

    log_msg(log_path, "Stopped native bgkeeperd cleanly");
    return 0;
}
