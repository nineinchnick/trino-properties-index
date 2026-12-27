#!/usr/bin/env bash
#
set -euo pipefail

usage() {
    cat <<EOF >&2
Usage: $0 [-h] [-f] -s <SOURCE_VERSION> -t <TARGET_VERSION>
Extract Trino configuration properties

-h       Display help
-f       Force regeneration of existing version CSV files
-s       Source version
-t       Target version
EOF
}

list_version_files() {
    shopt -s nullglob
    local file
    local versions=()
    for file in *.csv; do
        if [[ "$file" =~ ^([0-9]+)\.csv$ ]]; then
            versions+=("${BASH_REMATCH[1]}")
        fi
    done
    if [ "${#versions[@]}" -gt 0 ]; then
        printf '%s\n' "${versions[@]}" | sort -n -u
    fi
}

SOURCE=
TARGET=
FORCE=false

while getopts ":s:t:fh" OPTKEY; do
    case "${OPTKEY}" in
        s)
            SOURCE="$OPTARG"
            ;;
        t)
            TARGET="$OPTARG"
            ;;
        f)
            FORCE=true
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
    latest=$(list_version_files | tail -n 1 || true)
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
    if [ "$FORCE" != true ] && [ -f "$properties" ]; then
        ((version++))
        continue
    fi
    if [ "$version" -ge 477 ]; then
        trino_server="../target/trino-server-${version}.tar.gz"
        if ! curl -fLsS -o "$trino_server" "https://github.com/trinodb/trino/releases/download/$version/trino-server-$version.tar.gz"; then
            rm -f "$trino_server"
            if [ -n "$TARGET" ]; then
                ((version++))
                continue
            fi
            break
        fi
        tmp_properties="${properties}.tmp"
        ${cmd[0]} "$trino_server" >"$tmp_properties"
        mv "$tmp_properties" "$properties"
        rm -f "$trino_server"
    else
        if [ -z "$local_repo" ]; then
            local_repo=$(../mvnw -B help:evaluate -Dexpression=settings.localRepository -q -DforceStdout)
        fi
        artifact=io.trino:trino-server:${version}:tar.gz
        trino_server="$local_repo/io/trino/trino-server/${version}/trino-server-${version}.tar.gz"
        if ! ../mvnw -q -C dependency:get -Dtransitive=false "-Dartifact=$artifact"; then
            if [ -n "$TARGET" ]; then
                ((version++))
                continue
            fi
            break
        fi
        tmp_properties="${properties}.tmp"
        ${cmd[0]} "$trino_server" >"$tmp_properties"
        mv "$tmp_properties" "$properties"
        rm -f "$trino_server"
    fi
    ((version++))
done

# combine all properties into one file and emit web manifests
properties=properties.csv
echo >"$properties" "version,jar,plugin,config,description,is_deprecated"
versions=()
while IFS= read -r ver; do
    [ -z "$ver" ] && continue
    tail -n +2 "${ver}.csv" >>"$properties"
    versions+=("$ver")
done < <(list_version_files)

if [ "${#versions[@]}" -gt 0 ]; then
    printf '[%s]\n' "$(IFS=,; echo "${versions[*]}")" >versions.json
else
    echo '[]' >versions.json
fi

python3 - "${versions[@]}" <<'EOF'
import csv
import json
import sys

versions = [int(v) for v in sys.argv[1:]]
deprecated_runs = {}

for ver in versions:
    current = {}
    with open(f"{ver}.csv", newline="", encoding="utf-8") as f:
        reader = csv.reader(f)
        next(reader, None)
        for row in reader:
            if len(row) < 6 or not row[3]:
                continue
            key = f"{row[2]}\0{row[3]}"
            if row[5].strip().lower() == "true":
                current[key] = True
            elif key not in current:
                current[key] = False

    for key in list(deprecated_runs):
        if not current.get(key, False):
            del deprecated_runs[key]
    for key, is_dep in current.items():
        if is_dep and key not in deprecated_runs:
            deprecated_runs[key] = ver

out = {}
for key in sorted(deprecated_runs):
    plugin, config = key.split("\0", 1)
    out.setdefault(plugin, {})[config] = deprecated_runs[key]

with open("deprecated-since.json", "w", encoding="utf-8") as f:
    json.dump(out, f, sort_keys=True, separators=(",", ":"))
    f.write("\n")
EOF
