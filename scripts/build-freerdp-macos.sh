#!/bin/bash
# Build the upstream SDL3 client and collect a relocatable, signed runtime.
set -euo pipefail

if [[ "$(uname -s)" != Darwin ]]; then
    echo "This build requires macOS and Xcode Command Line Tools." >&2
    exit 1
fi
case "$(uname -m)" in
    arm64|x86_64) target_arch="$(uname -m)" ;;
    *) echo "Unsupported architecture: $(uname -m)" >&2; exit 1 ;;
esac

repo_dir="$(cd "$(dirname "$0")/.." && pwd)"
work_dir="$repo_dir/build/freerdp"
version=3.34.1
source_sha256=2f20a4936ee0b996e99f9c4dbedc1aabc5c780552b12a3932871a1e343211c59
archive="$work_dir/downloads/freerdp-$version.tar.gz"
source_dir="$work_dir/sources/freerdp-$version"
cmake_dir="$work_dir/cmake-$target_arch"
install_dir="$work_dir/install-$target_arch"
stage_dir="$work_dir/macos-stage"
source_patches=(
    "$repo_dir/scripts/patches/freerdp-3.34.1-sdl-exit-status.patch"
    "$repo_dir/scripts/patches/freerdp-3.34.1-sdl-ttf-dependency.patch"
    "$repo_dir/scripts/patches/freerdp-3.34.1-sdl-event-version.patch"
)
patch_sha256="$(cat "${source_patches[@]}" | shasum -a 256 | cut -d ' ' -f 1)"
patch_arguments=()
for source_patch in "${source_patches[@]}"; do
    patch_arguments+=(--patch "$source_patch")
done

for tool in brew cmake ninja pkg-config python3; do
    if ! command -v "$tool" >/dev/null; then
        echo "Missing $tool. Install: brew install cmake ninja pkgconf sdl3 sdl3_ttf openssl@3" >&2
        exit 1
    fi
done
xcrun --find clang >/dev/null
prefixes=()
for formula in sdl3 sdl3_ttf openssl@3; do
    prefix="$(brew --prefix "$formula")"
    if [[ ! -d "$prefix" ]]; then
        echo "Missing Homebrew dependency: $formula" >&2
        exit 1
    fi
    prefixes+=("$prefix")
done
cmake_prefix="$(IFS=';'; echo "${prefixes[*]}")"
openssl_prefix="$(brew --prefix openssl@3)"
mkdir -p "$work_dir/downloads" "$work_dir/sources"

verify_archive() {
    [[ -f "$archive" ]] && [[ "$(shasum -a 256 "$archive" | cut -d ' ' -f 1)" == "$source_sha256" ]]
}
if ! verify_archive; then
    # Keep a partial download separate; an interrupted download is never extracted.
    curl --fail --location --retry 3 --connect-timeout 30 \
        --output "$archive.part" "https://pub.freerdp.com/releases/freerdp-$version.tar.gz"
    if [[ "$(shasum -a 256 "$archive.part" | cut -d ' ' -f 1)" != "$source_sha256" ]]; then
        echo "FreeRDP source checksum mismatch; refusing to build." >&2
        exit 1
    fi
    mv "$archive.part" "$archive"
fi
if [[ ! -f "$source_dir/.termora-source-sha256" ]] || \
    [[ "$(cat "$source_dir/.termora-source-sha256")" != "$source_sha256:$patch_sha256" ]]; then
    rm -rf "$source_dir"
    tar -xzf "$archive" -C "$work_dir/sources"
    # Refuse fuzzy application: an upstream change must be reviewed rather than silently patched.
    for source_patch in "${source_patches[@]}"; do
        patch --batch --fuzz=0 -d "$source_dir" -p1 < "$source_patch"
    done
    printf '%s\n' "$source_sha256:$patch_sha256" > "$source_dir/.termora-source-sha256"
fi

# Options are from the pinned release's cmake/ConfigOptions.cmake and channels/*/ChannelOptions.cmake.
# MacAudio and Apple's VideoToolbox provide audio/H.264 without external codec libraries.
# Clean build/install dirs and disable optional library probes so local Homebrew formulae do not leak in.
rm -rf "$cmake_dir" "$install_dir"
cmake -S "$source_dir" -B "$cmake_dir" -G Ninja \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_OSX_ARCHITECTURES="$target_arch" \
    -DCMAKE_INSTALL_PREFIX="$install_dir" \
    -DCMAKE_PREFIX_PATH="$cmake_prefix" \
    -DOPENSSL_ROOT_DIR="$openssl_prefix" \
    -DCMAKE_EXE_LINKER_FLAGS=-Wl,-headerpad_max_install_names \
    -DCMAKE_SHARED_LINKER_FLAGS=-Wl,-headerpad_max_install_names \
    -DCMAKE_INTERPROCEDURAL_OPTIMIZATION=OFF \
    -DBUILD_SHARED_LIBS=ON -DBUILD_TESTING=OFF -DBUILD_TESTING_INTERNAL=OFF \
    -DWITH_CLIENT=ON -DWITH_CLIENT_SDL=ON -DWITH_CLIENT_SDL3=ON -DWITH_CLIENT_SDL2=OFF \
    -DWITH_CLIENT_SDL_VERSIONED=OFF -DWITH_BINARY_VERSIONING=OFF -DWITH_SDL_LINK_SHARED=ON \
    -DWITH_SDL_IMAGE_DIALOGS=OFF -DSDL_USE_COMPILED_RESOURCES=ON \
    -DWITH_SERVER=OFF -DWITH_SAMPLE=OFF -DWITH_X11=OFF \
    -DWITH_MANPAGES=OFF -DWITH_WINPR_TOOLS=OFF -DWITH_CLANG_FORMAT=OFF \
    -DWITH_FFMPEG=OFF -DWITH_SWSCALE=OFF -DWITH_CAIRO=OFF -DWITH_OPENH264=OFF \
    -DWITH_JSON_DISABLED=ON -DWITH_KRB5=OFF -DWITH_URIPARSER=OFF \
    -DWITH_TIMEZONE_ICU=OFF -DWITH_WEBVIEW_AAD_AUTH_HELPER=OFF \
    -DWITH_APPLE_VIDEOTOOLBOX=ON -DWITH_INTERNAL_MD4=ON -DWITH_INTERNAL_RC4=ON \
    -DWITH_MACAUDIO=ON -DWITH_SDL_AUDIO=OFF -DWITH_OPUS=OFF \
    -DWITH_FUSE=OFF -DWITH_CUPS=OFF -DWITH_PCSC=OFF -DWITH_SMARTCARD_EMULATE=OFF \
    -DCHANNEL_AUDIN=OFF -DCHANNEL_DRIVE=OFF -DCHANNEL_PRINTER=OFF -DCHANNEL_SMARTCARD=OFF \
    -DCHANNEL_URBDRC=OFF -DCHANNEL_RDPECAM=OFF \
    -DCHANNEL_SERIAL=OFF -DCHANNEL_PARALLEL=OFF
cmake --build "$cmake_dir" --parallel "${CMAKE_BUILD_PARALLEL_LEVEL:-$(sysctl -n hw.logicalcpu)}"
cmake --install "$cmake_dir"

rm -rf "$stage_dir"
python3 "$repo_dir/scripts/bundle-freerdp-macos.py" \
    --prefix "$install_dir" --source "$source_dir" --output "$stage_dir" \
    --arch "$target_arch" --version "$version" --source-sha256 "$source_sha256" \
    "${patch_arguments[@]}"

# Publish only after dependency validation, license collection, signing and a relocation smoke test.
rm -rf "$work_dir/macos"
mv "$stage_dir" "$work_dir/macos"
echo "FreeRDP runtime ready: $work_dir/macos/bin/sdl-freerdp"
