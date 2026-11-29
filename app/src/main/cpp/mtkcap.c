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
#define SNDRV_PCM_HW_PARAM_FIRST_MASK  0
#define SNDRV_PCM_HW_PARAM_LAST_MASK   2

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
#define SNDRV_PCM_HW_PARAM_LAST_INTERVAL  19

struct snd_pcm_hw_params {
    unsigned int flags;
    struct snd_mask masks[8];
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

struct snd_ctl_elem_id {
    unsigned int numid;
    int iface;
    unsigned int device;
    unsigned int subdevice;
    unsigned char name[44];
    unsigned int index;
};

struct snd_ctl_elem_value {
    struct snd_ctl_elem_id id;
    unsigned int indirect:1;
    union {
        union {
            long value[128];
            long *value_ptr;
        } integer;
        unsigned char reserved[1024];
    } value;
    unsigned char reserved[128];
};

#define SNDRV_CTL_IOCTL_ELEM_WRITE _IOWR('U', 0x13, struct snd_ctl_elem_value)

#define SNDRV_PCM_IOCTL_HW_PARAMS    _IOWR('A', 0x11, struct snd_pcm_hw_params)
#define SNDRV_PCM_IOCTL_SW_PARAMS    _IOWR('A', 0x13, struct snd_pcm_sw_params)
#define SNDRV_PCM_IOCTL_PREPARE      _IO('A', 0x40)
#define SNDRV_PCM_IOCTL_START        _IO('A', 0x42)
#define SNDRV_PCM_IOCTL_DROP         _IO('A', 0x43)
#define SNDRV_PCM_IOCTL_READI_FRAMES _IOR('A', 0x51, struct snd_xferi)

static volatile sig_atomic_t g_running = 1;

static void handle_sig(int sig) {
    (void)sig;
    g_running = 0;
}

static void set_ctl_bool(int ctl_fd, unsigned int numid, int val) {
    struct snd_ctl_elem_value elem;
    memset(&elem, 0, sizeof(elem));
    elem.id.numid = numid;
    elem.value.integer.value[0] = val ? 1 : 0;
    if (ioctl(ctl_fd, SNDRV_CTL_IOCTL_ELEM_WRITE, &elem) < 0) {
        fprintf(stderr, "Failed to set switch %u to %d: %s\n", numid, val, strerror(errno));
    }
}

/*
 * Switch IDs for MediaTek MT6768 (Redmi 9):
 * 53: UL4_CH1 ADDA_UL_CH1 (Mic -> Left channel)
 * 60: UL4_CH2 DL1_CH2     (Downlink 1 -> Right channel)
 * 61: UL4_CH2 DL12_CH2    (Downlink 12 -> Right channel)
 * 62: UL4_CH2 DL2_CH2     (Downlink 2 -> Right channel)
 * 63: UL4_CH2 DL3_CH2     (Downlink 3 -> Right channel)
 */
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
    for (int m = 0; m < 8; m++) {
        hw.masks[m].bits[0] = 0xFFFFFFFFU;
    }
    hw.masks[SNDRV_PCM_HW_PARAM_ACCESS].bits[0] = (1U << 3);    // SNDRV_PCM_ACCESS_RW_INTERLEAVED
    hw.masks[SNDRV_PCM_HW_PARAM_FORMAT].bits[0] = (1U << 2);    // SNDRV_PCM_FORMAT_S16_LE
    hw.masks[SNDRV_PCM_HW_PARAM_SUBFORMAT].bits[0] = (1U << 0); // SNDRV_PCM_SUBFORMAT_STD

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
