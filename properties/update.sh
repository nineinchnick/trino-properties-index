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

detect_container_cli() {
    if command -v podman >/dev/null 2>&1; then
        echo "podman"
    elif command -v docker >/dev/null 2>&1; then
        echo "docker"
    else
        echo ""
    fi
}

run_scanner() {
    local archive_path="$1"
    local output_path="$2"
    if command -v java >/dev/null 2>&1; then
        "${cmd[0]}" "$archive_path" >"$output_path"
        return
    fi
    if [ -z "$container_cli" ]; then
        echo >&2 "ERROR: java is not installed and neither podman nor docker is available."
        exit 2
    fi
    "$container_cli" run --rm \
        -v "${SCRIPT_DIR}/..:/work" \
        -w /work/properties \
        docker.io/library/eclipse-temurin:25-jdk \
        java -Xmx1G -jar "${cmd[0]}" "$archive_path" >"$output_path"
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

container_cli=$(detect_container_cli)
version=$SOURCE
processed_containers=0
while [ -z "$TARGET" ] || [ "$version" -le "$TARGET" ]; do
    properties="$version".csv
    if [ "$FORCE" != true ] && [ -f "$properties" ]; then
        ((version++))
        continue
    fi
    trino_server="../target/trino-server-${version}.tar.gz"
    if [ "$version" -ge 477 ]; then
        if ! curl -fLsS -o "$trino_server" "https://github.com/trinodb/trino/releases/download/$version/trino-server-$version.tar.gz"; then
            rm -f "$trino_server"
            if [ -n "$TARGET" ]; then
                ((version++))
                continue
            fi
            break
        fi
        tmp_properties="${properties}.tmp"
        run_scanner "$trino_server" "$tmp_properties"
        mv "$tmp_properties" "$properties"
        rm -f "$trino_server"
    else
        if [ -z "$container_cli" ]; then
            echo >&2 "ERROR: Trino versions < 477 require podman or docker (Maven Central removed server tarballs)."
            exit 2
        fi
        image="docker.io/trinodb/trino:${version}"
        pull_err=$(mktemp)
        if ! "$container_cli" pull -q "$image" 2>"$pull_err"; then
            err_text=$(cat "$pull_err")
            rm -f "$pull_err"
            if echo "$err_text" | grep -qiE 'toomanyrequests|rate.?limit|429'; then
                echo >&2 "ERROR: Container registry rate limit hit while pulling ${image}: ${err_text}"
                exit 1
            fi
            if [ -n "$TARGET" ]; then
                ((version++))
                continue
            fi
            break
        fi
        rm -f "$pull_err"
        cid=$("$container_cli" create "$image")
        if ! "$container_cli" cp "${cid}:/usr/lib/trino" - | gzip -1 >"$trino_server"; then
            "$container_cli" rm -f "$cid" >/dev/null || true
            "$container_cli" rmi -f "$image" >/dev/null || true
            rm -f "$trino_server"
            exit 1
        fi
        "$container_cli" rm -f "$cid" >/dev/null
        "$container_cli" rmi -f "$image" >/dev/null
        tmp_properties="${properties}.tmp"
        run_scanner "$trino_server" "$tmp_properties"
        rm -f "$trino_server"
        sed -i "s|^${version},trino/|${version},trino-server-${version}/|" "$tmp_properties"
        mv "$tmp_properties" "$properties"
        processed_containers=$((processed_containers + 1))
        if (( processed_containers % 10 == 0 )); then
            "$container_cli" image prune -f >/dev/null || true
        fi
    fi
    ((version++))
done

# emit web manifests
versions=()
while IFS= read -r ver; do
    [ -z "$ver" ] && continue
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
