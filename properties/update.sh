#!/usr/bin/env bash
#
set -euo pipefail

usage() {
    cat <<EOF >&2
Usage: $0 [-h] -s <SOURCE_VERSION> -t <TARGET_VERSION>
Extract Trino configuration properties

-h       Display help
-s       Source version
-t       Target version
EOF
}

SOURCE=
TARGET=

while getopts ":s:t:h" OPTKEY; do
    case "${OPTKEY}" in
        s)
            SOURCE="$OPTARG"
            ;;
        t)
            TARGET="$OPTARG"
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
[[ ${1:-} == "--" ]] && shift

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" &>/dev/null && pwd)"
cd "$SCRIPT_DIR" || exit 1

if [ -z "$SOURCE" ]; then
    latest=$(ls [0-9]*.csv 2>/dev/null | sed 's/\.csv$//' | sort -n | tail -n 1 || true)
    if [ -n "$latest" ]; then
        SOURCE=$((latest + 1))
    else
        SOURCE=372
    fi
fi

cmd=(../target/trino-properties-index-*-executable.jar)
if [ "${#cmd[@]}" -eq 0 ]; then
    echo >&2 "ERROR: missing properties scanner executable, run mvn package"
    exit 2
elif [ "${#cmd[@]}" -gt 1 ]; then
    echo >&2 "ERROR: multiple properties scanner executable found, run mvn clean package"
    exit 2
fi

local_repo=
version=$SOURCE
while [ -z "$TARGET" ] || [ "$version" -le "$TARGET" ]; do
    properties="$version".csv
    if [ -f "$properties" ]; then
        ((version++))
        continue
    fi
    if [ "$version" -ge 477 ]; then
        trino_server="../target/trino-server-${version}.tar.gz"
        if ! curl -fLsS -o "$trino_server" "https://github.com/trinodb/trino/releases/download/$version/trino-server-$version.tar.gz"; then
            rm -f "$trino_server"
            break
        fi
        ${cmd[0]} "$trino_server" >"$properties"
        rm -f "$trino_server"
    else
        if [ -z "$local_repo" ]; then
            local_repo=$(../mvnw -B help:evaluate -Dexpression=settings.localRepository -q -DforceStdout)
        fi
        artifact=io.trino:trino-server:${version}:tar.gz
        trino_server="$local_repo/io/trino/trino-server/${version}/trino-server-${version}.tar.gz"
        if ! ../mvnw -q -C dependency:get -Dtransitive=false "-Dartifact=$artifact"; then
            break
        fi
        ${cmd[0]} "$trino_server" >"$properties"
    fi
    ((version++))
done

# combine all properties into one file
properties=properties.csv
echo >"$properties" "version,jar,plugin,config,description,is_deprecated"
while IFS= read -r file; do
    tail -n +2 "$file" >>"$properties"
done < <(ls [0-9]*.csv | sort -V)
