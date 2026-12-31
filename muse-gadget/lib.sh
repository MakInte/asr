# Shared by build.sh and flash.sh: what each kind of firmware turns on.
. ./sdk.lock
export IDF_EXPORT="${IDF_EXPORT:-$HOME/.espressif/esp-idf-$IDF_TAG/export.sh}"
[ -d sdk/esp32 ] && [ -f "$IDF_EXPORT" ] || { echo "Run ./setup.sh first." >&2; exit 1; }
# A slow first connection to Espressif's component server shouldn't fail a build.
export IDF_COMPONENT_API_TIMEOUT="${IDF_COMPONENT_API_TIMEOUT:-60}"
kind() {
    export MUSE_APPS=1 MUSE_CALLS=1
    unset MUSE_WAKEWORD
    case "$1" in
        voice) ;;
        handsfree) export MUSE_WAKEWORD=1 ;;
        *) echo "Which firmware: voice or handsfree?" >&2; exit 2 ;;
    esac
}
