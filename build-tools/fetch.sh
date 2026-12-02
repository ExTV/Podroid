#!/bin/sh
# Download helper for the Docker builds.
# Usage: fetch.sh <out-file> <sha256 | -> <url> [mirror-url ...]
# Tries each URL in order, a few times each with a growing pause, and keeps
# wget's error output visible so a failed build says why. When a sha256 is
# given, a download that does not match it is rejected and the next source is
# tried; "-" skips the check (used where the version is a build argument).
set -u
out="$1"
sum="$2"
shift 2
for url in "$@"; do
    for attempt in 1 2 3; do
        echo "fetch: ${url} (attempt ${attempt}/3)"
        if wget --no-verbose --tries=1 --timeout=60 -O "${out}.part" "$url"; then
            if [ "$sum" = "-" ] || echo "${sum}  ${out}.part" | sha256sum -c -; then
                mv "${out}.part" "$out"
                exit 0
            fi
            echo "fetch: sha256 mismatch for ${url}, trying the next source" >&2
            rm -f "${out}.part"
            break
        fi
        rm -f "${out}.part"
        sleep $((attempt * 10))
    done
done
echo "fetch: every source failed for ${out}" >&2
exit 1
