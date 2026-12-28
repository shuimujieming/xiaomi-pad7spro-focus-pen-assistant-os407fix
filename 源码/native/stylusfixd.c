#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/input.h>
#include <linux/uinput.h>
#include <poll.h>
#include <signal.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/resource.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <time.h>
#include <unistd.h>

#define DEFAULT_ENTER 256
#define DEFAULT_REARM 1024
#define DEFAULT_CONFIRM 2
#define MAX_FRAME 96
#define MAX_CONFIRM_BUF 12
#define PATH_LEN 512
/* Raw ABS_X spans 0..213599 (~2136 px), ABS_Y spans 0..319999 (~3200 px).
 * Keep only a narrow ~4.5 mm (50 px) bezel guard for system back/home gestures
 * so writing near page margins still gets full hover-tail protection. */
#define EDGE_GUARD_X 5000
#define EDGE_GUARD_Y 5000

/*
 * Userspace contact-state filter for the Xiaomi Focus Pen Pro (Novatek P81c).
 *
 * It never modifies firmware or the kernel. It grabs only the original pen
 * evdev node, reproduces the same capabilities through /dev/uinput, and cuts
 * a contact when the transmitter reports ABS_DISTANCE=1 together with a
 * near-floor pressure. A pressure hysteresis keeps 1<->0 distance jitter from
 * restarting the false stroke.
 */

enum filter_state {
    ST_IDLE,
    ST_ENTRY_WAIT,
    ST_UNARMED,
    ST_ARMED,
    ST_GHOST_LOCK
};

struct options {
    int enter_max;
    int rearm_pressure;
    int confirm_frames;
    bool daemonize;
    char run_dir[PATH_LEN];
};

struct counters {
    unsigned long long raw_down;
    unsigned long long raw_up;
    unsigned long long releases;
    unsigned long long rearms;
    unsigned long long frames_in;
    unsigned long long frames_forwarded;
    unsigned long long frames_dropped;
    unsigned long long synthetic_events;
    unsigned long long edge_bypasses;
};

static volatile sig_atomic_t g_stop = 0;
static int g_logfd = STDERR_FILENO;
static struct options g_opt;
static struct counters g_cnt;
static char g_status_path[PATH_LEN];
static char g_pid_path[PATH_LEN];
static char g_log_path[PATH_LEN];
static char g_source_path[PATH_LEN];
static char g_source_name[128];
static char g_state_name[24] = "starting";
static char g_last_error[384] = "";
static long long g_started_ms = 0;
static bool g_status_dirty = true;

static void on_signal(int sig)
{
    (void)sig;
    g_stop = 1;
}

static long long now_ms(void)
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (long long)ts.tv_sec * 1000LL + ts.tv_nsec / 1000000LL;
}

static void log_line(const char *fmt, ...)
{
    if (g_logfd < 0) return;
    char buf[1024];
    va_list ap;
    va_start(ap, fmt);
    int n = vsnprintf(buf, sizeof(buf), fmt, ap);
    va_end(ap);
    if (n < 0) return;
    if ((size_t)n >= sizeof(buf)) n = (int)sizeof(buf) - 1;
    char prefix[64];
    int m = snprintf(prefix, sizeof(prefix), "[%lld] ", now_ms());
    if (m > 0) {
        ssize_t unused = write(g_logfd, prefix, (size_t)m);
        (void)unused;
    }
    ssize_t unused = write(g_logfd, buf, (size_t)n);
    (void)unused;
    if (n == 0 || buf[n - 1] != '\n') {
        unused = write(g_logfd, "\n", 1);
        (void)unused;
    }
}

static void set_error(const char *fmt, ...)
{
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(g_last_error, sizeof(g_last_error), fmt, ap);
    va_end(ap);
}

static int write_all(int fd, const void *data, size_t len)
{
    const uint8_t *p = (const uint8_t *)data;
    while (len > 0) {
        ssize_t n = write(fd, p, len);
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        p += n;
        len -= (size_t)n;
    }
    return 0;
}

static void atomic_text(const char *path, const char *text)
{
    char tmp[PATH_LEN + 32];
    snprintf(tmp, sizeof(tmp), "%s.tmp.%d", path, (int)getpid());
    int fd = open(tmp, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (fd < 0) return;
    (void)write_all(fd, text, strlen(text));
    close(fd);
    (void)chmod(tmp, 0644);
    (void)rename(tmp, path);
}

static void write_status(void)
{
    if (g_status_path[0] == '\0') return;
    char buf[2048];
    snprintf(buf, sizeof(buf),
             "state=%s\n"
             "pid=%d\n"
             "enter=%d\n"
             "rearm=%d\n"
             "confirm=%d\n"
             "source=%s\n"
             "source_name=%s\n"
             "raw_down=%llu\n"
             "raw_up=%llu\n"
             "releases=%llu\n"
             "rearms=%llu\n"
             "frames_in=%llu\n"
             "frames_forwarded=%llu\n"
             "frames_dropped=%llu\n"
             "edge_bypasses=%llu\n"
             "last_error=%s\n"
             "uptime_ms=%lld\n",
             g_state_name, (int)getpid(), g_opt.enter_max, g_opt.rearm_pressure,
             g_opt.confirm_frames, g_source_path, g_source_name,
             g_cnt.raw_down, g_cnt.raw_up, g_cnt.releases, g_cnt.rearms,
             g_cnt.frames_in, g_cnt.frames_forwarded, g_cnt.frames_dropped,
             g_cnt.edge_bypasses,
             g_last_error, g_started_ms > 0 ? now_ms() - g_started_ms : 0);
    atomic_text(g_status_path, buf);
    g_status_dirty = false;
}

static void write_pidfile(void)
{
    char buf[64];
    snprintf(buf, sizeof(buf), "%d\n", (int)getpid());
    atomic_text(g_pid_path, buf);
}

static void remove_own_pidfile(void)
{
    FILE *f = fopen(g_pid_path, "r");
    if (!f) return;
    int pid = -1;
    (void)fscanf(f, "%d", &pid);
    fclose(f);
    if (pid == (int)getpid()) unlink(g_pid_path);
}

static int read_pid(void)
{
    FILE *f = fopen(g_pid_path, "r");
    if (!f) return -1;
    int pid = -1;
    (void)fscanf(f, "%d", &pid);
    fclose(f);
    return pid > 1 ? pid : -1;
}

static int process_alive(int pid)
{
    if (pid <= 1) return 0;
    if (kill(pid, 0) == 0) return 1;
    return errno == EPERM;
}

static int pid_is_our_daemon(int pid)
{
    if (pid <= 1 || pid == (int)getpid()) return 0;
    if (!process_alive(pid)) return 0;
    char path[64];
    snprintf(path, sizeof(path), "/proc/%d/comm", pid);
    FILE *f = fopen(path, "r");
    if (!f) return 0;
    char comm[64] = "";
    (void)fgets(comm, sizeof(comm), f);
    fclose(f);
    // Installed APK: "libstylusfix.so"; adb test copy: "stylusfixd".
    // Never signal a reused PID that belongs to an unrelated process.
    return strstr(comm, "stylusfix") != NULL;
}

static int find_other_daemons(int *out_pids, int max_pids)
{
    int count = 0;
    int self = (int)getpid();
    int pf_pid = read_pid();
    if (pf_pid > 1 && pf_pid != self && pid_is_our_daemon(pf_pid) && count < max_pids) {
        out_pids[count++] = pf_pid;
    }
    DIR *dir = opendir("/proc");
    if (!dir) return count;
    struct dirent *de;
    while ((de = readdir(dir)) != NULL && count < max_pids) {
        if (de->d_name[0] < '1' || de->d_name[0] > '9') continue;
        char *end = NULL;
        long v = strtol(de->d_name, &end, 10);
        if (!end || *end != '\0' || v <= 1 || v > 4194304) continue;
        int pid = (int)v;
        if (pid == self) continue;
        bool seen = false;
        for (int i = 0; i < count; i++) {
            if (out_pids[i] == pid) { seen = true; break; }
        }
        if (seen) continue;
        if (pid_is_our_daemon(pid)) {
            out_pids[count++] = pid;
        }
    }
    closedir(dir);
    return count;
}

static int cmd_stop(void)
{
    int pids[16];
    int n = find_other_daemons(pids, 16);
    if (n == 0) {
        unlink(g_pid_path);
        printf("not_running\n");
        return 0;
    }
    for (int i = 0; i < n; i++) {
        (void)kill(pids[i], SIGTERM);
    }
    for (int step = 0; step < 40; step++) {
        usleep(50000);
        bool any_alive = false;
        for (int i = 0; i < n; i++) {
            if (process_alive(pids[i])) { any_alive = true; break; }
        }
        if (!any_alive) {
            unlink(g_pid_path);
            printf("stopped count=%d pid=%d\n", n, pids[0]);
            return 0;
        }
    }
    for (int i = 0; i < n; i++) {
        if (process_alive(pids[i])) (void)kill(pids[i], SIGKILL);
    }
    usleep(100000);
    unlink(g_pid_path);
    printf("killed count=%d pid=%d\n", n, pids[0]);
    return 0;
}

static int cmd_status(void)
{
    FILE *f = fopen(g_status_path, "r");
    if (f) {
        char buf[2048];
        size_t n;
        while ((n = fread(buf, 1, sizeof(buf), f)) > 0) {
            (void)write_all(STDOUT_FILENO, buf, n);
        }
        fclose(f);
    } else {
        printf("state=not_started\n");
    }
    int pids[4];
    int alive = find_other_daemons(pids, 4) > 0 ? 1 : 0;
    printf("process_alive=%d\n", alive);
    return 0;
}

static int daemonize(void)
{
    pid_t pid = fork();
    if (pid < 0) return -1;
    if (pid > 0) _exit(0);
    if (setsid() < 0) return -1;
    pid = fork();
    if (pid < 0) return -1;
    if (pid > 0) _exit(0);
    (void)chdir("/");
    umask(022);
    int logfd = open(g_log_path, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0644);
    if (logfd < 0) return -1;
    (void)dup2(logfd, STDOUT_FILENO);
    (void)dup2(logfd, STDERR_FILENO);
    if (logfd > STDERR_FILENO) close(logfd);
    g_logfd = STDOUT_FILENO;
    int nullfd = open("/dev/null", O_RDONLY | O_CLOEXEC);
    if (nullfd >= 0) {
        (void)dup2(nullfd, STDIN_FILENO);
        if (nullfd > STDERR_FILENO) close(nullfd);
    }
    return 0;
}

static int bit_is_set(const uint8_t *bits, int bit)
{
    return (bits[bit / 8] >> (bit % 8)) & 1;
}

struct found_device {
    int fd;
    char path[PATH_LEN];
    char name[128];
    struct input_id id;
    struct input_absinfo abs_pressure;
};

static int find_pen_device(struct found_device *out)
{
    memset(out, 0, sizeof(*out));
    out->fd = -1;
    int fallback_fd = -1;
    char fallback_path[PATH_LEN] = "";
    char fallback_name[128] = "";
    for (int i = 0; i < 64; i++) {
        char path[128];
        snprintf(path, sizeof(path), "/dev/input/event%d", i);
        int fd = open(path, O_RDONLY | O_NONBLOCK | O_CLOEXEC);
        if (fd < 0) continue;
        char name[128] = "";
        if (ioctl(fd, EVIOCGNAME(sizeof(name) - 1), name) < 0) {
            close(fd);
            continue;
        }
        if (strcmp(name, "NVTCapacitivePenP81c") == 0) {
            if (fallback_fd >= 0) close(fallback_fd);
            out->fd = fd;
            snprintf(out->path, sizeof(out->path), "%s", path);
            snprintf(out->name, sizeof(out->name), "%s", name);
            break;
        }
        if (fallback_fd < 0 && strstr(name, "NVTCapacitivePen") != NULL) {
            struct input_absinfo ai;
            memset(&ai, 0, sizeof(ai));
            if (ioctl(fd, EVIOCGABS(ABS_PRESSURE), &ai) == 0 && ai.maximum >= 16383) {
                fallback_fd = fd;
                snprintf(fallback_path, sizeof(fallback_path), "%s", path);
                snprintf(fallback_name, sizeof(fallback_name), "%s", name);
                continue;
            }
        }
        close(fd);
    }
    if (out->fd < 0 && fallback_fd >= 0) {
        out->fd = fallback_fd;
        snprintf(out->path, sizeof(out->path), "%s", fallback_path);
        snprintf(out->name, sizeof(out->name), "%s", fallback_name);
    } else if (fallback_fd >= 0) {
        close(fallback_fd);
    }
    if (out->fd < 0) return -1;
    (void)ioctl(out->fd, EVIOCGID, &out->id);
    (void)ioctl(out->fd, EVIOCGABS(ABS_PRESSURE), &out->abs_pressure);
    return 0;
}

struct raw_state {
    int pressure;
    int distance;
    int x;
    int y;
    int tilt_x;
    int tilt_y;
    int brake;
};

struct runtime {
    int src_fd;
    int ufd;
    struct raw_state raw;
    struct raw_state confirm_buf[MAX_CONFIRM_BUF];
    int confirm_buf_len;
    enum filter_state state;
    int streak;
    int max_x;
    int max_y;
    bool has_brake;
    bool edge_bypass;
    bool raw_digi;
    bool virtual_digi;
    bool virtual_down;
};

static void update_raw_from_event(struct raw_state *s, const struct input_event *ev)
{
    if (ev->type != EV_ABS) return;
    switch (ev->code) {
        case ABS_PRESSURE: s->pressure = ev->value; break;
        case ABS_DISTANCE: s->distance = ev->value; break;
        case ABS_X: s->x = ev->value; break;
        case ABS_Y: s->y = ev->value; break;
        case ABS_TILT_X: s->tilt_x = ev->value; break;
        case ABS_TILT_Y: s->tilt_y = ev->value; break;
        case ABS_BRAKE: s->brake = ev->value; break;
        default: break;
    }
}

static int ufd_write_event(int ufd, uint16_t type, uint16_t code, int32_t value)
{
    struct input_event ev;
    memset(&ev, 0, sizeof(ev));
    ev.type = type;
    ev.code = code;
    ev.value = value;
    for (;;) {
        ssize_t n = write(ufd, &ev, sizeof(ev));
        if (n == (ssize_t)sizeof(ev)) return 0;
        if (n < 0 && errno == EINTR) continue;
        if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
            struct pollfd pfd = {.fd = ufd, .events = POLLOUT};
            (void)poll(&pfd, 1, 100);
            continue;
        }
        return -1;
    }
}

static int forward_event(int ufd, const struct input_event *ev)
{
    for (;;) {
        ssize_t n = write(ufd, ev, sizeof(*ev));
        if (n == (ssize_t)sizeof(*ev)) return 0;
        if (n < 0 && errno == EINTR) continue;
        if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
            struct pollfd pfd = {.fd = ufd, .events = POLLOUT};
            (void)poll(&pfd, 1, 100);
            continue;
        }
        return -1;
    }
}

static int forward_frame(int ufd, const struct input_event *frame, int count,
                         bool ensure_digi_down)
{
    if (count <= 0 && !ensure_digi_down) return 0;
    bool has_digi = false;
    for (int i = 0; i < count; i++) {
        if (frame[i].type == EV_KEY && frame[i].code == BTN_DIGI) {
            has_digi = true;
        }
    }
    if (ensure_digi_down && !has_digi) {
        if (ufd_write_event(ufd, EV_KEY, BTN_DIGI, 1) != 0) return -1;
    }
    for (int i = 0; i < count; i++) {
        if (forward_event(ufd, &frame[i]) != 0) return -1;
    }
    return ufd_write_event(ufd, EV_SYN, SYN_REPORT, 0);
}

static int emit_synthetic_release(int ufd, bool has_brake)
{
    int r = 0;
    r |= ufd_write_event(ufd, EV_KEY, BTN_TOUCH, 0);
    r |= ufd_write_event(ufd, EV_ABS, ABS_PRESSURE, 0);
    r |= ufd_write_event(ufd, EV_ABS, ABS_X, 0);
    r |= ufd_write_event(ufd, EV_ABS, ABS_Y, 0);
    r |= ufd_write_event(ufd, EV_ABS, ABS_TILT_X, 0);
    r |= ufd_write_event(ufd, EV_ABS, ABS_TILT_Y, 0);
    if (has_brake) r |= ufd_write_event(ufd, EV_ABS, ABS_BRAKE, 0);
    r |= ufd_write_event(ufd, EV_ABS, ABS_DISTANCE, 0);
    r |= ufd_write_event(ufd, EV_KEY, BTN_DIGI, 0);
    r |= ufd_write_event(ufd, EV_SYN, SYN_REPORT, 0);
    g_cnt.synthetic_events++;
    return r == 0 ? 0 : -1;
}

static int write_passthrough_keys(int ufd, const struct input_event *frame, int count)
{
    if (!frame || count <= 0) return 0;
    for (int i = 0; i < count; i++) {
        if (frame[i].type == EV_KEY &&
            frame[i].code != BTN_TOUCH &&
            frame[i].code != BTN_DIGI) {
            if (ufd_write_event(ufd, EV_KEY, frame[i].code, frame[i].value) != 0) return -1;
        }
    }
    return 0;
}

static int emit_synthetic_hover_release(int ufd, const struct raw_state *s, bool has_brake,
                                        const struct input_event *frame, int count)
{
    int r = 0;
    r |= ufd_write_event(ufd, EV_KEY, BTN_DIGI, 1);
    r |= ufd_write_event(ufd, EV_KEY, BTN_TOUCH, 0);
    r |= write_passthrough_keys(ufd, frame, count);
    r |= ufd_write_event(ufd, EV_ABS, ABS_PRESSURE, 0);
    r |= ufd_write_event(ufd, EV_ABS, ABS_X, s->x);
    r |= ufd_write_event(ufd, EV_ABS, ABS_Y, s->y);
    r |= ufd_write_event(ufd, EV_ABS, ABS_TILT_X, s->tilt_x);
    r |= ufd_write_event(ufd, EV_ABS, ABS_TILT_Y, s->tilt_y);
    if (has_brake) r |= ufd_write_event(ufd, EV_ABS, ABS_BRAKE, s->brake);
    r |= ufd_write_event(ufd, EV_ABS, ABS_DISTANCE, 1);
    r |= ufd_write_event(ufd, EV_SYN, SYN_REPORT, 0);
    g_cnt.synthetic_events++;
    return r == 0 ? 0 : -1;
}

static int emit_synthetic_hover_move(int ufd, const struct raw_state *s, bool has_brake,
                                     const struct input_event *frame, int count)
{
    int r = 0;
    r |= ufd_write_event(ufd, EV_KEY, BTN_DIGI, 1);
    r |= write_passthrough_keys(ufd, frame, count);
    r |= ufd_write_event(ufd, EV_ABS, ABS_X, s->x);
    r |= ufd_write_event(ufd, EV_ABS, ABS_Y, s->y);
    r |= ufd_write_event(ufd, EV_ABS, ABS_TILT_X, s->tilt_x);
    r |= ufd_write_event(ufd, EV_ABS, ABS_TILT_Y, s->tilt_y);
    if (has_brake) r |= ufd_write_event(ufd, EV_ABS, ABS_BRAKE, s->brake);
    r |= ufd_write_event(ufd, EV_ABS, ABS_DISTANCE, 1);
    r |= ufd_write_event(ufd, EV_ABS, ABS_PRESSURE, 0);
    r |= ufd_write_event(ufd, EV_SYN, SYN_REPORT, 0);
    return r == 0 ? 0 : -1;
}

static int emit_synthetic_down(int ufd, const struct raw_state *s, bool has_brake,
                               const struct input_event *frame, int count)
{
    int r = 0;
    r |= ufd_write_event(ufd, EV_KEY, BTN_DIGI, 1);
    r |= ufd_write_event(ufd, EV_KEY, BTN_TOUCH, 1);
    r |= write_passthrough_keys(ufd, frame, count);
    r |= ufd_write_event(ufd, EV_ABS, ABS_X, s->x);
    r |= ufd_write_event(ufd, EV_ABS, ABS_Y, s->y);
    r |= ufd_write_event(ufd, EV_ABS, ABS_PRESSURE, s->pressure);
    r |= ufd_write_event(ufd, EV_ABS, ABS_TILT_X, s->tilt_x);
    r |= ufd_write_event(ufd, EV_ABS, ABS_TILT_Y, s->tilt_y);
    if (has_brake) r |= ufd_write_event(ufd, EV_ABS, ABS_BRAKE, s->brake);
    r |= ufd_write_event(ufd, EV_ABS, ABS_DISTANCE, s->distance);
    r |= ufd_write_event(ufd, EV_SYN, SYN_REPORT, 0);
    g_cnt.synthetic_events++;
    return r == 0 ? 0 : -1;
}

static int emit_synthetic_move(int ufd, const struct raw_state *s, bool has_brake,
                               const struct input_event *frame, int count)
{
    int r = 0;
    r |= write_passthrough_keys(ufd, frame, count);
    r |= ufd_write_event(ufd, EV_ABS, ABS_X, s->x);
    r |= ufd_write_event(ufd, EV_ABS, ABS_Y, s->y);
    r |= ufd_write_event(ufd, EV_ABS, ABS_PRESSURE, s->pressure);
    r |= ufd_write_event(ufd, EV_ABS, ABS_TILT_X, s->tilt_x);
    r |= ufd_write_event(ufd, EV_ABS, ABS_TILT_Y, s->tilt_y);
    if (has_brake) r |= ufd_write_event(ufd, EV_ABS, ABS_BRAKE, s->brake);
    r |= ufd_write_event(ufd, EV_ABS, ABS_DISTANCE, s->distance);
    r |= ufd_write_event(ufd, EV_SYN, SYN_REPORT, 0);
    return r == 0 ? 0 : -1;
}

static int process_frame(struct runtime *rt, const struct input_event *frame, int count)
{
    int touch_change = -1;
    int digi_change = -1;
    for (int i = 0; i < count; i++) {
        const struct input_event *ev = &frame[i];
        update_raw_from_event(&rt->raw, ev);
        if (ev->type == EV_KEY && ev->code == BTN_TOUCH) {
            if (ev->value == 1) touch_change = 1;
            else if (ev->value == 0) touch_change = 0;
        } else if (ev->type == EV_KEY && ev->code == BTN_DIGI) {
            if (ev->value == 1) {
                digi_change = 1;
                rt->raw_digi = true;
            } else if (ev->value == 0) {
                digi_change = 0;
                rt->raw_digi = false;
            }
        }
    }
    int rc = 0;
    switch (rt->state) {
        case ST_IDLE:
            if (touch_change == 1) {
                g_cnt.raw_down++;
                rt->edge_bypass = (rt->raw.x <= EDGE_GUARD_X ||
                                   (rt->max_x > 0 && rt->raw.x >= rt->max_x - EDGE_GUARD_X) ||
                                   rt->raw.y <= EDGE_GUARD_Y ||
                                   (rt->max_y > 0 && rt->raw.y >= rt->max_y - EDGE_GUARD_Y));
                if (rt->edge_bypass) g_cnt.edge_bypasses++;
                if (!rt->edge_bypass && rt->raw.distance == 1 &&
                    rt->raw.pressure <= g_opt.enter_max) {
                    // Hover-entry phantom touch: keep reporting hover only
                    // until real contact (distance=0 and pressure > enter_max).
                    rc = emit_synthetic_hover_move(rt->ufd, &rt->raw, rt->has_brake, frame, count);
                    rt->virtual_digi = true;
                    rt->virtual_down = false;
                    rt->state = ST_ENTRY_WAIT;
                    g_cnt.frames_dropped++;
                } else {
                    rc = forward_frame(rt->ufd, frame, count, !rt->virtual_digi);
                    rt->virtual_digi = true;
                    rt->virtual_down = true;
                    g_cnt.frames_forwarded++;
                    rt->state = (rt->raw.distance == 0) ? ST_ARMED : ST_UNARMED;
                }
            } else {
                // Forward genuine hover frames (including BTN_DIGI DOWN/UP)
                // so Android keeps recognizing the virtual device as STYLUS
                // and hover cursor works natively on OS4.0.7.0+.
                bool need_digi = rt->raw_digi && !rt->virtual_digi && digi_change != 0;
                rc = forward_frame(rt->ufd, frame, count, need_digi);
                if (digi_change == 1 || need_digi) rt->virtual_digi = true;
                else if (digi_change == 0) rt->virtual_digi = false;
                g_cnt.frames_forwarded++;
            }
            break;
        case ST_ENTRY_WAIT:
            if (touch_change == 0) {
                g_cnt.raw_up++;
                g_cnt.releases++;
                g_cnt.frames_dropped++;
                if (!rt->raw_digi) {
                    rc = emit_synthetic_release(rt->ufd, rt->has_brake);
                    rt->virtual_digi = false;
                } else {
                    rc = emit_synthetic_hover_move(rt->ufd, &rt->raw, rt->has_brake, frame, count);
                    rt->virtual_digi = true;
                }
                rt->virtual_down = false;
                rt->state = ST_IDLE;
            } else if (rt->raw.distance == 0 && rt->raw.pressure > g_opt.enter_max) {
                rc = emit_synthetic_down(rt->ufd, &rt->raw, rt->has_brake, frame, count);
                rt->virtual_digi = true;
                rt->virtual_down = true;
                g_cnt.frames_forwarded++;
                rt->state = ST_ARMED;
            } else {
                rc = emit_synthetic_hover_move(rt->ufd, &rt->raw, rt->has_brake, frame, count);
                rt->virtual_digi = true;
                g_cnt.frames_dropped++;
            }
            break;
        case ST_UNARMED:
            rc = forward_frame(rt->ufd, frame, count,
                               !rt->virtual_digi && touch_change != 0);
            if (digi_change == 0) rt->virtual_digi = false;
            else if (digi_change == 1 || touch_change != 0) rt->virtual_digi = true;
            g_cnt.frames_forwarded++;
            if (touch_change == 0) {
                g_cnt.raw_up++;
                rt->state = ST_IDLE;
                rt->virtual_down = false;
            } else if (rt->raw.distance == 0) {
                rt->state = ST_ARMED;
            }
            break;
        case ST_ARMED:
            if (touch_change == 0) {
                g_cnt.raw_up++;
                rc = forward_frame(rt->ufd, frame, count, false);
                if (digi_change == 0) rt->virtual_digi = false;
                g_cnt.frames_forwarded++;
                rt->state = ST_IDLE;
                rt->virtual_down = false;
            } else if (!rt->edge_bypass && rt->raw.distance == 1 &&
                       rt->raw.pressure <= g_opt.enter_max) {
                // The transmitter still accepts coordinates at the 1 mm hover
                // threshold and reports pressure=1. End the contact cleanly
                // into hover while preserving BTN_DIGI.
                rc = emit_synthetic_hover_release(rt->ufd, &rt->raw, rt->has_brake, frame, count);
                g_cnt.releases++;
                g_cnt.frames_dropped++;
                rt->state = ST_GHOST_LOCK;
                rt->streak = 0;
                rt->confirm_buf_len = 0;
                rt->virtual_down = false;
                rt->virtual_digi = true;
            } else {
                rc = forward_frame(rt->ufd, frame, count, !rt->virtual_digi);
                rt->virtual_digi = true;
                g_cnt.frames_forwarded++;
            }
            break;
        case ST_GHOST_LOCK:
            if (touch_change == 0) {
                g_cnt.raw_up++;
                g_cnt.frames_dropped++;
                if (!rt->raw_digi) {
                    rc = emit_synthetic_release(rt->ufd, rt->has_brake);
                    rt->virtual_digi = false;
                } else {
                    rc = emit_synthetic_hover_move(rt->ufd, &rt->raw, rt->has_brake, frame, count);
                    rt->virtual_digi = true;
                }
                rt->state = ST_IDLE;
                rt->streak = 0;
                rt->confirm_buf_len = 0;
                rt->virtual_down = false;
            } else if (rt->raw.distance == 0 && rt->raw.pressure >= g_opt.rearm_pressure) {
                rt->streak++;
                if (rt->streak >= g_opt.confirm_frames) {
                    if (rt->confirm_buf_len > 0) {
                        // Replay buffered head frames so confirm>=2 never clips stroke start.
                        rc = emit_synthetic_down(rt->ufd, &rt->confirm_buf[0],
                                                 rt->has_brake, NULL, 0);
                        for (int k = 1; k < rt->confirm_buf_len && rc == 0; k++) {
                            rc = emit_synthetic_move(rt->ufd, &rt->confirm_buf[k],
                                                     rt->has_brake, NULL, 0);
                        }
                        if (rc == 0) {
                            rc = emit_synthetic_move(rt->ufd, &rt->raw,
                                                     rt->has_brake, frame, count);
                        }
                    } else {
                        rc = emit_synthetic_down(rt->ufd, &rt->raw, rt->has_brake, frame, count);
                    }
                    g_cnt.rearms++;
                    g_cnt.frames_forwarded++;
                    rt->state = ST_ARMED;
                    rt->streak = 0;
                    rt->confirm_buf_len = 0;
                    rt->virtual_down = true;
                    rt->virtual_digi = true;
                } else {
                    if (rt->confirm_buf_len < MAX_CONFIRM_BUF) {
                        rt->confirm_buf[rt->confirm_buf_len++] = rt->raw;
                    }
                    rc = emit_synthetic_hover_move(rt->ufd, &rt->raw, rt->has_brake, frame, count);
                    rt->virtual_digi = true;
                    g_cnt.frames_dropped++;
                }
            } else {
                rt->streak = 0;
                rt->confirm_buf_len = 0;
                rc = emit_synthetic_hover_move(rt->ufd, &rt->raw, rt->has_brake, frame, count);
                rt->virtual_digi = true;
                g_cnt.frames_dropped++;
            }
            break;
    }
    return rc;
}

static int setup_devices(struct runtime *rt, struct found_device *dev)
{
    memset(rt, 0, sizeof(*rt));
    rt->src_fd = -1;
    rt->ufd = -1;
    rt->state = ST_IDLE;
    if (find_pen_device(dev) != 0) {
        set_error("pen input node not found");
        return -1;
    }
    snprintf(g_source_path, sizeof(g_source_path), "%s", dev->path);
    snprintf(g_source_name, sizeof(g_source_name), "%s", dev->name);

    uint8_t evbits[(EV_MAX + 8) / 8];
    uint8_t keybits[(KEY_MAX + 8) / 8];
    uint8_t absbits[(ABS_MAX + 8) / 8];
    uint8_t propbits[(INPUT_PROP_MAX + 8) / 8];
    memset(evbits, 0, sizeof(evbits));
    memset(keybits, 0, sizeof(keybits));
    memset(absbits, 0, sizeof(absbits));
    memset(propbits, 0, sizeof(propbits));
    if (ioctl(dev->fd, EVIOCGBIT(0, sizeof(evbits)), evbits) < 0 ||
        ioctl(dev->fd, EVIOCGBIT(EV_KEY, sizeof(keybits)), keybits) < 0 ||
        ioctl(dev->fd, EVIOCGBIT(EV_ABS, sizeof(absbits)), absbits) < 0) {
        set_error("EVIOCGBIT failed: %s", strerror(errno));
        close(dev->fd);
        return -1;
    }
    (void)ioctl(dev->fd, EVIOCGPROP(sizeof(propbits)), propbits);

    rt->ufd = open("/dev/uinput", O_WRONLY | O_NONBLOCK | O_CLOEXEC);
    if (rt->ufd < 0) {
        set_error("open /dev/uinput failed: %s", strerror(errno));
        close(dev->fd);
        return -1;
    }
    if (ioctl(rt->ufd, UI_SET_EVBIT, EV_KEY) < 0 ||
        ioctl(rt->ufd, UI_SET_EVBIT, EV_ABS) < 0) {
        set_error("UI_SET_EVBIT failed: %s", strerror(errno));
        goto fail;
    }
    for (int code = 0; code <= KEY_MAX; code++) {
        if (bit_is_set(keybits, code)) (void)ioctl(rt->ufd, UI_SET_KEYBIT, code);
    }
    struct input_absinfo absinfos[ABS_CNT];
    memset(absinfos, 0, sizeof(absinfos));
    for (int axis = 0; axis <= ABS_MAX; axis++) {
        if (!bit_is_set(absbits, axis)) continue;
        struct input_absinfo ai;
        memset(&ai, 0, sizeof(ai));
        if (ioctl(dev->fd, EVIOCGABS(axis), &ai) == 0) {
            absinfos[axis] = ai;
            // Legacy ABSBIT as well as the modern per-axis setup below.
            (void)ioctl(rt->ufd, UI_SET_ABSBIT, axis);
        }
    }
    for (int prop = 0; prop <= INPUT_PROP_MAX; prop++) {
        if (bit_is_set(propbits, prop)) (void)ioctl(rt->ufd, UI_SET_PROPBIT, prop);
    }

    char phys[128] = "";
    if (ioctl(dev->fd, EVIOCGPHYS(sizeof(phys) - 1), phys) > 0 && phys[0] != '\0') {
        (void)ioctl(rt->ufd, UI_SET_PHYS, phys);
    }

    struct uinput_setup usetup;
    memset(&usetup, 0, sizeof(usetup));
    usetup.id = dev->id;
    snprintf(usetup.name, sizeof(usetup.name), "%s", dev->name);
    if (ioctl(rt->ufd, UI_DEV_SETUP, &usetup) < 0) {
        set_error("UI_DEV_SETUP failed: %s", strerror(errno));
        goto fail;
    }
    for (int axis = 0; axis <= ABS_MAX; axis++) {
        if (!bit_is_set(absbits, axis)) continue;
        struct uinput_abs_setup setup;
        memset(&setup, 0, sizeof(setup));
        setup.code = (uint16_t)axis;
        setup.absinfo = absinfos[axis];
        setup.absinfo.value = 0;
        (void)ioctl(rt->ufd, UI_ABS_SETUP, &setup);
    }

    // Grab the real node first so Android cannot see a duplicate during the
    // short window while the virtual node is being registered.
    if (ioctl(dev->fd, EVIOCGRAB, 1) < 0) {
        set_error("EVIOCGRAB failed: %s", strerror(errno));
        goto fail;
    }
    if (ioctl(rt->ufd, UI_DEV_CREATE) < 0) {
        set_error("UI_DEV_CREATE failed: %s", strerror(errno));
        (void)ioctl(dev->fd, EVIOCGRAB, 0);
        goto fail;
    }
    rt->src_fd = dev->fd;
    dev->fd = -1;
    rt->has_brake = bit_is_set(absbits, ABS_BRAKE) != 0;
    rt->raw.pressure = dev->abs_pressure.value;
    // Initial values of the remaining axes are read below through the same
    // EVIOCGABS interface. They are only relevant if a re-arm occurs.
    int axes[] = {ABS_X, ABS_Y, ABS_TILT_X, ABS_TILT_Y, ABS_DISTANCE};
    int *fields[] = {&rt->raw.x, &rt->raw.y, &rt->raw.tilt_x, &rt->raw.tilt_y, &rt->raw.distance};
    for (int i = 0; i < 5; i++) {
        struct input_absinfo ai;
        memset(&ai, 0, sizeof(ai));
        if (ioctl(rt->src_fd, EVIOCGABS(axes[i]), &ai) == 0) *fields[i] = ai.value;
    }
    if (rt->has_brake) {
        struct input_absinfo bi;
        memset(&bi, 0, sizeof(bi));
        if (ioctl(rt->src_fd, EVIOCGABS(ABS_BRAKE), &bi) == 0) rt->raw.brake = bi.value;
    }
    struct input_absinfo xinfo;
    memset(&xinfo, 0, sizeof(xinfo));
    if (ioctl(rt->src_fd, EVIOCGABS(ABS_X), &xinfo) == 0) rt->max_x = xinfo.maximum;
    struct input_absinfo yinfo;
    memset(&yinfo, 0, sizeof(yinfo));
    if (ioctl(rt->src_fd, EVIOCGABS(ABS_Y), &yinfo) == 0) rt->max_y = yinfo.maximum;
    uint8_t keystate[(KEY_MAX + 8) / 8];
    memset(keystate, 0, sizeof(keystate));
    if (ioctl(rt->src_fd, EVIOCGKEY(sizeof(keystate)), keystate) >= 0) {
        rt->raw_digi = bit_is_set(keystate, BTN_DIGI) != 0;
    }
    rt->edge_bypass = false;
    usleep(350000);
    return 0;

fail:
    if (rt->ufd >= 0) close(rt->ufd);
    rt->ufd = -1;
    if (dev->fd >= 0) close(dev->fd);
    dev->fd = -1;
    return -1;
}

static void cleanup_devices(struct runtime *rt, struct found_device *dev)
{
    (void)dev;
    // Never remove a virtual pen while the framework still thinks the tip is
    // down. A phantom active stylus is seen by some SystemUI builds as
    // "stylus in use" and temporarily suppresses finger navigation gestures.
    // Finish an in-flight contact explicitly and give InputReader time to
    // process the UP before removing the uinput device.
    if (rt->ufd >= 0) {
        // Always send an explicit neutral/up frame, even if our state machine
        // thinks the virtual pen is already up. This also clears a framework
        // "stylus still active" flag on ROMs that otherwise keep suppressing
        // finger edge gestures after an input device disappears.
        (void)emit_synthetic_release(rt->ufd, rt->has_brake);
        rt->virtual_down = false;
        usleep(150000);
    }
    if (rt->src_fd >= 0) {
        (void)ioctl(rt->src_fd, EVIOCGRAB, 0);
        close(rt->src_fd);
        rt->src_fd = -1;
    }
    usleep(80000);
    if (rt->ufd >= 0) {
        (void)ioctl(rt->ufd, UI_DEV_DESTROY);
        close(rt->ufd);
        rt->ufd = -1;
    }
}

static void resync_after_dropped(struct runtime *rt)
{
    int axes[] = {ABS_X, ABS_Y, ABS_PRESSURE, ABS_TILT_X, ABS_TILT_Y, ABS_DISTANCE};
    int *fields[] = {&rt->raw.x, &rt->raw.y, &rt->raw.pressure,
                     &rt->raw.tilt_x, &rt->raw.tilt_y, &rt->raw.distance};
    for (int i = 0; i < 6; i++) {
        struct input_absinfo ai;
        memset(&ai, 0, sizeof(ai));
        if (ioctl(rt->src_fd, EVIOCGABS(axes[i]), &ai) == 0) *fields[i] = ai.value;
    }
    if (rt->has_brake) {
        struct input_absinfo bi;
        memset(&bi, 0, sizeof(bi));
        if (ioctl(rt->src_fd, EVIOCGABS(ABS_BRAKE), &bi) == 0) rt->raw.brake = bi.value;
    }
    bool real_touch = false;
    uint8_t keystate[(KEY_MAX + 8) / 8];
    memset(keystate, 0, sizeof(keystate));
    if (ioctl(rt->src_fd, EVIOCGKEY(sizeof(keystate)), keystate) >= 0) {
        rt->raw_digi = bit_is_set(keystate, BTN_DIGI) != 0;
        real_touch = bit_is_set(keystate, BTN_TOUCH) != 0;
    }
    if (!real_touch) {
        if (rt->virtual_down || (rt->virtual_digi && !rt->raw_digi)) {
            if (rt->raw_digi) {
                (void)emit_synthetic_hover_release(rt->ufd, &rt->raw, rt->has_brake, NULL, 0);
                rt->virtual_digi = true;
            } else {
                (void)emit_synthetic_release(rt->ufd, rt->has_brake);
                rt->virtual_digi = false;
            }
        }
        rt->virtual_down = false;
        rt->state = ST_IDLE;
        rt->streak = 0;
        rt->confirm_buf_len = 0;
    }
    g_status_dirty = true;
}

static int run_loop(struct runtime *rt)
{
    struct input_event frame[MAX_FRAME];
    int frame_len = 0;
    long long last_status = now_ms();
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = on_signal;
    sigemptyset(&sa.sa_mask);
    (void)sigaction(SIGTERM, &sa, NULL);
    (void)sigaction(SIGINT, &sa, NULL);
    (void)sigaction(SIGHUP, &sa, NULL);

    while (!g_stop) {
        struct pollfd pfd = {.fd = rt->src_fd, .events = POLLIN};
        int pr = poll(&pfd, 1, 1000);
        if (pr < 0) {
            if (errno == EINTR) continue;
            set_error("poll failed: %s", strerror(errno));
            break;
        }
        if (pr == 0) {
            if (g_status_dirty) {
                long long t = now_ms();
                if (t - last_status >= 500) {
                    write_status();
                    last_status = t;
                }
            }
            continue;
        }
        if (pfd.revents & (POLLERR | POLLHUP | POLLNVAL)) {
            set_error("source poll error revents=%d", pfd.revents);
            break;
        }
        struct input_event batch[256];
        ssize_t n = read(rt->src_fd, batch, sizeof(batch));
        if (n < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) continue;
            set_error("source read failed: %s", strerror(errno));
            break;
        }
        if (n == 0) {
            set_error("source EOF");
            break;
        }
        int count = (int)(n / (ssize_t)sizeof(struct input_event));
        for (int i = 0; i < count && !g_stop; i++) {
            const struct input_event *ev = &batch[i];
            if (ev->type == EV_SYN && ev->code == SYN_DROPPED) {
                frame_len = 0;
                resync_after_dropped(rt);
                continue;
            }
            if (ev->type == EV_SYN && ev->code == SYN_REPORT) {
                g_cnt.frames_in++;
                g_status_dirty = true;
                if (process_frame(rt, frame, frame_len) != 0) {
                    set_error("write to uinput failed: %s", strerror(errno));
                    g_stop = 1;
                    break;
                }
                frame_len = 0;
            } else {
                if (frame_len < MAX_FRAME) {
                    frame[frame_len++] = *ev;
                } else {
                    // This never occurred in the measured stream (max frame
                    // was well below the limit), but never lose SYN ordering.
                    set_error("frame overflow");
                    g_stop = 1;
                    break;
                }
            }
        }
        // Avoid flash I/O (open/write/rename status.txt) while actively drawing.
        // Flush only once the pen has lifted back to idle (or on 1s poll timeout).
        if (g_status_dirty && rt->state == ST_IDLE && !rt->virtual_down) {
            long long t = now_ms();
            if (t - last_status >= 500) {
                write_status();
                last_status = t;
            }
        }
    }
    return 0;
}

static void usage(void)
{
    printf("stylusfixd --enter N --rearm N --confirm N [--run-dir DIR] [--daemon]\n"
           "stylusfixd --stop [--run-dir DIR]\n"
           "stylusfixd --status [--run-dir DIR]\n");
}

int main(int argc, char **argv)
{
    memset(&g_opt, 0, sizeof(g_opt));
    g_opt.enter_max = DEFAULT_ENTER;
    g_opt.rearm_pressure = DEFAULT_REARM;
    g_opt.confirm_frames = DEFAULT_CONFIRM;
    snprintf(g_opt.run_dir, sizeof(g_opt.run_dir), "/data/local/tmp/stylusfix");
    bool do_stop = false, do_status = false, do_help = false;
    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--stop") == 0) do_stop = true;
        else if (strcmp(argv[i], "--status") == 0) do_status = true;
        else if (strcmp(argv[i], "--daemon") == 0) g_opt.daemonize = true;
        else if (strcmp(argv[i], "--help") == 0 || strcmp(argv[i], "-h") == 0) do_help = true;
        else if (i + 1 < argc && strcmp(argv[i], "--enter") == 0) g_opt.enter_max = atoi(argv[++i]);
        else if (i + 1 < argc && strcmp(argv[i], "--rearm") == 0) g_opt.rearm_pressure = atoi(argv[++i]);
        else if (i + 1 < argc && strcmp(argv[i], "--confirm") == 0) g_opt.confirm_frames = atoi(argv[++i]);
        else if (i + 1 < argc && strcmp(argv[i], "--run-dir") == 0) {
            snprintf(g_opt.run_dir, sizeof(g_opt.run_dir), "%s", argv[++i]);
        } else {
            fprintf(stderr, "unknown or incomplete option: %s\n", argv[i]);
            return 2;
        }
    }
    if (do_help) {
        usage();
        return 0;
    }
    (void)mkdir(g_opt.run_dir, 0755);
    (void)chmod(g_opt.run_dir, 0755);
    snprintf(g_status_path, sizeof(g_status_path), "%s/status.txt", g_opt.run_dir);
    snprintf(g_pid_path, sizeof(g_pid_path), "%s/stylusfixd.pid", g_opt.run_dir);
    snprintf(g_log_path, sizeof(g_log_path), "%s/daemon.log", g_opt.run_dir);
    if (do_stop) return cmd_stop();
    if (do_status) return cmd_status();

    if (g_opt.enter_max < 1 || g_opt.enter_max > 8191 ||
        g_opt.rearm_pressure <= g_opt.enter_max || g_opt.rearm_pressure > 16383 ||
        g_opt.confirm_frames < 1 || g_opt.confirm_frames > 12) {
        fprintf(stderr, "invalid parameters: enter=%d rearm=%d confirm=%d\n",
                g_opt.enter_max, g_opt.rearm_pressure, g_opt.confirm_frames);
        return 2;
    }
    g_started_ms = now_ms();
    if (g_opt.daemonize) {
        int rc = daemonize();
        if (rc != 0) return 1;
    } else {
        g_logfd = STDERR_FILENO;
    }
    // Prioritize input forwarding ahead of normal background tasks for stable latency.
    (void)setpriority(PRIO_PROCESS, 0, -10);
    log_line("starting version=8 enter=%d rearm=%d confirm=%d pid=%d",
             g_opt.enter_max, g_opt.rearm_pressure, g_opt.confirm_frames, (int)getpid());

    struct found_device dev;
    memset(&dev, 0, sizeof(dev));
    dev.fd = -1;
    struct runtime rt;
    if (setup_devices(&rt, &dev) != 0) {
        log_line("setup failed: %s", g_last_error);
        // Never overwrite an already-running daemon's pidfile or status.txt.
        int existing[4];
        if (find_other_daemons(existing, 4) == 0) {
            snprintf(g_state_name, sizeof(g_state_name), "failed");
            write_status();
        }
        if (g_logfd > STDERR_FILENO) close(g_logfd);
        return 1;
    }
    write_pidfile();
    snprintf(g_state_name, sizeof(g_state_name), "running");
    g_last_error[0] = '\0';
    write_status();
    log_line("running source=%s name=%s", g_source_path, g_source_name);
    run_loop(&rt);
    log_line("stopping releases=%llu rearms=%llu",
             g_cnt.releases, g_cnt.rearms);
    cleanup_devices(&rt, &dev);
    snprintf(g_state_name, sizeof(g_state_name), "stopped");
    write_status();
    remove_own_pidfile();
    if (g_logfd > STDERR_FILENO) close(g_logfd);
    return 0;
}
