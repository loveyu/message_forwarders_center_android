#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
NDK_DIR="${FLOWGATE_ANDROID_NDK_DIR:-$REPO_ROOT/app/build/tools/android-ndk/r27c}"
NDK_BIN="$NDK_DIR/toolchains/llvm/prebuilt/linux-x86_64/bin"

WORK_ROOT="${ZSH_BUILD_WORK_DIR:-$REPO_ROOT/app/build/tools/zsh-build}"
OUT_ROOT="${1:-$REPO_ROOT/app/build/generated/jniLibs/zsh}"
ABIS="${ZSH_ABIS:-arm64-v8a x86_64}"

NCURSES_VER="6.5"
ZSH_VER="5.9"
NCURSES_TARBALL="ncurses-${NCURSES_VER}.tar.gz"
ZSH_TARBALL="zsh-${ZSH_VER}.tar.xz"

if [[ ! -x "$NDK_BIN/aarch64-linux-android33-clang" ]]; then
  echo "未找到 Android NDK r27c: $NDK_BIN" >&2
  exit 1
fi

SRC_CACHE="$WORK_ROOT/downloads"
mkdir -p "$SRC_CACHE" "$OUT_ROOT"

download_with_fallback() {
  local dest="$1"
  shift
  if [[ -s "$dest" ]]; then
    return 0
  fi
  local tmp="${dest}.part"
  for url in "$@"; do
    echo "Downloading $url ..."
    if curl -fL --retry 3 --connect-timeout 15 "$url" -o "$tmp"; then
      mv "$tmp" "$dest"
      return 0
    fi
  done
  rm -f "$tmp"
  echo "下载失败: $dest" >&2
  return 1
}

download_with_fallback "$SRC_CACHE/$NCURSES_TARBALL" \
  "https://mirrors.tuna.tsinghua.edu.cn/gnu/ncurses/$NCURSES_TARBALL" \
  "https://ftp.gnu.org/gnu/ncurses/$NCURSES_TARBALL" \
  "https://invisible-mirror.net/archives/$NCURSES_TARBALL"

download_with_fallback "$SRC_CACHE/$ZSH_TARBALL" \
  "https://sourceforge.net/projects/zsh/files/zsh/${ZSH_VER}/${ZSH_TARBALL}/download" \
  "https://www.zsh.org/pub/${ZSH_TARBALL}" \
  "https://mirrors.ustc.edu.cn/gentoo/distfiles/9b/${ZSH_TARBALL}"

JOBS="$(nproc 2>/dev/null || echo 4)"

build_for_abi() {
  local abi="$1"
  local host_triple cc_prefix
  case "$abi" in
    arm64-v8a)
      host_triple="aarch64-linux-android"
      cc_prefix="aarch64-linux-android33"
      ;;
    x86_64)
      host_triple="x86_64-linux-android"
      cc_prefix="x86_64-linux-android33"
      ;;
    *)
      echo "不支持的 ABI: $abi" >&2
      exit 1
      ;;
  esac

  local abi_out="$OUT_ROOT/$abi/libzsh.so"
  if [[ -s "$abi_out" && "${ZSH_FORCE_REBUILD:-0}" != "1" ]]; then
    echo "=== [$abi] libzsh.so already up-to-date ==="
    return 0
  fi

  local abi_work="$WORK_ROOT/$abi"
  local prefix="$abi_work/sysroot"
  rm -rf "$abi_work"
  mkdir -p "$abi_work" "$prefix" "$OUT_ROOT/$abi"

  export CC="$NDK_BIN/${cc_prefix}-clang"
  export AR="$NDK_BIN/llvm-ar"
  export RANLIB="$NDK_BIN/llvm-ranlib"
  export STRIP="$NDK_BIN/llvm-strip"
  export NM="$NDK_BIN/llvm-nm"

  echo "=== [$abi] Building static ncurses ${NCURSES_VER} ==="
  tar -xzf "$SRC_CACHE/$NCURSES_TARBALL" -C "$abi_work"
  pushd "$abi_work/ncurses-${NCURSES_VER}" >/dev/null
  ./configure \
    --host="$host_triple" \
    --prefix="$prefix" \
    --without-shared \
    --with-normal \
    --without-debug \
    --without-cxx \
    --without-cxx-binding \
    --without-ada \
    --without-manpages \
    --without-progs \
    --without-tests \
    --without-termlib \
    --enable-widec \
    --with-fallbacks=xterm-256color,xterm,dumb \
    CFLAGS="-O2 -fPIE -fPIC" \
    CPPFLAGS="-P"
  make -j"$JOBS" libs
  make install.libs install.includes
  popd >/dev/null

  echo "=== [$abi] Building static-module zsh ${ZSH_VER} ==="
  tar -xJf "$SRC_CACHE/$ZSH_TARBALL" -C "$abi_work"
  pushd "$abi_work/zsh-${ZSH_VER}" >/dev/null

  # Android Bionic + Clang 18 兼容参数
  local zsh_cflags="-O2 -fPIE -I${prefix}/include -I${prefix}/include/ncursesw -Wno-implicit-function-declaration -Wno-implicit-int -Wno-incompatible-function-pointer-types -Wno-int-conversion"
  local zsh_ldflags="-pie -Wl,-z,max-page-size=16384 -L${prefix}/lib"

  ./configure \
    --host="$host_triple" \
    --prefix="/data/local/tmp/zsh" \
    --disable-dynamic \
    --enable-multibyte \
    --enable-unicode9 \
    --disable-gdbm \
    --disable-pcre \
    --disable-cap \
    --disable-etcdir \
    --disable-site-fndir \
    --with-term-lib="ncursesw" \
    CFLAGS="$zsh_cflags" \
    LDFLAGS="$zsh_ldflags" \
    LIBS="-lncursesw -lm" \
    zsh_cv_shared_environ=yes \
    zsh_cv_sys_nis=no \
    zsh_cv_sys_nis_plus=no \
    ac_cv_func_getpwuid=yes \
    ac_cv_func_getpwnam=yes \
    ac_cv_func_getpwent=no \
    ac_cv_func_setpwent=no \
    ac_cv_func_endpwent=no \
    zsh_cv_func_dlsym_needs_underscore=no \
    zsh_cv_rlimit_rss_is_as=no \
    zsh_cv_rlimit_vmem_is_rss=no \
    zsh_cv_rlimit_vmem_is_as=no \
    zsh_cv_c_broken_signed_to_unsigned_casting=no

  # 将核心交互与补全模块静态编译进单文件 libzsh.so（零运行时 .so 模块路径依赖）
  python3 - <<'PY'
from pathlib import Path
import re

static_modules = {
    "zsh/main",
    "zsh/rlimits",
    "zsh/sched",
    "zsh/parameter",
    "zsh/termcap",
    "zsh/terminfo",
    "zsh/zutil",
    "zsh/compctl",
    "zsh/complete",
    "zsh/complist",
    "zsh/computil",
    "zsh/zle",
    "zsh/zleparameter",
    "zsh/datetime",
    "zsh/stat",
    "zsh/files",
    "zsh/mathfunc",
    "zsh/regex",
    "zsh/system",
}

p = Path("config.modules")
lines = p.read_text().splitlines()
out = []
for line in lines:
    m = re.match(r"^name=([^\s]+)\s+", line)
    if m and m.group(1) in static_modules:
        line = re.sub(r"link=\S+", "link=static", line)
        line = re.sub(r"load=\S+", "load=yes", line)
        line = re.sub(r"auto=\S+", "auto=yes", line)
    out.append(line)
p.write_text("\n".join(out) + "\n")
PY

  make prep
  make -j"$JOBS" -C Src zsh
  cp Src/zsh "$abi_out"
  "$STRIP" "$abi_out"
  chmod 755 "$abi_out"
  popd >/dev/null

  ls -lh "$abi_out"
}

for abi in $ABIS; do
  build_for_abi "$abi"
done
