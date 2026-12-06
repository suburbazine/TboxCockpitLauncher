/*
 * stinger_touchfix - Transparent evdev/uinput filter for Kia Gen5 (CK19) CarPlay touch
 *
 * Grabs raw Carlinkit virtual touchscreen ("gaei", vendor 0x0088, product 0x0099)
 * via EVIOCGRAB and republishes a clean virtual "gaei" device via /dev/uinput
 * (phys="stinger_touchfix", version=1) with all key/axis capabilities mirrored.
 *
 * Eliminates the Kia Gen5 swapped-order post-release phantom down=1 bug (3-5 ms
 * after down=0) with 0 ms added latency on normal taps/drags and automatic fallback
 * to raw "gaei" if terminated.
 */

#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/input.h>
#include <linux/uinput.h>
#include <poll.h>
#include <signal.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/time.h>
#include <time.h>
#include <unistd.h>

#ifdef __ANDROID__
#include <android/log.h>
#define LOG_TAG "StingerTouchFix"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN,  LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#else
#define LOGI(...) do { fprintf(stderr, "[I] " __VA_ARGS__); fprintf(stderr, "\n"); } while (0)
#define LOGW(...) do { fprintf(stderr, "[W] " __VA_ARGS__); fprintf(stderr, "\n"); } while (0)
#define LOGE(...) do { fprintf(stderr, "[E] " __VA_ARGS__); fprintf(stderr, "\n"); } while (0)
#endif

#include "touch_filter.h"

#define CLONE_PHYS       "stinger_touchfix"
#define STATUS_FILE      "/data/local/tmp/stinger_touchfix.status"
#define BIT_LONG_BITS    (sizeof(unsigned long) * 8)
#define TEST_BIT(b, arr) (((arr)[(b) / BIT_LONG_BITS] >> ((b) % BIT_LONG_BITS)) & 1UL)
#define NLONGS(nbits)    (((nbits) + BIT_LONG_BITS - 1) / BIT_LONG_BITS)

static volatile sig_atomic_t g_running = 1;

static void handle_sig(int sig) {
    (void)sig;
    g_running = 0;
}

static int64_t monotonic_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000LL + (int64_t)(ts.tv_nsec / 1000000LL);
}

static void write_status(const tf_ctx_t *ctx, const char *src_path, const char *state_str) {
    FILE *fp = fopen(STATUS_FILE, "w");
    if (!fp) return;
    fprintf(fp,
            "pid=%d\nstate=%s\nsource=%s\nframes_in=%llu\nframes_out=%llu\n"
            "phantoms_dropped=%llu\nsuspects_promoted=%llu\n",
            (int)getpid(),
            state_str,
            src_path ? src_path : "none",
            (unsigned long long)ctx->frames_in,
            (unsigned long long)ctx->frames_out,
            (unsigned long long)ctx->phantoms_dropped,
            (unsigned long long)ctx->suspects_promoted);
    fclose(fp);
}

/* Locate raw Carlinkit "gaei" touchscreen, strictly skipping our own uinput clone */
static int find_and_open_gaei(char *out_path, size_t out_sz) {
    for (int i = 0; i < 32; i++) {
        char path[64];
        snprintf(path, sizeof(path), "/dev/input/event%d", i);
        int fd = open(path, O_RDONLY | O_NONBLOCK);
        if (fd < 0) continue;

        char name[128] = {0};
        char phys[128] = {0};
        struct input_id id;
        memset(&id, 0, sizeof(id));

        ioctl(fd, EVIOCGNAME(sizeof(name) - 1), name);
        ioctl(fd, EVIOCGPHYS(sizeof(phys) - 1), phys);
        ioctl(fd, EVIOCGID, &id);

        bool is_target = (strcmp(name, "gaei") == 0) &&
                         (strcmp(phys, CLONE_PHYS) != 0) &&
                         (id.vendor == 0x0088 && id.product == 0x0099 && id.version == 0x0000);
        if (is_target) {
            snprintf(out_path, out_sz, "%s", path);
            return fd;
        }
        close(fd);
    }
    return -1;
}

/* Create a virtual /dev/uinput device mirroring all capabilities of src_fd */
static int create_uinput_clone(int src_fd) {
    int ufd = open("/dev/uinput", O_WRONLY | O_NONBLOCK);
    if (ufd < 0) {
        ufd = open("/dev/input/uinput", O_WRONLY | O_NONBLOCK);
    }
    if (ufd < 0) {
        LOGE("open(/dev/uinput) failed: %s", strerror(errno));
        return -1;
    }

    unsigned long ev_bits[NLONGS(EV_MAX + 1)] = {0};
    unsigned long key_bits[NLONGS(KEY_MAX + 1)] = {0};
    unsigned long abs_bits[NLONGS(ABS_MAX + 1)] = {0};
    unsigned long rel_bits[NLONGS(REL_MAX + 1)] = {0};
    unsigned long msc_bits[NLONGS(MSC_MAX + 1)] = {0};
    unsigned long prop_bits[NLONGS(INPUT_PROP_MAX + 1)] = {0};

    ioctl(src_fd, EVIOCGBIT(0, sizeof(ev_bits)), ev_bits);
    ioctl(src_fd, EVIOCGBIT(EV_KEY, sizeof(key_bits)), key_bits);
    ioctl(src_fd, EVIOCGBIT(EV_ABS, sizeof(abs_bits)), abs_bits);
    ioctl(src_fd, EVIOCGBIT(EV_REL, sizeof(rel_bits)), rel_bits);
    ioctl(src_fd, EVIOCGBIT(EV_MSC, sizeof(msc_bits)), msc_bits);
    ioctl(src_fd, EVIOCGPROP(sizeof(prop_bits)), prop_bits);

    for (int ev = 0; ev <= EV_MAX; ev++) {
        if (ev == EV_SYN) continue;
        if (TEST_BIT(ev, ev_bits)) {
            ioctl(ufd, UI_SET_EVBIT, ev);
        }
    }
    if (TEST_BIT(EV_KEY, ev_bits)) {
        for (int k = 0; k <= KEY_MAX; k++) {
            if (TEST_BIT(k, key_bits)) ioctl(ufd, UI_SET_KEYBIT, k);
        }
    }
    if (TEST_BIT(EV_REL, ev_bits)) {
        for (int r = 0; r <= REL_MAX; r++) {
            if (TEST_BIT(r, rel_bits)) ioctl(ufd, UI_SET_RELBIT, r);
        }
    }
    if (TEST_BIT(EV_MSC, ev_bits)) {
        for (int m = 0; m <= MSC_MAX; m++) {
            if (TEST_BIT(m, msc_bits)) ioctl(ufd, UI_SET_MSCBIT, m);
        }
    }
    for (int p = 0; p <= INPUT_PROP_MAX; p++) {
        if (TEST_BIT(p, prop_bits)) ioctl(ufd, UI_SET_PROPBIT, p);
    }

    /* Tag phys so we never re-open our own clone */
    ioctl(ufd, UI_SET_PHYS, CLONE_PHYS);

    struct uinput_user_dev udev;
    memset(&udev, 0, sizeof(udev));
    snprintf(udev.name, UINPUT_MAX_NAME_SIZE, "stinger_touch");
    udev.id.bustype = 0x0000;
    udev.id.vendor  = 0x0088;
    udev.id.product = 0x0099;
    udev.id.version = 0x0001; /* Distinct from raw gaei (0x0000) */

    if (TEST_BIT(EV_ABS, ev_bits)) {
        for (int a = 0; a <= ABS_MAX; a++) {
            if (!TEST_BIT(a, abs_bits)) continue;
            ioctl(ufd, UI_SET_ABSBIT, a);
            struct input_absinfo ai;
            memset(&ai, 0, sizeof(ai));
            if (ioctl(src_fd, EVIOCGABS(a), &ai) == 0) {
                udev.absmin[a]  = ai.minimum;
                udev.absmax[a]  = ai.maximum;
                udev.absfuzz[a] = ai.fuzz;
                udev.absflat[a] = ai.flat;
            }
        }
    }

    if (write(ufd, &udev, sizeof(udev)) != (ssize_t)sizeof(udev)) {
        LOGE("write(uinput_user_dev) failed: %s", strerror(errno));
        close(ufd);
        return -1;
    }
    if (ioctl(ufd, UI_DEV_CREATE) < 0) {
        LOGE("ioctl(UI_DEV_CREATE) failed: %s", strerror(errno));
        close(ufd);
        return -1;
    }
    return ufd;
}

typedef struct {
    int        ufd;
    const char *src_path;
    tf_ctx_t   *tf;
} runtime_t;

static void emit_to_uinput(const tf_ev_t *evs, int count, int64_t now_ms, void *user) {
    (void)now_ms;
    runtime_t *rt = (runtime_t *)user;
    struct input_event out[TF_MAX_FRAME_EVENTS];
    struct timeval tv;
    gettimeofday(&tv, NULL);
    int n = count < TF_MAX_FRAME_EVENTS ? count : TF_MAX_FRAME_EVENTS;
    for (int i = 0; i < n; i++) {
        out[i].time  = tv;
        out[i].type  = evs[i].type;
        out[i].code  = evs[i].code;
        out[i].value = evs[i].value;
    }
    ssize_t want = (ssize_t)(sizeof(struct input_event) * (size_t)n);
    if (write(rt->ufd, out, (size_t)want) != want) {
        LOGW("uinput write short/err: %s", strerror(errno));
    }
}

static void log_phantom(const char *reason, int x, int y, int64_t dt_ms, void *user) {
    runtime_t *rt = (runtime_t *)user;
    LOGI("Suppressed phantom down=1 (%s) at (%d,%d) dt=%lldms total=%llu",
         reason, x, y, (long long)dt_ms, (unsigned long long)rt->tf->phantoms_dropped);
    write_status(rt->tf, rt->src_path, "running");
}

static void emit_clean_release(int ufd) {
    struct input_event evs[3];
    struct timeval tv;
    gettimeofday(&tv, NULL);
    memset(evs, 0, sizeof(evs));
    evs[0].time = tv; evs[0].type = EV_KEY; evs[0].code = BTN_TOUCH;     evs[0].value = 0;
    evs[1].time = tv; evs[1].type = EV_SYN; evs[1].code = SYN_MT_REPORT; evs[1].value = 0;
    evs[2].time = tv; evs[2].type = EV_SYN; evs[2].code = SYN_REPORT;    evs[2].value = 0;
    ssize_t r = write(ufd, evs, sizeof(evs));
    (void)r;
}

static void frame_reset(tf_frame_t *f) {
    memset(f, 0, sizeof(*f));
}

static void frame_append(tf_frame_t *f, const struct input_event *ev) {
    if (f->count < TF_MAX_FRAME_EVENTS) {
        f->evs[f->count].type  = ev->type;
        f->evs[f->count].code  = ev->code;
        f->evs[f->count].value = ev->value;
        f->count++;
    }
    if (ev->type == EV_KEY && ev->code == BTN_TOUCH) {
        f->has_touch = true;
        f->has_btn_touch = true;
        f->btn_touch_val = ev->value;
    } else if (ev->type == EV_ABS) {
        if (ev->code == ABS_MT_POSITION_X || ev->code == ABS_X) {
            f->has_touch = true;
            if (!f->has_x) { f->x = ev->value; f->has_x = true; }
        } else if (ev->code == ABS_MT_POSITION_Y || ev->code == ABS_Y) {
            f->has_touch = true;
            if (!f->has_y) { f->y = ev->value; f->has_y = true; }
        } else if (ev->code == ABS_MT_TRACKING_ID || ev->code == ABS_MT_TOUCH_MAJOR ||
                   ev->code == ABS_MT_WIDTH_MAJOR || ev->code == ABS_MT_SLOT) {
            f->has_touch = true;
        }
    } else if (ev->type == EV_SYN && ev->code == SYN_MT_REPORT) {
        f->has_touch = true;
        if (f->has_x || f->has_y) {
            f->mt_contacts++;
        }
    }
}

int main(void) {
    signal(SIGTERM, handle_sig);
    signal(SIGINT,  handle_sig);
    signal(SIGHUP,  SIG_IGN);
    signal(SIGPIPE, SIG_IGN);

    LOGI("stinger_touchfix starting (pid=%d, window=%dms, expire=%dms, tol=%dpx)",
         (int)getpid(), TF_PHANTOM_WINDOW_MS, TF_SUSPECT_EXPIRE_MS, TF_PHANTOM_TOL_PX);

    while (g_running) {
        char src_path[64] = {0};
        int src_fd = find_and_open_gaei(src_path, sizeof(src_path));
        if (src_fd < 0) {
            usleep(500000); /* Wait 500 ms for sdCarplaySvc to probe gaei */
            continue;
        }

        /* Brief settle so InputReader finishes its initial gaei registration on cold boot */
        usleep(300000);

        int ufd = create_uinput_clone(src_fd);
        if (ufd < 0) {
            close(src_fd);
            usleep(1000000);
            continue;
        }

        if (ioctl(src_fd, EVIOCGRAB, 1) < 0) {
            LOGE("EVIOCGRAB on %s failed: %s", src_path, strerror(errno));
            ioctl(ufd, UI_DEV_DESTROY);
            close(ufd);
            close(src_fd);
            usleep(1000000);
            continue;
        }

        LOGI("Grabbed raw %s (gaei) -> publishing clean uinput clone (%s)", src_path, CLONE_PHYS);

        tf_ctx_t tf;
        runtime_t rt = { .ufd = ufd, .src_path = src_path, .tf = &tf };
        tf_init(&tf, emit_to_uinput, log_phantom, &rt);
        write_status(&tf, src_path, "running");

        /* Ensure clean released state on startup */
        emit_clean_release(ufd);

        tf_frame_t cur;
        frame_reset(&cur);

        while (g_running) {
            int timeout_ms = tf_tick(&tf, monotonic_ms());
            struct pollfd pfd = { .fd = src_fd, .events = POLLIN };
            int pr = poll(&pfd, 1, timeout_ms);
            if (pr < 0) {
                if (errno == EINTR) continue;
                LOGW("poll error: %s", strerror(errno));
                break;
            }
            if (pr == 0) {
                /* Suspect timeout elapsed */
                tf_tick(&tf, monotonic_ms());
                continue;
            }
            if (pfd.revents & (POLLERR | POLLHUP | POLLNVAL)) {
                LOGW("Source %s disconnected (revents=0x%x)", src_path, pfd.revents);
                break;
            }

            struct input_event buf[64];
            ssize_t rd = read(src_fd, buf, sizeof(buf));
            if (rd < 0) {
                if (errno == EAGAIN || errno == EINTR) continue;
                LOGW("read(%s) error: %s", src_path, strerror(errno));
                break;
            }
            if (rd == 0) break;

            int nev = (int)(rd / (ssize_t)sizeof(struct input_event));
            int64_t now = monotonic_ms();
            for (int i = 0; i < nev; i++) {
                frame_append(&cur, &buf[i]);
                if (buf[i].type == EV_SYN && buf[i].code == SYN_REPORT) {
                    tf_process_frame(&tf, &cur, now);
                    frame_reset(&cur);
                }
            }
        }

        /* Clean shutdown / reconnect: release any active touch, ungrab raw gaei, destroy clone */
        if (tf.state == TF_ACTIVE) {
            emit_clean_release(ufd);
        }
        write_status(&tf, src_path, g_running ? "reconnecting" : "stopped");
        ioctl(src_fd, EVIOCGRAB, 0);
        ioctl(ufd, UI_DEV_DESTROY);
        close(ufd);
        close(src_fd);
        LOGI("Released %s cleanly (dropped=%llu, promoted=%llu)",
             src_path, (unsigned long long)tf.phantoms_dropped,
             (unsigned long long)tf.suspects_promoted);
    }

    LOGI("stinger_touchfix exited cleanly.");
    return 0;
}
