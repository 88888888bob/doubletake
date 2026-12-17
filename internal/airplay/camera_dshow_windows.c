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
static const GUID dt_ds_IID_ISampleGrabber = {0x6B652FFF, 0x11FE, 0x4FCE, {0x92, 0xAD, 0x02, 0x66, 0xB5, 0xD7, 0xC7, 0x8F}};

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

struct DTDShowCamera {
    BOOL co_initialized;
    IGraphBuilder *graph;
    ICaptureGraphBuilder2 *builder;
    IBaseFilter *source;
    IBaseFilter *grabber_filter;
    IBaseFilter *null_renderer;
    DT_ISampleGrabber *grabber;
    IMediaControl *control;
    int width;
    int height;
    int bottom_up;
    int pixel_format;
    uint8_t *buf;
    int buf_cap;
};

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
        cam->grabber->lpVtbl->Release(cam->grabber);
        cam->grabber = NULL;
    }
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

int32_t dt_win_dshow_camera_read_frame(DTDShowCamera *cam, uint8_t **out_buf, int *out_size,
        int *out_w, int *out_h, int *out_bottom_up, int *out_fmt) {
    if (!cam || !cam->grabber) return E_POINTER;
    *out_buf = NULL;
    *out_size = 0;

    long size = 0;
    HRESULT hr = cam->grabber->lpVtbl->GetCurrentBuffer(cam->grabber, &size, NULL);
    if (hr == (HRESULT)0x80040227 || size <= 0) { // VFW_E_WRONG_STATE or no frame yet
        return S_FALSE;
    }
    if (FAILED(hr)) return hr;

    if ((int)size > cam->buf_cap) {
        uint8_t *next = realloc(cam->buf, (size_t)size);
        if (!next) return E_OUTOFMEMORY;
        cam->buf = next;
        cam->buf_cap = (int)size;
    }

    long copied = size;
    hr = cam->grabber->lpVtbl->GetCurrentBuffer(cam->grabber, &copied, (long *)cam->buf);
    if (hr == (HRESULT)0x80040227 || copied <= 0) {
        return S_FALSE;
    }
    if (FAILED(hr)) return hr;

    *out_buf = cam->buf;
    *out_size = (int)copied;
    *out_w = cam->width;
    *out_h = cam->height;
    *out_bottom_up = cam->bottom_up;
    *out_fmt = cam->pixel_format;
    return S_OK;
}

void dt_win_dshow_camera_close(DTDShowCamera *cam) {
    if (!cam) return;
    dt_ds_release_graph(cam);
    free(cam->buf);
    if (cam->co_initialized) CoUninitialize();
    free(cam);
}
