package main

/*
#include <jni.h>
#include <stdlib.h>

static jstring new_jstring(JNIEnv *env, const char *s) {
    return (*env)->NewStringUTF(env, s ? s : "");
}

static const char *get_jstring(JNIEnv *env, jstring s) {
    if (!s) return NULL;
    return (*env)->GetStringUTFChars(env, s, NULL);
}

static void release_jstring(JNIEnv *env, jstring s, const char *utf) {
    if (s && utf) (*env)->ReleaseStringUTFChars(env, s, utf);
}
*/
import "C"
import (
	"encoding/json"
	"unsafe"
)

const pluginVersion = "flowgate-cli-1.0.0"

//export Java_info_loveyu_mfca_plugin_CliPluginCore_nativeGetVersion
func Java_info_loveyu_mfca_plugin_CliPluginCore_nativeGetVersion(env *C.JNIEnv, obj C.jobject) C.jstring {
	_ = obj
	cs := C.CString(pluginVersion)
	defer C.free(unsafe.Pointer(cs))
	return C.new_jstring(env, cs)
}

//export Java_info_loveyu_mfca_plugin_CliPluginCore_nativeListCommands
func Java_info_loveyu_mfca_plugin_CliPluginCore_nativeListCommands(env *C.JNIEnv, obj C.jobject) C.jstring {
	_ = obj
	raw, _ := json.Marshal(listCommandSpecs())
	cs := C.CString(string(raw))
	defer C.free(unsafe.Pointer(cs))
	return C.new_jstring(env, cs)
}

//export Java_info_loveyu_mfca_plugin_CliPluginCore_nativeStartServer
func Java_info_loveyu_mfca_plugin_CliPluginCore_nativeStartServer(env *C.JNIEnv, obj C.jobject, jSockPath C.jstring) C.jint {
	_ = obj
	cPath := C.get_jstring(env, jSockPath)
	if cPath == nil {
		return -1
	}
	sockPath := C.GoString(cPath)
	C.release_jstring(env, jSockPath, cPath)

	if err := startCliServer(sockPath); err != nil {
		return -2
	}
	return 0
}

//export Java_info_loveyu_mfca_plugin_CliPluginCore_nativeStopServer
func Java_info_loveyu_mfca_plugin_CliPluginCore_nativeStopServer(env *C.JNIEnv, obj C.jobject) {
	_ = env
	_ = obj
	stopCliServer()
}

//export Java_info_loveyu_mfca_plugin_CliPluginCore_nativeIsRunning
func Java_info_loveyu_mfca_plugin_CliPluginCore_nativeIsRunning(env *C.JNIEnv, obj C.jobject) C.jboolean {
	_ = env
	_ = obj
	if isCliServerRunning() {
		return C.JNI_TRUE
	}
	return C.JNI_FALSE
}

func main() {}
