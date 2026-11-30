#!/usr/bin/env bash
# Clone whisper.cpp + download Montserrat Bold font for subtitle rendering.
# Run once before first gradle build.
set -euo pipefail

SCRIPT_DIR="$( cd "$( dirname "${BASH_SOURCE[0]}" )" && pwd )"
CPP_DIR="$SCRIPT_DIR/app/src/main/cpp"
FONT_DIR="$SCRIPT_DIR/app/src/main/assets/fonts"
WHISPER_VERSION="v1.9.5"

echo "==> Cloning whisper.cpp ($WHISPER_VERSION) into $CPP_DIR/whisper.cpp"
if [ ! -d "$CPP_DIR/whisper.cpp" ]; then
    git init -q "$CPP_DIR/whisper.cpp"
    git -C "$CPP_DIR/whisper.cpp" remote add origin https://github.com/ggml-org/whisper.cpp
    git -C "$CPP_DIR/whisper.cpp" fetch --depth 1 origin "refs/tags/$WHISPER_VERSION:refs/tags/$WHISPER_VERSION"
    git -C "$CPP_DIR/whisper.cpp" -c advice.detachedHead=false checkout "refs/tags/$WHISPER_VERSION"
else
    echo "    (already present — skipping)"
fi

echo "==> Downloading Montserrat-Bold.ttf"
mkdir -p "$FONT_DIR"
if [ ! -f "$FONT_DIR/Montserrat-Bold.ttf" ]; then
    curl -fSL -o "$FONT_DIR/Montserrat-Bold.ttf" \
        "https://github.com/JulietaUla/Montserrat/raw/master/fonts/ttf/Montserrat-Bold.ttf"
else
    echo "    (already present — skipping)"
fi

VAD_DIR="$SCRIPT_DIR/app/src/main/assets/models"
echo "==> Downloading ggml-silero-v6.2.0.bin"
mkdir -p "$VAD_DIR"
if [ ! -f "$VAD_DIR/ggml-silero-v6.2.0.bin" ]; then
    curl -fSL -o "$VAD_DIR/ggml-silero-v6.2.0.bin" \
        "https://huggingface.co/ggml-org/whisper-vad/resolve/main/ggml-silero-v6.2.0.bin"
else
    echo "    (already present — skipping)"
fi

KLEIDIAI_DIR="$CPP_DIR/kleidiai"
KLEIDIAI_TAG="v1.24.0"
echo "==> Downloading Arm KleidiAI ($KLEIDIAI_TAG) into $KLEIDIAI_DIR"
if [ ! -f "$KLEIDIAI_DIR/CMakeLists.txt" ]; then
    mkdir -p "$KLEIDIAI_DIR"
    curl -fSL "https://github.com/ARM-software/kleidiai/releases/download/${KLEIDIAI_TAG}/kleidiai-${KLEIDIAI_TAG}-src.tar.gz" \
        | tar -xz --strip-components=1 -C "$KLEIDIAI_DIR"
else
    echo "    (already present — skipping)"
fi


echo ""
echo "Done. Next steps:"
echo "  ./gradlew assembleDebug"
echo "  ./gradlew installDebug"
