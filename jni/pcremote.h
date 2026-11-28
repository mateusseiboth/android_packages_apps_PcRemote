/*
 * PcRemote: the RDP server of LineageOS for PCs, on FreeRDP's shadow server.
 *
 * The app captures the screen, injects input and moves clipboard and sound; this library runs
 * FreeRDP's shadow server with an Android subsystem (android_subsystem.c) that takes the frames
 * the app pushes and hands client input back to it.
 *
 * SPDX-License-Identifier: Apache-2.0
 */
#ifndef PCREMOTE_H
#define PCREMOTE_H

#include <jni.h>

#include <winpr/wtypes.h>
#include <freerdp/server/shadow.h>

/* Kotlin's ServerCallbacks, called from FreeRDP's threads. */
typedef struct
{
	JavaVM* vm;
	jobject callbacks;
	jmethodID onKeyboard;
	jmethodID onUnicode;
	jmethodID onMouse;
	jmethodID onExtendedMouse;
	jmethodID onSynchronize;
	jmethodID onClientsChanged;
	jmethodID onRemoteClipboardText;
} PcRemoteJni;

extern PcRemoteJni g_jni;

/* The JNIEnv of the calling thread, attached for the thread's lifetime on first use. */
JNIEnv* pcremote_env(void);
void pcremote_check(JNIEnv* env);

/* Subsystem (android_subsystem.c). */
int ShadowSubsystemEntry(RDP_SHADOW_ENTRY_POINTS* entryPoints);
const char* ShadowSubsystemName(void);
BOOL android_subsystem_push_frame(const BYTE* data, UINT32 width, UINT32 height, UINT32 stride);
BOOL android_subsystem_push_audio(const BYTE* pcm, size_t bytes);
BOOL android_subsystem_set_pointer(const UINT32* argb, UINT32 width, UINT32 height, UINT32 hotX,
                                   UINT32 hotY);
void android_subsystem_set_size(UINT32 width, UINT32 height);
/* Trailing unchanged frames after each change, for H.264 clients whose decoder lags. */
void android_subsystem_set_trailing(BOOL enabled);
void android_subsystem_refresh(void);

/* Connected clients and their clipboards (clients.c). */
void clients_init(void);
void clients_uninit(void);
BOOL clients_add(rdpShadowClient* client);
void clients_remove(rdpShadowClient* client);
void clients_disconnect(jlong id);
void clients_set_clipboard_text(const WCHAR* text, size_t bytes);
void clients_notify(void);
void clients_send_pointer(rdpShadowClient* client);

#endif /* PCREMOTE_H */
