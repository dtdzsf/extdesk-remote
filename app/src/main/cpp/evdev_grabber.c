/*
 * evdev_grabber.c — Lightweight native Linux input exclusive grab helper for ExtDesk Remote.
 *
 * Features:
 *   - --list: Enumerates candidate mouse/keyboard /dev/input/event* nodes (Bluetooth, USB, etc.),
 *     automatically excluding phone touchscreens (ABS_MT_POSITION_X).
 *   - --grab <event_path> [...]: Exclusively grabs one or more nodes via ioctl(EVIOCGRAB, 1),
 *     supporting high-resolution scrolling (REL_WHEEL_HI_RES / REL_HWHEEL_HI_RES, e.g. Logitech
 *     MX Master 3S MagSpeed) without double-scrolling, partial detach resilience (one device
 *     disconnecting keeps remaining devices grabbed), stdin EOF/QUIT clean exit, and
 *     emergency hotkey Ctrl+Alt+Esc.
 */

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/input.h>
#include <poll.h>
#include <signal.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <unistd.h>

#ifndef REL_WHEEL_HI_RES
#define REL_WHEEL_HI_RES 0x0b
#endif
#ifndef REL_HWHEEL_HI_RES
#define REL_HWHEEL_HI_RES 0x0c
#endif

#define MAX_GRAB_FDS 8
#define WHEEL_DELTA 120
#define BIT_TEST(bit, array) ((array[(bit) / 8] >> ((bit) % 8)) & 1)

static volatile sig_atomic_t g_running = 1;

static void handle_signal(int sig) {
    (void)sig;
    g_running = 0;
}

static const char *bus_name(uint16_t bustype) {
    switch (bustype) {
        case BUS_BLUETOOTH: return "BLUETOOTH";
        case BUS_USB:       return "USB";
        case BUS_VIRTUAL:   return "VIRTUAL";
        case BUS_I2C:       return "I2C";
        default:            return "OTHER";
    }
}

static int list_devices(void) {
    DIR *dir = opendir("/dev/input");
    if (!dir) {
        fprintf(stderr, "ERR: opendir(/dev/input) failed: %s\n", strerror(errno));
        return 1;
    }

    struct dirent *ent;
    while ((ent = readdir(dir)) != NULL) {
        if (strncmp(ent->d_name, "event", 5) != 0) continue;

        char path[128];
        snprintf(path, sizeof(path), "/dev/input/%s", ent->d_name);

        int fd = open(path, O_RDONLY | O_NONBLOCK);
        if (fd < 0) continue;

        char name[128] = "Unknown";
        ioctl(fd, EVIOCGNAME(sizeof(name) - 1), name);

        struct input_id id;
        memset(&id, 0, sizeof(id));
        ioctl(fd, EVIOCGID, &id);

        uint8_t ev_bits[(EV_MAX + 7) / 8] = {0};
        uint8_t rel_bits[(REL_MAX + 7) / 8] = {0};
        uint8_t key_bits[(KEY_MAX + 7) / 8] = {0};
        uint8_t abs_bits[(ABS_MAX + 7) / 8] = {0};

        ioctl(fd, EVIOCGBIT(0, sizeof(ev_bits)), ev_bits);
        bool has_rel = BIT_TEST(EV_REL, ev_bits);
        bool has_key = BIT_TEST(EV_KEY, ev_bits);
        bool has_abs = BIT_TEST(EV_ABS, ev_bits);

        bool is_mouse = false;
        bool is_keyboard = false;
        bool is_touchscreen = false;
        bool has_hires_scroll = false;

        if (has_rel) {
            ioctl(fd, EVIOCGBIT(EV_REL, sizeof(rel_bits)), rel_bits);
            if (BIT_TEST(REL_X, rel_bits) && BIT_TEST(REL_Y, rel_bits)) {
                is_mouse = true;
            }
            if (BIT_TEST(REL_WHEEL_HI_RES, rel_bits) || BIT_TEST(REL_HWHEEL_HI_RES, rel_bits)) {
                has_hires_scroll = true;
            }
        }
        if (has_key) {
            ioctl(fd, EVIOCGBIT(EV_KEY, sizeof(key_bits)), key_bits);
            if (BIT_TEST(KEY_A, key_bits) && BIT_TEST(KEY_ENTER, key_bits)) {
                is_keyboard = true;
            }
            if (BIT_TEST(BTN_LEFT, key_bits)) {
                is_mouse = true;
            }
        }
        if (has_abs) {
            ioctl(fd, EVIOCGBIT(EV_ABS, sizeof(abs_bits)), abs_bits);
            if (BIT_TEST(ABS_MT_POSITION_X, abs_bits)) {
                is_touchscreen = true;
            }
        }

        // Skip internal phone touchscreen so user can never accidentally lock themselves out
        if ((is_mouse || is_keyboard) && !is_touchscreen) {
            const char *kind = (is_mouse && is_keyboard) ? "MOUSE+KB"
                             : is_mouse ? (has_hires_scroll ? "MOUSE(HiRes)" : "MOUSE")
                             : "KEYBOARD";
            for (char *p = name; *p; ++p) {
                if (*p == '|' || *p == '\n' || *p == '\r') *p = ' ';
            }
            printf("DEV|%s|%s|%s|%s|%04x:%04x\n",
                   path, name, bus_name(id.bustype), kind, id.vendor, id.product);
        }

        close(fd);
    }

    closedir(dir);
    fflush(stdout);
    return 0;
}

static int map_mouse_button(uint16_t code) {
    switch (code) {
        case BTN_LEFT:   return 1;
        case BTN_MIDDLE: return 2;
        case BTN_RIGHT:  return 3;
        case BTN_SIDE:   return 4;
        case BTN_EXTRA:  return 5;
        default:         return 0;
    }
}

typedef struct {
    int fd;
    char path[128];
    bool has_hires_v;
    bool has_hires_h;
} GrabbedDevice;

static int grab_devices(int count, char **paths) {
    if (count <= 0) {
        fprintf(stderr, "ERR: No device paths specified\n");
        return 1;
    }
    if (count > MAX_GRAB_FDS) count = MAX_GRAB_FDS;

    GrabbedDevice devs[MAX_GRAB_FDS];
    int opened = 0;

    for (int i = 0; i < count; i++) {
        int fd = open(paths[i], O_RDONLY | O_NONBLOCK);
        if (fd < 0) {
            fprintf(stderr, "ERR: open(%s) failed: %s\n", paths[i], strerror(errno));
            continue;
        }
        if (ioctl(fd, EVIOCGRAB, 1) < 0) {
            fprintf(stderr, "ERR: EVIOCGRAB(%s) failed: %s\n", paths[i], strerror(errno));
            close(fd);
            continue;
        }

        uint8_t rel_bits[(REL_MAX + 7) / 8] = {0};
        ioctl(fd, EVIOCGBIT(EV_REL, sizeof(rel_bits)), rel_bits);

        devs[opened].fd = fd;
        snprintf(devs[opened].path, sizeof(devs[opened].path), "%s", paths[i]);
        devs[opened].has_hires_v = BIT_TEST(REL_WHEEL_HI_RES, rel_bits);
        devs[opened].has_hires_h = BIT_TEST(REL_HWHEEL_HI_RES, rel_bits);

        printf("GRABBED|%s|hiresV=%d|hiresH=%d\n",
               devs[opened].path,
               devs[opened].has_hires_v ? 1 : 0,
               devs[opened].has_hires_h ? 1 : 0);
        opened++;
    }

    if (opened == 0) {
        fprintf(stderr, "ERR: Failed to grab any input device\n");
        return 2;
    }

    fflush(stdout);

    bool ctrl_down = false;
    bool alt_down = false;
    int pending_dx = 0;
    int pending_dy = 0;
    int pending_v_hires = 0;
    int pending_h_hires = 0;

    while (g_running && opened > 0) {
        struct pollfd pfds[MAX_GRAB_FDS + 1];
        pfds[0].fd = STDIN_FILENO;
        pfds[0].events = POLLIN | POLLHUP | POLLERR;

        for (int i = 0; i < opened; i++) {
            pfds[i + 1].fd = devs[i].fd;
            pfds[i + 1].events = POLLIN;
        }

        int ret = poll(pfds, (nfds_t)(opened + 1), 200);
        if (ret < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (ret == 0) continue;

        // Parent died or sent command on stdin -> cleanly exit and release all grabs
        if (pfds[0].revents & (POLLHUP | POLLERR)) {
            break;
        }
        if (pfds[0].revents & POLLIN) {
            char cmd[64];
            ssize_t n = read(STDIN_FILENO, cmd, sizeof(cmd) - 1);
            if (n <= 0) break;
            cmd[n] = '\0';
            if (strstr(cmd, "QUIT") != NULL) break;
        }

        int i = 0;
        while (i < opened) {
            if (pfds[i + 1].revents & (POLLHUP | POLLERR)) {
                // One device detached (e.g., mouse switched back to 2.4G) — release only that FD
                // and keep any remaining devices grabbed!
                printf("DETACHED|%s\n", devs[i].path);
                fflush(stdout);
                ioctl(devs[i].fd, EVIOCGRAB, 0);
                close(devs[i].fd);
                for (int j = i; j < opened - 1; j++) {
                    devs[j] = devs[j + 1];
                    pfds[j + 1] = pfds[j + 2];
                }
                opened--;
                continue;
            }

            if (pfds[i + 1].revents & POLLIN) {
                struct input_event ev;
                while (read(devs[i].fd, &ev, sizeof(ev)) == (ssize_t)sizeof(ev)) {
                    if (ev.type == EV_REL) {
                        if (ev.code == REL_X) {
                            pending_dx += ev.value;
                        } else if (ev.code == REL_Y) {
                            pending_dy += ev.value;
                        } else if (ev.code == REL_WHEEL_HI_RES) {
                            pending_v_hires += ev.value;
                        } else if (ev.code == REL_HWHEEL_HI_RES) {
                            pending_h_hires += ev.value;
                        } else if (ev.code == REL_WHEEL && !devs[i].has_hires_v) {
                            pending_v_hires += ev.value * WHEEL_DELTA;
                        } else if (ev.code == REL_HWHEEL && !devs[i].has_hires_h) {
                            pending_h_hires += ev.value * WHEEL_DELTA;
                        }
                    } else if (ev.type == EV_KEY) {
                        if (ev.value == 2) continue; // ignore autorepeat
                        bool pressed = (ev.value == 1);

                        if (ev.code == KEY_LEFTCTRL || ev.code == KEY_RIGHTCTRL) ctrl_down = pressed;
                        if (ev.code == KEY_LEFTALT || ev.code == KEY_RIGHTALT) alt_down = pressed;

                        // Emergency ungrab hotkey: Ctrl + Alt + Esc
                        if (pressed && ev.code == KEY_ESC && ctrl_down && alt_down) {
                            printf("HOTKEY_UNGRAB\n");
                            fflush(stdout);
                            g_running = 0;
                            break;
                        }

                        int btn = map_mouse_button(ev.code);
                        if (btn != 0) {
                            printf("B|%d|%d\n", btn, pressed ? 1 : 0);
                        } else {
                            printf("K|%u|%d\n", ev.code, pressed ? 1 : 0);
                        }
                    } else if (ev.type == EV_SYN && ev.code == SYN_REPORT) {
                        if (pending_dx != 0 || pending_dy != 0) {
                            printf("M|%d|%d\n", pending_dx, pending_dy);
                            pending_dx = 0;
                            pending_dy = 0;
                        }
                        if (pending_v_hires != 0 || pending_h_hires != 0) {
                            printf("WH|%d|%d\n", pending_v_hires, pending_h_hires);
                            pending_v_hires = 0;
                            pending_h_hires = 0;
                        }
                    }
                }
                fflush(stdout);
            }
            i++;
        }
    }

    for (int i = 0; i < opened; i++) {
        ioctl(devs[i].fd, EVIOCGRAB, 0);
        close(devs[i].fd);
    }
    printf("RELEASED\n");
    fflush(stdout);
    return 0;
}

int main(int argc, char **argv) {
    setvbuf(stdout, NULL, _IOLBF, 0);
    signal(SIGTERM, handle_signal);
    signal(SIGINT, handle_signal);
    signal(SIGPIPE, handle_signal);

    if (argc >= 2 && strcmp(argv[1], "--list") == 0) {
        return list_devices();
    }
    if (argc >= 3 && strcmp(argv[1], "--grab") == 0) {
        return grab_devices(argc - 2, argv + 2);
    }

    fprintf(stderr, "Usage: %s --list | --grab <event_path> [...]\n", argv[0]);
    return 1;
}
