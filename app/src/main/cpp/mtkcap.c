#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <unistd.h>

typedef unsigned long snd_pcm_uframes_t;
typedef long snd_pcm_sframes_t;

struct snd_interval {
    unsigned int min;
    unsigned int max;
    unsigned int openmin:1;
    unsigned int openmax:1;
    unsigned int integer:1;
    unsigned int empty:1;
};

struct snd_mask {
    uint32_t bits[8];
};

#define SNDRV_PCM_HW_PARAM_ACCESS      0
#define SNDRV_PCM_HW_PARAM_FORMAT      1
#define SNDRV_PCM_HW_PARAM_SUBFORMAT   2

#define SNDRV_PCM_HW_PARAM_SAMPLE_BITS 8
#define SNDRV_PCM_HW_PARAM_FRAME_BITS  9
#define SNDRV_PCM_HW_PARAM_CHANNELS    10
#define SNDRV_PCM_HW_PARAM_RATE        11
#define SNDRV_PCM_HW_PARAM_PERIOD_TIME 12
#define SNDRV_PCM_HW_PARAM_PERIOD_SIZE 13
#define SNDRV_PCM_HW_PARAM_PERIOD_BYTES 14
#define SNDRV_PCM_HW_PARAM_PERIODS     15
#define SNDRV_PCM_HW_PARAM_BUFFER_TIME 16
#define SNDRV_PCM_HW_PARAM_BUFFER_SIZE 17
#define SNDRV_PCM_HW_PARAM_BUFFER_BYTES 18
#define SNDRV_PCM_HW_PARAM_TICK_TIME   19
#define SNDRV_PCM_HW_PARAM_FIRST_INTERVAL 8

struct snd_pcm_hw_params {
    unsigned int flags;
    struct snd_mask masks[3];
    struct snd_mask mres[5];
    struct snd_interval intervals[12];
    struct snd_interval ires[9];
    unsigned int rmask;
    unsigned int cmask;
    unsigned int info;
    unsigned int msbits;
    unsigned int rate_num;
    unsigned int rate_den;
    snd_pcm_uframes_t fifo_size;
    unsigned char reserved[64];
};

struct snd_pcm_sw_params {
    int tstamp_mode;
    unsigned int period_step;
    unsigned int sleep_min;
    snd_pcm_uframes_t avail_min;
    snd_pcm_uframes_t xfer_align;
    snd_pcm_uframes_t start_threshold;
    snd_pcm_uframes_t stop_threshold;
    snd_pcm_uframes_t silence_threshold;
    snd_pcm_uframes_t silence_size;
    snd_pcm_uframes_t boundary;
    unsigned int proto;
    unsigned int tstamp_type;
    unsigned char reserved[56];
};

struct snd_xferi {
    snd_pcm_sframes_t result;
    void *buf;
    snd_pcm_uframes_t frames;
};

#define SNDRV_CTL_IOCTL_ELEM_WRITE   0xc4c85513U
#define SNDRV_PCM_IOCTL_HW_PARAMS    0xc2604111U
#define SNDRV_PCM_IOCTL_SW_PARAMS    0xc0884113U
#define SNDRV_PCM_IOCTL_PREPARE      0x00004140U
#define SNDRV_PCM_IOCTL_START        0x00004142U
#define SNDRV_PCM_IOCTL_DROP         0x00004143U
#define SNDRV_PCM_IOCTL_READI_FRAMES 0x80184151U

static volatile sig_atomic_t g_running = 1;

static void handle_sig(int sig) {
    (void)sig;
    g_running = 0;
}

static void set_ctl_bool(int ctl_fd, unsigned int numid, int val) {
    uint8_t buf[1224];
    memset(buf, 0, sizeof(buf));
    *(uint32_t *)(buf + 0) = numid;
    *(int64_t *)(buf + 72) = val ? 1 : 0;
    if (ioctl(ctl_fd, SNDRV_CTL_IOCTL_ELEM_WRITE, buf) < 0) {
        fprintf(stderr, "Failed to set switch %u to %d: %s\n", numid, val, strerror(errno));
    }
}

static const unsigned int SWITCHES[] = {53, 60, 61, 62, 63};
static const size_t NUM_SWITCHES = sizeof(SWITCHES) / sizeof(SWITCHES[0]);

static void set_switches(int ctl_fd, int val) {
    for (size_t i = 0; i < NUM_SWITCHES; i++) {
        set_ctl_bool(ctl_fd, SWITCHES[i], val);
    }
}

static void set_interval_exact(struct snd_pcm_hw_params *hw, int idx, unsigned int val) {
    struct snd_interval *iv = &hw->intervals[idx - SNDRV_PCM_HW_PARAM_FIRST_INTERVAL];
    iv->min = val;
    iv->max = val;
    iv->openmin = 0;
    iv->openmax = 0;
    iv->integer = 1;
    iv->empty = 0;
}

int main(void) {
    signal(SIGINT, handle_sig);
    signal(SIGTERM, handle_sig);
    signal(SIGPIPE, handle_sig);

    int ctl_fd = open("/dev/snd/controlC0", O_RDWR);
    if (ctl_fd < 0) {
        perror("open /dev/snd/controlC0 failed");
        return 1;
    }

    set_switches(ctl_fd, 1);

    int pcm_fd = open("/dev/snd/pcmC0D7c", O_RDWR);
    if (pcm_fd < 0) {
        perror("open /dev/snd/pcmC0D7c failed");
        set_switches(ctl_fd, 0);
        close(ctl_fd);
        return 1;
    }

    struct snd_pcm_hw_params hw;
    memset(&hw, 0, sizeof(hw));
    for (int m = 0; m < 3; m++) {
        hw.masks[m].bits[0] = 0xFFFFFFFFU;
    }
    for (int m = 0; m < 5; m++) {
        hw.mres[m].bits[0] = 0xFFFFFFFFU;
    }
    hw.masks[SNDRV_PCM_HW_PARAM_ACCESS].bits[0] = (1U << 3);
    hw.masks[SNDRV_PCM_HW_PARAM_FORMAT].bits[0] = (1U << 2);
    hw.masks[SNDRV_PCM_HW_PARAM_SUBFORMAT].bits[0] = (1U << 0);

    for (int i = 0; i < 12; i++) {
        hw.intervals[i].min = 0;
        hw.intervals[i].max = 0xFFFFFFFFU;
    }
    set_interval_exact(&hw, SNDRV_PCM_HW_PARAM_CHANNELS, 2);
    set_interval_exact(&hw, SNDRV_PCM_HW_PARAM_RATE, 48000);
    hw.rmask = 0xFFFFFFFFU;

    if (ioctl(pcm_fd, SNDRV_PCM_IOCTL_HW_PARAMS, &hw) < 0) {
        perror("HW_PARAMS failed");
        close(pcm_fd);
        set_switches(ctl_fd, 0);
        close(ctl_fd);
        return 1;
    }

    snd_pcm_uframes_t period_size = hw.intervals[SNDRV_PCM_HW_PARAM_PERIOD_SIZE - SNDRV_PCM_HW_PARAM_FIRST_INTERVAL].min;
    snd_pcm_uframes_t buffer_size = hw.intervals[SNDRV_PCM_HW_PARAM_BUFFER_SIZE - SNDRV_PCM_HW_PARAM_FIRST_INTERVAL].min;

    struct snd_pcm_sw_params sw;
    memset(&sw, 0, sizeof(sw));
    sw.tstamp_mode = 1;
    sw.period_step = 1;
    sw.avail_min = 1;
    sw.start_threshold = 1;
    sw.stop_threshold = buffer_size;
    sw.silence_threshold = 0;
    sw.silence_size = 0;
    sw.boundary = buffer_size;

    if (ioctl(pcm_fd, SNDRV_PCM_IOCTL_SW_PARAMS, &sw) < 0) {
        perror("SW_PARAMS failed");
        close(pcm_fd);
        set_switches(ctl_fd, 0);
        close(ctl_fd);
        return 1;
    }

    if (ioctl(pcm_fd, SNDRV_PCM_IOCTL_PREPARE) < 0) {
        perror("PREPARE failed");
        close(pcm_fd);
        set_switches(ctl_fd, 0);
        close(ctl_fd);
        return 1;
    }

    if (ioctl(pcm_fd, SNDRV_PCM_IOCTL_START) < 0) {
        perror("START failed");
        close(pcm_fd);
        set_switches(ctl_fd, 0);
        close(ctl_fd);
        return 1;
    }

    snd_pcm_uframes_t chunk_frames = (period_size > 0 && period_size <= 960) ? period_size : 960;
    size_t buf_bytes = chunk_frames * 4;
    int16_t *buf = (int16_t *)malloc(buf_bytes);
    if (!buf) {
        perror("malloc failed");
        ioctl(pcm_fd, SNDRV_PCM_IOCTL_DROP);
        close(pcm_fd);
        set_switches(ctl_fd, 0);
        close(ctl_fd);
        return 1;
    }

    while (g_running) {
        struct snd_xferi xferi;
        memset(&xferi, 0, sizeof(xferi));
        xferi.buf = buf;
        xferi.frames = chunk_frames;

        if (ioctl(pcm_fd, SNDRV_PCM_IOCTL_READI_FRAMES, &xferi) < 0) {
            if (errno == EPIPE) {
                ioctl(pcm_fd, SNDRV_PCM_IOCTL_PREPARE);
                continue;
            }
            if (errno == EINTR) {
                continue;
            }
            perror("READI_FRAMES failed");
            break;
        }

        if (xferi.result > 0) {
            size_t bytes_to_write = (size_t)xferi.result * 4;
            size_t written = fwrite(buf, 1, bytes_to_write, stdout);
            fflush(stdout);
            if (written < bytes_to_write) {
                break;
            }
        }
    }

    free(buf);
    ioctl(pcm_fd, SNDRV_PCM_IOCTL_DROP);
    close(pcm_fd);
    set_switches(ctl_fd, 0);
    close(ctl_fd);
    return 0;
}
