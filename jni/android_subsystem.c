/*
 * PcRemote: the shadow server subsystem for Android.
 *
 * Frames arrive from the app (a mirror of the display, RGBA) into a back buffer; the capture
 * thread swaps it with the front buffer, finds what changed against the shadow surface, copies
 * that and publishes the frame to the clients. Input from clients goes back to the app, which
 * injects it. Sound samples the app captures are broadcast to the clients' sound channels.
 *
 * SPDX-License-Identifier: Apache-2.0
 */
#include <string.h>

#include <winpr/collections.h>
#include <winpr/interlocked.h>
#include <winpr/synch.h>
#include <winpr/thread.h>
#include <freerdp/codec/audio.h>
#include <freerdp/codec/color.h>
#include <freerdp/codec/region.h>
#include <freerdp/log.h>
#include <freerdp/server/shadow.h>

#include "pcremote.h"

#define TAG SERVER_TAG("pcremote.subsystem")

/* What the app's frames are: ImageReader with PixelFormat.RGBA_8888. */
#define FRAME_FORMAT PIXEL_FORMAT_RGBA32

/* Sound the app captures: 44.1 kHz, stereo, 16 bit PCM, which every RDP client plays. */
#define AUDIO_RATE 44100
#define AUDIO_CHANNELS 2
#define AUDIO_BITS 16
#define AUDIO_FRAME_BYTES (AUDIO_CHANNELS * AUDIO_BITS / 8)

typedef struct
{
	rdpShadowSubsystem base; /* must stay first */

	CRITICAL_SECTION frameLock;
	BYTE* back;
	BYTE* front;
	size_t capacity;
	UINT32 frameWidth;
	UINT32 frameHeight;
	BOOL frameReady;
	BOOL refresh;

	UINT32 width;
	UINT32 height;

	HANDLE frameEvent;
	HANDLE stopEvent;
	HANDLE thread;

	AUDIO_FORMAT audioFormat;
	UINT16 audioClock;

	CRITICAL_SECTION pointerLock;
	UINT32* pointer;
	UINT32 pointerWidth;
	UINT32 pointerHeight;
	UINT32 pointerHotX;
	UINT32 pointerHotY;
} AndroidSubsystem;

/* One server runs at a time; the app pushes frames to it. */
static AndroidSubsystem* g_subsystem = NULL;
static UINT32 g_width = 1280;
static BOOL g_trailing = FALSE;
static UINT32 g_height = 720;

/* The first events of each kind in a session are logged at INFO, the rest at DEBUG: enough to
 * see whether input arrives without flooding the log. */
#define INPUT_LOG_LIMIT 5

typedef enum
{
	INPUT_KEY,
	INPUT_MOUSE,
	INPUT_KINDS
} InputKind;

static const char* const INPUT_NAMES[INPUT_KINDS] = { "key", "mouse" };
static volatile LONG g_inputLogged[INPUT_KINDS] = { 0 };
static volatile LONG g_inputDropsLogged = 0;

static void reset_input_log(void)
{
	for (size_t x = 0; x < INPUT_KINDS; x++)
		(void)InterlockedExchange(&g_inputLogged[x], 0);
	(void)InterlockedExchange(&g_inputDropsLogged, 0);
}

static void log_input(InputKind kind, jint flags, jint a, jint b)
{
	const DWORD level =
	    (InterlockedIncrement(&g_inputLogged[kind]) <= INPUT_LOG_LIMIT) ? WLOG_INFO : WLOG_DEBUG;
	WLog_Print(WLog_Get(TAG), level, "%s input flags=0x%04" PRIx32 " %" PRId32 " %" PRId32,
	           INPUT_NAMES[kind], (UINT32)flags, (INT32)a, (INT32)b);
}

static void call_input(jmethodID method, jint flags, jint a, jint b)
{
	JNIEnv* env = pcremote_env();
	if (!env || !g_jni.callbacks)
	{
		if (InterlockedIncrement(&g_inputDropsLogged) == 1)
			WLog_ERR(TAG, "input dropped: %s", env ? "no service callbacks" : "no Java thread");
		return;
	}
	(*env)->CallVoidMethod(env, g_jni.callbacks, method, flags, a, b);
	pcremote_check(env);
}

static BOOL on_synchronize(rdpShadowSubsystem* subsystem, rdpShadowClient* client, UINT32 flags)
{
	call_input(g_jni.onSynchronize, (jint)flags, 0, 0);
	return TRUE;
}

static BOOL on_keyboard(rdpShadowSubsystem* subsystem, rdpShadowClient* client, UINT16 flags,
                        UINT8 code)
{
	log_input(INPUT_KEY, flags, code, 0);
	call_input(g_jni.onKeyboard, flags, code, 0);
	return TRUE;
}

static BOOL on_unicode(rdpShadowSubsystem* subsystem, rdpShadowClient* client, UINT16 flags,
                       UINT16 code)
{
	log_input(INPUT_KEY, flags, code, 0);
	call_input(g_jni.onUnicode, flags, code, 0);
	return TRUE;
}

static BOOL on_mouse(rdpShadowSubsystem* subsystem, rdpShadowClient* client, UINT16 flags,
                     UINT16 x, UINT16 y)
{
	/* Moves would use up the logged events before the first click. */
	if (flags != PTR_FLAGS_MOVE)
		log_input(INPUT_MOUSE, flags, x, y);
	call_input(g_jni.onMouse, flags, x, y);
	return TRUE;
}

static BOOL on_extended_mouse(rdpShadowSubsystem* subsystem, rdpShadowClient* client,
                              UINT16 flags, UINT16 x, UINT16 y)
{
	log_input(INPUT_MOUSE, flags, x, y);
	call_input(g_jni.onExtendedMouse, flags, x, y);
	return TRUE;
}

static BOOL on_client_connect(rdpShadowSubsystem* subsystem, rdpShadowClient* client)
{
	if (!clients_add(client))
		return FALSE;
	reset_input_log();
	clients_send_pointer(client);
	android_subsystem_refresh();
	WLog_INFO(TAG, "client connected, sharing the screen");
	return TRUE;
}

static void on_client_disconnect(rdpShadowSubsystem* subsystem, rdpShadowClient* client)
{
	clients_remove(client);
}

static void fill_monitor(MONITOR_DEF* monitor, UINT32 width, UINT32 height)
{
	monitor->left = 0;
	monitor->top = 0;
	monitor->right = (INT32)width - 1;
	monitor->bottom = (INT32)height - 1;
	monitor->flags = 1;
}

static UINT32 enum_monitors(MONITOR_DEF* monitors, UINT32 maxMonitors)
{
	if (maxMonitors < 1)
		return 0;
	fill_monitor(&monitors[0], g_width, g_height);
	return 1;
}

static void apply_size(AndroidSubsystem* subsystem, UINT32 width, UINT32 height)
{
	subsystem->width = width;
	subsystem->height = height;
	subsystem->base.numMonitors = 1;
	subsystem->base.selectedMonitor = 0;
	fill_monitor(&subsystem->base.monitors[0], width, height);
	fill_monitor(&subsystem->base.virtualScreen, width, height);
}

static int subsystem_init(rdpShadowSubsystem* base)
{
	AndroidSubsystem* subsystem = (AndroidSubsystem*)base;
	apply_size(subsystem, g_width, g_height);

	AUDIO_FORMAT* format = &subsystem->audioFormat;
	format->wFormatTag = WAVE_FORMAT_PCM;
	format->nChannels = AUDIO_CHANNELS;
	format->nSamplesPerSec = AUDIO_RATE;
	format->wBitsPerSample = AUDIO_BITS;
	format->nBlockAlign = AUDIO_FRAME_BYTES;
	format->nAvgBytesPerSec = AUDIO_RATE * AUDIO_FRAME_BYTES;
	base->rdpsndFormats = audio_formats_new(1);
	if (!base->rdpsndFormats || !audio_format_copy(format, &base->rdpsndFormats[0]))
		return -1;
	base->nRdpsndFormats = 1;
	return 1;
}

static int subsystem_uninit(rdpShadowSubsystem* base)
{
	audio_formats_free(base->rdpsndFormats, base->nRdpsndFormats);
	base->rdpsndFormats = NULL;
	base->nRdpsndFormats = 0;
	return 1;
}

/* The front buffer against the surface: copy what changed and tell the clients. */
/* Returns TRUE when a changed frame went out. */
static BOOL publish(AndroidSubsystem* subsystem, BOOL everything)
{
	rdpShadowServer* server = subsystem->base.server;
	rdpShadowSurface* surface = server ? server->surface : NULL;
	if (!surface || !subsystem->front)
		return FALSE;

	const UINT32 stride = subsystem->frameWidth * 4;
	RECTANGLE_16 invalid = { 0 };
	EnterCriticalSection(&surface->lock);
	const RECTANGLE_16 all = { 0, 0, (UINT16)surface->width, (UINT16)surface->height };
	int changed = 1;
	if (everything)
		invalid = all;
	else
		changed = shadow_capture_compare_with_format(surface->data, surface->format,
		                                             surface->scanline, surface->width,
		                                             surface->height, subsystem->front,
		                                             FRAME_FORMAT, stride, &invalid);
	if (changed > 0)
	{
		(void)region16_union_rect(&surface->invalidRegion, &surface->invalidRegion, &invalid);
		(void)region16_intersect_rect(&surface->invalidRegion, &surface->invalidRegion, &all);
		const RECTANGLE_16* box = region16_extents(&surface->invalidRegion);
		(void)freerdp_image_copy_no_overlap(surface->data, surface->format, surface->scanline,
		                                    box->left, box->top, box->right - box->left,
		                                    box->bottom - box->top, subsystem->front,
		                                    FRAME_FORMAT, stride, box->left, box->top, NULL,
		                                    FREERDP_FLIP_NONE);
	}
	const BOOL empty = region16_is_empty(&surface->invalidRegion);
	LeaveCriticalSection(&surface->lock);
	if (changed <= 0 || empty)
		return FALSE;

	/* Waits until every client took the frame: the clients pace the capture. */
	WLog_DBG(TAG, "frame %" PRIu16 "x%" PRIu16 " at %" PRIu16 ",%" PRIu16, invalid.right - invalid.left,
	         invalid.bottom - invalid.top, invalid.left, invalid.top);
	shadow_subsystem_frame_update(&subsystem->base);

	EnterCriticalSection(&surface->lock);
	region16_clear(&surface->invalidRegion);
	LeaveCriticalSection(&surface->lock);
	return TRUE;
}

/* After the screen stops changing, a few frames with a tiny unchanged area: a client decoder
 * that holds pictures back (software H.264 decoders hold two) gets the input it needs to show
 * the last change. Unchanged frames cost a few bytes each. */
#define TRAILING_FRAMES 4
#define TRAILING_INTERVAL_MS 33

static void publish_trailing(AndroidSubsystem* subsystem)
{
	rdpShadowServer* server = subsystem->base.server;
	rdpShadowSurface* surface = server ? server->surface : NULL;
	if (!surface)
		return;
	const RECTANGLE_16 corner = { 0, 0, 16, 16 };
	EnterCriticalSection(&surface->lock);
	(void)region16_union_rect(&surface->invalidRegion, &surface->invalidRegion, &corner);
	LeaveCriticalSection(&surface->lock);
	shadow_subsystem_frame_update(&subsystem->base);
	EnterCriticalSection(&surface->lock);
	region16_clear(&surface->invalidRegion);
	LeaveCriticalSection(&surface->lock);
}

/* A frame of another size: resize the shadow screen first, the clients follow. */
static void follow_size(AndroidSubsystem* subsystem)
{
	if ((subsystem->frameWidth == subsystem->width) && (subsystem->frameHeight == subsystem->height))
		return;
	apply_size(subsystem, subsystem->frameWidth, subsystem->frameHeight);
	if (!shadow_screen_resize(subsystem->base.server->screen))
		WLog_WARN(TAG, "screen resize to %" PRIu32 "x%" PRIu32 " failed", subsystem->width,
		          subsystem->height);
}

static BOOL take_frame(AndroidSubsystem* subsystem, BOOL* everything)
{
	EnterCriticalSection(&subsystem->frameLock);
	const BOOL ready = subsystem->frameReady;
	if (ready)
	{
		BYTE* swap = subsystem->front;
		subsystem->front = subsystem->back;
		subsystem->back = swap;
		subsystem->frameReady = FALSE;
	}
	*everything = subsystem->refresh;
	subsystem->refresh = FALSE;
	LeaveCriticalSection(&subsystem->frameLock);
	return ready || *everything;
}

static void process_messages(AndroidSubsystem* subsystem)
{
	wMessage message = { 0 };
	wMessageQueue* queue = subsystem->base.MsgPipe->In;
	while (MessageQueue_Peek(queue, &message, TRUE))
	{
		if (message.id == SHADOW_MSG_IN_REFRESH_REQUEST_ID)
			android_subsystem_refresh();
		if (message.Free)
			message.Free(&message);
	}
}

static DWORD WINAPI capture_thread(LPVOID arg)
{
	AndroidSubsystem* subsystem = arg;
	HANDLE events[] = { subsystem->stopEvent, subsystem->frameEvent,
		                MessageQueue_Event(subsystem->base.MsgPipe->In) };
	int trailing = 0;

	for (;;)
	{
		const DWORD status = WaitForMultipleObjects(ARRAYSIZE(events), events, FALSE,
		                                            trailing > 0 ? TRAILING_INTERVAL_MS : INFINITE);
		if ((status == WAIT_OBJECT_0) || (status == WAIT_FAILED))
			break;
		if (status == WAIT_TIMEOUT)
		{
			trailing--;
			if (ArrayList_Count(subsystem->base.server->clients) > 0)
				publish_trailing(subsystem);
			continue;
		}
		if (status == WAIT_OBJECT_0 + 2)
		{
			process_messages(subsystem);
			continue;
		}
		(void)ResetEvent(subsystem->frameEvent);

		BOOL everything = FALSE;
		if (!take_frame(subsystem, &everything))
			continue;
		if (ArrayList_Count(subsystem->base.server->clients) < 1)
			continue;
		follow_size(subsystem);
		if (publish(subsystem, everything) && g_trailing)
			trailing = TRAILING_FRAMES;
	}
	return 0;
}

static int subsystem_start(rdpShadowSubsystem* base)
{
	AndroidSubsystem* subsystem = (AndroidSubsystem*)base;
	subsystem->thread = CreateThread(NULL, 0, capture_thread, subsystem, 0, NULL);
	return subsystem->thread ? 1 : -1;
}

static int subsystem_stop(rdpShadowSubsystem* base)
{
	AndroidSubsystem* subsystem = (AndroidSubsystem*)base;
	if (!subsystem->thread)
		return 1;
	(void)SetEvent(subsystem->stopEvent);
	(void)WaitForSingleObject(subsystem->thread, INFINITE);
	(void)CloseHandle(subsystem->thread);
	subsystem->thread = NULL;
	return 1;
}

static void subsystem_free(rdpShadowSubsystem* base)
{
	AndroidSubsystem* subsystem = (AndroidSubsystem*)base;
	if (!subsystem)
		return;
	if (g_subsystem == subsystem)
		g_subsystem = NULL;
	(void)subsystem_stop(base);
	(void)CloseHandle(subsystem->frameEvent);
	(void)CloseHandle(subsystem->stopEvent);
	DeleteCriticalSection(&subsystem->frameLock);
	DeleteCriticalSection(&subsystem->pointerLock);
	free(subsystem->back);
	free(subsystem->front);
	free(subsystem->pointer);
	free(subsystem);
}

static rdpShadowSubsystem* subsystem_new(void)
{
	AndroidSubsystem* subsystem = calloc(1, sizeof(AndroidSubsystem));
	if (!subsystem)
		return NULL;
	if (!InitializeCriticalSectionAndSpinCount(&subsystem->frameLock, 4000) ||
	    !InitializeCriticalSectionAndSpinCount(&subsystem->pointerLock, 4000))
	{
		free(subsystem);
		return NULL;
	}
	subsystem->frameEvent = CreateEvent(NULL, TRUE, FALSE, NULL);
	subsystem->stopEvent = CreateEvent(NULL, TRUE, FALSE, NULL);
	if (!subsystem->frameEvent || !subsystem->stopEvent)
	{
		subsystem_free(&subsystem->base);
		return NULL;
	}

	rdpShadowSubsystem* base = &subsystem->base;
	base->SynchronizeEvent = on_synchronize;
	base->KeyboardEvent = on_keyboard;
	base->UnicodeKeyboardEvent = on_unicode;
	base->MouseEvent = on_mouse;
	base->ExtendedMouseEvent = on_extended_mouse;
	base->ClientConnect = on_client_connect;
	base->ClientDisconnect = on_client_disconnect;
	g_subsystem = subsystem;
	return base;
}

const char* ShadowSubsystemName(void)
{
	return "Android";
}

int ShadowSubsystemEntry(RDP_SHADOW_ENTRY_POINTS* entryPoints)
{
	entryPoints->New = subsystem_new;
	entryPoints->Free = subsystem_free;
	entryPoints->Init = subsystem_init;
	entryPoints->Uninit = subsystem_uninit;
	entryPoints->Start = subsystem_start;
	entryPoints->Stop = subsystem_stop;
	entryPoints->EnumMonitors = enum_monitors;
	return 1;
}

void android_subsystem_set_trailing(BOOL enabled)
{
	g_trailing = enabled;
}

void android_subsystem_set_size(UINT32 width, UINT32 height)
{
	g_width = width;
	g_height = height;
}

void android_subsystem_refresh(void)
{
	AndroidSubsystem* subsystem = g_subsystem;
	if (!subsystem)
		return;
	EnterCriticalSection(&subsystem->frameLock);
	subsystem->refresh = subsystem->front != NULL;
	LeaveCriticalSection(&subsystem->frameLock);
	(void)SetEvent(subsystem->frameEvent);
}

BOOL android_subsystem_push_frame(const BYTE* data, UINT32 width, UINT32 height, UINT32 stride)
{
	AndroidSubsystem* subsystem = g_subsystem;
	if (!subsystem || !data || (width == 0) || (height == 0))
		return FALSE;

	const size_t row = (size_t)width * 4;
	const size_t bytes = row * height;
	EnterCriticalSection(&subsystem->frameLock);
	BOOL rc = TRUE;
	if ((bytes > subsystem->capacity) || (width != subsystem->frameWidth) ||
	    (height != subsystem->frameHeight))
	{
		/* New size: both buffers change, and the next frame is sent whole. */
		BYTE* back = realloc(subsystem->back, bytes);
		BYTE* front = back ? realloc(subsystem->front, bytes) : NULL;
		if (back)
			subsystem->back = back;
		if (front)
			subsystem->front = front;
		rc = back && front;
		if (rc)
		{
			memset(subsystem->front, 0, bytes);
			subsystem->capacity = bytes;
			subsystem->frameWidth = width;
			subsystem->frameHeight = height;
		}
	}
	if (rc)
	{
		for (UINT32 y = 0; y < height; y++)
			memcpy(subsystem->back + y * row, data + (size_t)y * stride, row);
		subsystem->frameReady = TRUE;
	}
	LeaveCriticalSection(&subsystem->frameLock);
	if (rc)
		(void)SetEvent(subsystem->frameEvent);
	return rc;
}

static void free_message(UINT32 id, SHADOW_MSG_OUT* msg)
{
	SHADOW_MSG_OUT_AUDIO_OUT_SAMPLES* samples = (SHADOW_MSG_OUT_AUDIO_OUT_SAMPLES*)msg;
	free(samples->buf);
	free(samples);
}

BOOL android_subsystem_push_audio(const BYTE* pcm, size_t bytes)
{
	AndroidSubsystem* subsystem = g_subsystem;
	if (!subsystem || !pcm || (bytes < AUDIO_FRAME_BYTES))
		return FALSE;
	if (ArrayList_Count(subsystem->base.server->clients) < 1)
		return TRUE;

	SHADOW_MSG_OUT_AUDIO_OUT_SAMPLES* msg = calloc(1, sizeof(SHADOW_MSG_OUT_AUDIO_OUT_SAMPLES));
	if (!msg)
		return FALSE;
	msg->buf = malloc(bytes);
	if (!msg->buf)
	{
		free(msg);
		return FALSE;
	}
	memcpy(msg->buf, pcm, bytes);
	msg->nFrames = bytes / AUDIO_FRAME_BYTES;
	msg->audio_format = &subsystem->audioFormat;
	/* The sound channel's clock is in milliseconds, wrapping at 16 bits. */
	subsystem->audioClock = (UINT16)(subsystem->audioClock + msg->nFrames * 1000 / AUDIO_RATE);
	msg->wTimestamp = subsystem->audioClock;
	msg->common.Free = free_message;
	return shadow_client_boardcast_msg(subsystem->base.server, NULL,
	                                   SHADOW_MSG_OUT_AUDIO_OUT_SAMPLES_ID, &msg->common,
	                                   NULL) >= 0;
}

BOOL android_subsystem_set_pointer(const UINT32* argb, UINT32 width, UINT32 height, UINT32 hotX,
                                   UINT32 hotY)
{
	AndroidSubsystem* subsystem = g_subsystem;
	if (!subsystem || !argb || (width == 0) || (height == 0))
		return FALSE;
	UINT32* copy = malloc((size_t)width * height * 4);
	if (!copy)
		return FALSE;
	memcpy(copy, argb, (size_t)width * height * 4);
	EnterCriticalSection(&subsystem->pointerLock);
	free(subsystem->pointer);
	subsystem->pointer = copy;
	subsystem->pointerWidth = width;
	subsystem->pointerHeight = height;
	subsystem->pointerHotX = hotX;
	subsystem->pointerHotY = hotY;
	LeaveCriticalSection(&subsystem->pointerLock);
	return TRUE;
}

static void free_pointer_message(UINT32 id, SHADOW_MSG_OUT* msg)
{
	SHADOW_MSG_OUT_POINTER_ALPHA_UPDATE* pointer = (SHADOW_MSG_OUT_POINTER_ALPHA_UPDATE*)msg;
	free(pointer->xorMaskData);
	free(pointer->andMaskData);
	free(pointer);
}

/* The app's arrow, sent to a new client: Android cannot tell apps the current cursor shape. */
void clients_send_pointer(rdpShadowClient* client)
{
	AndroidSubsystem* subsystem = g_subsystem;
	if (!subsystem || !client)
		return;

	SHADOW_MSG_OUT_POINTER_ALPHA_UPDATE* msg = calloc(1, sizeof(SHADOW_MSG_OUT_POINTER_ALPHA_UPDATE));
	if (!msg)
		return;
	EnterCriticalSection(&subsystem->pointerLock);
	int rc = -1;
	if (subsystem->pointer)
	{
		msg->xHot = subsystem->pointerHotX;
		msg->yHot = subsystem->pointerHotY;
		msg->width = subsystem->pointerWidth;
		msg->height = subsystem->pointerHeight;
		/* ARGB ints in little endian memory are B, G, R, A; not premultiplied. */
		rc = shadow_subsystem_pointer_convert_alpha_pointer_data_to_format(
		    (const BYTE*)subsystem->pointer, PIXEL_FORMAT_BGRA32, FALSE, msg->width, msg->height,
		    msg);
	}
	LeaveCriticalSection(&subsystem->pointerLock);
	if (rc < 0)
	{
		free(msg);
		return;
	}
	msg->common.Free = free_pointer_message;
	if (!shadow_client_post_msg(client, NULL, SHADOW_MSG_OUT_POINTER_ALPHA_UPDATE_ID, &msg->common,
	                            NULL))
		WLog_WARN(TAG, "pointer shape not queued");
}
