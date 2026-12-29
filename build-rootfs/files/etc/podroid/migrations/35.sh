#!/bin/sh
# Alpine 3.24 -> 3.25. Files the guest rewrote live in the persistent upper and
# hide the new ones. Edit the upper directly: deleting through the overlay union
# would hide the shipped copy too.
set -eu

upper=/mnt/persist/upper

# Keep the user's own repositories; only move Alpine's branch forward.
repos=$upper/etc/apk/repositories
if [ -f "$repos" ]; then
    sed -i '/alpine/s,/v3\.2[0-4]/,/v3.25/,' "$repos"
fi

# Release identity only, never user data.
rm -f "$upper/etc/alpine-release" "$upper/etc/os-release"

exit 0
