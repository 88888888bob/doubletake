#ifndef DOUBLETAKE_CAMERA_DSHOW_WINDOWS_H
#define DOUBLETAKE_CAMERA_DSHOW_WINDOWS_H

#include <stdint.h>

typedef struct DTDShowCamera DTDShowCamera;

typedef struct DTDShowCameraInfo {
    char *id;
    char *name;
    char *device_path;
} DTDShowCameraInfo;

int32_t dt_win_dshow_camera_list(DTDShowCameraInfo **out_items, int *out_count);
void dt_win_dshow_camera_list_free(DTDShowCameraInfo *items, int count);

DTDShowCamera *dt_win_dshow_camera_open(const char *selector, int target_w, int target_h,
    int *out_w, int *out_h, int *out_bottom_up, int32_t *status);
int32_t dt_win_dshow_camera_read_bgr24(DTDShowCamera *cam, uint8_t **out_buf, int *out_size,
    int *out_w, int *out_h, int *out_bottom_up);
void dt_win_dshow_camera_close(DTDShowCamera *cam);

#endif
