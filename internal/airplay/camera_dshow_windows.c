//go:build cgo && no_gstreamer

#define COBJMACROS
#include <windows.h>
#include <objbase.h>
#include <oleauto.h>
#include <dshow.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <wchar.h>

#include "camera_dshow_windows.h"

static const GUID dt_ds_CLSID_SystemDeviceEnum = {0x62BE5D10, 0x60EB, 0x11D0, {0xBD, 0x3B, 0x00, 0xA0, 0xC9, 0x11, 0xCE, 0x86}};
static const GUID dt_ds_CLSID_VideoInputDeviceCategory = {0x860BB310, 0x5D01, 0x11D0, {0xBD, 0x3B, 0x00, 0xA0, 0xC9, 0x11, 0xCE, 0x86}};
static const GUID dt_ds_CLSID_FilterGraph = {0xE436EBB3, 0x524F, 0x11CE, {0x9F, 0x53, 0x00, 0x20, 0xAF, 0x0B, 0xA7, 0x70}};
static const GUID dt_ds_CLSID_CaptureGraphBuilder2 = {0xBF87B6E1, 0x8C27, 0x11D0, {0xB3, 0xF0, 0x00, 0xAA, 0x00, 0x37, 0x61, 0xC5}};
static const GUID dt_ds_CLSID_SampleGrabber = {0xC1F400A0, 0x3F08, 0x11D3, {0x9F, 0x0B, 0x00, 0x60, 0x08, 0x03, 0x9E, 0x37}};
static const GUID dt_ds_CLSID_NullRenderer = {0xC1F400A4, 0x3F08, 0x11D3, {0x9F, 0x0B, 0x00, 0x60, 0x08, 0x03, 0x9E, 0x37}};
static const GUID dt_ds_IID_IUnknown = {0x00000000, 0x0000, 0x0000, {0xC0, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x46}};
static const GUID dt_ds_IID_ISampleGrabber = {0x6B652FFF, 0x11FE, 0x4FCE, {0x92, 0xAD, 0x02, 0x66, 0xB5, 0xD7, 0xC7, 0x8F}};
static const GUID dt_ds_IID_ISampleGrabberCB = {0x0579154A, 0x2B53, 0x4994, {0xB0, 0xD0, 0xE7, 0x73, 0x14, 0x8E, 0xFF, 0x85}};

#define DT_DS_MAX_FRAME_BYTES (64 * 1024 * 1024)

static const GUID dt_ds_GUID_NULL = {0x00000000, 0x0000, 0x0000, {0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00}};
static const GUID dt_ds_MEDIATYPE_Video = {0x73646976, 0x0000, 0x0010, {0x80, 0x00, 0x00, 0xAA, 0x00, 0x38, 0x9B, 0x71}};
static const GUID dt_ds_MEDIASUBTYPE_RGB24 = {0xE436EB7D, 0x524F, 0x11CE, {0x9F, 0x53, 0x00, 0x20, 0xAF, 0x0B, 0xA7, 0x70}};
static const GUID dt_ds_MEDIASUBTYPE_RGB32 = {0xE436EB7E, 0x524F, 0x11CE, {0x9F, 0x53, 0x00, 0x20, 0xAF, 0x0B, 0xA7, 0x70}};
static const GUID dt_ds_MEDIASUBTYPE_NV12 = {0x3231564E, 0x0000, 0x0010, {0x80, 0x00, 0x00, 0xAA, 0x00, 0x38, 0x9B, 0x71}};
static const GUID dt_ds_MEDIASUBTYPE_YUY2 = {0x32595559, 0x0000, 0x0010, {0x80, 0x00, 0x00, 0xAA, 0x00, 0x38, 0x9B, 0x71}};
static const GUID dt_ds_MEDIASUBTYPE_I420 = {0x30323449, 0x0000, 0x0010, {0x80, 0x00, 0x00, 0xAA, 0x00, 0x38, 0x9B, 0x71}};
static const GUID dt_ds_MEDIASUBTYPE_IYUV = {0x56555949, 0x0000, 0x0010, {0x80, 0x00, 0x00, 0xAA, 0x00, 0x38, 0x9B, 0x71}};
static const GUID dt_ds_FORMAT_VideoInfo = {0x05589F80, 0xC356, 0x11CE, {0xBF, 0x01, 0x00, 0xAA, 0x00, 0x55, 0x59, 0x5A}};
static const GUID dt_ds_FORMAT_VideoInfo2 = {0xF72A76A0, 0xEB0A, 0x11D0, {0xAC, 0xE4, 0x00, 0x00, 0xC0, 0xCC, 0x16, 0xBA}};
static const GUID dt_ds_PIN_CATEGORY_CAPTURE = {0xFB6C4281, 0x0353, 0x11D1, {0x90, 0x5F, 0x00, 0x00, 0xC0, 0xCC, 0x16, 0xBA}};

static const GUID dt_ds_IID_ICreateDevEnum = {0x29840822, 0x5B84, 0x11D0, {0xBD, 0x3B, 0x00, 0xA0, 0xC9, 0x11, 0xCE, 0x86}};
static const GUID dt_ds_IID_IPropertyBag = {0x55272A00, 0x42CB, 0x11CE, {0x81, 0x35, 0x00, 0xAA, 0x00, 0x4B, 0xB8, 0x51}};
static const GUID dt_ds_IID_IBaseFilter = {0x56A86895, 0x0AD4, 0x11CE, {0xB0, 0x3A, 0x00, 0x20, 0xAF, 0x0B, 0xA7, 0x70}};
static const GUID dt_ds_IID_IGraphBuilder = {0x56A868A9, 0x0AD4, 0x11CE, {0xB0, 0x3A, 0x00, 0x20, 0xAF, 0x0B, 0xA7, 0x70}};
static const GUID dt_ds_IID_ICaptureGraphBuilder2 = {0x93E5A4E0, 0x2D50, 0x11D2, {0xAB, 0xFA, 0x00, 0xA0, 0xC9, 0xC6, 0xE3, 0x8D}};
static const GUID dt_ds_IID_IMediaControl = {0x56A868B1, 0x0AD4, 0x11CE, {0xB0, 0x3A, 0x00, 0x20, 0xAF, 0x0B, 0xA7, 0x70}};

typedef struct DT_ISampleGrabber DT_ISampleGrabber;

typedef struct DT_ISampleGrabberVtbl {
    BEGIN_INTERFACE
    HRESULT (STDMETHODCALLTYPE *QueryInterface)(DT_ISampleGrabber *This, REFIID riid, void **ppvObject);
    ULONG (STDMETHODCALLTYPE *AddRef)(DT_ISampleGrabber *This);
    ULONG (STDMETHODCALLTYPE *Release)(DT_ISampleGrabber *This);
    HRESULT (STDMETHODCALLTYPE *SetOneShot)(DT_ISampleGrabber *This, BOOL OneShot);
    HRESULT (STDMETHODCALLTYPE *SetMediaType)(DT_ISampleGrabber *This, const AM_MEDIA_TYPE *pType);
    HRESULT (STDMETHODCALLTYPE *GetConnectedMediaType)(DT_ISampleGrabber *This, AM_MEDIA_TYPE *pType);
    HRESULT (STDMETHODCALLTYPE *SetBufferSamples)(DT_ISampleGrabber *This, BOOL BufferThem);
    HRESULT (STDMETHODCALLTYPE *GetCurrentBuffer)(DT_ISampleGrabber *This, long *pBufferSize, long *pBuffer);
    HRESULT (STDMETHODCALLTYPE *GetCurrentSample)(DT_ISampleGrabber *This, IMediaSample **ppSample);
    HRESULT (STDMETHODCALLTYPE *SetCallback)(DT_ISampleGrabber *This, void *pCallback, long WhichMethodToCallback);
    END_INTERFACE
} DT_ISampleGrabberVtbl;

struct DT_ISampleGrabber {
    const DT_ISampleGrabberVtbl *lpVtbl;
};

typedef struct DT_VIDEOINFOHEADER2_MIN {
    RECT rcSource;
    RECT rcTarget;
    DWORD dwBitRate;
    DWORD dwBitErrorRate;
    REFERENCE_TIME AvgTimePerFrame;
    DWORD dwInterlaceFlags;
    DWORD dwCopyProtectFlags;
    DWORD dwPictAspectRatioX;
    DWORD dwPictAspectRatioY;
    DWORD dwControlFlags;
    DWORD dwReserved2;
    BITMAPINFOHEADER bmiHeader;
} DT_VIDEOINFOHEADER2_MIN;

typedef struct DT_ISampleGrabberCB DT_ISampleGrabberCB;

typedef struct DT_ISampleGrabberCBVtbl {
    BEGIN_INTERFACE
    HRESULT (STDMETHODCALLTYPE *QueryInterface)(DT_ISampleGrabberCB *This, REFIID riid, void **ppvObject);
    ULONG (STDMETHODCALLTYPE *AddRef)(DT_ISampleGrabberCB *This);
    ULONG (STDMETHODCALLTYPE *Release)(DT_ISampleGrabberCB *This);
    HRESULT (STDMETHODCALLTYPE *SampleCB)(DT_ISampleGrabberCB *This, double SampleTime, IMediaSample *pSample);
    HRESULT (STDMETHODCALLTYPE *BufferCB)(DT_ISampleGrabberCB *This, double SampleTime, BYTE *pBuffer, long BufferLen);
    END_INTERFACE
} DT_ISampleGrabberCBVtbl;

struct DT_ISampleGrabberCB {
    const DT_ISampleGrabberCBVtbl *lpVtbl;
    volatile LONG refcount;
    CRITICAL_SECTION cs;
    DTDShowCamera *cam;
};

struct DTDShowCamera {
    BOOL co_initialized;
    IGraphBuilder *graph;
    ICaptureGraphBuilder2 *builder;
    IBaseFilter *source;
    IBaseFilter *grabber_filter;
    IBaseFilter *null_renderer;
    DT_ISampleGrabber *grabber;
    IMediaControl *control;
    DT_ISampleGrabberCB *cb;
    BOOL use_callback;
    HANDLE frame_event;
    CRITICAL_SECTION data_cs;
    int width;
    int height;
    int bottom_up;
    int pixel_format;
    // Triple-buffer slots for lock-minimal callback delivery:
    // producer owns write_idx, consumer owns read_idx, data_cs swaps with ready_idx.
    // Fallback GetCurrentBuffer polling mode uses slot 0 only.
    uint8_t *buf[3];
    int buf_cap[3];
    int slot_size[3];
    int write_idx;
    int ready_idx;
    int read_idx;
    BOOL ready_new;
    uint64_t frames_received;
    uint64_t frames_dropped;
};

static void dt_ds_cb_push_frame(DTDShowCamera *cam, const BYTE *pBuffer, long buffer_len) {
    int w = cam->write_idx;
    if ((int)buffer_len > cam->buf_cap[w]) {
        uint8_t *next = realloc(cam->buf[w], (size_t)buffer_len);
        if (!next) {
            EnterCriticalSection(&cam->data_cs);
            cam->frames_dropped++;
            LeaveCriticalSection(&cam->data_cs);
            return;
        }
        cam->buf[w] = next;
        cam->buf_cap[w] = (int)buffer_len;
    }
    memcpy(cam->buf[w], pBuffer, (size_t)buffer_len);
    cam->slot_size[w] = (int)buffer_len;

    EnterCriticalSection(&cam->data_cs);
    if (cam->ready_new) {
        cam->frames_dropped++;
    }
    int prev_ready = cam->ready_idx;
    cam->ready_idx = w;
    cam->write_idx = prev_ready;
    cam->ready_new = TRUE;
    cam->frames_received++;
    LeaveCriticalSection(&cam->data_cs);

    if (cam->frame_event) {
        SetEvent(cam->frame_event);
    }
}

static HRESULT STDMETHODCALLTYPE dt_ds_cb_query_interface(DT_ISampleGrabberCB *This, REFIID riid, void **ppvObject) {
    if (!ppvObject) return E_POINTER;
    if (IsEqualGUID(riid, &dt_ds_IID_IUnknown) || IsEqualGUID(riid, &dt_ds_IID_ISampleGrabberCB)) {
        *ppvObject = This;
        InterlockedIncrement(&This->refcount);
        return S_OK;
    }
    *ppvObject = NULL;
    return E_NOINTERFACE;
}

static ULONG STDMETHODCALLTYPE dt_ds_cb_add_ref(DT_ISampleGrabberCB *This) {
    return (ULONG)InterlockedIncrement(&This->refcount);
}

static ULONG STDMETHODCALLTYPE dt_ds_cb_release(DT_ISampleGrabberCB *This) {
    LONG refs = InterlockedDecrement(&This->refcount);
    if (refs == 0) {
        DeleteCriticalSection(&This->cs);
        free(This);
    }
    return (ULONG)refs;
}

static HRESULT STDMETHODCALLTYPE dt_ds_cb_sample_cb(DT_ISampleGrabberCB *This, double SampleTime, IMediaSample *pSample) {
    (void)This;
    (void)SampleTime;
    (void)pSample;
    return E_NOTIMPL;
}

static HRESULT STDMETHODCALLTYPE dt_ds_cb_buffer_cb(DT_ISampleGrabberCB *This, double SampleTime, BYTE *pBuffer, long BufferLen) {
    (void)SampleTime;
    if (!pBuffer || BufferLen <= 0 || BufferLen > DT_DS_MAX_FRAME_BYTES) {
        return S_OK;
    }
    EnterCriticalSection(&This->cs);
    DTDShowCamera *cam = This->cam;
    if (cam) {
        dt_ds_cb_push_frame(cam, pBuffer, BufferLen);
    }
    LeaveCriticalSection(&This->cs);
    return S_OK;
}

static const DT_ISampleGrabberCBVtbl dt_ds_cb_vtbl = {
    dt_ds_cb_query_interface,
    dt_ds_cb_add_ref,
    dt_ds_cb_release,
    dt_ds_cb_sample_cb,
    dt_ds_cb_buffer_cb,
};

static DT_ISampleGrabberCB *dt_ds_cb_create(DTDShowCamera *cam) {
    DT_ISampleGrabberCB *cb = calloc(1, sizeof(*cb));
    if (!cb) return NULL;
    cb->lpVtbl = &dt_ds_cb_vtbl;
    cb->refcount = 1;
    cb->cam = cam;
    InitializeCriticalSection(&cb->cs);
    return cb;
}

static char *dt_ds_utf16_to_utf8(const WCHAR *ws) {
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

static WCHAR *dt_ds_utf8_to_utf16(const char *s) {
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

static char *dt_ds_strdup(const char *s) {
    if (!s) return NULL;
    size_t len = strlen(s);
    char *out = malloc(len + 1);
    if (!out) return NULL;
    memcpy(out, s, len + 1);
    return out;
}

static char *dt_ds_make_prefixed_id(const char *raw) {
    if (!raw || !raw[0]) return NULL;
    size_t len = strlen(raw);
    char *out = malloc(6 + len + 1);
    if (!out) return NULL;
    memcpy(out, "dshow:", 6);
    memcpy(out + 6, raw, len + 1);
    return out;
}

static void dt_ds_free_media_type(AM_MEDIA_TYPE *mt) {
    if (!mt) return;
    if (mt->cbFormat != 0 && mt->pbFormat != NULL) {
        CoTaskMemFree(mt->pbFormat);
        mt->cbFormat = 0;
        mt->pbFormat = NULL;
    }
    if (mt->pUnk != NULL) {
        IUnknown_Release(mt->pUnk);
        mt->pUnk = NULL;
    }
}

static HRESULT dt_ds_read_prop_bstr(IPropertyBag *bag, const WCHAR *prop_name, WCHAR **out_str) {
    *out_str = NULL;
    VARIANT var;
    VariantInit(&var);
    HRESULT hr = IPropertyBag_Read(bag, prop_name, &var, NULL);
    if (SUCCEEDED(hr) && V_VT(&var) == VT_BSTR && V_BSTR(&var) != NULL) {
        size_t len = wcslen(V_BSTR(&var));
        WCHAR *copy = malloc((len + 1) * sizeof(WCHAR));
        if (copy) {
            memcpy(copy, V_BSTR(&var), (len + 1) * sizeof(WCHAR));
            *out_str = copy;
        } else {
            hr = E_OUTOFMEMORY;
        }
    } else if (SUCCEEDED(hr)) {
        hr = E_FAIL;
    }
    VariantClear(&var);
    return hr;
}

void dt_win_dshow_camera_list_free(DTDShowCameraInfo *items, int count) {
    if (!items) return;
    for (int i = 0; i < count; i++) {
        free(items[i].id);
        free(items[i].name);
        free(items[i].device_path);
    }
    free(items);
}

int32_t dt_win_dshow_camera_list(DTDShowCameraInfo **out_items, int *out_count) {
    *out_items = NULL;
    *out_count = 0;

    BOOL co_init = FALSE;
    HRESULT hr = CoInitializeEx(NULL, COINIT_MULTITHREADED);
    if (hr == RPC_E_CHANGED_MODE) {
        hr = S_OK;
    } else if (SUCCEEDED(hr)) {
        co_init = TRUE;
    } else {
        return hr;
    }

    ICreateDevEnum *dev_enum = NULL;
    IEnumMoniker *enum_moniker = NULL;
    IBindCtx *bind_ctx = NULL;
    DTDShowCameraInfo *items = NULL;
    int count = 0;
    int cap = 0;

    hr = CoCreateInstance(&dt_ds_CLSID_SystemDeviceEnum, NULL, CLSCTX_INPROC_SERVER,
        &dt_ds_IID_ICreateDevEnum, (void **)&dev_enum);
    if (FAILED(hr)) goto done;

    hr = ICreateDevEnum_CreateClassEnumerator(dev_enum, &dt_ds_CLSID_VideoInputDeviceCategory, &enum_moniker, 0);
    if (hr == S_FALSE || !enum_moniker) {
        hr = S_OK;
        goto done;
    }
    if (FAILED(hr)) goto done;

    hr = CreateBindCtx(0, &bind_ctx);
    if (FAILED(hr) || !bind_ctx) goto done;

    IMoniker *moniker = NULL;
    while (IEnumMoniker_Next(enum_moniker, 1, &moniker, NULL) == S_OK) {
        IPropertyBag *bag = NULL;
        WCHAR *w_name = NULL;
        WCHAR *w_path = NULL;
        LPOLESTR w_disp = NULL;

        if (SUCCEEDED(IMoniker_BindToStorage(moniker, bind_ctx, NULL, &dt_ds_IID_IPropertyBag, (void **)&bag))) {
            dt_ds_read_prop_bstr(bag, L"FriendlyName", &w_name);
            dt_ds_read_prop_bstr(bag, L"DevicePath", &w_path);
            IPropertyBag_Release(bag);
        }
        IMoniker_GetDisplayName(moniker, bind_ctx, NULL, &w_disp);

        char *name = dt_ds_utf16_to_utf8(w_name);
        char *path = dt_ds_utf16_to_utf8(w_path);
        char *disp = dt_ds_utf16_to_utf8(w_disp);

        const char *id_base = (disp && disp[0]) ? disp : ((path && path[0]) ? path : name);
        char *id = dt_ds_make_prefixed_id(id_base);
        if (id && (name || id_base)) {
            if (count == cap) {
                int new_cap = cap == 0 ? 8 : cap * 2;
                DTDShowCameraInfo *next = realloc(items, (size_t)new_cap * sizeof(*items));
                if (next) {
                    items = next;
                    cap = new_cap;
                } else {
                    free(id);
                    id = NULL;
                }
            }
            if (id) {
                items[count].id = id;
                items[count].name = name ? name : dt_ds_strdup(id_base);
                items[count].device_path = path;
                name = NULL;
                path = NULL;
                count++;
            }
        } else {
            free(id);
        }

        free(name);
        free(path);
        free(disp);
        free(w_name);
        free(w_path);
        if (w_disp) CoTaskMemFree(w_disp);
        IMoniker_Release(moniker);
        moniker = NULL;
    }

    *out_items = items;
    *out_count = count;
    items = NULL;
    hr = S_OK;

done:
    if (items) dt_win_dshow_camera_list_free(items, count);
    if (bind_ctx) IBindCtx_Release(bind_ctx);
    if (enum_moniker) IEnumMoniker_Release(enum_moniker);
    if (dev_enum) ICreateDevEnum_Release(dev_enum);
    if (co_init) CoUninitialize();
    return hr;
}

static HRESULT dt_ds_bind_source(const WCHAR *target, IBaseFilter **out_source) {
    *out_source = NULL;
    ICreateDevEnum *dev_enum = NULL;
    IEnumMoniker *enum_moniker = NULL;
    IBindCtx *bind_ctx = NULL;

    HRESULT hr = CoCreateInstance(&dt_ds_CLSID_SystemDeviceEnum, NULL, CLSCTX_INPROC_SERVER,
        &dt_ds_IID_ICreateDevEnum, (void **)&dev_enum);
    if (FAILED(hr)) return hr;

    hr = ICreateDevEnum_CreateClassEnumerator(dev_enum, &dt_ds_CLSID_VideoInputDeviceCategory, &enum_moniker, 0);
    if (hr == S_FALSE || !enum_moniker) {
        ICreateDevEnum_Release(dev_enum);
        return HRESULT_FROM_WIN32(ERROR_NOT_FOUND);
    }
    if (FAILED(hr)) {
        ICreateDevEnum_Release(dev_enum);
        return hr;
    }

    hr = CreateBindCtx(0, &bind_ctx);
    if (FAILED(hr) || !bind_ctx) {
        IEnumMoniker_Release(enum_moniker);
        ICreateDevEnum_Release(dev_enum);
        return FAILED(hr) ? hr : E_FAIL;
    }

    IMoniker *best_name_match = NULL;
    IMoniker *moniker = NULL;
    BOOL matched_exact = FALSE;
    while (IEnumMoniker_Next(enum_moniker, 1, &moniker, NULL) == S_OK) {
        IPropertyBag *bag = NULL;
        WCHAR *w_name = NULL;
        WCHAR *w_path = NULL;
        LPOLESTR w_disp = NULL;

        if (SUCCEEDED(IMoniker_BindToStorage(moniker, bind_ctx, NULL, &dt_ds_IID_IPropertyBag, (void **)&bag))) {
            dt_ds_read_prop_bstr(bag, L"FriendlyName", &w_name);
            dt_ds_read_prop_bstr(bag, L"DevicePath", &w_path);
            IPropertyBag_Release(bag);
        }
        IMoniker_GetDisplayName(moniker, bind_ctx, NULL, &w_disp);

        if ((w_disp && _wcsicmp(w_disp, target) == 0) || (w_path && _wcsicmp(w_path, target) == 0)) {
            hr = IMoniker_BindToObject(moniker, bind_ctx, NULL, &dt_ds_IID_IBaseFilter, (void **)out_source);
            matched_exact = TRUE;
        } else if (!best_name_match && w_name && _wcsicmp(w_name, target) == 0) {
            IMoniker_AddRef(moniker);
            best_name_match = moniker;
        }

        free(w_name);
        free(w_path);
        if (w_disp) CoTaskMemFree(w_disp);
        IMoniker_Release(moniker);
        moniker = NULL;
        if (matched_exact) break;
    }

    if (!matched_exact) {
        if (best_name_match) {
            hr = IMoniker_BindToObject(best_name_match, bind_ctx, NULL, &dt_ds_IID_IBaseFilter, (void **)out_source);
        } else {
            hr = HRESULT_FROM_WIN32(ERROR_NOT_FOUND);
        }
    }

    if (best_name_match) IMoniker_Release(best_name_match);
    if (bind_ctx) IBindCtx_Release(bind_ctx);
    IEnumMoniker_Release(enum_moniker);
    ICreateDevEnum_Release(dev_enum);
    return hr;
}

static int dt_ds_map_subtype(const GUID *sub) {
    if (IsEqualGUID(sub, &dt_ds_MEDIASUBTYPE_RGB24)) return DT_DS_FMT_RGB24;
    if (IsEqualGUID(sub, &dt_ds_MEDIASUBTYPE_RGB32)) return DT_DS_FMT_RGB32;
    if (IsEqualGUID(sub, &dt_ds_MEDIASUBTYPE_NV12)) return DT_DS_FMT_NV12;
    if (IsEqualGUID(sub, &dt_ds_MEDIASUBTYPE_YUY2)) return DT_DS_FMT_YUY2;
    if (IsEqualGUID(sub, &dt_ds_MEDIASUBTYPE_I420) || IsEqualGUID(sub, &dt_ds_MEDIASUBTYPE_IYUV)) return DT_DS_FMT_I420;
    return -1;
}

static void dt_ds_release_graph(DTDShowCamera *cam) {
    if (!cam) return;
    if (cam->control) {
        IMediaControl_Stop(cam->control);
        IMediaControl_Release(cam->control);
        cam->control = NULL;
    }
    if (cam->grabber) {
        if (cam->use_callback) {
            cam->grabber->lpVtbl->SetCallback(cam->grabber, NULL, 1);
        }
        cam->grabber->lpVtbl->Release(cam->grabber);
        cam->grabber = NULL;
    }
    if (cam->cb) {
        // Null out cam under cb->cs so any late/in-flight BufferCB cannot touch freed memory.
        EnterCriticalSection(&cam->cb->cs);
        cam->cb->cam = NULL;
        LeaveCriticalSection(&cam->cb->cs);
        cam->cb->lpVtbl->Release(cam->cb);
        cam->cb = NULL;
    }
    cam->use_callback = FALSE;
    if (cam->null_renderer) {
        IBaseFilter_Release(cam->null_renderer);
        cam->null_renderer = NULL;
    }
    if (cam->grabber_filter) {
        IBaseFilter_Release(cam->grabber_filter);
        cam->grabber_filter = NULL;
    }
    if (cam->source) {
        IBaseFilter_Release(cam->source);
        cam->source = NULL;
    }
    if (cam->builder) {
        ICaptureGraphBuilder2_Release(cam->builder);
        cam->builder = NULL;
    }
    if (cam->graph) {
        IGraphBuilder_Release(cam->graph);
        cam->graph = NULL;
    }
}

static HRESULT dt_ds_build_graph(DTDShowCamera *cam, const WCHAR *w_target, const GUID *req_subtype) {
    HRESULT hr = dt_ds_bind_source(w_target, &cam->source);
    if (FAILED(hr)) return hr;

    hr = CoCreateInstance(&dt_ds_CLSID_FilterGraph, NULL, CLSCTX_INPROC_SERVER,
        &dt_ds_IID_IGraphBuilder, (void **)&cam->graph);
    if (FAILED(hr)) return hr;

    hr = CoCreateInstance(&dt_ds_CLSID_CaptureGraphBuilder2, NULL, CLSCTX_INPROC_SERVER,
        &dt_ds_IID_ICaptureGraphBuilder2, (void **)&cam->builder);
    if (FAILED(hr)) return hr;

    hr = ICaptureGraphBuilder2_SetFiltergraph(cam->builder, cam->graph);
    if (FAILED(hr)) return hr;

    hr = CoCreateInstance(&dt_ds_CLSID_SampleGrabber, NULL, CLSCTX_INPROC_SERVER,
        &dt_ds_IID_IBaseFilter, (void **)&cam->grabber_filter);
    if (FAILED(hr)) return hr;

    hr = IBaseFilter_QueryInterface(cam->grabber_filter, &dt_ds_IID_ISampleGrabber, (void **)&cam->grabber);
    if (FAILED(hr)) return hr;

    hr = CoCreateInstance(&dt_ds_CLSID_NullRenderer, NULL, CLSCTX_INPROC_SERVER,
        &dt_ds_IID_IBaseFilter, (void **)&cam->null_renderer);
    if (FAILED(hr)) return hr;

    hr = IGraphBuilder_AddFilter(cam->graph, cam->source, L"VideoSource");
    if (FAILED(hr)) return hr;
    hr = IGraphBuilder_AddFilter(cam->graph, cam->grabber_filter, L"SampleGrabber");
    if (FAILED(hr)) return hr;
    hr = IGraphBuilder_AddFilter(cam->graph, cam->null_renderer, L"NullRenderer");
    if (FAILED(hr)) return hr;

    AM_MEDIA_TYPE req_mt;
    ZeroMemory(&req_mt, sizeof(req_mt));
    req_mt.majortype = dt_ds_MEDIATYPE_Video;
    req_mt.subtype = *req_subtype;
    hr = cam->grabber->lpVtbl->SetMediaType(cam->grabber, &req_mt);
    if (FAILED(hr)) return hr;
    hr = cam->grabber->lpVtbl->SetOneShot(cam->grabber, FALSE);
    if (FAILED(hr)) return hr;
    hr = cam->grabber->lpVtbl->SetBufferSamples(cam->grabber, TRUE);
    if (FAILED(hr)) return hr;

    hr = ICaptureGraphBuilder2_RenderStream(cam->builder, &dt_ds_PIN_CATEGORY_CAPTURE,
        &dt_ds_MEDIATYPE_Video, (IUnknown *)cam->source, cam->grabber_filter, cam->null_renderer);
    if (FAILED(hr)) {
        // Virtual cameras such as OBS Virtual Camera may expose an uncategorized output pin.
        hr = ICaptureGraphBuilder2_RenderStream(cam->builder, NULL,
            &dt_ds_MEDIATYPE_Video, (IUnknown *)cam->source, cam->grabber_filter, cam->null_renderer);
    }
    if (FAILED(hr)) return hr;

    AM_MEDIA_TYPE conn_mt;
    ZeroMemory(&conn_mt, sizeof(conn_mt));
    hr = cam->grabber->lpVtbl->GetConnectedMediaType(cam->grabber, &conn_mt);
    if (SUCCEEDED(hr)) {
        const BITMAPINFOHEADER *bmi = NULL;
        if (IsEqualGUID(&conn_mt.formattype, &dt_ds_FORMAT_VideoInfo) &&
                conn_mt.cbFormat >= sizeof(VIDEOINFOHEADER) && conn_mt.pbFormat) {
            bmi = &((const VIDEOINFOHEADER *)conn_mt.pbFormat)->bmiHeader;
        } else if (IsEqualGUID(&conn_mt.formattype, &dt_ds_FORMAT_VideoInfo2) &&
                conn_mt.cbFormat >= sizeof(DT_VIDEOINFOHEADER2_MIN) && conn_mt.pbFormat) {
            bmi = &((const DT_VIDEOINFOHEADER2_MIN *)conn_mt.pbFormat)->bmiHeader;
        }
        cam->pixel_format = dt_ds_map_subtype(&conn_mt.subtype);
        if (!bmi || bmi->biWidth < 2 || bmi->biHeight == 0) {
            hr = E_FAIL;
        } else {
            cam->width = (int)bmi->biWidth;
            cam->bottom_up = bmi->biHeight > 0 ? 1 : 0;
            cam->height = bmi->biHeight > 0 ? (int)bmi->biHeight : (int)(-bmi->biHeight);
            if (cam->height < 2) hr = E_FAIL;
        }
        dt_ds_free_media_type(&conn_mt);
    }
    return hr;
}

DTDShowCamera *dt_win_dshow_camera_open(const char *selector, int target_w, int target_h,
        int *out_w, int *out_h, int *out_bottom_up, int *out_fmt, int32_t *status) {
    (void)target_w;
    (void)target_h;
    *out_w = 0;
    *out_h = 0;
    *out_bottom_up = 1;
    *out_fmt = DT_DS_FMT_RGB24;
    *status = E_FAIL;

    if (!selector || !selector[0]) {
        *status = E_INVALIDARG;
        return NULL;
    }
    WCHAR *w_target = dt_ds_utf8_to_utf16(selector);
    if (!w_target) {
        *status = E_OUTOFMEMORY;
        return NULL;
    }

    BOOL co_init = FALSE;
    HRESULT hr = CoInitializeEx(NULL, COINIT_MULTITHREADED);
    if (hr == RPC_E_CHANGED_MODE) {
        hr = S_OK;
    } else if (SUCCEEDED(hr)) {
        co_init = TRUE;
    } else {
        free(w_target);
        *status = hr;
        return NULL;
    }

    DTDShowCamera *cam = calloc(1, sizeof(*cam));
    if (!cam) {
        if (co_init) CoUninitialize();
        free(w_target);
        *status = E_OUTOFMEMORY;
        return NULL;
    }
    cam->co_initialized = co_init;
    cam->pixel_format = -1;
    cam->write_idx = 0;
    cam->ready_idx = 1;
    cam->read_idx = 2;
    InitializeCriticalSection(&cam->data_cs);
    cam->frame_event = CreateEventW(NULL, FALSE, FALSE, NULL);

    // Prefer native uncompressed format (e.g. NV12 on OBS Virtual Camera) to avoid
    // broken system color-space converters that produce VFW_E_WRONG_STATE on RGB24.
    hr = dt_ds_build_graph(cam, w_target, &dt_ds_GUID_NULL);
    if (SUCCEEDED(hr) && cam->pixel_format < 0) {
        dt_ds_release_graph(cam);
        hr = dt_ds_build_graph(cam, w_target, &dt_ds_MEDIASUBTYPE_RGB24);
    }
    free(w_target);
    if (FAILED(hr)) goto fail;
    if (cam->pixel_format < 0) {
        hr = E_FAIL;
        goto fail;
    }

    // Attach triple-buffered BufferCB callback to eliminate polling GetCurrentBuffer copies
    // and skip redundant color conversion on unchanged frames. Fall back to polling if rejected.
    cam->cb = dt_ds_cb_create(cam);
    if (cam->cb) {
        HRESULT cb_hr = cam->grabber->lpVtbl->SetCallback(cam->grabber, cam->cb, 1);
        if (SUCCEEDED(cb_hr)) {
            cam->grabber->lpVtbl->SetBufferSamples(cam->grabber, FALSE);
            cam->use_callback = TRUE;
        } else {
            EnterCriticalSection(&cam->cb->cs);
            cam->cb->cam = NULL;
            LeaveCriticalSection(&cam->cb->cs);
            cam->cb->lpVtbl->Release(cam->cb);
            cam->cb = NULL;
        }
    }

    hr = IGraphBuilder_QueryInterface(cam->graph, &dt_ds_IID_IMediaControl, (void **)&cam->control);
    if (FAILED(hr)) goto fail;

    hr = IMediaControl_Run(cam->control);
    if (FAILED(hr)) goto fail;

    *out_w = cam->width;
    *out_h = cam->height;
    *out_bottom_up = cam->bottom_up;
    *out_fmt = cam->pixel_format;
    *status = S_OK;
    return cam;

fail:
    *status = hr;
    dt_win_dshow_camera_close(cam);
    return NULL;
}

int32_t dt_win_dshow_camera_wait_frame(DTDShowCamera *cam, uint32_t timeout_ms) {
    if (!cam) return E_POINTER;
    if (cam->use_callback && cam->frame_event) {
        EnterCriticalSection(&cam->data_cs);
        BOOL ready = cam->ready_new;
        LeaveCriticalSection(&cam->data_cs);
        if (ready) return S_OK;
        DWORD w = WaitForSingleObject(cam->frame_event, (DWORD)timeout_ms);
        return w == WAIT_OBJECT_0 ? S_OK : S_FALSE;
    }
    Sleep(timeout_ms < 5 ? (DWORD)timeout_ms : 5);
    return S_FALSE;
}

int32_t dt_win_dshow_camera_read_frame(DTDShowCamera *cam, uint8_t **out_buf, int *out_size,
        int *out_w, int *out_h, int *out_bottom_up, int *out_fmt) {
    if (!cam || !cam->grabber) return E_POINTER;
    *out_buf = NULL;
    *out_size = 0;

    if (cam->use_callback) {
        EnterCriticalSection(&cam->data_cs);
        if (!cam->ready_new) {
            LeaveCriticalSection(&cam->data_cs);
            return S_FALSE;
        }
        int prev_ready = cam->ready_idx;
        cam->ready_idx = cam->read_idx;
        cam->read_idx = prev_ready;
        cam->ready_new = FALSE;
        int idx = cam->read_idx;
        int sz = cam->slot_size[idx];
        LeaveCriticalSection(&cam->data_cs);

        if (sz <= 0 || !cam->buf[idx]) {
            return S_FALSE;
        }
        *out_buf = cam->buf[idx];
        *out_size = sz;
        *out_w = cam->width;
        *out_h = cam->height;
        *out_bottom_up = cam->bottom_up;
        *out_fmt = cam->pixel_format;
        return S_OK;
    }

    long size = 0;
    HRESULT hr = cam->grabber->lpVtbl->GetCurrentBuffer(cam->grabber, &size, NULL);
    if (hr == (HRESULT)0x80040227 || size <= 0) { // VFW_E_WRONG_STATE or no frame yet
        return S_FALSE;
    }
    if (FAILED(hr)) return hr;
    if (size > DT_DS_MAX_FRAME_BYTES) return E_OUTOFMEMORY;

    if ((int)size > cam->buf_cap[0]) {
        uint8_t *next = realloc(cam->buf[0], (size_t)size);
        if (!next) return E_OUTOFMEMORY;
        cam->buf[0] = next;
        cam->buf_cap[0] = (int)size;
    }

    long copied = size;
    hr = cam->grabber->lpVtbl->GetCurrentBuffer(cam->grabber, &copied, (long *)cam->buf[0]);
    if (hr == (HRESULT)0x80040227 || copied <= 0) {
        return S_FALSE;
    }
    if (FAILED(hr)) return hr;

    cam->frames_received++;
    *out_buf = cam->buf[0];
    *out_size = (int)copied;
    *out_w = cam->width;
    *out_h = cam->height;
    *out_bottom_up = cam->bottom_up;
    *out_fmt = cam->pixel_format;
    return S_OK;
}

void dt_win_dshow_camera_get_stats(DTDShowCamera *cam, uint64_t *out_received,
        uint64_t *out_dropped, int *out_use_callback) {
    if (!cam) {
        if (out_received) *out_received = 0;
        if (out_dropped) *out_dropped = 0;
        if (out_use_callback) *out_use_callback = 0;
        return;
    }
    EnterCriticalSection(&cam->data_cs);
    if (out_received) *out_received = cam->frames_received;
    if (out_dropped) *out_dropped = cam->frames_dropped;
    LeaveCriticalSection(&cam->data_cs);
    if (out_use_callback) *out_use_callback = cam->use_callback ? 1 : 0;
}

void dt_win_dshow_camera_close(DTDShowCamera *cam) {
    if (!cam) return;
    dt_ds_release_graph(cam);
    if (cam->frame_event) {
        CloseHandle(cam->frame_event);
        cam->frame_event = NULL;
    }
    DeleteCriticalSection(&cam->data_cs);
    for (int i = 0; i < 3; i++) {
        free(cam->buf[i]);
        cam->buf[i] = NULL;
    }
    if (cam->co_initialized) CoUninitialize();
    free(cam);
}
