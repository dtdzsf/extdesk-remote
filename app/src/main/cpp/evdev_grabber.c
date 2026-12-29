/*
 * evdev_grabber.c — Lightweight native Linux input exclusive grab helper for ExtDesk Remote.
 *
 * Usage:
 *   libevdev_grabber.so --list
 *       Lists candidate mouse/keyboard /dev/input/event* nodes (Bluetooth, USB, etc.).
 *   libevdev_grabber.so --grab /dev/input/eventX [/dev/input/eventY ...]
 *       Exclusively grabs specified nodes via ioctl(EVIOCGRAB, 1) and streams normalized
 *       events on stdout. Automatically releases grab on EOF/HUP on stdin, SIGTERM/SIGINT,
 *       or emergency hotkey Ctrl+Alt+Esc.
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

#define MAX_GRAB_FDS 8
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

        if (has_rel) {
            ioctl(fd, EVIOCGBIT(EV_REL, sizeof(rel_bits)), rel_bits);
            if (BIT_TEST(REL_X, rel_bits) && BIT_TEST(REL_Y, rel_bits)) {
                is_mouse = true;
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
                             : is_mouse ? "MOUSE" : "KEYBOARD";
            // Sanitize pipe characters in device name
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

static int grab_devices(int count, char **paths) {
    if (count <= 0) {
        fprintf(stderr, "ERR: No device paths specified\n");
        return 1;
    }
    if (count > MAX_GRAB_FDS) count = MAX_GRAB_FDS;

    int fds[MAX_GRAB_FDS];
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
        fds[opened++] = fd;
        printf("GRABBED|%s\n", paths[i]);
    }

    if (opened == 0) {
        fprintf(stderr, "ERR: Failed to grab any input device\n");
        return 2;
    }

    fflush(stdout);

    struct pollfd pfds[MAX_GRAB_FDS + 1];
    pfds[0].fd = STDIN_FILENO;
    pfds[0].events = POLLIN | POLLHUP | POLLERR;

    for (int i = 0; i < opened; i++) {
        pfds[i + 1].fd = fds[i];
        pfds[i + 1].events = POLLIN;
    }

    bool ctrl_down = false;
    bool alt_down = false;
    int pending_dx = 0;
    int pending_dy = 0;

    while (g_running) {
        int ret = poll(pfds, (nfds_t)(opened + 1), 200);
        if (ret < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (ret == 0) continue;

        // Parent died or sent command on stdin -> cleanly exit and release grab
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

        for (int i = 0; i < opened; i++) {
            if (pfds[i + 1].revents & (POLLHUP | POLLERR)) {
                printf("DETACHED|%d\n", i);
                fflush(stdout);
                g_running = 0;
                break;
            }
            if (!(pfds[i + 1].revents & POLLIN)) continue;

            struct input_event ev;
            while (read(fds[i], &ev, sizeof(ev)) == (ssize_t)sizeof(ev)) {
                if (ev.type == EV_REL) {
                    if (ev.code == REL_X) {
                        pending_dx += ev.value;
                    } else if (ev.code == REL_Y) {
                        pending_dy += ev.value;
                    } else if (ev.code == REL_WHEEL) {
                        printf("W|%d|0\n", ev.value);
                    } else if (ev.code == REL_HWHEEL) {
                        printf("W|0|%d\n", ev.value);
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
                }
            }
            fflush(stdout);
        }
    }

    for (int i = 0; i < opened; i++) {
        ioctl(fds[i], EVIOCGRAB, 0);
        close(fds[i]);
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
