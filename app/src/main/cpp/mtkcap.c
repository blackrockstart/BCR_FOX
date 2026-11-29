/*
 * Direct ALSA PCM capture helper for MediaTek MT6768 (UL4 / pcmC0D7c)
 * Outputs raw 48000 Hz, 2ch (Left=Mic, Right=Downlink), S16_LE PCM to stdout.
 */
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <unistd.h>

#define SNDRV_CTL_IOCTL_ELEM_WRITE 0xc4c85513UL
#define SNDRV_PCM_IOCTL_HW_PARAMS  0xc2604111UL
#define SNDRV_PCM_IOCTL_SW_PARAMS  0xc0884113UL
#define SNDRV_PCM_IOCTL_PREPARE    0x00004140UL
#define SNDRV_PCM_IOCTL_START      0x00004142UL
#define SNDRV_PCM_IOCTL_DROP       0x00004143UL
#define SNDRV_PCM_IOCTL_READI_FRAMES 0x80184151UL

struct snd_xferi {
    int64_t result;
    void *buf;
    uint64_t frames;
};

static volatile sig_atomic_t g_running = 1;

static void on_signal(int sig) {
    (void)sig;
    g_running = 0;
}

static void set_ctl_bool(int ctl_fd, uint32_t numid, int val) {
    uint8_t buf[1224];
    memset(buf, 0, sizeof(buf));
    *(uint32_t *)(buf + 0) = numid;
    *(int64_t *)(buf + 72) = val ? 1 : 0;
    ioctl(ctl_fd, SNDRV_CTL_IOCTL_ELEM_WRITE, buf);
}

static void set_switches(int ctl_fd, int enable) {
    /*
     * MT6768 mixer numids:
     * 53: UL4_CH1 ADDA_UL_CH1 (Mic -> Left channel)
     * 60: UL4_CH2 DL1_CH2     (Downlink 1 -> Right channel)
     * 61: UL4_CH2 DL12_CH2    (Downlink 12 -> Right channel)
     * 62: UL4_CH2 DL2_CH2     (Downlink 2 -> Right channel)
     * 63: UL4_CH2 DL3_CH2     (Downlink 3 -> Right channel)
     */
    const uint32_t switches[] = {53, 60, 61, 62, 63};
    for (size_t i = 0; i < sizeof(switches) / sizeof(switches[0]); i++) {
        set_ctl_bool(ctl_fd, switches[i], enable);
    }
}

static void set_interval(uint8_t *hw, int idx, uint32_t min_v, uint32_t max_v, uint32_t flags) {
    uint8_t *p = hw + 260 + idx * 12;
    *(uint32_t *)(p + 0) = min_v;
    *(uint32_t *)(p + 4) = max_v;
    *(uint32_t *)(p + 8) = flags;
}

int main(void) {
    signal(SIGINT, on_signal);
    signal(SIGTERM, on_signal);
    signal(SIGPIPE, on_signal);

    int ctl_fd = open("/dev/snd/controlC0", O_RDWR);
    if (ctl_fd < 0) {
        fprintf(stderr, "Failed to open /dev/snd/controlC0: %s\n", strerror(errno));
        return 1;
    }

    set_switches(ctl_fd, 1);

    int pcm_fd = open("/dev/snd/pcmC0D7c", O_RDWR);
    if (pcm_fd < 0) {
        fprintf(stderr, "Failed to open /dev/snd/pcmC0D7c: %s\n", strerror(errno));
        set_switches(ctl_fd, 0);
        close(ctl_fd);
        return 2;
    }

    uint8_t hw[608];
    memset(hw, 0, sizeof(hw));
    for (int m = 0; m < 8; m++) {
        *(uint32_t *)(hw + 4 + m * 32) = 0xFFFFFFFFU;
    }
    *(uint32_t *)(hw + 4 + 0 * 32) = (1U << 3); /* RW_INTERLEAVED */
    *(uint32_t *)(hw + 4 + 1 * 32) = (1U << 2); /* S16_LE */
    *(uint32_t *)(hw + 4 + 2 * 32) = 1U;        /* STD */

    for (int i = 0; i < 12; i++) {
        set_interval(hw, i, 0, 0xFFFFFFFFU, 0);
    }
    set_interval(hw, 2, 2, 2, 4);         /* 2 channels */
    set_interval(hw, 3, 48000, 48000, 4); /* 48000 Hz */
    *(uint32_t *)(hw + 580) = 0xFFFFFFFFU;

    if (ioctl(pcm_fd, SNDRV_PCM_IOCTL_HW_PARAMS, hw) < 0) {
        fprintf(stderr, "HW_PARAMS failed: %s\n", strerror(errno));
        close(pcm_fd);
        set_switches(ctl_fd, 0);
        close(ctl_fd);
        return 3;
    }

    uint32_t period_sz = *(uint32_t *)(hw + 260 + 5 * 12);
    uint32_t buf_sz = *(uint32_t *)(hw + 260 + 9 * 12);
    if (period_sz == 0) period_sz = 960;
    if (buf_sz == 0) buf_sz = 7680;

    uint8_t sw[136];
    memset(sw, 0, sizeof(sw));
    *(uint32_t *)(sw + 0) = 1;           /* tstamp_mode */
    *(uint64_t *)(sw + 8) = period_sz;   /* period_step */
    *(uint64_t *)(sw + 24) = 1;          /* avail_min */
    *(uint64_t *)(sw + 32) = 1;          /* start_threshold */
    *(uint64_t *)(sw + 40) = buf_sz;     /* stop_threshold */
    *(uint64_t *)(sw + 48) = buf_sz;     /* silence_threshold */

    if (ioctl(pcm_fd, SNDRV_PCM_IOCTL_SW_PARAMS, sw) < 0) {
        fprintf(stderr, "SW_PARAMS failed: %s\n", strerror(errno));
        close(pcm_fd);
        set_switches(ctl_fd, 0);
        close(ctl_fd);
        return 4;
    }

    if (ioctl(pcm_fd, SNDRV_PCM_IOCTL_PREPARE) < 0 ||
        ioctl(pcm_fd, SNDRV_PCM_IOCTL_START) < 0) {
        fprintf(stderr, "PREPARE/START failed: %s\n", strerror(errno));
        close(pcm_fd);
        set_switches(ctl_fd, 0);
        close(ctl_fd);
        return 5;
    }

    size_t buf_bytes = (size_t)period_sz * 4;
    uint8_t *pcm_buf = (uint8_t *)malloc(buf_bytes);
    if (!pcm_buf) {
        ioctl(pcm_fd, SNDRV_PCM_IOCTL_DROP);
        close(pcm_fd);
        set_switches(ctl_fd, 0);
        close(ctl_fd);
        return 6;
    }

    while (g_running) {
        struct snd_xferi xferi;
        memset(&xferi, 0, sizeof(xferi));
        xferi.buf = pcm_buf;
        xferi.frames = period_sz;

        if (ioctl(pcm_fd, SNDRV_PCM_IOCTL_READI_FRAMES, &xferi) < 0) {
            if (errno == EPIPE) {
                ioctl(pcm_fd, SNDRV_PCM_IOCTL_PREPARE);
                continue;
            }
            if (errno == EINTR) {
                continue;
            }
            break;
        }

        if (xferi.result > 0) {
            size_t to_write = (size_t)xferi.result * 4;
            size_t written = 0;
            while (written < to_write) {
                ssize_t w = write(STDOUT_FILENO, pcm_buf + written, to_write - written);
                if (w <= 0) {
                    g_running = 0;
                    break;
                }
                written += (size_t)w;
            }
        }
    }

    free(pcm_buf);
    ioctl(pcm_fd, SNDRV_PCM_IOCTL_DROP);
    close(pcm_fd);
    set_switches(ctl_fd, 0);
    close(ctl_fd);
    return 0;
}
