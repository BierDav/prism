// Prism's JNI adapter for the vendored enriched-markdown core (README.md).
//
// Upstream binds its parser with fbjni (packages/enriched-markdown-android/
// parser/src/main/cpp/jni/ParserJni.cpp) and its streaming session through the
// React Native adapter (packages/react-native-enriched-markdown/android/src/
// main/cpp/jni-adapter.cpp). This is the same binding in plain JNI: no fbjni,
// no React Native. The library is libprism_markdown.so, built by the Rust
// crate next to it (src/lib.rs), which exports JNI_OnLoad and calls
// prism_markdown_jni_onload below; every native method is registered from
// here, by the Kotlin names upstream uses.

#include "CodeBlockLanguages.hpp"
#include "DocumentStore.hpp"
#include "LatexSpeech.hpp"
#include "MD4CParser.hpp"
#include "StreamingSession.hpp"
#include "Utf16.hpp"

#include <jni.h>

#include <memory>
#include <string>
#include <string_view>

#ifdef __ANDROID__
#include <android/log.h>
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "PrismMarkdownJNI", __VA_ARGS__)
#else
#include <cstdio>
#define LOGE(...) (std::fprintf(stderr, "PrismMarkdownJNI: " __VA_ARGS__), std::fputc('\n', stderr))
#endif

using namespace Markdown;

namespace {

// The Kotlin enum (parser/MarkdownASTNode.kt) has the C++ NodeType's entries
// up to Admonition; a node of a later type (Video) is left out of the tree.
constexpr jint kKotlinNodeTypes = static_cast<jint>(NodeType::Admonition) + 1;

// Null, with an exception pending, when the JVM cannot allocate it.
jstring javaString(JNIEnv *env, std::string_view utf8) {
  std::u16string utf16 = toUtf16(utf8);
  return env->NewString(reinterpret_cast<const jchar *>(utf16.data()), static_cast<jsize>(utf16.size()));
}

std::string utf8String(JNIEnv *env, jstring string) {
  if (!string)
    return {};
  // Prism: longer text is over the parser's budget anyway (MD4CParser.hpp); it is not copied.
  if (static_cast<size_t>(env->GetStringLength(string)) > kMaxMarkdownBytes)
    return {};
  std::u16string utf16(static_cast<size_t>(env->GetStringLength(string)), u'\0');
  env->GetStringRegion(string, 0, static_cast<jsize>(utf16.size()), reinterpret_cast<jchar *>(utf16.data()));
  return toUtf8(utf16);
}

Md4cFlags flagsFromJava(JNIEnv *env, jobject flags) {
  Md4cFlags out;
  // Kotlin's Md4cFlags (parser/Parser.kt) decides; the C++ defaults (math on) do not.
  out.latexMath = false;
  if (!flags)
    return out;
  struct Field {
    bool Md4cFlags::*member;
    const char *name;
  };
  static constexpr Field kFields[] = {
      {&Md4cFlags::underline, "underline"},
      {&Md4cFlags::latexMath, "latexMath"},
      {&Md4cFlags::superscript, "superscript"},
      {&Md4cFlags::subscript, "subscript"},
      {&Md4cFlags::highlight, "highlight"},
      {&Md4cFlags::permissiveAutolinks, "permissiveAutolinks"},
      {&Md4cFlags::hardSoftBreaks, "hardSoftBreaks"},
      {&Md4cFlags::preserveBlankLines, "preserveBlankLines"},
      {&Md4cFlags::preserveWindowsPaths, "preserveWindowsPaths"},
      {&Md4cFlags::admonitions, "admonitions"},
  };
  jclass flagsClass = env->GetObjectClass(flags);
  for (const Field &field : kFields) {
    jfieldID id = env->GetFieldID(flagsClass, field.name, "Z");
    if (!id) {
      env->ExceptionClear();
      continue;
    }
    out.*field.member = env->GetBooleanField(flags, id) == JNI_TRUE;
  }
  env->DeleteLocalRef(flagsClass);
  return out;
}

// Builds the Kotlin MarkdownASTNode tree; the classes and methods are looked
// up once per conversion.
class NodeFactory {
public:
  explicit NodeFactory(JNIEnv *env) : env_(env) {
    ready_ = lookUp();
    if (!ready_) {
      env_->ExceptionClear();
      LOGE("MarkdownASTNode's classes are missing");
    }
  }

  ~NodeFactory() {
    for (jobject ref : {(jobject)nodeClass_, (jobject)mapClass_, (jobject)listClass_, (jobject)nodeTypes_}) {
      if (ref)
        env_->DeleteLocalRef(ref);
    }
  }

  // The Kotlin tree of `node`, or null: then nothing is pending in the JVM, and the whole
  // conversion is given up (a failed allocation, a JNI error, or a tree over the budget).
  jobject convert(const MarkdownASTNode &node) {
    jobject result = create(node, 0);
    if (failed_ || env_->ExceptionCheck()) {
      env_->ExceptionClear();
      if (result)
        env_->DeleteLocalRef(result);
      return nullptr;
    }
    return result;
  }

private:
  // Whether a JNI call failed: an exception is pending, or it returned null.
  bool failedOn(const void *made) {
    if (!made || env_->ExceptionCheck())
      failed_ = true;
    return failed_;
  }

  jobject create(const MarkdownASTNode &node, size_t depth) {
    if (!ready_ || failed_)
      return nullptr;
    // MD4CParser already rejects deeper trees; this keeps the recursion bounded whatever the tree.
    if (depth > kMaxTreeDepth + 4) {
      failed_ = true;
      return nullptr;
    }
    const jint ordinal = static_cast<jint>(node.type);
    if (ordinal < 0 || ordinal >= kKotlinNodeTypes || ordinal >= env_->GetArrayLength(nodeTypes_))
      return nullptr;
    // A frame of local references per level, freed however this level ends.
    if (env_->PushLocalFrame(16) != 0) {
      failed_ = true;
      return nullptr;
    }
    jobject type = env_->GetObjectArrayElement(nodeTypes_, ordinal);
    if (failedOn(type))
      return env_->PopLocalFrame(nullptr);
    jstring content = javaString(env_, node.content);
    if (failedOn(content))
      return env_->PopLocalFrame(nullptr);
    jobject attributes = env_->NewObject(mapClass_, mapInit_);
    if (failedOn(attributes))
      return env_->PopLocalFrame(nullptr);
    for (const auto &[key, value] : node.attributes) {
      jstring k = javaString(env_, key);
      if (failedOn(k))
        return env_->PopLocalFrame(nullptr);
      jstring v = javaString(env_, value);
      if (failedOn(v))
        return env_->PopLocalFrame(nullptr);
      jobject previous = env_->CallObjectMethod(attributes, mapPut_, k, v);
      if (env_->ExceptionCheck()) {
        failed_ = true;
        return env_->PopLocalFrame(nullptr);
      }
      if (previous)
        env_->DeleteLocalRef(previous);
      env_->DeleteLocalRef(k);
      env_->DeleteLocalRef(v);
    }
    jobject children = env_->NewObject(listClass_, listInit_, static_cast<jint>(node.children.size()));
    if (failedOn(children))
      return env_->PopLocalFrame(nullptr);
    for (const auto &child : node.children) {
      if (!child)
        continue;
      jobject javaChild = create(*child, depth + 1);
      if (failed_)
        return env_->PopLocalFrame(nullptr);
      if (javaChild) {
        env_->CallBooleanMethod(children, listAdd_, javaChild);
        env_->DeleteLocalRef(javaChild);
        if (env_->ExceptionCheck()) {
          failed_ = true;
          return env_->PopLocalFrame(nullptr);
        }
      }
    }
    jobject result = env_->NewObject(nodeClass_, nodeInit_, type, content, attributes, children);
    if (failedOn(result))
      return env_->PopLocalFrame(nullptr);
    return env_->PopLocalFrame(result);
  }

  // Whether a lookup succeeded: non-null, and nothing pending (a failed one throws).
  bool found(const void *made) {
    return made && !env_->ExceptionCheck();
  }

  // On false, an exception may be pending: the constructor clears it.
  bool lookUp() {
    nodeClass_ = env_->FindClass("com/swmansion/enriched/markdown/parser/MarkdownASTNode");
    if (!found(nodeClass_))
      return false;
    nodeInit_ = env_->GetMethodID(nodeClass_, "<init>",
                                  "(Lcom/swmansion/enriched/markdown/parser/MarkdownASTNode$NodeType;"
                                  "Ljava/lang/String;Ljava/util/Map;Ljava/util/List;)V");
    if (!found(nodeInit_))
      return false;
    jclass typeClass = env_->FindClass("com/swmansion/enriched/markdown/parser/MarkdownASTNode$NodeType");
    if (!found(typeClass)) {
      if (typeClass)
        env_->DeleteLocalRef(typeClass);
      return false;
    }
    jmethodID values =
        env_->GetStaticMethodID(typeClass, "values", "()[Lcom/swmansion/enriched/markdown/parser/MarkdownASTNode$NodeType;");
    if (found(values))
      nodeTypes_ = static_cast<jobjectArray>(env_->CallStaticObjectMethod(typeClass, values));
    // Freed whatever happened above; checked before the next call into the JVM.
    env_->DeleteLocalRef(typeClass);
    if (!found(nodeTypes_))
      return false;
    mapClass_ = env_->FindClass("java/util/HashMap");
    if (!found(mapClass_))
      return false;
    listClass_ = env_->FindClass("java/util/ArrayList");
    if (!found(listClass_))
      return false;
    mapInit_ = env_->GetMethodID(mapClass_, "<init>", "()V");
    if (!found(mapInit_))
      return false;
    mapPut_ = env_->GetMethodID(mapClass_, "put", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;");
    if (!found(mapPut_))
      return false;
    listInit_ = env_->GetMethodID(listClass_, "<init>", "(I)V");
    if (!found(listInit_))
      return false;
    listAdd_ = env_->GetMethodID(listClass_, "add", "(Ljava/lang/Object;)Z");
    return found(listAdd_);
  }

  JNIEnv *env_;
  bool ready_ = false;
  bool failed_ = false;
  jclass nodeClass_ = nullptr;
  jclass mapClass_ = nullptr;
  jclass listClass_ = nullptr;
  jobjectArray nodeTypes_ = nullptr;
  jmethodID nodeInit_ = nullptr;
  jmethodID mapInit_ = nullptr;
  jmethodID mapPut_ = nullptr;
  jmethodID listInit_ = nullptr;
  jmethodID listAdd_ = nullptr;
};

// Parser.nativeParseMarkdown(String, Md4cFlags): MarkdownASTNode?
jobject parseMarkdown(JNIEnv *env, jclass, jstring markdown, jobject flags) {
  if (!markdown)
    return nullptr;
  try {
    if (static_cast<size_t>(env->GetStringLength(markdown)) > kMaxMarkdownBytes)
      return nullptr;
    const Md4cFlags md4cFlags = flagsFromJava(env, flags);
    if (env->ExceptionCheck()) {
      env->ExceptionClear();
      return nullptr;
    }
    MD4CParser parser;
    auto ast = parser.parse(utf8String(env, markdown), md4cFlags);
    if (!ast)
      return nullptr;
    return NodeFactory(env).convert(*ast);
  } catch (const std::exception &e) {
    LOGE("Exception during parsing: %s", e.what());
  } catch (...) {
    LOGE("Unknown exception during parsing");
  }
  return nullptr;
}

// Parser.nativeRenderableForStreaming(String, Md4cFlags): String?
//
// The core's streaming session (StreamingSession.hpp), as T3's app runs it on
// a message still arriving: what to parse for this state of the stream, its
// unfinished tail repaired (an open `**` closed, a half-typed link held back)
// and a half-arrived table row or media block withheld.
jstring renderableForStreaming(JNIEnv *env, jclass, jstring markdown, jobject flags) {
  if (!markdown)
    return nullptr;
  try {
    if (static_cast<size_t>(env->GetStringLength(markdown)) > kMaxMarkdownBytes)
      return nullptr;
    StreamingOptions options;
    options.flags = flagsFromJava(env, flags);
    if (env->ExceptionCheck()) {
      env->ExceptionClear();
      return nullptr;
    }
    StreamingSnapshot snapshot = DocumentStore::shared().snapshot(utf8String(env, markdown), options);
    jstring result = javaString(env, snapshot.markdown);
    if (env->ExceptionCheck()) {
      env->ExceptionClear();
      return nullptr;
    }
    return result;
  } catch (const std::exception &e) {
    LOGE("Exception during streaming repair: %s", e.what());
  } catch (...) {
    LOGE("Unknown exception during streaming repair");
  }
  return nullptr;
}

// CodeBlockLanguages.nativeDisplayName(String): String
jstring displayName(JNIEnv *env, jclass, jstring language) {
  try {
    return javaString(env, displayNameForLanguage(utf8String(env, language)));
  } catch (...) {
    return language;
  }
}

// LatexSpeech.nativeSpokenForm(String): String
jstring spokenForm(JNIEnv *env, jclass, jstring latex) {
  try {
    return javaString(env, spokenLatex(utf8String(env, latex)));
  } catch (...) {
    return latex;
  }
}

bool registerNatives(JNIEnv *env, const char *className, const JNINativeMethod *methods, jint count) {
  jclass clazz = env->FindClass(className);
  if (!clazz) {
    env->ExceptionClear();
    LOGE("%s is missing", className);
    return false;
  }
  const bool ok = env->RegisterNatives(clazz, methods, count) == JNI_OK;
  if (!ok) {
    env->ExceptionClear();
    LOGE("Could not register the natives of %s", className);
  }
  env->DeleteLocalRef(clazz);
  return ok;
}

} // namespace

extern "C" jint prism_markdown_jni_onload(JavaVM *vm) {
  JNIEnv *env = nullptr;
  if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK)
    return JNI_ERR;

  static const JNINativeMethod parser[] = {
      {const_cast<char *>("nativeParseMarkdown"),
       const_cast<char *>("(Ljava/lang/String;Lcom/swmansion/enriched/markdown/parser/Md4cFlags;)"
                          "Lcom/swmansion/enriched/markdown/parser/MarkdownASTNode;"),
       reinterpret_cast<void *>(parseMarkdown)},
      {const_cast<char *>("nativeRenderableForStreaming"),
       const_cast<char *>("(Ljava/lang/String;Lcom/swmansion/enriched/markdown/parser/Md4cFlags;)Ljava/lang/String;"),
       reinterpret_cast<void *>(renderableForStreaming)},
  };
  static const JNINativeMethod languages[] = {
      {const_cast<char *>("nativeDisplayName"), const_cast<char *>("(Ljava/lang/String;)Ljava/lang/String;"),
       reinterpret_cast<void *>(displayName)},
  };
  static const JNINativeMethod speech[] = {
      {const_cast<char *>("nativeSpokenForm"), const_cast<char *>("(Ljava/lang/String;)Ljava/lang/String;"),
       reinterpret_cast<void *>(spokenForm)},
  };
  // The parser is what the views need; the other two fall back to their input without it.
  if (!registerNatives(env, "com/swmansion/enriched/markdown/parser/Parser", parser, 2))
    return JNI_ERR;
  registerNatives(env, "com/swmansion/enriched/markdown/parser/CodeBlockLanguages", languages, 1);
  registerNatives(env, "com/swmansion/enriched/markdown/parser/LatexSpeech", speech, 1);
  return JNI_VERSION_1_6;
}
