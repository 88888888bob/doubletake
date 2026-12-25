//go:build cgo && no_gstreamer

#define COBJMACROS
#include <windows.h>
#include <initguid.h>
#include <mfapi.h>
#include <mferror.h>
#include <mfidl.h>
#include <mfreadwrite.h>
#include <mftransform.h>
#include <icodecapi.h>
#include <codecapi.h>
#include <oleauto.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <wchar.h>

#include "camera_dshow_windows.h"

// CLSID_CMSH264EncoderMFT from wmcodecdsp.h. That header pulls in legacy
// DirectShow declarations that clash with icodecapi.h in newer MinGW headers.
static const GUID dt_CMSH264EncoderMFT = {0x6ca50344, 0x051a, 0x4ded, {0x97, 0x79, 0xa4, 0x33, 0x05, 0x16, 0x5e, 0x35}};

static const GUID dt_AVEncCommonMeanBitRate = {STATIC_CODECAPI_AVEncCommonMeanBitRate};
static const GUID dt_AVEncVideoForceKeyFrame = {STATIC_CODECAPI_AVEncVideoForceKeyFrame};
static const GUID dt_AVLowLatencyMode = {STATIC_CODECAPI_AVLowLatencyMode};
static const GUID dt_AVEncCommonRateControlMode = {STATIC_CODECAPI_AVEncCommonRateControlMode};
static const GUID dt_AVEncMPVGOPSize = {STATIC_CODECAPI_AVEncMPVGOPSize};
static const GUID dt_AVEncMPVDefaultBPictureCount = {STATIC_CODECAPI_AVEncMPVDefaultBPictureCount};
// Defined explicitly so older MinGW-w64 codecapi.h headers still compile.
static const GUID dt_AVEncCommonQualityVsSpeed = {0x98332df8, 0x03cd, 0x476b, {0x89, 0xfa, 0x3f, 0x9e, 0x44, 0x2d, 0xec, 0x9f}};
static const GUID dt_AVEncCommonRealTime = {0x143a0ff6, 0xa131, 0x43da, {0xb8, 0x1e, 0x98, 0xfb, 0xb8, 0xec, 0x37, 0x8e}};

static const GUID dt_MF_DEVSOURCE_ATTRIBUTE_SOURCE_TYPE = {0xc60ac5fe, 0x252a, 0x478f, {0xa0, 0xef, 0xbc, 0x8f, 0xa5, 0xf7, 0xca, 0xd3}};
static const GUID dt_MF_DEVSOURCE_ATTRIBUTE_SOURCE_TYPE_VIDCAP_GUID = {0x8ac3587a, 0x4ae7, 0x42d8, {0x99, 0xe0, 0x0a, 0x60, 0x13, 0xee, 0xf9, 0x0f}};
static const GUID dt_MF_DEVSOURCE_ATTRIBUTE_FRIENDLY_NAME = {0x60d0e559, 0x52f8, 0x4fa2, {0xbb, 0xce, 0xac, 0xdb, 0x34, 0xa8, 0xec, 0x01}};
static const GUID dt_MF_DEVSOURCE_ATTRIBUTE_SOURCE_TYPE_VIDCAP_SYMBOLIC_LINK = {0x58f0aad8, 0x22bf, 0x4f8a, {0xbb, 0x3d, 0xd2, 0xc4, 0x97, 0x8c, 0x6e, 0x2f}};
static const GUID dt_MF_SOURCE_READER_ENABLE_VIDEO_PROCESSING = {0xfb394f3d, 0xccf1, 0x42ee, {0xbb, 0xb3, 0xf9, 0xb8, 0x45, 0xd5, 0x68, 0x1d}};
static const GUID dt_MF_MT_DEFAULT_STRIDE = {0x644b4e48, 0x1e02, 0x4516, {0xb0, 0xeb, 0xc0, 0x1c, 0xa9, 0xd4, 0x9a, 0xc6}};
static const GUID dt_IID_IMFMediaSource = {0x279a808d, 0xaec7, 0x40c8, {0x9c, 0x6b, 0xa6, 0xb4, 0x92, 0xc7, 0x8a, 0x66}};
static const GUID dt_IID_IMF2DBuffer = {0x7dc9d5f9, 0x9ed9, 0x44ec, {0x9b, 0xbf, 0x06, 0x00, 0xbb, 0x58, 0x9f, 0xbb}};

#define DT_WIN_INPUT_POOL_SIZE 4

typedef UINT (WINAPI *DTTimePeriodFn)(UINT);

typedef struct DTWinCameraInfo {
    char *id;
    char *name;
} DTWinCameraInfo;

typedef struct DTWinVideoStats {
    uint64_t cap_frames;
    uint64_t cam_new_frames;
    uint64_t cam_dup_frames;
    uint64_t cam_ds_received;
    uint64_t cam_ds_dropped;
    uint64_t cap_us_total;
    uint64_t cap_us_max;
    uint64_t enc_in_us_total;
    uint64_t enc_in_us_max;
    uint64_t enc_out_us_total;
    uint64_t enc_out_us_max;
    uint64_t enc_packets;
    uint64_t enc_bytes;
    uint64_t input_pool_hits;
    uint64_t input_pool_misses;
    int32_t cam_w;
    int32_t cam_h;
    int32_t cam_fmt;
    int32_t cam_mode; // 0=screen/test, 1=MF camera, 2=DShow callback, 3=DShow polling
    int32_t timer_1ms;
    int32_t reserved;
} DTWinVideoStats;

typedef struct DTWinInputSlot {
    IMFSample *sample;
    IMFMediaBuffer *buffer;
    DWORD cap;
} DTWinInputSlot;

typedef struct DTWinVideo {
    IMFTransform *encoder;
    ICodecAPI *controls;
    BOOL co_initialized;
    BOOL mf_started;
    HMODULE winmm;
    DTTimePeriodFn time_end_period;
    BOOL timer_period_active;
    LARGE_INTEGER qpc_freq;
    BOOL test;
    BOOL cursor;
    BOOL camera;
    int width, height, fps;
    int src_x, src_y, src_w, src_h;
    HDC screen, target;
    HBITMAP bitmap;
    HGDIOBJ previous;
    BYTE *rgb;
    int last_dst_x, last_dst_y, last_dst_w, last_dst_h;
    IMFMediaSource *cam_source;
    IMFSourceReader *cam_reader;
    DTDShowCamera *cam_dshow;
    BOOL cam_is_dshow;
    int cam_w, cam_h, cam_stride, cam_bottom_up, cam_fmt;
    BYTE *cam_nv12;
    BOOL cam_have_frame;
    // Cached nearest-neighbor scaling coordinate LUTs to eliminate per-pixel division.
    int lut_sw, lut_sh, lut_dw, lut_dh;
    int *lut_x;
    int *lut_y;
    int *lut_uv_x;
    int *lut_uv_y;
    // Reusable MFT input/output sample & buffer pools to avoid multi-MB per-frame allocs.
    DTWinInputSlot input_pool[DT_WIN_INPUT_POOL_SIZE];
    MFT_OUTPUT_STREAM_INFO out_info;
    BOOL out_info_valid;
    IMFSample *out_sample;
    IMFMediaBuffer *out_buffer;
    DWORD out_buffer_cap;
    BYTE *encoded;
    size_t capacity;
    BYTE *configuration;
    UINT32 configuration_size;
    // Cumulative & window-max telemetry (read on the capture thread only).
    uint64_t cap_frames;
    uint64_t cam_new_frames;
    uint64_t cam_dup_frames;
    uint64_t cap_us_total;
    uint64_t cap_us_max;
    uint64_t enc_in_us_total;
    uint64_t enc_in_us_max;
    uint64_t enc_out_us_total;
    uint64_t enc_out_us_max;
    uint64_t enc_packets;
    uint64_t enc_bytes;
    uint64_t input_pool_hits;
    uint64_t input_pool_misses;
} DTWinVideo;

static uint64_t dt_win_qpc_us(const DTWinVideo *video, LARGE_INTEGER start, LARGE_INTEGER end) {
    if (video->qpc_freq.QuadPart <= 0 || end.QuadPart <= start.QuadPart) {
        return 0;
    }
    return (uint64_t)((end.QuadPart - start.QuadPart) * 1000000LL / video->qpc_freq.QuadPart);
}

static HRESULT dt_win_set(DTWinVideo *video, const GUID *key, UINT32 value) {
    if (!video->controls) return E_NOINTERFACE;
    VARIANT setting = {0};
    V_VT(&setting) = VT_UI4;
    V_UI4(&setting) = value;
    return ICodecAPI_SetValue(video->controls, key, &setting);
}

static HRESULT dt_win_set_bool(DTWinVideo *video, const GUID *key, BOOL value) {
    if (!video->controls) return E_NOINTERFACE;
    VARIANT setting = {0};
    V_VT(&setting) = VT_BOOL;
    V_BOOL(&setting) = value ? VARIANT_TRUE : VARIANT_FALSE;
    return ICodecAPI_SetValue(video->controls, key, &setting);
}

int32_t dt_win_bitrate(DTWinVideo *video, int bits) {
    return dt_win_set(video, &dt_AVEncCommonMeanBitRate, (UINT32)bits);
}

int32_t dt_win_gop(DTWinVideo *video, int gop) {
    if (gop < 1) gop = 1;
    return dt_win_set(video, &dt_AVEncMPVGOPSize, (UINT32)gop);
}

int32_t dt_win_keyframe(DTWinVideo *video) {
    return dt_win_set(video, &dt_AVEncVideoForceKeyFrame, 1);
}

void dt_win_video_stats(DTWinVideo *video, DTWinVideoStats *out) {
    if (!out) return;
    memset(out, 0, sizeof(*out));
    if (!video) return;
    out->cap_frames = video->cap_frames;
    out->cam_new_frames = video->cam_new_frames;
    out->cam_dup_frames = video->cam_dup_frames;
    out->cap_us_total = video->cap_us_total;
    out->cap_us_max = video->cap_us_max;
    out->enc_in_us_total = video->enc_in_us_total;
    out->enc_in_us_max = video->enc_in_us_max;
    out->enc_out_us_total = video->enc_out_us_total;
    out->enc_out_us_max = video->enc_out_us_max;
    out->enc_packets = video->enc_packets;
    out->enc_bytes = video->enc_bytes;
    out->input_pool_hits = video->input_pool_hits;
    out->input_pool_misses = video->input_pool_misses;
    out->cam_w = video->cam_w;
    out->cam_h = video->cam_h;
    out->cam_fmt = video->cam_fmt;
    out->timer_1ms = video->timer_period_active ? 1 : 0;
    if (video->camera) {
        if (video->cam_is_dshow && video->cam_dshow) {
            int use_cb = 0;
            dt_win_dshow_camera_get_stats(video->cam_dshow, &out->cam_ds_received, &out->cam_ds_dropped, &use_cb);
            out->cam_mode = use_cb ? 2 : 3;
        } else {
            out->cam_mode = 1;
        }
    }
    video->cap_us_max = 0;
    video->enc_in_us_max = 0;
    video->enc_out_us_max = 0;
}

static void dt_win_free_scale_luts(DTWinVideo *video) {
    free(video->lut_x);
    free(video->lut_y);
    free(video->lut_uv_x);
    free(video->lut_uv_y);
    video->lut_x = NULL;
    video->lut_y = NULL;
    video->lut_uv_x = NULL;
    video->lut_uv_y = NULL;
    video->lut_sw = 0;
    video->lut_sh = 0;
    video->lut_dw = 0;
    video->lut_dh = 0;
}

static BOOL dt_win_ensure_scale_luts(DTWinVideo *video, int sw, int sh, int dw, int dh) {
    if (video->lut_sw == sw && video->lut_sh == sh &&
        video->lut_dw == dw && video->lut_dh == dh &&
        video->lut_x && video->lut_y && video->lut_uv_x && video->lut_uv_y) {
        return TRUE;
    }
    int half_sw = sw / 2;
    int half_sh = sh / 2;
    int half_dw = dw / 2;
    int half_dh = dh / 2;
    if (half_sw < 1 || half_sh < 1 || half_dw < 1 || half_dh < 1) {
        return FALSE;
    }
    int *lx = malloc((size_t)dw * sizeof(int));
    int *ly = malloc((size_t)dh * sizeof(int));
    int *lux = malloc((size_t)half_dw * sizeof(int));
    int *luy = malloc((size_t)half_dh * sizeof(int));
    if (!lx || !ly || !lux || !luy) {
        free(lx);
        free(ly);
        free(lux);
        free(luy);
        return FALSE;
    }
    for (int x = 0; x < dw; x++) {
        int sx = (int)((int64_t)x * sw / dw);
        lx[x] = sx >= sw ? sw - 1 : sx;
    }
    for (int y = 0; y < dh; y++) {
        int sy = (int)((int64_t)y * sh / dh);
        ly[y] = sy >= sh ? sh - 1 : sy;
    }
    for (int x = 0; x < half_dw; x++) {
        int sx = (int)((int64_t)x * half_sw / half_dw);
        lux[x] = sx >= half_sw ? half_sw - 1 : sx;
    }
    for (int y = 0; y < half_dh; y++) {
        int sy = (int)((int64_t)y * half_sh / half_dh);
        luy[y] = sy >= half_sh ? half_sh - 1 : sy;
    }
    dt_win_free_scale_luts(video);
    video->lut_x = lx;
    video->lut_y = ly;
    video->lut_uv_x = lux;
    video->lut_uv_y = luy;
    video->lut_sw = sw;
    video->lut_sh = sh;
    video->lut_dw = dw;
    video->lut_dh = dh;
    return TRUE;
}

void dt_win_video_close(DTWinVideo *video) {
    if (!video) return;
    if (video->previous) SelectObject(video->target, video->previous);
    if (video->bitmap) DeleteObject(video->bitmap);
    if (video->target) DeleteDC(video->target);
    if (video->screen) ReleaseDC(NULL, video->screen);
    if (video->cam_dshow) dt_win_dshow_camera_close(video->cam_dshow);
    if (video->cam_reader) IMFSourceReader_Release(video->cam_reader);
    if (video->cam_source) {
        IMFMediaSource_Shutdown(video->cam_source);
        IMFMediaSource_Release(video->cam_source);
    }
    free(video->cam_nv12);
    dt_win_free_scale_luts(video);
    if (video->controls) ICodecAPI_Release(video->controls);
    if (video->encoder) {
        IMFTransform_ProcessMessage(video->encoder, MFT_MESSAGE_NOTIFY_END_STREAMING, 0);
        IMFTransform_Release(video->encoder);
    }
    for (int i = 0; i < DT_WIN_INPUT_POOL_SIZE; i++) {
        if (video->input_pool[i].buffer) IMFMediaBuffer_Release(video->input_pool[i].buffer);
        if (video->input_pool[i].sample) IMFSample_Release(video->input_pool[i].sample);
    }
    if (video->out_buffer) IMFMediaBuffer_Release(video->out_buffer);
    if (video->out_sample) IMFSample_Release(video->out_sample);
    if (video->mf_started) MFShutdown();
    if (video->timer_period_active && video->time_end_period) {
        video->time_end_period(1);
    }
    if (video->winmm) FreeLibrary(video->winmm);
    if (video->co_initialized) CoUninitialize();
    free(video->encoded);
    if (video->configuration) CoTaskMemFree(video->configuration);
    free(video);
}

static char *dt_win_utf16_to_utf8(const WCHAR *ws) {
    if (!ws) return NULL;
    int len = WideCharToMultiByte(CP_UTF8, 0, ws, -1, NULL, 0, NULL, NULL);
    if (len <= 0) return NULL;
    char *out = malloc((size_t)len);
    if (!out) return NULL;
    if (WideCharToMultiByte(CP_UTF8, 0, ws, -1, out, len, NULL, NULL) <= 0) {
        free(out);
        return NULL;
    }
    return out;
}

static WCHAR *dt_win_utf8_to_utf16(const char *s) {
    if (!s) return NULL;
    int len = MultiByteToWideChar(CP_UTF8, 0, s, -1, NULL, 0);
    if (len <= 0) return NULL;
    WCHAR *out = malloc((size_t)len * sizeof(WCHAR));
    if (!out) return NULL;
    if (MultiByteToWideChar(CP_UTF8, 0, s, -1, out, len) <= 0) {
        free(out);
        return NULL;
    }
    return out;
}

void dt_win_camera_list_free(DTWinCameraInfo *items, int count) {
    if (!items) return;
    for (int i = 0; i < count; i++) {
        free(items[i].id);
        free(items[i].name);
    }
    free(items);
}

static BOOL dt_win_camera_exists(const DTWinCameraInfo *items, int count, const char *device_path, const char *name) {
    for (int i = 0; i < count; i++) {
        if (device_path && device_path[0] && items[i].id && _stricmp(items[i].id, device_path) == 0) {
            return TRUE;
        }
        if (name && name[0] && items[i].name && _stricmp(items[i].name, name) == 0) {
            return TRUE;
        }
    }
    return FALSE;
}

int32_t dt_win_camera_list(DTWinCameraInfo **out_items, int *out_count) {
    *out_items = NULL;
    *out_count = 0;
    BOOL co_init = FALSE;
    BOOL mf_init = FALSE;
    HRESULT hr = CoInitializeEx(NULL, COINIT_MULTITHREADED);
    if (hr == RPC_E_CHANGED_MODE) {
        hr = S_OK;
    } else if (SUCCEEDED(hr)) {
        co_init = TRUE;
    } else {
        return hr;
    }

    IMFAttributes *attrs = NULL;
    IMFActivate **devices = NULL;
    UINT32 count = 0;
    DTWinCameraInfo *items = NULL;
    int valid = 0;
    int cap = 0;
    DTDShowCameraInfo *ds_items = NULL;
    int ds_count = 0;

    HRESULT mf_hr = MFStartup(MF_VERSION, MFSTARTUP_LITE);
    if (SUCCEEDED(mf_hr)) {
        mf_init = TRUE;
        mf_hr = MFCreateAttributes(&attrs, 1);
        if (SUCCEEDED(mf_hr)) {
            mf_hr = IMFAttributes_SetGUID(attrs, &dt_MF_DEVSOURCE_ATTRIBUTE_SOURCE_TYPE, &dt_MF_DEVSOURCE_ATTRIBUTE_SOURCE_TYPE_VIDCAP_GUID);
        }
        if (SUCCEEDED(mf_hr)) {
            mf_hr = MFEnumDeviceSources(attrs, &devices, &count);
        }
    }

    if (SUCCEEDED(mf_hr) && count > 0) {
        cap = (int)count;
        items = calloc((size_t)cap, sizeof(*items));
        if (!items) {
            hr = E_OUTOFMEMORY;
            goto done;
        }
        for (UINT32 i = 0; i < count; i++) {
            WCHAR *link = NULL;
            WCHAR *name = NULL;
            UINT32 len = 0;
            if (SUCCEEDED(IMFAttributes_GetAllocatedString((IMFAttributes *)devices[i],
                    &dt_MF_DEVSOURCE_ATTRIBUTE_SOURCE_TYPE_VIDCAP_SYMBOLIC_LINK, &link, &len))) {
                items[valid].id = dt_win_utf16_to_utf8(link);
                CoTaskMemFree(link);
            }
            len = 0;
            if (SUCCEEDED(IMFAttributes_GetAllocatedString((IMFAttributes *)devices[i],
                    &dt_MF_DEVSOURCE_ATTRIBUTE_FRIENDLY_NAME, &name, &len))) {
                items[valid].name = dt_win_utf16_to_utf8(name);
                CoTaskMemFree(name);
            }
            if (items[valid].id && items[valid].id[0]) {
                valid++;
            } else {
                free(items[valid].id);
                free(items[valid].name);
                items[valid].id = NULL;
                items[valid].name = NULL;
            }
        }
    }

    HRESULT ds_hr = dt_win_dshow_camera_list(&ds_items, &ds_count);
    if (SUCCEEDED(ds_hr) && ds_count > 0) {
        for (int i = 0; i < ds_count; i++) {
            if (!ds_items[i].id || !ds_items[i].id[0]) continue;
            if (dt_win_camera_exists(items, valid, ds_items[i].device_path, ds_items[i].name)) continue;
            if (valid == cap) {
                int new_cap = cap == 0 ? ds_count : cap + ds_count;
                DTWinCameraInfo *next = realloc(items, (size_t)new_cap * sizeof(*items));
                if (!next) {
                    hr = E_OUTOFMEMORY;
                    goto done;
                }
                items = next;
                cap = new_cap;
            }
            items[valid].id = ds_items[i].id;
            items[valid].name = ds_items[i].name;
            ds_items[i].id = NULL;
            ds_items[i].name = NULL;
            valid++;
        }
    }

    if (valid == 0 && FAILED(mf_hr) && FAILED(ds_hr)) {
        hr = mf_hr;
        goto done;
    }

    *out_items = items;
    *out_count = valid;
    items = NULL;
    hr = S_OK;

done:
    if (ds_items) dt_win_dshow_camera_list_free(ds_items, ds_count);
    if (items) dt_win_camera_list_free(items, valid);
    if (devices) {
        for (UINT32 i = 0; i < count; i++) {
            if (devices[i]) IMFActivate_Release(devices[i]);
        }
        CoTaskMemFree(devices);
    }
    if (attrs) IMFAttributes_Release(attrs);
    if (mf_init) MFShutdown();
    if (co_init) CoUninitialize();
    return hr;
}

static HRESULT dt_win_media_type(DTWinVideo *video, BOOL output, int bitrate) {
    IMFMediaType *type = NULL;
    HRESULT hr = MFCreateMediaType(&type);
    if (FAILED(hr)) return hr;
    hr = IMFMediaType_SetGUID(type, &MF_MT_MAJOR_TYPE, &MFMediaType_Video);
    if (SUCCEEDED(hr)) hr = IMFMediaType_SetGUID(type, &MF_MT_SUBTYPE, output ? &MFVideoFormat_H264 : &MFVideoFormat_NV12);
    if (SUCCEEDED(hr)) hr = IMFMediaType_SetUINT64(type, &MF_MT_FRAME_SIZE, ((UINT64)video->width << 32) | (UINT32)video->height);
    if (SUCCEEDED(hr)) hr = IMFMediaType_SetUINT64(type, &MF_MT_FRAME_RATE, ((UINT64)video->fps << 32) | 1);
    if (SUCCEEDED(hr)) hr = IMFMediaType_SetUINT64(type, &MF_MT_PIXEL_ASPECT_RATIO, (1ULL << 32) | 1);
    if (SUCCEEDED(hr)) hr = IMFMediaType_SetUINT32(type, &MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive);
    if (output) {
        if (SUCCEEDED(hr)) hr = IMFMediaType_SetUINT32(type, &MF_MT_MPEG2_PROFILE, eAVEncH264VProfile_Main);
        if (SUCCEEDED(hr)) hr = IMFMediaType_SetUINT32(type, &MF_MT_AVG_BITRATE, bitrate);
        if (SUCCEEDED(hr)) hr = IMFTransform_SetOutputType(video->encoder, 0, type, 0);
    } else if (SUCCEEDED(hr)) {
        hr = IMFTransform_SetInputType(video->encoder, 0, type, 0);
    }
    IMFMediaType_Release(type);
    return hr;
}

static void dt_win_nv12_fill_black(BYTE *nv12, int w, int h) {
    int pixels = w * h;
    memset(nv12, 16, (size_t)pixels);
    memset(nv12 + pixels, 128, (size_t)(pixels / 2));
}

static HRESULT dt_win_camera_open(DTWinVideo *video, const char *camera_id) {
    if (strncmp(camera_id, "dshow:", 6) == 0) {
        int32_t ds_status = S_OK;
        int ds_fmt = DT_DS_FMT_RGB24;
        video->cam_is_dshow = TRUE;
        video->cam_dshow = dt_win_dshow_camera_open(camera_id + 6, video->width, video->height,
            &video->cam_w, &video->cam_h, &video->cam_bottom_up, &ds_fmt, &ds_status);
        video->cam_fmt = ds_fmt;
        if (!video->cam_dshow) {
            return FAILED((HRESULT)ds_status) ? (HRESULT)ds_status : E_FAIL;
        }
        video->cam_nv12 = malloc((size_t)(video->width * video->height * 3 / 2));
        if (!video->cam_nv12) {
            dt_win_dshow_camera_close(video->cam_dshow);
            video->cam_dshow = NULL;
            return E_OUTOFMEMORY;
        }
        dt_win_nv12_fill_black(video->cam_nv12, video->width, video->height);
        return S_OK;
    }

    WCHAR *target_id = dt_win_utf8_to_utf16(camera_id);
    if (!target_id) return E_OUTOFMEMORY;

    IMFAttributes *enum_attrs = NULL;
    IMFActivate **devices = NULL;
    UINT32 count = 0;
    IMFAttributes *reader_attrs = NULL;
    IMFMediaType *req_type = NULL;
    IMFMediaType *cur_type = NULL;
    HRESULT hr = MFCreateAttributes(&enum_attrs, 1);
    if (SUCCEEDED(hr)) {
        hr = IMFAttributes_SetGUID(enum_attrs, &dt_MF_DEVSOURCE_ATTRIBUTE_SOURCE_TYPE, &dt_MF_DEVSOURCE_ATTRIBUTE_SOURCE_TYPE_VIDCAP_GUID);
    }
    if (SUCCEEDED(hr)) {
        hr = MFEnumDeviceSources(enum_attrs, &devices, &count);
    }
    if (SUCCEEDED(hr)) {
        BOOL found = FALSE;
        for (UINT32 i = 0; i < count; i++) {
            WCHAR *link = NULL;
            UINT32 len = 0;
            if (SUCCEEDED(IMFAttributes_GetAllocatedString((IMFAttributes *)devices[i],
                    &dt_MF_DEVSOURCE_ATTRIBUTE_SOURCE_TYPE_VIDCAP_SYMBOLIC_LINK, &link, &len))) {
                if (link && _wcsicmp(link, target_id) == 0) {
                    hr = IMFActivate_ActivateObject(devices[i], &dt_IID_IMFMediaSource, (void **)&video->cam_source);
                    found = TRUE;
                }
                CoTaskMemFree(link);
                if (found) break;
            }
        }
        if (!found) hr = HRESULT_FROM_WIN32(ERROR_NOT_FOUND);
    }
    if (SUCCEEDED(hr)) {
        hr = MFCreateAttributes(&reader_attrs, 1);
    }
    if (SUCCEEDED(hr)) {
        hr = IMFAttributes_SetUINT32(reader_attrs, &dt_MF_SOURCE_READER_ENABLE_VIDEO_PROCESSING, TRUE);
    }
    if (SUCCEEDED(hr)) {
        hr = MFCreateSourceReaderFromMediaSource(video->cam_source, reader_attrs, &video->cam_reader);
    }
    if (SUCCEEDED(hr)) {
        hr = MFCreateMediaType(&req_type);
    }
    if (SUCCEEDED(hr)) hr = IMFMediaType_SetGUID(req_type, &MF_MT_MAJOR_TYPE, &MFMediaType_Video);
    if (SUCCEEDED(hr)) hr = IMFMediaType_SetGUID(req_type, &MF_MT_SUBTYPE, &MFVideoFormat_NV12);
    if (SUCCEEDED(hr)) {
        hr = IMFSourceReader_SetCurrentMediaType(video->cam_reader, MF_SOURCE_READER_FIRST_VIDEO_STREAM, NULL, req_type);
    }
    if (SUCCEEDED(hr)) {
        hr = IMFSourceReader_GetCurrentMediaType(video->cam_reader, MF_SOURCE_READER_FIRST_VIDEO_STREAM, &cur_type);
    }
    if (SUCCEEDED(hr)) {
        UINT64 frame_size = 0;
        hr = IMFMediaType_GetUINT64(cur_type, &MF_MT_FRAME_SIZE, &frame_size);
        if (SUCCEEDED(hr)) {
            video->cam_w = (int)(frame_size >> 32);
            video->cam_h = (int)(uint32_t)frame_size;
        }
        UINT32 stride_u32 = 0;
        if (SUCCEEDED(IMFMediaType_GetUINT32(cur_type, &dt_MF_MT_DEFAULT_STRIDE, &stride_u32))) {
            int s = (int)(int32_t)stride_u32;
            video->cam_stride = s < 0 ? -s : s;
        }
        if (video->cam_stride < video->cam_w) {
            video->cam_stride = video->cam_w;
        }
        if (video->cam_w < 2 || video->cam_h < 2) {
            hr = MF_E_INVALIDMEDIATYPE;
        }
    }
    if (SUCCEEDED(hr)) {
        video->cam_fmt = DT_DS_FMT_NV12;
        video->cam_nv12 = malloc((size_t)(video->width * video->height * 3 / 2));
        if (!video->cam_nv12) {
            hr = E_OUTOFMEMORY;
        } else {
            dt_win_nv12_fill_black(video->cam_nv12, video->width, video->height);
        }
    }

    if (cur_type) IMFMediaType_Release(cur_type);
    if (req_type) IMFMediaType_Release(req_type);
    if (reader_attrs) IMFAttributes_Release(reader_attrs);
    if (devices) {
        for (UINT32 i = 0; i < count; i++) {
            if (devices[i]) IMFActivate_Release(devices[i]);
        }
        CoTaskMemFree(devices);
    }
    if (enum_attrs) IMFAttributes_Release(enum_attrs);
    free(target_id);
    return hr;
}

DTWinVideo *dt_win_video_open(int width, int height, int fps, int bitrate,
        int test, int cursor, int gop, int src_x, int src_y, int src_w, int src_h,
        const char *camera_id, int32_t *status) {
    HRESULT hr = CoInitializeEx(NULL, COINIT_MULTITHREADED);
    BOOL co_init = FALSE;
    if (hr == RPC_E_CHANGED_MODE) {
        hr = S_OK;
    } else if (SUCCEEDED(hr)) {
        co_init = TRUE;
    } else {
        *status = hr;
        return NULL;
    }
    DTWinVideo *video = calloc(1, sizeof(*video));
    if (!video) {
        if (co_init) CoUninitialize();
        *status = E_OUTOFMEMORY;
        return NULL;
    }
    video->co_initialized = co_init;
    video->width = width;
    video->height = height;
    video->fps = fps;
    video->test = test;
    video->cursor = cursor;
    video->camera = (!test && camera_id && camera_id[0] != '\0');
    video->src_x = src_x;
    video->src_y = src_y;
    video->src_w = src_w;
    video->src_h = src_h;
    video->last_dst_x = -1;
    video->last_dst_y = -1;
    video->last_dst_w = -1;
    video->last_dst_h = -1;
    QueryPerformanceFrequency(&video->qpc_freq);

    // Raise Windows system timer resolution to 1 ms so Go tickers and WaitForSingleObject
    // keep stable 30/60+ FPS pacing instead of slipping to 15.6 ms granularity.
    video->winmm = LoadLibraryW(L"winmm.dll");
    if (video->winmm) {
        DTTimePeriodFn begin_fn = (DTTimePeriodFn)(void *)GetProcAddress(video->winmm, "timeBeginPeriod");
        DTTimePeriodFn end_fn = (DTTimePeriodFn)(void *)GetProcAddress(video->winmm, "timeEndPeriod");
        if (begin_fn && end_fn && begin_fn(1) == 0) {
            video->time_end_period = end_fn;
            video->timer_period_active = TRUE;
        }
    }

    hr = MFStartup(MF_VERSION, MFSTARTUP_LITE);
    if (FAILED(hr)) goto fail;
    video->mf_started = TRUE;
    hr = CoCreateInstance(&dt_CMSH264EncoderMFT, NULL, CLSCTX_INPROC_SERVER,
        &IID_IMFTransform, (void **)&video->encoder);
    if (FAILED(hr)) goto fail;
    IMFTransform_QueryInterface(video->encoder, &IID_ICodecAPI, (void **)&video->controls);
    if (video->controls) {
        dt_win_set_bool(video, &dt_AVLowLatencyMode, TRUE);
        dt_win_set_bool(video, &dt_AVEncCommonRealTime, TRUE);
        dt_win_set(video, &dt_AVEncCommonQualityVsSpeed, 0); // fastest tier for real-time FPS
        dt_win_set(video, &dt_AVEncCommonRateControlMode, eAVEncCommonRateControlMode_CBR);
        dt_win_set(video, &dt_AVEncMPVGOPSize, gop);
        dt_win_set(video, &dt_AVEncMPVDefaultBPictureCount, 0);
    }
    hr = dt_win_media_type(video, TRUE, bitrate);
    if (SUCCEEDED(hr)) hr = dt_win_media_type(video, FALSE, bitrate);
    if (SUCCEEDED(hr)) hr = IMFTransform_ProcessMessage(video->encoder, MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0);
    if (SUCCEEDED(hr)) hr = IMFTransform_ProcessMessage(video->encoder, MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0);
    if (FAILED(hr)) goto fail;

    if (video->camera) {
        hr = dt_win_camera_open(video, camera_id);
        if (FAILED(hr)) goto fail;
    } else if (!test) {
        SetProcessDPIAware();
        video->screen = GetDC(NULL);
        if (!video->screen) {
            hr = E_FAIL;
            goto fail;
        }
        video->target = CreateCompatibleDC(video->screen);
        BITMAPINFO info = {0};
        info.bmiHeader.biSize = sizeof(info.bmiHeader);
        info.bmiHeader.biWidth = width;
        info.bmiHeader.biHeight = -height;
        info.bmiHeader.biPlanes = 1;
        info.bmiHeader.biBitCount = 32;
        info.bmiHeader.biCompression = BI_RGB;
        video->bitmap = CreateDIBSection(video->screen, &info, DIB_RGB_COLORS, (void **)&video->rgb, NULL, 0);
        if (!video->target || !video->bitmap) {
            hr = E_OUTOFMEMORY;
            goto fail;
        }
        video->previous = SelectObject(video->target, video->bitmap);
        SetStretchBltMode(video->target, COLORONCOLOR);
    }
    return video;

fail:
    *status = hr;
    dt_win_video_close(video);
    return NULL;
}

static BOOL dt_win_screen(DTWinVideo *video) {
    int sx = video->src_x, sy = video->src_y;
    int sw = video->src_w, sh = video->src_h;
    if (sw <= 0 || sh <= 0) {
        sx = 0;
        sy = 0;
        sw = GetSystemMetrics(SM_CXSCREEN);
        sh = GetSystemMetrics(SM_CYSCREEN);
    }
    if (sw <= 0 || sh <= 0) return FALSE;
    int w = video->width, h = video->height;
    if (w * sh > h * sw) w = h * sw / sh;
    else h = w * sh / sw;
    int x = (video->width - w) / 2, y = (video->height - h) / 2;
    if ((x || y) && (x != video->last_dst_x || y != video->last_dst_y ||
            w != video->last_dst_w || h != video->last_dst_h)) {
        PatBlt(video->target, 0, 0, video->width, video->height, BLACKNESS);
    }
    video->last_dst_x = x;
    video->last_dst_y = y;
    video->last_dst_w = w;
    video->last_dst_h = h;
    // CAPTUREBLT can disturb the local pointer on virtual display drivers.
    // Copy the desktop normally and draw the cursor only into our own bitmap.
    BOOL blt_ok;
    if (w == sw && h == sh) {
        blt_ok = BitBlt(video->target, x, y, w, h, video->screen, sx, sy, SRCCOPY);
    } else {
        blt_ok = StretchBlt(video->target, x, y, w, h, video->screen, sx, sy, sw, sh, SRCCOPY);
    }
    if (!blt_ok) return FALSE;
    CURSORINFO cursor = { .cbSize = sizeof(cursor) };
    if (video->cursor && GetCursorInfo(&cursor) && (cursor.flags & CURSOR_SHOWING)) {
        int cx = cursor.ptScreenPos.x - sx;
        int cy = cursor.ptScreenPos.y - sy;
        if (cx >= 0 && cx < sw && cy >= 0 && cy < sh) {
            ICONINFO icon;
            if (GetIconInfo(cursor.hCursor, &icon)) {
                int saved = 0;
                if (x || y) {
                    // Clip cursor to the active picture rect so letterbox margins stay clean without per-frame PatBlt.
                    saved = SaveDC(video->target);
                    if (saved) {
                        IntersectClipRect(video->target, x, y, x + w, y + h);
                    }
                }
                DrawIconEx(video->target, x + cx * w / sw - (int)icon.xHotspot,
                    y + cy * h / sh - (int)icon.yHotspot, cursor.hCursor,
                    0, 0, 0, NULL, DI_NORMAL);
                if (saved) {
                    RestoreDC(video->target, saved);
                }
                if (icon.hbmMask) DeleteObject(icon.hbmMask);
                if (icon.hbmColor) DeleteObject(icon.hbmColor);
            }
        }
    }
    GdiFlush();
    return TRUE;
}

// Convert the desktop DIB to studio-range BT.601 NV12 with flat row pointers.
static void dt_win_nv12(DTWinVideo *video, BYTE *nv12) {
    int w = video->width, h = video->height;
    size_t row_bytes = (size_t)w * 4;
    const BYTE * __restrict s0 = video->rgb;
    BYTE * __restrict dy0 = nv12;
    BYTE * __restrict duv = nv12 + (size_t)w * (size_t)h;
    for (int y = 0; y < h; y += 2) {
        const BYTE * __restrict s1 = s0 + row_bytes;
        BYTE * __restrict dy1 = dy0 + w;
        for (int x = 0; x < w; x += 2) {
            int b00 = s0[0], g00 = s0[1], r00 = s0[2];
            int b01 = s0[4], g01 = s0[5], r01 = s0[6];
            int b10 = s1[0], g10 = s1[1], r10 = s1[2];
            int b11 = s1[4], g11 = s1[5], r11 = s1[6];

            dy0[0] = (BYTE)(16 + ((66 * r00 + 129 * g00 + 25 * b00 + 128) >> 8));
            dy0[1] = (BYTE)(16 + ((66 * r01 + 129 * g01 + 25 * b01 + 128) >> 8));
            dy1[0] = (BYTE)(16 + ((66 * r10 + 129 * g10 + 25 * b10 + 128) >> 8));
            dy1[1] = (BYTE)(16 + ((66 * r11 + 129 * g11 + 25 * b11 + 128) >> 8));

            int r = r00 + r01 + r10 + r11;
            int g = g00 + g01 + g10 + g11;
            int b = b00 + b01 + b10 + b11;
            duv[0] = (BYTE)(128 + ((-38 * r - 74 * g + 112 * b + 512) >> 10));
            duv[1] = (BYTE)(128 + ((112 * r - 94 * g - 18 * b + 512) >> 10));

            s0 += 8;
            s1 += 8;
            dy0 += 2;
            dy1 += 2;
            duv += 2;
        }
        s0 += row_bytes;
        dy0 += w;
    }
}

static void dt_win_nv12_scale(DTWinVideo *video, const BYTE *src, int pitch) {
    int sw = video->cam_w, sh = video->cam_h;
    int w = video->width, h = video->height;
    if (sw < 2 || sh < 2 || w < 2 || h < 2) return;
    const BYTE *src_y = src;
    const BYTE *src_uv = src + (size_t)pitch * (size_t)sh;
    BYTE *dst_y = video->cam_nv12;
    BYTE *dst_uv = video->cam_nv12 + (size_t)w * (size_t)h;

    int dw = w, dh = h;
    if ((int64_t)dw * sh > (int64_t)dh * sw) dw = (int)((int64_t)dh * sw / sh);
    else dh = (int)((int64_t)dw * sh / sw);
    dw &= ~1;
    dh &= ~1;
    if (dw < 2) dw = 2;
    if (dh < 2) dh = 2;
    int dx = ((w - dw) / 2) & ~1;
    int dy = ((h - dh) / 2) & ~1;

    if (dx == 0 && dy == 0 && dw == sw && dh == sh) {
        if (pitch == w) {
            memcpy(dst_y, src_y, (size_t)w * (size_t)h);
            memcpy(dst_uv, src_uv, (size_t)w * (size_t)(h / 2));
        } else {
            for (int y = 0; y < h; y++) {
                memcpy(dst_y + (size_t)y * (size_t)w, src_y + (size_t)y * (size_t)pitch, (size_t)w);
            }
            for (int y = 0; y < h / 2; y++) {
                memcpy(dst_uv + (size_t)y * (size_t)w, src_uv + (size_t)y * (size_t)pitch, (size_t)w);
            }
        }
        return;
    }

    BOOL have_lut = dt_win_ensure_scale_luts(video, sw, sh, dw, dh);
    const int *lx = have_lut ? video->lut_x : NULL;
    const int *ly = have_lut ? video->lut_y : NULL;
    for (int y = 0; y < dh; y++) {
        int sy = ly ? ly[y] : (y * sh / dh);
        const BYTE *srow = src_y + (size_t)sy * (size_t)pitch;
        BYTE *drow = dst_y + (size_t)(dy + y) * (size_t)w + (size_t)dx;
        if (dw == sw) {
            memcpy(drow, srow, (size_t)dw);
        } else if (lx) {
            for (int x = 0; x < dw; x++) {
                drow[x] = srow[lx[x]];
            }
        } else {
            for (int x = 0; x < dw; x++) {
                drow[x] = srow[x * sw / dw];
            }
        }
    }

    int half_sh = sh / 2;
    int half_dh = dh / 2;
    int half_sw = sw / 2;
    int half_dw = dw / 2;
    const int *lux = have_lut ? video->lut_uv_x : NULL;
    const int *luy = have_lut ? video->lut_uv_y : NULL;
    for (int y = 0; y < half_dh; y++) {
        int sy = luy ? luy[y] : (y * half_sh / half_dh);
        const BYTE *srow = src_uv + (size_t)sy * (size_t)pitch;
        BYTE *drow = dst_uv + (size_t)(dy / 2 + y) * (size_t)w + (size_t)dx;
        if (half_dw == half_sw) {
            memcpy(drow, srow, (size_t)dw);
        } else if (lux) {
            for (int x = 0; x < half_dw; x++) {
                int sx = lux[x] * 2;
                drow[x * 2] = srow[sx];
                drow[x * 2 + 1] = srow[sx + 1];
            }
        } else {
            for (int x = 0; x < half_dw; x++) {
                int sx = (x * half_sw / half_dw) * 2;
                drow[x * 2] = srow[sx];
                drow[x * 2 + 1] = srow[sx + 1];
            }
        }
    }
}

static void dt_win_bgr_to_nv12_scale(DTWinVideo *video, const BYTE *src, int sw, int sh, int bottom_up, int bpp) {
    int w = video->width, h = video->height;
    if (sw < 2 || sh < 2 || w < 2 || h < 2) return;
    int src_stride = (sw * bpp + 3) & ~3;
    BYTE *dst_y = video->cam_nv12;
    BYTE *dst_uv = video->cam_nv12 + (size_t)w * (size_t)h;

    int dw = w, dh = h;
    if ((int64_t)dw * sh > (int64_t)dh * sw) dw = (int)((int64_t)dh * sw / sh);
    else dh = (int)((int64_t)dw * sh / sw);
    dw &= ~1;
    dh &= ~1;
    if (dw < 2) dw = 2;
    if (dh < 2) dh = 2;
    int dx = ((w - dw) / 2) & ~1;
    int dy = ((h - dh) / 2) & ~1;

    if (dw == sw && dh == sh) {
        int step2 = bpp * 2;
        for (int y = 0; y < dh; y += 2) {
            int row_idx0 = bottom_up ? (sh - 1 - y) : y;
            int row_idx1 = bottom_up ? (sh - 2 - y) : (y + 1);
            const BYTE * __restrict srow0 = src + (size_t)row_idx0 * (size_t)src_stride;
            const BYTE * __restrict srow1 = src + (size_t)row_idx1 * (size_t)src_stride;
            BYTE * __restrict dy0 = dst_y + (size_t)(dy + y) * (size_t)w + (size_t)dx;
            BYTE * __restrict dy1 = dy0 + w;
            BYTE * __restrict duv = dst_uv + (size_t)((dy + y) / 2) * (size_t)w + (size_t)dx;

            for (int x = 0; x < dw; x += 2) {
                const BYTE *p00 = srow0;
                const BYTE *p01 = srow0 + bpp;
                const BYTE *p10 = srow1;
                const BYTE *p11 = srow1 + bpp;

                dy0[0] = (BYTE)(16 + ((66 * p00[2] + 129 * p00[1] + 25 * p00[0] + 128) >> 8));
                dy0[1] = (BYTE)(16 + ((66 * p01[2] + 129 * p01[1] + 25 * p01[0] + 128) >> 8));
                dy1[0] = (BYTE)(16 + ((66 * p10[2] + 129 * p10[1] + 25 * p10[0] + 128) >> 8));
                dy1[1] = (BYTE)(16 + ((66 * p11[2] + 129 * p11[1] + 25 * p11[0] + 128) >> 8));

                int r = p00[2] + p01[2] + p10[2] + p11[2];
                int g = p00[1] + p01[1] + p10[1] + p11[1];
                int b = p00[0] + p01[0] + p10[0] + p11[0];
                duv[0] = (BYTE)(128 + ((-38 * r - 74 * g + 112 * b + 512) >> 10));
                duv[1] = (BYTE)(128 + ((112 * r - 94 * g - 18 * b + 512) >> 10));

                srow0 += step2;
                srow1 += step2;
                dy0 += 2;
                dy1 += 2;
                duv += 2;
            }
        }
        return;
    }

    BOOL have_lut = dt_win_ensure_scale_luts(video, sw, sh, dw, dh);
    const int *lx = have_lut ? video->lut_x : NULL;
    const int *ly = have_lut ? video->lut_y : NULL;
    for (int y = 0; y < dh; y += 2) {
        int sy0 = ly ? ly[y] : (y * sh / dh);
        int sy1 = ly ? ly[y + 1] : ((y + 1) * sh / dh);
        if (sy0 >= sh) sy0 = sh - 1;
        if (sy1 >= sh) sy1 = sh - 1;
        int row_idx0 = bottom_up ? (sh - 1 - sy0) : sy0;
        int row_idx1 = bottom_up ? (sh - 1 - sy1) : sy1;
        const BYTE *srow0 = src + (size_t)row_idx0 * (size_t)src_stride;
        const BYTE *srow1 = src + (size_t)row_idx1 * (size_t)src_stride;
        BYTE *dy0 = dst_y + (size_t)(dy + y) * (size_t)w + (size_t)dx;
        BYTE *dy1 = dy0 + w;
        BYTE *duv = dst_uv + (size_t)((dy + y) / 2) * (size_t)w + (size_t)dx;

        for (int x = 0; x < dw; x += 2) {
            int sx0 = lx ? lx[x] : (x * sw / dw);
            int sx1 = lx ? lx[x + 1] : ((x + 1) * sw / dw);
            if (sx0 >= sw) sx0 = sw - 1;
            if (sx1 >= sw) sx1 = sw - 1;

            const BYTE *p00 = srow0 + sx0 * bpp;
            const BYTE *p01 = srow0 + sx1 * bpp;
            const BYTE *p10 = srow1 + sx0 * bpp;
            const BYTE *p11 = srow1 + sx1 * bpp;

            dy0[x] = (BYTE)(16 + ((66 * p00[2] + 129 * p00[1] + 25 * p00[0] + 128) >> 8));
            dy0[x + 1] = (BYTE)(16 + ((66 * p01[2] + 129 * p01[1] + 25 * p01[0] + 128) >> 8));
            dy1[x] = (BYTE)(16 + ((66 * p10[2] + 129 * p10[1] + 25 * p10[0] + 128) >> 8));
            dy1[x + 1] = (BYTE)(16 + ((66 * p11[2] + 129 * p11[1] + 25 * p11[0] + 128) >> 8));

            int r = p00[2] + p01[2] + p10[2] + p11[2];
            int g = p00[1] + p01[1] + p10[1] + p11[1];
            int b = p00[0] + p01[0] + p10[0] + p11[0];
            duv[x] = (BYTE)(128 + ((-38 * r - 74 * g + 112 * b + 512) >> 10));
            duv[x + 1] = (BYTE)(128 + ((112 * r - 94 * g - 18 * b + 512) >> 10));
        }
    }
}

static void dt_win_yuy2_to_nv12_scale(DTWinVideo *video, const BYTE *src, int sw, int sh) {
    int w = video->width, h = video->height;
    if (sw < 2 || sh < 2 || w < 2 || h < 2) return;
    int src_stride = sw * 2;
    BYTE *dst_y = video->cam_nv12;
    BYTE *dst_uv = video->cam_nv12 + (size_t)w * (size_t)h;

    int dw = w, dh = h;
    if ((int64_t)dw * sh > (int64_t)dh * sw) dw = (int)((int64_t)dh * sw / sh);
    else dh = (int)((int64_t)dw * sh / sw);
    dw &= ~1;
    dh &= ~1;
    if (dw < 2) dw = 2;
    if (dh < 2) dh = 2;
    int dx = ((w - dw) / 2) & ~1;
    int dy = ((h - dh) / 2) & ~1;

    if (dw == sw && dh == sh) {
        for (int y = 0; y < dh; y += 2) {
            const BYTE * __restrict srow0 = src + (size_t)y * (size_t)src_stride;
            const BYTE * __restrict srow1 = srow0 + src_stride;
            BYTE * __restrict dy0 = dst_y + (size_t)(dy + y) * (size_t)w + (size_t)dx;
            BYTE * __restrict dy1 = dy0 + w;
            BYTE * __restrict duv = dst_uv + (size_t)((dy + y) / 2) * (size_t)w + (size_t)dx;
            for (int x = 0; x < dw; x += 2) {
                dy0[0] = srow0[0];
                dy0[1] = srow0[2];
                dy1[0] = srow1[0];
                dy1[1] = srow1[2];
                duv[0] = srow0[1];
                duv[1] = srow0[3];
                srow0 += 4;
                srow1 += 4;
                dy0 += 2;
                dy1 += 2;
                duv += 2;
            }
        }
        return;
    }

    BOOL have_lut = dt_win_ensure_scale_luts(video, sw, sh, dw, dh);
    const int *lx = have_lut ? video->lut_x : NULL;
    const int *ly = have_lut ? video->lut_y : NULL;
    for (int y = 0; y < dh; y += 2) {
        int sy0 = ly ? ly[y] : (y * sh / dh);
        int sy1 = ly ? ly[y + 1] : ((y + 1) * sh / dh);
        if (sy0 >= sh) sy0 = sh - 1;
        if (sy1 >= sh) sy1 = sh - 1;
        const BYTE *srow0 = src + (size_t)sy0 * (size_t)src_stride;
        const BYTE *srow1 = src + (size_t)sy1 * (size_t)src_stride;
        BYTE *dy0 = dst_y + (size_t)(dy + y) * (size_t)w + (size_t)dx;
        BYTE *dy1 = dy0 + w;
        BYTE *duv = dst_uv + (size_t)((dy + y) / 2) * (size_t)w + (size_t)dx;

        for (int x = 0; x < dw; x += 2) {
            int sx0 = lx ? lx[x] : (x * sw / dw);
            int sx1 = lx ? lx[x + 1] : ((x + 1) * sw / dw);
            if (sx0 >= sw) sx0 = sw - 1;
            if (sx1 >= sw) sx1 = sw - 1;
            int pair0 = (sx0 & ~1) * 2;
            int pair1 = (sx1 & ~1) * 2;

            dy0[x] = srow0[pair0 + (sx0 & 1) * 2];
            dy0[x + 1] = srow0[pair1 + (sx1 & 1) * 2];
            dy1[x] = srow1[pair0 + (sx0 & 1) * 2];
            dy1[x + 1] = srow1[pair1 + (sx1 & 1) * 2];
            duv[x] = srow0[pair0 + 1];
            duv[x + 1] = srow0[pair0 + 3];
        }
    }
}

static void dt_win_i420_to_nv12_scale(DTWinVideo *video, const BYTE *src, int sw, int sh) {
    int w = video->width, h = video->height;
    if (sw < 2 || sh < 2 || w < 2 || h < 2) return;
    int half_sw = sw / 2;
    int half_sh = sh / 2;
    const BYTE *src_y = src;
    const BYTE *src_u = src + (size_t)sw * (size_t)sh;
    const BYTE *src_v = src_u + (size_t)half_sw * (size_t)half_sh;
    BYTE *dst_y = video->cam_nv12;
    BYTE *dst_uv = video->cam_nv12 + (size_t)w * (size_t)h;

    int dw = w, dh = h;
    if ((int64_t)dw * sh > (int64_t)dh * sw) dw = (int)((int64_t)dh * sw / sh);
    else dh = (int)((int64_t)dw * sh / sw);
    dw &= ~1;
    dh &= ~1;
    if (dw < 2) dw = 2;
    if (dh < 2) dh = 2;
    int dx = ((w - dw) / 2) & ~1;
    int dy = ((h - dh) / 2) & ~1;

    if (dw == sw && dh == sh) {
        if (dx == 0 && dy == 0 && dw == w) {
            memcpy(dst_y, src_y, (size_t)w * (size_t)h);
        } else {
            for (int y = 0; y < dh; y++) {
                memcpy(dst_y + (size_t)(dy + y) * (size_t)w + (size_t)dx,
                    src_y + (size_t)y * (size_t)sw, (size_t)dw);
            }
        }
        int half_dh = dh / 2;
        int half_dw = dw / 2;
        for (int y = 0; y < half_dh; y++) {
            const BYTE * __restrict urow = src_u + (size_t)y * (size_t)half_sw;
            const BYTE * __restrict vrow = src_v + (size_t)y * (size_t)half_sw;
            BYTE * __restrict drow = dst_uv + (size_t)(dy / 2 + y) * (size_t)w + (size_t)dx;
            for (int x = 0; x < half_dw; x++) {
                drow[0] = urow[x];
                drow[1] = vrow[x];
                drow += 2;
            }
        }
        return;
    }

    BOOL have_lut = dt_win_ensure_scale_luts(video, sw, sh, dw, dh);
    const int *lx = have_lut ? video->lut_x : NULL;
    const int *ly = have_lut ? video->lut_y : NULL;
    for (int y = 0; y < dh; y++) {
        int sy = ly ? ly[y] : (y * sh / dh);
        const BYTE *srow = src_y + (size_t)sy * (size_t)sw;
        BYTE *drow = dst_y + (size_t)(dy + y) * (size_t)w + (size_t)dx;
        if (dw == sw) {
            memcpy(drow, srow, (size_t)dw);
        } else if (lx) {
            for (int x = 0; x < dw; x++) {
                drow[x] = srow[lx[x]];
            }
        } else {
            for (int x = 0; x < dw; x++) {
                drow[x] = srow[x * sw / dw];
            }
        }
    }

    int half_dh = dh / 2;
    int half_dw = dw / 2;
    const int *lux = have_lut ? video->lut_uv_x : NULL;
    const int *luy = have_lut ? video->lut_uv_y : NULL;
    for (int y = 0; y < half_dh; y++) {
        int sy = luy ? luy[y] : (y * half_sh / half_dh);
        const BYTE *urow = src_u + (size_t)sy * (size_t)half_sw;
        const BYTE *vrow = src_v + (size_t)sy * (size_t)half_sw;
        BYTE *drow = dst_uv + (size_t)(dy / 2 + y) * (size_t)w + (size_t)dx;
        if (lux) {
            for (int x = 0; x < half_dw; x++) {
                int sx = lux[x];
                drow[x * 2] = urow[sx];
                drow[x * 2 + 1] = vrow[sx];
            }
        } else {
            for (int x = 0; x < half_dw; x++) {
                int sx = x * half_sw / half_dw;
                drow[x * 2] = urow[sx];
                drow[x * 2 + 1] = vrow[sx];
            }
        }
    }
}

static int dt_win_dshow_min_bytes(int fmt, int bw, int bh) {
    switch (fmt) {
        case DT_DS_FMT_RGB24: return ((bw * 3 + 3) & ~3) * bh;
        case DT_DS_FMT_RGB32: return bw * 4 * bh;
        case DT_DS_FMT_NV12:  return bw * bh * 3 / 2;
        case DT_DS_FMT_YUY2:  return bw * 2 * bh;
        case DT_DS_FMT_I420:  return bw * bh * 3 / 2;
        default: return 0;
    }
}

static HRESULT dt_win_dshow_camera_frame(DTWinVideo *video, BYTE *dst_nv12) {
    int attempts = video->cam_have_frame ? 1 : 30;
    for (int i = 0; i < attempts; i++) {
        uint8_t *buf = NULL;
        int size = 0, bw = 0, bh = 0, bottom_up = 1, fmt = DT_DS_FMT_RGB24;
        HRESULT hr = dt_win_dshow_camera_read_frame(video->cam_dshow, &buf, &size, &bw, &bh, &bottom_up, &fmt);
        if (FAILED(hr)) return hr;
        if (hr == S_OK && buf && bw >= 2 && bh >= 2) {
            int needed = dt_win_dshow_min_bytes(fmt, bw, bh);
            if (needed > 0 && size >= needed) {
                if (bw != video->cam_w || bh != video->cam_h || fmt != video->cam_fmt) {
                    video->cam_w = bw;
                    video->cam_h = bh;
                    video->cam_bottom_up = bottom_up;
                    video->cam_fmt = fmt;
                    dt_win_nv12_fill_black(video->cam_nv12, video->width, video->height);
                }
                switch (fmt) {
                    case DT_DS_FMT_NV12:
                        dt_win_nv12_scale(video, buf, bw);
                        break;
                    case DT_DS_FMT_RGB24:
                        dt_win_bgr_to_nv12_scale(video, buf, bw, bh, bottom_up, 3);
                        break;
                    case DT_DS_FMT_RGB32:
                        dt_win_bgr_to_nv12_scale(video, buf, bw, bh, bottom_up, 4);
                        break;
                    case DT_DS_FMT_YUY2:
                        dt_win_yuy2_to_nv12_scale(video, buf, bw, bh);
                        break;
                    case DT_DS_FMT_I420:
                        dt_win_i420_to_nv12_scale(video, buf, bw, bh);
                        break;
                    default:
                        return E_FAIL;
                }
                video->cam_have_frame = TRUE;
                video->cam_new_frames++;
                memcpy(dst_nv12, video->cam_nv12, (size_t)(video->width * video->height * 3 / 2));
                return S_OK;
            }
        }
        if (video->cam_have_frame) {
            // No new callback frame yet: reuse cached NV12 without redundant conversion.
            video->cam_dup_frames++;
            memcpy(dst_nv12, video->cam_nv12, (size_t)(video->width * video->height * 3 / 2));
            return S_OK;
        }
        dt_win_dshow_camera_wait_frame(video->cam_dshow, 50);
    }
    video->cam_dup_frames++;
    memcpy(dst_nv12, video->cam_nv12, (size_t)(video->width * video->height * 3 / 2));
    return S_OK;
}

static HRESULT dt_win_camera_frame(DTWinVideo *video, BYTE *dst_nv12) {
    if (video->cam_is_dshow) {
        return dt_win_dshow_camera_frame(video, dst_nv12);
    }
    IMFSample *sample = NULL;
    DWORD flags = 0;
    HRESULT hr = S_OK;
    int attempts = video->cam_have_frame ? 1 : 30;
    for (int i = 0; i < attempts; i++) {
        hr = IMFSourceReader_ReadSample(video->cam_reader, MF_SOURCE_READER_FIRST_VIDEO_STREAM, 0, NULL, &flags, NULL, &sample);
        if (FAILED(hr)) return hr;
        if (flags & MF_SOURCE_READERF_ENDOFSTREAM) {
            if (sample) IMFSample_Release(sample);
            return HRESULT_FROM_WIN32(ERROR_HANDLE_EOF);
        }
        if (flags & MF_SOURCE_READERF_CURRENTMEDIATYPECHANGED) {
            IMFMediaType *cur_type = NULL;
            if (SUCCEEDED(IMFSourceReader_GetCurrentMediaType(video->cam_reader, MF_SOURCE_READER_FIRST_VIDEO_STREAM, &cur_type))) {
                UINT64 frame_size = 0;
                if (SUCCEEDED(IMFMediaType_GetUINT64(cur_type, &MF_MT_FRAME_SIZE, &frame_size))) {
                    int nw = (int)(frame_size >> 32);
                    int nh = (int)(uint32_t)frame_size;
                    if (nw >= 2 && nh >= 2 && (nw != video->cam_w || nh != video->cam_h)) {
                        video->cam_w = nw;
                        video->cam_h = nh;
                        dt_win_nv12_fill_black(video->cam_nv12, video->width, video->height);
                    }
                }
                UINT32 stride_u32 = 0;
                if (SUCCEEDED(IMFMediaType_GetUINT32(cur_type, &dt_MF_MT_DEFAULT_STRIDE, &stride_u32))) {
                    int s = (int)(int32_t)stride_u32;
                    video->cam_stride = s < 0 ? -s : s;
                }
                if (video->cam_stride < video->cam_w) {
                    video->cam_stride = video->cam_w;
                }
                IMFMediaType_Release(cur_type);
            }
        }
        if (sample) break;
        if (video->cam_have_frame) {
            video->cam_dup_frames++;
            memcpy(dst_nv12, video->cam_nv12, (size_t)(video->width * video->height * 3 / 2));
            return S_OK;
        }
    }
    if (!sample) return E_FAIL;

    IMFMediaBuffer *buffer = NULL;
    IMF2DBuffer *buf2d = NULL;
    hr = IMFSample_ConvertToContiguousBuffer(sample, &buffer);
    if (SUCCEEDED(hr)) {
        BYTE *scanline0 = NULL;
        LONG pitch = 0;
        if (SUCCEEDED(IMFMediaBuffer_QueryInterface(buffer, &dt_IID_IMF2DBuffer, (void **)&buf2d)) &&
                SUCCEEDED(IMF2DBuffer_Lock2D(buf2d, &scanline0, &pitch))) {
            if (pitch >= video->cam_w) {
                dt_win_nv12_scale(video, scanline0, (int)pitch);
                video->cam_have_frame = TRUE;
                IMF2DBuffer_Unlock2D(buf2d);
            } else {
                IMF2DBuffer_Unlock2D(buf2d);
                IMF2DBuffer_Release(buf2d);
                buf2d = NULL;
            }
        } else if (buf2d) {
            IMF2DBuffer_Release(buf2d);
            buf2d = NULL;
        }
        if (!buf2d) {
            BYTE *raw = NULL;
            DWORD max_len = 0, cur_len = 0;
            hr = IMFMediaBuffer_Lock(buffer, &raw, &max_len, &cur_len);
            if (SUCCEEDED(hr)) {
                int pitch_1d = video->cam_stride >= video->cam_w ? video->cam_stride : video->cam_w;
                DWORD needed = (DWORD)(pitch_1d * video->cam_h * 3 / 2);
                if (cur_len >= needed) {
                    dt_win_nv12_scale(video, raw, pitch_1d);
                    video->cam_have_frame = TRUE;
                } else {
                    hr = MF_E_BUFFERTOOSMALL;
                }
                IMFMediaBuffer_Unlock(buffer);
            }
        }
    }
    if (buf2d) IMF2DBuffer_Release(buf2d);
    if (buffer) IMFMediaBuffer_Release(buffer);
    IMFSample_Release(sample);
    if (SUCCEEDED(hr)) {
        video->cam_new_frames++;
        memcpy(dst_nv12, video->cam_nv12, (size_t)(video->width * video->height * 3 / 2));
    }
    return hr;
}

static HRESULT dt_win_acquire_input_slot(DTWinVideo *video, DWORD bytes,
        IMFSample **out_sample, IMFMediaBuffer **out_buffer, BOOL *out_pooled) {
    *out_sample = NULL;
    *out_buffer = NULL;
    *out_pooled = FALSE;

    for (int i = 0; i < DT_WIN_INPUT_POOL_SIZE; i++) {
        DTWinInputSlot *slot = &video->input_pool[i];
        if (!slot->sample || !slot->buffer) {
            IMFSample *s = NULL;
            IMFMediaBuffer *b = NULL;
            HRESULT hr = MFCreateSample(&s);
            if (SUCCEEDED(hr)) hr = MFCreateMemoryBuffer(bytes, &b);
            if (SUCCEEDED(hr)) hr = IMFSample_AddBuffer(s, b);
            if (FAILED(hr)) {
                if (b) IMFMediaBuffer_Release(b);
                if (s) IMFSample_Release(s);
                return hr;
            }
            slot->sample = s;
            slot->buffer = b;
            slot->cap = bytes;
            *out_sample = s;
            *out_buffer = b;
            *out_pooled = TRUE;
            video->input_pool_hits++;
            return S_OK;
        }
        // Sole ownership check: refcount 1 on sample and 2 on buffer (our pool + sample).
        ULONG s_ref = IMFSample_AddRef(slot->sample);
        IMFSample_Release(slot->sample);
        ULONG b_ref = IMFMediaBuffer_AddRef(slot->buffer);
        IMFMediaBuffer_Release(slot->buffer);
        if (s_ref == 2 && b_ref == 3 && slot->cap >= bytes) {
            *out_sample = slot->sample;
            *out_buffer = slot->buffer;
            *out_pooled = TRUE;
            video->input_pool_hits++;
            return S_OK;
        }
    }

    IMFSample *s = NULL;
    IMFMediaBuffer *b = NULL;
    HRESULT hr = MFCreateSample(&s);
    if (SUCCEEDED(hr)) hr = MFCreateMemoryBuffer(bytes, &b);
    if (SUCCEEDED(hr)) hr = IMFSample_AddBuffer(s, b);
    if (FAILED(hr)) {
        if (b) IMFMediaBuffer_Release(b);
        if (s) IMFSample_Release(s);
        return hr;
    }
    *out_sample = s;
    *out_buffer = b;
    *out_pooled = FALSE;
    video->input_pool_misses++;
    return S_OK;
}

int32_t dt_win_video_input(DTWinVideo *video, int64_t pts, int64_t duration, int number) {
    int pixels = video->width * video->height;
    DWORD bytes = (DWORD)(pixels * 3 / 2);
    IMFSample *sample = NULL;
    IMFMediaBuffer *buffer = NULL;
    BOOL pooled = FALSE;
    BYTE *data = NULL;
    LARGE_INTEGER t0, t1, t2;

    HRESULT hr = dt_win_acquire_input_slot(video, bytes, &sample, &buffer, &pooled);
    if (SUCCEEDED(hr)) hr = IMFMediaBuffer_Lock(buffer, &data, NULL, NULL);
    if (SUCCEEDED(hr)) {
        QueryPerformanceCounter(&t0);
        if (video->test) {
            int num_off = number >> 1;
            for (int y = 0; y < video->height; y++) {
                int y_tile = (y >> 5) + num_off;
                BYTE *row = data + (size_t)y * (size_t)video->width;
                for (int x = 0; x < video->width; x++) {
                    row[x] = (((x >> 5) + y_tile) & 1) ? 188 : 54;
                }
            }
            memset(data + pixels, 128, (size_t)(pixels / 2));
        } else if (video->camera) {
            hr = dt_win_camera_frame(video, data);
        } else if (dt_win_screen(video)) {
            dt_win_nv12(video, data);
        } else {
            hr = E_FAIL;
        }
        QueryPerformanceCounter(&t1);
        uint64_t cap_us = dt_win_qpc_us(video, t0, t1);
        video->cap_us_total += cap_us;
        if (cap_us > video->cap_us_max) video->cap_us_max = cap_us;
        IMFMediaBuffer_Unlock(buffer);
    }
    if (SUCCEEDED(hr)) hr = IMFMediaBuffer_SetCurrentLength(buffer, bytes);
    if (SUCCEEDED(hr)) hr = IMFSample_SetSampleTime(sample, pts);
    if (SUCCEEDED(hr)) hr = IMFSample_SetSampleDuration(sample, duration);
    if (SUCCEEDED(hr)) {
        QueryPerformanceCounter(&t1);
        hr = IMFTransform_ProcessInput(video->encoder, 0, sample, 0);
        QueryPerformanceCounter(&t2);
        uint64_t in_us = dt_win_qpc_us(video, t1, t2);
        video->enc_in_us_total += in_us;
        if (in_us > video->enc_in_us_max) video->enc_in_us_max = in_us;
        if (SUCCEEDED(hr)) {
            video->cap_frames++;
        }
    }
    if (!pooled) {
        if (buffer) IMFMediaBuffer_Release(buffer);
        if (sample) IMFSample_Release(sample);
    }
    return hr;
}

int32_t dt_win_video_output(DTWinVideo *video, const void **data, uint32_t *size, int64_t *pts,
        const void **config, uint32_t *config_size) {
    *data = NULL;
    *size = 0;
    *config = NULL;
    *config_size = 0;

    if (!video->out_info_valid) {
        HRESULT info_hr = IMFTransform_GetOutputStreamInfo(video->encoder, 0, &video->out_info);
        if (FAILED(info_hr)) return info_hr;
        video->out_info_valid = TRUE;
    }

    HRESULT hr = S_OK;
    DWORD status = 0, bytes = 0;
    IMFMediaBuffer *buffer = NULL;
    IMFSample *provided = NULL;
    MFT_OUTPUT_DATA_BUFFER output = {0};

    if (!(video->out_info.dwFlags & MFT_OUTPUT_STREAM_PROVIDES_SAMPLES)) {
        DWORD needed = video->out_info.cbSize ? video->out_info.cbSize : (DWORD)(video->width * video->height * 2);
        if (!video->out_sample || !video->out_buffer || video->out_buffer_cap < needed) {
            if (video->out_buffer) {
                IMFMediaBuffer_Release(video->out_buffer);
                video->out_buffer = NULL;
            }
            if (video->out_sample) {
                IMFSample_Release(video->out_sample);
                video->out_sample = NULL;
            }
            video->out_buffer_cap = 0;
            hr = MFCreateSample(&video->out_sample);
            if (SUCCEEDED(hr)) hr = MFCreateMemoryBuffer(needed, &video->out_buffer);
            if (SUCCEEDED(hr)) hr = IMFSample_AddBuffer(video->out_sample, video->out_buffer);
            if (SUCCEEDED(hr)) {
                video->out_buffer_cap = needed;
            } else {
                if (video->out_buffer) {
                    IMFMediaBuffer_Release(video->out_buffer);
                    video->out_buffer = NULL;
                }
                if (video->out_sample) {
                    IMFSample_Release(video->out_sample);
                    video->out_sample = NULL;
                }
            }
        }
        if (SUCCEEDED(hr)) {
            IMFMediaBuffer_SetCurrentLength(video->out_buffer, 0);
            provided = video->out_sample;
            output.pSample = provided;
        }
    }

    LARGE_INTEGER t0, t1;
    QueryPerformanceCounter(&t0);
    if (SUCCEEDED(hr)) hr = IMFTransform_ProcessOutput(video->encoder, 0, 1, &output, &status);
    QueryPerformanceCounter(&t1);
    uint64_t out_us = dt_win_qpc_us(video, t0, t1);
    video->enc_out_us_total += out_us;
    if (out_us > video->enc_out_us_max) video->enc_out_us_max = out_us;

    if (hr == MF_E_TRANSFORM_NEED_MORE_INPUT) hr = S_FALSE;
    if (hr == S_OK && output.pSample) {
        hr = IMFSample_GetSampleTime(output.pSample, pts);
        if (SUCCEEDED(hr)) hr = IMFSample_ConvertToContiguousBuffer(output.pSample, &buffer);
        BYTE *sample = NULL;
        if (SUCCEEDED(hr)) hr = IMFMediaBuffer_Lock(buffer, &sample, NULL, &bytes);
        if (SUCCEEDED(hr)) {
            if (bytes > video->capacity) {
                BYTE *replacement = realloc(video->encoded, bytes);
                if (!replacement) hr = E_OUTOFMEMORY;
                else {
                    video->encoded = replacement;
                    video->capacity = bytes;
                }
            }
            if (SUCCEEDED(hr) && bytes) {
                memcpy(video->encoded, sample, bytes);
                *data = video->encoded;
                *size = bytes;
                video->enc_packets++;
                video->enc_bytes += bytes;
            }
            IMFMediaBuffer_Unlock(buffer);
        }
    }
    if (output.pEvents) IMFCollection_Release(output.pEvents);
    if (buffer) IMFMediaBuffer_Release(buffer);
    if (output.pSample && output.pSample != provided) IMFSample_Release(output.pSample);
    if (hr == MF_E_TRANSFORM_STREAM_CHANGE) {
        video->out_info_valid = FALSE;
        IMFMediaType *type = NULL;
        hr = IMFTransform_GetOutputAvailableType(video->encoder, 0, 0, &type);
        if (SUCCEEDED(hr)) hr = IMFTransform_SetOutputType(video->encoder, 0, type, 0);
        if (type) IMFMediaType_Release(type);
        if (SUCCEEDED(hr)) return 2; // retry output using the newly negotiated type
    }
    if (*size && !video->configuration) {
        IMFMediaType *type = NULL;
        if (SUCCEEDED(IMFTransform_GetOutputCurrentType(video->encoder, 0, &type))) {
            IMFMediaType_GetAllocatedBlob(type, &MF_MT_MPEG_SEQUENCE_HEADER, &video->configuration, &video->configuration_size);
            IMFMediaType_Release(type);
        }
    }
    *config = video->configuration;
    *config_size = video->configuration_size;
    return hr;
}

void dt_win_dimensions(int *width, int *height) {
    SetProcessDPIAware();
    *width = GetSystemMetrics(SM_CXSCREEN);
    *height = GetSystemMetrics(SM_CYSCREEN);
}
