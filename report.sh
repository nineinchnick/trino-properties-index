#!/usr/bin/env bash

set -euo pipefail

usage() {
    cat <<EOF >&2
Usage: $0 [-h] [-a] -s <SOURCE_VERSION> -t <TARGET_VERSION>
List removed and deprecated Trino properties with release notes links when
upgrading from one version to another

-h       Display help
-a       Include all changes (added, removed, and deprecated properties)
-s       Source version
-t       Target version
EOF
}

SOURCE=
TARGET=
ALL_CHANGES=false

while getopts ":s:t:ah" OPTKEY; do
    case "${OPTKEY}" in
        s)
            SOURCE="$OPTARG"
            ;;
        t)
            TARGET="$OPTARG"
            ;;
        a)
            ALL_CHANGES=true
            ;;
        h)
            usage
            exit 0
            ;;
        '?')
            echo >&2 "ERROR: INVALID OPTION -- ${OPTARG}"
            usage
            exit 1
            ;;

        ':')
            echo >&2 "MISSING ARGUMENT for option -- ${OPTARG}"
            usage
            exit 1
            ;;
        *)
            echo >&2 "ERROR: UNKNOWN OPTION -- ${OPTARG}"
            usage
            exit 1
            ;;
    esac
done
shift $((OPTIND - 1))

if [ "$#" -gt 0 ]; then
    echo >&2 "ERROR: Unexpected argument(s): $*"
    usage
    exit 1
fi

if [ -z "$SOURCE" ]; then
    echo >&2 "ERROR: Option '-s <SOURCE_VERSION>' is required."
    usage
    exit 1
fi

if [ -z "$TARGET" ]; then
    echo >&2 "ERROR: Option '-t <TARGET_VERSION>' is required."
    usage
    exit 1
fi

if ! [[ "$SOURCE" =~ ^[0-9]+$ ]] || ! [[ "$TARGET" =~ ^[0-9]+$ ]]; then
    echo >&2 "ERROR: Versions must be positive integers (got source='$SOURCE', target='$TARGET')."
    usage
    exit 1
fi

if (( 10#$SOURCE >= 10#$TARGET )); then
    echo >&2 "ERROR: Source version ($SOURCE) must be lower than target version ($TARGET)."
    usage
    exit 1
fi

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" &>/dev/null && pwd)"
cd "$SCRIPT_DIR" || exit 1

if [ ! -f "properties/${SOURCE}.csv" ]; then
    echo >&2 "ERROR: Source version '$SOURCE' not found (missing properties/${SOURCE}.csv)."
    exit 1
fi

if [ ! -f "properties/${TARGET}.csv" ]; then
    echo >&2 "ERROR: Target version '$TARGET' not found (missing properties/${TARGET}.csv)."
    exit 1
fi

PROPERTIES_CSV=$(mktemp "${TMPDIR:-/tmp}/trino-properties.XXXXXX.csv")
trap 'rm -f "$PROPERTIES_CSV"' EXIT

echo "version,jar,plugin,config,description,is_deprecated" >"$PROPERTIES_CSV"
shopt -s nullglob
version_files=()
for file in properties/*.csv; do
    base=$(basename "$file")
    if [[ "$base" =~ ^([0-9]+)\.csv$ ]]; then
        ver="${BASH_REMATCH[1]}"
        if [ "$ALL_CHANGES" = true ]; then
            if (( 10#$ver >= 10#$SOURCE && 10#$ver <= 10#$TARGET )); then
                version_files+=("$ver")
            fi
        elif (( 10#$ver <= 10#$TARGET )); then
            version_files+=("$ver")
        fi
    fi
done
while IFS= read -r ver; do
    [ -z "$ver" ] && continue
    tail -n +2 "properties/${ver}.csv" >>"$PROPERTIES_CSV"
done < <(printf '%s\n' "${version_files[@]}" | sort -n)

# substitute params in a query and execute it
export SOURCE TARGET PROPERTIES_CSV
if [ "$ALL_CHANGES" = true ]; then
    echo "Changes per version:"
    # shellcheck disable=SC2016
    envsubst '$SOURCE $TARGET $PROPERTIES_CSV' <sql/changes-per-version.sql | sqlite3 --line
    echo ""

    echo "Changes per status:"
    # shellcheck disable=SC2016
    envsubst '$SOURCE $TARGET $PROPERTIES_CSV' <sql/changes-per-status.sql | sqlite3 --line
    echo ""
else
    echo "Removed and deprecated properties:"
    # shellcheck disable=SC2016
    envsubst '$SOURCE $TARGET $PROPERTIES_CSV' <sql/removed-and-deprecated.sql | sqlite3 --line
    echo ""
fi
