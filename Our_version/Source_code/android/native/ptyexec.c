/*
 * ptyexec — give the VNC Guard shell a real controlling terminal.
 *
 * Android apps cannot call openpty() from Java, and a plain pipe is not a
 * terminal: programs that ask questions (input(), read, y/n prompts), job
 * control (Ctrl+Z / bg) and line editing all need a tty.  This tiny static
 * helper allocates a PTY with forkpty(), runs `sh -i` on the slave and relays
 * bytes between its own stdin/stdout (pipes owned by the agent) and the PTY
 * master.  The kernel line discipline then provides echo, canonical input,
 * signals (^C, ^Z) and job control for free.
 *
 * The agent writes the shell's pid to --pidfile so it can signal the
 * foreground process group.  --rows/--cols set the initial window size.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pty.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/prctl.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

static volatile sig_atomic_t g_child = 0;
static volatile sig_atomic_t g_stop = 0;

static void on_signal(int sig) {
    (void)sig;
    g_stop = 1;
    if (g_child > 0) kill(-(pid_t)g_child, SIGHUP);
}

static int write_all(int fd, const char *p, size_t n) {
    while (n > 0) {
        ssize_t w = write(fd, p, n);
        if (w > 0) {
            p += w;
            n -= (size_t)w;
            continue;
        }
        if (w < 0 && errno == EINTR) continue;
        if (w < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
            struct pollfd pfd;
            pfd.fd = fd;
            pfd.events = POLLOUT;
            pfd.revents = 0;
            if (poll(&pfd, 1, 200) < 0 && errno != EINTR) return -1;
            continue;
        }
        return -1;
    }
    return 0;
}

int main(int argc, char **argv) {
    int rows = 40, cols = 120, root = 0;
    const char *cwd = NULL, *pidfile = NULL;
    int i;
    for (i = 1; i < argc; i++) {
        if (!strcmp(argv[i], "--rows") && i + 1 < argc) rows = atoi(argv[++i]);
        else if (!strcmp(argv[i], "--cols") && i + 1 < argc) cols = atoi(argv[++i]);
        else if (!strcmp(argv[i], "--cwd") && i + 1 < argc) cwd = argv[++i];
        else if (!strcmp(argv[i], "--pidfile") && i + 1 < argc) pidfile = argv[++i];
        else if (!strcmp(argv[i], "--root")) root = 1;
    }
    if (rows < 5 || rows > 500) rows = 40;
    if (cols < 20 || cols > 1000) cols = 120;

    prctl(PR_SET_PDEATHSIG, SIGTERM);
    struct sigaction sa;
    memset(&sa, 0, sizeof sa);
    sa.sa_handler = on_signal;
    sigemptyset(&sa.sa_mask);
    sigaction(SIGTERM, &sa, NULL);
    sigaction(SIGINT, &sa, NULL);
    sigaction(SIGHUP, &sa, NULL);
    signal(SIGPIPE, SIG_IGN);

    struct winsize ws;
    memset(&ws, 0, sizeof ws);
    ws.ws_row = (unsigned short)rows;
    ws.ws_col = (unsigned short)cols;

    int master = -1;
    pid_t pid = forkpty(&master, NULL, NULL, &ws);
    if (pid < 0) return 2;

    if (pid == 0) {
        /* Child: forkpty already made us a session leader with the slave as
         * stdin/stdout/stderr and our controlling terminal. */
        if (cwd && *cwd) chdir(cwd);
        setenv("TERM", "dumb", 1);
        setenv("PYTHONUNBUFFERED", "1", 1);
        setenv("PYTHONIOENCODING", "utf-8", 1);
        unsetenv("COLORTERM");
        if (root) {
            execl("/system/bin/su", "su", "-c", "exec /system/bin/sh -i", (char *)NULL);
            execl("/system/xbin/su", "su", "-c", "exec /system/bin/sh -i", (char *)NULL);
        }
        execl("/system/bin/sh", "sh", "-i", (char *)NULL);
        _exit(127);
    }

    g_child = pid;
    if (pidfile) {
        int fd = open(pidfile, O_WRONLY | O_CREAT | O_TRUNC, 0600);
        if (fd >= 0) {
            char b[32];
            int n = snprintf(b, sizeof b, "%d\n", (int)pid);
            if (n > 0) {
                ssize_t r = write(fd, b, (size_t)n);
                (void)r;
            }
            close(fd);
        }
    }

    int fl = fcntl(master, F_GETFL, 0);
    if (fl >= 0) fcntl(master, F_SETFL, fl | O_NONBLOCK);

    char buf[65536];
    int stdin_open = 1;
    int eof_ticks = 0;
    int exit_code = 0;

    while (!g_stop) {
        if (!stdin_open) {
            /* The agent is gone (or closed our stdin).  Interactive mksh can
             * ignore SIGHUP, so escalate instead of leaving an orphan shell. */
            if (eof_ticks == 1) {
                kill(-pid, SIGTERM);
                kill(-pid, SIGCONT);
            } else if (eof_ticks >= 3) {
                kill(-pid, SIGKILL);
                break;
            }
            eof_ticks++;
        }
        struct pollfd pfd[2];
        pfd[0].fd = 0;
        pfd[0].events = POLLIN;
        pfd[0].revents = 0;
        pfd[1].fd = master;
        pfd[1].events = POLLIN;
        pfd[1].revents = 0;

        int n = poll(pfd, 2, 400);
        if (n < 0) {
            if (errno == EINTR) continue;
            break;
        }

        if (pfd[1].revents & (POLLIN | POLLHUP | POLLERR)) {
            for (;;) {
                ssize_t r = read(master, buf, sizeof buf);
                if (r > 0) {
                    if (write_all(1, buf, (size_t)r) < 0) goto done;
                    continue;
                }
                if (r < 0 && errno == EINTR) continue;
                if (r < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) break;
                goto done;          /* EIO: the last slave closed */
            }
        }

        if (stdin_open && (pfd[0].revents & (POLLIN | POLLHUP | POLLERR))) {
            ssize_t r = read(0, buf, sizeof buf);
            if (r > 0) {
                if (write_all(master, buf, (size_t)r) < 0) goto done;
            } else if (r == 0) {
                /* The agent closed our input: hang up the shell. */
                stdin_open = 0;
                kill(-pid, SIGHUP);
            } else if (errno != EINTR && errno != EAGAIN) {
                stdin_open = 0;
            }
        }

        int st = 0;
        pid_t w = waitpid(pid, &st, WNOHANG);
        if (w == pid) {
            g_child = 0;
            if (WIFEXITED(st)) exit_code = WEXITSTATUS(st);
            else if (WIFSIGNALED(st)) exit_code = 128 + WTERMSIG(st);
            break;
        }
    }

done:
    if (g_child > 0) {
        kill(-pid, SIGHUP);
        g_child = 0;
    }
    /* Drain whatever the shell printed just before it died. */
    for (i = 0; i < 50; i++) {
        ssize_t r = read(master, buf, sizeof buf);
        if (r > 0) {
            if (write_all(1, buf, (size_t)r) < 0) break;
            continue;
        }
        if (r < 0 && errno == EINTR) continue;
        if (r < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
            struct pollfd pfd;
            pfd.fd = master;
            pfd.events = POLLIN;
            pfd.revents = 0;
            if (poll(&pfd, 1, 20) <= 0) break;
            continue;
        }
        break;
    }
    for (i = 0; i < 10; i++) {
        int st = 0;
        pid_t w = waitpid(pid, &st, WNOHANG);
        if (w == pid || (w < 0 && errno == ECHILD)) break;
        usleep(20000);
    }
    close(master);
    return exit_code;
}
