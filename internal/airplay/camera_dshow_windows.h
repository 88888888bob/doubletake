#ifndef DOUBLETAKE_CAMERA_DSHOW_WINDOWS_H
#define DOUBLETAKE_CAMERA_DSHOW_WINDOWS_H

#include <stdint.h>

typedef struct DTDShowCamera DTDShowCamera;

enum {
    DT_DS_FMT_RGB24 = 0,
    DT_DS_FMT_RGB32 = 1,
    DT_DS_FMT_NV12 = 2,
    DT_DS_FMT_YUY2 = 3,
    DT_DS_FMT_I420 = 4,
};

typedef struct DTDShowCameraInfo {
    char *id;
    char *name;
    char *device_path;
} DTDShowCameraInfo;

int32_t dt_win_dshow_camera_list(DTDShowCameraInfo **out_items, int *out_count);
void dt_win_dshow_camera_list_free(DTDShowCameraInfo *items, int count);

DTDShowCamera *dt_win_dshow_camera_open(const char *selector, int target_w, int target_h,
    int *out_w, int *out_h, int *out_bottom_up, int *out_fmt, int32_t *status);
int32_t dt_win_dshow_camera_wait_frame(DTDShowCamera *cam, uint32_t timeout_ms);
int32_t dt_win_dshow_camera_read_frame(DTDShowCamera *cam, uint8_t **out_buf, int *out_size,
    int *out_w, int *out_h, int *out_bottom_up, int *out_fmt);
void dt_win_dshow_camera_get_stats(DTDShowCamera *cam, uint64_t *out_received,
    uint64_t *out_dropped, int *out_use_callback);
void dt_win_dshow_camera_close(DTDShowCamera *cam);

#endif
