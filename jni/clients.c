/*
 * PcRemote: who is connected, how to put them out, and their clipboard channel.
 *
 * Each client that joined the clipboard channel gets a cliprdr server context. Text the app sets
 * is announced to every client (CF_UNICODETEXT) and sent when one asks; text a client announces
 * is fetched and handed to the app.
 *
 * SPDX-License-Identifier: Apache-2.0
 */
#include <string.h>

#include <winpr/collections.h>
#include <winpr/string.h>
#include <winpr/user.h>
#include <winpr/wtsapi.h>
#include <freerdp/channels/cliprdr.h>
#include <freerdp/log.h>
#include <freerdp/server/cliprdr.h>

#include "pcremote.h"

#define TAG SERVER_TAG("pcremote.clients")

typedef struct
{
	rdpShadowClient* client;
	CliprdrServerContext* cliprdr;
	BOOL clipboardReady;
} Client;

static wArrayList* g_clients = NULL;
static CRITICAL_SECTION g_textLock;
static WCHAR* g_text = NULL;
static size_t g_textBytes = 0;

static void free_client(void* obj)
{
	Client* c = obj;
	if (!c)
		return;
	if (c->cliprdr)
	{
		(void)c->cliprdr->Stop(c->cliprdr);
		cliprdr_server_context_free(c->cliprdr);
	}
	free(c);
}

void clients_init(void)
{
	(void)InitializeCriticalSectionAndSpinCount(&g_textLock, 4000);
	g_clients = ArrayList_New(TRUE);
	if (g_clients)
		ArrayList_Object(g_clients)->fnObjectFree = free_client;
}

void clients_uninit(void)
{
	ArrayList_Free(g_clients);
	g_clients = NULL;
	free(g_text);
	g_text = NULL;
	g_textBytes = 0;
	DeleteCriticalSection(&g_textLock);
}

/* ---- clipboard ---- */

static UINT announce_text(CliprdrServerContext* cliprdr)
{
	CLIPRDR_FORMAT format = { 0 };
	format.formatId = CF_UNICODETEXT;
	CLIPRDR_FORMAT_LIST list = { 0 };
	list.common.msgType = CB_FORMAT_LIST;
	EnterCriticalSection(&g_textLock);
	list.numFormats = g_text ? 1 : 0;
	LeaveCriticalSection(&g_textLock);
	list.formats = &format;
	return cliprdr->ServerFormatList(cliprdr, &list);
}

static UINT on_client_capabilities(CliprdrServerContext* cliprdr,
                                   const CLIPRDR_CAPABILITIES* capabilities)
{
	Client* c = cliprdr->custom;
	c->clipboardReady = TRUE;
	return announce_text(cliprdr);
}

static UINT on_client_format_list(CliprdrServerContext* cliprdr, const CLIPRDR_FORMAT_LIST* list)
{
	CLIPRDR_FORMAT_LIST_RESPONSE response = { 0 };
	response.common.msgType = CB_FORMAT_LIST_RESPONSE;
	response.common.msgFlags = CB_RESPONSE_OK;
	const UINT rc = cliprdr->ServerFormatListResponse(cliprdr, &response);
	if (rc != CHANNEL_RC_OK)
		return rc;

	for (UINT32 i = 0; i < list->numFormats; i++)
	{
		if (list->formats[i].formatId != CF_UNICODETEXT)
			continue;
		CLIPRDR_FORMAT_DATA_REQUEST request = { 0 };
		request.common.msgType = CB_FORMAT_DATA_REQUEST;
		request.requestedFormatId = CF_UNICODETEXT;
		return cliprdr->ServerFormatDataRequest(cliprdr, &request);
	}
	return CHANNEL_RC_OK;
}

static UINT on_client_format_list_response(CliprdrServerContext* cliprdr,
                                           const CLIPRDR_FORMAT_LIST_RESPONSE* response)
{
	return CHANNEL_RC_OK;
}

static UINT on_client_format_data_request(CliprdrServerContext* cliprdr,
                                          const CLIPRDR_FORMAT_DATA_REQUEST* request)
{
	CLIPRDR_FORMAT_DATA_RESPONSE response = { 0 };
	response.common.msgType = CB_FORMAT_DATA_RESPONSE;
	EnterCriticalSection(&g_textLock);
	const BOOL has = g_text && (request->requestedFormatId == CF_UNICODETEXT);
	response.common.msgFlags = has ? CB_RESPONSE_OK : CB_RESPONSE_FAIL;
	response.common.dataLen = has ? (UINT32)g_textBytes : 0;
	response.requestedFormatData = has ? (const BYTE*)g_text : NULL;
	const UINT rc = cliprdr->ServerFormatDataResponse(cliprdr, &response);
	LeaveCriticalSection(&g_textLock);
	return rc;
}

static UINT on_client_format_data_response(CliprdrServerContext* cliprdr,
                                           const CLIPRDR_FORMAT_DATA_RESPONSE* response)
{
	if ((response->common.msgFlags & CB_RESPONSE_FAIL) || !response->requestedFormatData)
		return CHANNEL_RC_OK;

	JNIEnv* env = pcremote_env();
	if (!env || !g_jni.callbacks)
		return CHANNEL_RC_OK;
	size_t units = response->common.dataLen / sizeof(WCHAR);
	const jchar* chars = (const jchar*)response->requestedFormatData;
	while ((units > 0) && (chars[units - 1] == 0))
		units--;
	jstring text = (*env)->NewString(env, chars, (jsize)units);
	if (text)
	{
		(*env)->CallVoidMethod(env, g_jni.callbacks, g_jni.onRemoteClipboardText, text);
		pcremote_check(env);
		(*env)->DeleteLocalRef(env, text);
	}
	return CHANNEL_RC_OK;
}

static CliprdrServerContext* open_clipboard(Client* c)
{
	rdpShadowClient* client = c->client;
	if (!WTSVirtualChannelManagerIsChannelJoined(client->vcm, CLIPRDR_SVC_CHANNEL_NAME))
	{
		WLog_INFO(TAG, "the client has no clipboard channel");
		return NULL;
	}
	CliprdrServerContext* cliprdr = cliprdr_server_context_new(client->vcm);
	if (!cliprdr)
	{
		WLog_WARN(TAG, "clipboard: no memory, the session goes on without it");
		return NULL;
	}
	cliprdr->custom = c;
	cliprdr->rdpcontext = &client->context;
	cliprdr->useLongFormatNames = TRUE;
	cliprdr->autoInitializationSequence = TRUE;
	cliprdr->ClientCapabilities = on_client_capabilities;
	cliprdr->ClientFormatList = on_client_format_list;
	cliprdr->ClientFormatListResponse = on_client_format_list_response;
	cliprdr->ClientFormatDataRequest = on_client_format_data_request;
	cliprdr->ClientFormatDataResponse = on_client_format_data_response;
	const UINT rc = cliprdr->Start(cliprdr);
	if (rc != CHANNEL_RC_OK)
	{
		WLog_WARN(TAG, "clipboard did not start (0x%08" PRIx32 "), the session goes on without it",
		          rc);
		cliprdr_server_context_free(cliprdr);
		return NULL;
	}
	WLog_INFO(TAG, "clipboard ready");
	return cliprdr;
}

void clients_set_clipboard_text(const WCHAR* text, size_t bytes)
{
	EnterCriticalSection(&g_textLock);
	free(g_text);
	g_text = NULL;
	g_textBytes = 0;
	if (text && (bytes > 0))
	{
		g_text = malloc(bytes);
		if (g_text)
		{
			memcpy(g_text, text, bytes);
			g_textBytes = bytes;
		}
	}
	LeaveCriticalSection(&g_textLock);

	if (!g_clients)
		return;
	ArrayList_Lock(g_clients);
	for (size_t i = 0; i < ArrayList_Count(g_clients); i++)
	{
		Client* c = ArrayList_GetItem(g_clients, i);
		if (c->cliprdr && c->clipboardReady)
			(void)announce_text(c->cliprdr);
	}
	ArrayList_Unlock(g_clients);
}

/* ---- the list ---- */

BOOL clients_add(rdpShadowClient* client)
{
	Client* c = calloc(1, sizeof(Client));
	if (!c)
	{
		WLog_ERR(TAG, "client: no memory");
		return FALSE;
	}
	c->client = client;
	c->cliprdr = open_clipboard(c);
	if (!g_clients || !ArrayList_Append(g_clients, c))
	{
		WLog_ERR(TAG, "client list %s", g_clients ? "full (no memory)" : "missing (clients_init)");
		free_client(c);
		return FALSE;
	}
	clients_notify();
	return TRUE;
}

void clients_remove(rdpShadowClient* client)
{
	if (!g_clients)
		return;
	ArrayList_Lock(g_clients);
	for (size_t i = 0; i < ArrayList_Count(g_clients); i++)
	{
		Client* c = ArrayList_GetItem(g_clients, i);
		if (c->client == client)
		{
			(void)ArrayList_RemoveAt(g_clients, i);
			break;
		}
	}
	ArrayList_Unlock(g_clients);
	clients_notify();
}

void clients_disconnect(jlong id)
{
	if (!g_clients)
		return;
	ArrayList_Lock(g_clients);
	for (size_t i = 0; i < ArrayList_Count(g_clients); i++)
	{
		Client* c = ArrayList_GetItem(g_clients, i);
		if ((jlong)(intptr_t)c->client == id)
			(void)MessageQueue_PostQuit(c->client->MsgQueue, 0);
	}
	ArrayList_Unlock(g_clients);
}

/* Tells the app who is connected: "<id>|<address>|<user>" per client. */
void clients_notify(void)
{
	JNIEnv* env = pcremote_env();
	if (!env || !g_jni.callbacks || !g_clients)
		return;
	if ((*env)->PushLocalFrame(env, 32) != 0)
		return;

	ArrayList_Lock(g_clients);
	const size_t count = ArrayList_Count(g_clients);
	jclass stringClass = (*env)->FindClass(env, "java/lang/String");
	jobjectArray list = (*env)->NewObjectArray(env, (jsize)count, stringClass, NULL);
	for (size_t i = 0; list && (i < count); i++)
	{
		Client* c = ArrayList_GetItem(g_clients, i);
		freerdp_peer* peer = c->client->context.peer;
		const char* user = freerdp_settings_get_string(c->client->context.settings, FreeRDP_Username);
		char line[512] = { 0 };
		(void)_snprintf(line, sizeof(line), "%" PRId64 "|%s|%s", (int64_t)(intptr_t)c->client,
		                peer ? peer->hostname : "", user ? user : "");
		(*env)->SetObjectArrayElement(env, list, (jsize)i, (*env)->NewStringUTF(env, line));
	}
	ArrayList_Unlock(g_clients);

	(*env)->CallVoidMethod(env, g_jni.callbacks, g_jni.onClientsChanged, list);
	pcremote_check(env);
	(*env)->PopLocalFrame(env, NULL);
}
