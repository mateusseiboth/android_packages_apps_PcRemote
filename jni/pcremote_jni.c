/*
 * PcRemote: the JNI surface of the server (RemoteNative in Kotlin) and the server's lifecycle.
 *
 * SPDX-License-Identifier: Apache-2.0
 */
#include <pthread.h>
#include <android/log.h>
#include <sys/system_properties.h>
#include <stdio.h>
#include <string.h>

#include <winpr/ntlm.h>
#include <winpr/string.h>
#include <freerdp/log.h>
#include <freerdp/server/shadow.h>
#include <freerdp/settings.h>

#include "pcremote.h"

#define TAG SERVER_TAG("pcremote")
#define LOGCAT_TAG "PcRemote"
#define LOGCAT_FREERDP_TAG "PcRemote/FreeRDP"
#define CALLBACKS "org/lineageos/pcremote/server/ServerCallbacks"

/* Sustained H.264 rate and frame rate: smooth on a local network, light on the encoder. */
#define H264_BIT_RATE 8000000
#define H264_FRAME_RATE 30

PcRemoteJni g_jni = { 0 };
static rdpShadowServer* g_server = NULL;
static pthread_key_t g_envKey;
static pthread_once_t g_envOnce = PTHREAD_ONCE_INIT;

static void detach_thread(void* env)
{
	if (env && g_jni.vm)
		(*g_jni.vm)->DetachCurrentThread(g_jni.vm);
}

static void make_env_key(void)
{
	(void)pthread_key_create(&g_envKey, detach_thread);
}

JNIEnv* pcremote_env(void)
{
	JNIEnv* env = NULL;
	if (!g_jni.vm)
		return NULL;
	if ((*g_jni.vm)->GetEnv(g_jni.vm, (void**)&env, JNI_VERSION_1_6) == JNI_OK)
		return env;
	if ((*g_jni.vm)->AttachCurrentThread(g_jni.vm, &env, NULL) != JNI_OK)
		return NULL;
	(void)pthread_once(&g_envOnce, make_env_key);
	(void)pthread_setspecific(g_envKey, env);
	return env;
}

void pcremote_check(JNIEnv* env)
{
	if (!(*env)->ExceptionCheck(env))
		return;
	(*env)->ExceptionDescribe(env);
	(*env)->ExceptionClear(env);
}

/* WLog levels (TRACE..FATAL) to logcat priorities. */
static const int LOG_PRIORITIES[] = { ANDROID_LOG_VERBOSE, ANDROID_LOG_DEBUG, ANDROID_LOG_INFO,
	                                  ANDROID_LOG_WARN,    ANDROID_LOG_ERROR, ANDROID_LOG_FATAL };

static BOOL wlog_to_logcat(const wLogMessage* msg)
{
	const int priority =
	    (msg->Level < ARRAYSIZE(LOG_PRIORITIES)) ? LOG_PRIORITIES[msg->Level] : ANDROID_LOG_FATAL;
	__android_log_print(priority, LOGCAT_FREERDP_TAG, "[%s] %s",
	                    msg->FunctionName ? msg->FunctionName : "",
	                    msg->TextString ? msg->TextString : "");
	return TRUE;
}

/* FreeRDP's log (WLog) straight to logcat, at INFO, whatever its default appender does. */
static void route_wlog(void)
{
	wLog* root = WLog_GetRoot();
	if (!root)
	{
		__android_log_print(ANDROID_LOG_ERROR, LOGCAT_TAG,
		                    "WinPR logging did not start: FreeRDP cannot accept clients");
		return;
	}
	wLogCallbacks callbacks = { 0 };
	callbacks.message = wlog_to_logcat;
	if (!WLog_SetLogAppenderType(root, WLOG_APPENDER_CALLBACK) ||
	    !WLog_ConfigureAppender(WLog_GetLogAppender(root), "callbacks", &callbacks) ||
	    !WLog_SetLogLevel(root, WLOG_INFO))
		__android_log_print(ANDROID_LOG_WARN, LOGCAT_TAG, "FreeRDP log not routed to logcat");
}

static char* get_string(JNIEnv* env, jstring value)
{
	if (!value)
		return NULL;
	const char* chars = (*env)->GetStringUTFChars(env, value, NULL);
	char* copy = chars ? _strdup(chars) : NULL;
	if (chars)
		(*env)->ReleaseStringUTFChars(env, value, chars);
	return copy;
}

/* NLA only: the shadow server checks the password against the SAM file (NT hash). */
/* H.264 stays off unless this property says otherwise (testing): the platform's software
 * decoder holds pictures back, and clients using it showed a blank session. */
#define H264_PROPERTY "persist.pcremote.h264"
/* The same switch where SELinux lets adb set it and the app read it without policy changes. */
#define H264_DEBUG_PROPERTY "debug.pcremote.h264"

static BOOL is_property_on(const char* name)
{
	char value[PROP_VALUE_MAX] = { 0 };
	(void)__system_property_get(name, value);
	return (strcmp(value, "1") == 0) || (strcmp(value, "true") == 0);
}

static BOOL is_h264_enabled(void)
{
	return is_property_on(H264_PROPERTY) || is_property_on(H264_DEBUG_PROPERTY);
}

static BOOL configure(rdpShadowServer* server, jint port, const char* configDir, const char* sam)
{
	const BOOL h264 = is_h264_enabled();
	android_subsystem_set_trailing(h264);
	__android_log_print(ANDROID_LOG_INFO, LOGCAT_TAG, "H.264 %s (%s, %s)", h264 ? "on" : "off",
	                    H264_PROPERTY, H264_DEBUG_PROPERTY);
	rdpSettings* settings = server->settings;
	server->port = (DWORD)port;
	server->authentication = TRUE;
	server->mayView = TRUE;
	server->mayInteract = TRUE;
	server->h264BitRate = H264_BIT_RATE;
	server->h264FrameRate = H264_FRAME_RATE;
	server->ConfigPath = _strdup(configDir);
	return server->ConfigPath && freerdp_settings_set_bool(settings, FreeRDP_NlaSecurity, TRUE) &&
	       freerdp_settings_set_bool(settings, FreeRDP_TlsSecurity, FALSE) &&
	       freerdp_settings_set_bool(settings, FreeRDP_RdpSecurity, FALSE) &&
	       freerdp_settings_set_bool(settings, FreeRDP_ExtSecurity, FALSE) &&
	       freerdp_settings_set_bool(settings, FreeRDP_UseRdpSecurityLayer, FALSE) &&
	       freerdp_settings_set_string(settings, FreeRDP_NtlmSamFile, sam) &&
	       freerdp_settings_set_bool(settings, FreeRDP_SupportGraphicsPipeline, TRUE) &&
	       freerdp_settings_set_bool(settings, FreeRDP_GfxH264, h264) &&
	       /* AVC444 needs two encodes per frame: the encoder keeps up better with AVC420. */
	       freerdp_settings_set_bool(settings, FreeRDP_GfxAVC444, FALSE) &&
	       freerdp_settings_set_bool(settings, FreeRDP_GfxAVC444v2, FALSE) &&
	       freerdp_settings_set_bool(settings, FreeRDP_GfxProgressive, TRUE) &&
	       freerdp_settings_set_bool(settings, FreeRDP_GfxPlanar, TRUE) &&
	       freerdp_settings_set_bool(settings, FreeRDP_RemoteFxCodec, TRUE) &&
	       freerdp_settings_set_bool(settings, FreeRDP_NSCodec, FALSE);
}

static void stop_server(void)
{
	if (!g_server)
		return;
	(void)shadow_server_stop(g_server);
	(void)shadow_server_uninit(g_server);
	shadow_server_free(g_server);
	g_server = NULL;
	clients_uninit();
}

static jboolean jni_start(JNIEnv* env, jclass cls, jstring configDir, jint port, jstring samFile,
                          jint width, jint height, jobject callbacks)
{
	stop_server();
	if (g_jni.callbacks)
		(*env)->DeleteGlobalRef(env, g_jni.callbacks);
	g_jni.callbacks = (*env)->NewGlobalRef(env, callbacks);

	char* dir = get_string(env, configDir);
	char* sam = get_string(env, samFile);
	clients_init();
	shadow_subsystem_set_entry(ShadowSubsystemEntry);
	android_subsystem_set_size((UINT32)width, (UINT32)height);

	const char* failed = NULL;
	g_server = shadow_server_new();
	if (!g_server || !dir || !sam)
		failed = "allocation";
	else if (!configure(g_server, port, dir, sam))
		failed = "settings";
	else if (shadow_server_init(g_server) < 0)
		failed = "init (certificate, subsystem)";
	else if (shadow_server_start(g_server) < 0)
		failed = "start (listening socket)";
	free(dir);
	free(sam);
	if (failed)
	{
		__android_log_print(ANDROID_LOG_ERROR, LOGCAT_TAG, "server did not start on port %d: %s",
		                    port, failed);
		stop_server();
		return JNI_FALSE;
	}
	__android_log_print(ANDROID_LOG_INFO, LOGCAT_TAG, "server listening on port %d (%dx%d)", port,
	                    width, height);
	return JNI_TRUE;
}

static void jni_stop(JNIEnv* env, jclass cls)
{
	stop_server();
	if (g_jni.callbacks)
		(*env)->DeleteGlobalRef(env, g_jni.callbacks);
	g_jni.callbacks = NULL;
}

static void jni_push_frame(JNIEnv* env, jclass cls, jobject buffer, jint width, jint height,
                           jint stride)
{
	const BYTE* data = (*env)->GetDirectBufferAddress(env, buffer);
	const jlong capacity = (*env)->GetDirectBufferCapacity(env, buffer);
	if (!data || (capacity < (jlong)stride * (height - 1) + (jlong)width * 4))
		return;
	(void)android_subsystem_push_frame(data, (UINT32)width, (UINT32)height, (UINT32)stride);
}

static void jni_push_audio(JNIEnv* env, jclass cls, jbyteArray pcm, jint length)
{
	jbyte* bytes = (*env)->GetPrimitiveArrayCritical(env, pcm, NULL);
	if (!bytes)
		return;
	(void)android_subsystem_push_audio((const BYTE*)bytes, (size_t)length);
	(*env)->ReleasePrimitiveArrayCritical(env, pcm, bytes, JNI_ABORT);
}

static void jni_set_pointer(JNIEnv* env, jclass cls, jintArray argb, jint width, jint height,
                            jint hotX, jint hotY)
{
	jint* pixels = (*env)->GetIntArrayElements(env, argb, NULL);
	if (!pixels)
		return;
	(void)android_subsystem_set_pointer((const UINT32*)pixels, (UINT32)width, (UINT32)height,
	                                    (UINT32)hotX, (UINT32)hotY);
	(*env)->ReleaseIntArrayElements(env, argb, pixels, JNI_ABORT);
}

static void jni_set_clipboard_text(JNIEnv* env, jclass cls, jstring text)
{
	if (!text)
	{
		clients_set_clipboard_text(NULL, 0);
		return;
	}
	const jsize length = (*env)->GetStringLength(env, text);
	WCHAR* units = calloc((size_t)length + 1, sizeof(WCHAR));
	if (!units)
		return;
	(*env)->GetStringRegion(env, text, 0, length, (jchar*)units);
	clients_set_clipboard_text(units, ((size_t)length + 1) * sizeof(WCHAR));
	free(units);
}

static void jni_disconnect(JNIEnv* env, jclass cls, jlong id)
{
	clients_disconnect(id);
}

static void jni_refresh(JNIEnv* env, jclass cls)
{
	android_subsystem_refresh();
}

/* The NT hash of a password (MD4 of its UTF-16LE form) in hex, as the SAM file stores it. */
static jstring jni_nt_hash(JNIEnv* env, jclass cls, jstring password)
{
	const jsize length = (*env)->GetStringLength(env, password);
	WCHAR* units = calloc((size_t)length + 1, sizeof(WCHAR));
	if (!units)
		return NULL;
	(*env)->GetStringRegion(env, password, 0, length, (jchar*)units);
	BYTE hash[16] = { 0 };
	const BOOL ok = NTOWFv1W(units, (UINT32)length * sizeof(WCHAR), hash);
	memset(units, 0, ((size_t)length + 1) * sizeof(WCHAR));
	free(units);
	if (!ok)
		return NULL;
	char hex[33] = { 0 };
	for (size_t i = 0; i < sizeof(hash); i++)
		(void)snprintf(&hex[i * 2], 3, "%02x", hash[i]);
	return (*env)->NewStringUTF(env, hex);
}

static const JNINativeMethod METHODS[] = {
	{ "start", "(Ljava/lang/String;ILjava/lang/String;IIL" CALLBACKS ";)Z", (void*)jni_start },
	{ "stop", "()V", (void*)jni_stop },
	{ "pushFrame", "(Ljava/nio/ByteBuffer;III)V", (void*)jni_push_frame },
	{ "pushAudio", "([BI)V", (void*)jni_push_audio },
	{ "setPointer", "([IIIII)V", (void*)jni_set_pointer },
	{ "setClipboardText", "(Ljava/lang/String;)V", (void*)jni_set_clipboard_text },
	{ "disconnect", "(J)V", (void*)jni_disconnect },
	{ "refresh", "()V", (void*)jni_refresh },
	{ "ntHash", "(Ljava/lang/String;)Ljava/lang/String;", (void*)jni_nt_hash },
};

typedef struct
{
	jmethodID* id;
	const char* name;
	const char* signature;
} Method;

static BOOL find_callbacks(JNIEnv* env)
{
	const Method methods[] = {
		{ &g_jni.onKeyboard, "onKeyboard", "(III)V" },
		{ &g_jni.onUnicode, "onUnicode", "(III)V" },
		{ &g_jni.onMouse, "onMouse", "(III)V" },
		{ &g_jni.onExtendedMouse, "onExtendedMouse", "(III)V" },
		{ &g_jni.onSynchronize, "onSynchronize", "(III)V" },
		{ &g_jni.onClientsChanged, "onClientsChanged", "([Ljava/lang/String;)V" },
		{ &g_jni.onRemoteClipboardText, "onRemoteClipboardText", "(Ljava/lang/String;)V" },
	};
	jclass cls = (*env)->FindClass(env, CALLBACKS);
	if (!cls)
		return FALSE;
	for (size_t i = 0; i < ARRAYSIZE(methods); i++)
	{
		*methods[i].id = (*env)->GetMethodID(env, cls, methods[i].name, methods[i].signature);
		if (!*methods[i].id)
			return FALSE;
	}
	(*env)->DeleteLocalRef(env, cls);
	return TRUE;
}

/* WinPR keeps its own JavaVM pointer (time zone lookup) and defines JNI_OnLoad itself, so the
 * setup runs from RemoteNative's initializer instead. */
extern JavaVM* jniVm;

JNIEXPORT jboolean JNICALL Java_org_lineageos_pcremote_server_RemoteNative_init(JNIEnv* env,
                                                                              jclass cls)
{
	if ((*env)->GetJavaVM(env, &g_jni.vm) != JNI_OK)
		return JNI_FALSE;
	jniVm = g_jni.vm;
	route_wlog();
	if (!find_callbacks(env))
		return JNI_FALSE;
	return ((*env)->RegisterNatives(env, cls, METHODS, ARRAYSIZE(METHODS)) == 0) ? JNI_TRUE
	                                                                             : JNI_FALSE;
}
