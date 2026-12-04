#!/usr/bin/env sh
set -eu

SCRIPT_DIR="$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)"
REPO_ROOT="$(CDPATH= cd -- "$SCRIPT_DIR/.." && pwd)"
SRC="$SCRIPT_DIR/word_index.cpp"
OUT_DIR="$REPO_ROOT/lsp/app/build/native"

OS="$(uname -s)"
case "$OS" in
  Darwin)
    JNI_OS_DIR="darwin"
    LIB_NAME="libkoda_wordindex.dylib"
    ;;
  Linux)
    JNI_OS_DIR="linux"
    LIB_NAME="libkoda_wordindex.so"
    ;;
  *)
    echo "Unsupported OS for native WordIndex: $OS" >&2
    exit 1
    ;;
esac

find_jni_include() {
  for candidate in \
    "${JAVA_HOME:-}/include" \
    "/opt/homebrew/opt/openjdk/include" \
    "/opt/homebrew/opt/openjdk@25/include" \
    "/opt/homebrew/opt/openjdk@21/include" \
    "/usr/local/opt/openjdk/include" \
    "/usr/lib/jvm/default-java/include"
  do
    if [ -n "$candidate" ] && [ -f "$candidate/jni.h" ] && [ -d "$candidate/$JNI_OS_DIR" ]; then
      echo "$candidate"
      return 0
    fi
  done

  if [ "$OS" = "Darwin" ] && [ -x /usr/libexec/java_home ]; then
    jh="$(/usr/libexec/java_home 2>/dev/null || true)"
    if [ -n "$jh" ] && [ -f "$jh/include/jni.h" ] && [ -d "$jh/include/$JNI_OS_DIR" ]; then
      echo "$jh/include"
      return 0
    fi
  fi

  for jni in /opt/homebrew/Cellar/openjdk/*/libexec/openjdk.jdk/Contents/Home/include/jni.h /usr/lib/jvm/*/include/jni.h; do
    if [ -f "$jni" ]; then
      dir="$(dirname -- "$jni")"
      if [ -d "$dir/$JNI_OS_DIR" ]; then
        echo "$dir"
        return 0
      fi
    fi
  done

  return 1
}

JNI_INC="$(find_jni_include || true)"
if [ -z "$JNI_INC" ]; then
  echo "Could not locate jni.h (checked JAVA_HOME and standard JDK paths)" >&2
  exit 1
fi

mkdir -p "$OUT_DIR"
OUT_FILE="$OUT_DIR/$LIB_NAME"

c++ -O3 -std=c++20 -shared -fPIC -pthread \
  -I"$JNI_INC" \
  -I"$JNI_INC/$JNI_OS_DIR" \
  "$SRC" \
  -o "$OUT_FILE"

echo "Built $OUT_FILE (JNI headers: $JNI_INC)"
