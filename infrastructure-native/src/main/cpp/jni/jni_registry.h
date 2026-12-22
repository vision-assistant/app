#pragma once

#include <jni.h>
#include <string>
#include "runtime/native_registry.h"

namespace va_native {

std::string jstrToStd(JNIEnv* env, jstring js);
jstring toJString(JNIEnv* env, const std::string& utf8);

}  // namespace va_native
