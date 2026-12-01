#!/bin/sh
#
# Copyright (c) 2026 Red Hat, Inc.
# This program and the accompanying materials are made
# available under the terms of the Eclipse Public License 2.0
# which is available at https://www.eclipse.org/legal/epl-2.0/
#
# SPDX-License-Identifier: EPL-2.0
#
# Contributors:
#   Red Hat, Inc. - initial API and implementation
#
set -e

# Example/test script (not part of the build): stands up a local HTTPS mirror that
# requires HTTP Basic authentication and serves a TLS certificate issued by a
# private CA, then runs entrypoint-init-container.sh against it with
# IDE_DOWNLOAD_NETRC_FILE and IDE_DOWNLOAD_CACERT_FILE set.
#
# This exercises the authenticated-download path end to end without needing an
# actual air-gapped mirror.
#
# Usage:
#   ./test-auth-download.sh [path-to-ide-tarball]
#
# Without arguments the script generates a minimal fake IDE tarball (a small
# gzip tarball containing product-info.json) — enough for the init container's
# download-and-extract pipeline. Pass a real tarball, or set IDE_TARBALL_URL,
# to also exercise extracting an actual IDE.
#
# Environment overrides:
#   CONTAINER_ENGINE  podman (default) or docker
#   INIT_IMAGE        init container image (default: locally built
#                     che-idea-dev-server:next — see the preflight check below)
#   MIRROR_IMAGE      nginx image used for the mirror (default: docker.io/library/nginx:alpine)
#   WORK_DIR          scratch directory (default: $TMPDIR/jetbrains-ide-auth-mirror-test)
#   MIRROR_USER       Basic auth user (default: mirror-user)
#   MIRROR_PASSWORD   Basic auth password (default: mirror-pass)
#   MIRROR_PORT       host port published for manual curl checks (default: 8443)
#   IDE_TARBALL_URL   download a real tarball from this URL instead of
#                     generating the fake one
#
#   AUTO_BUILD        build the init image (and plugin zip if needed) when the
#                     default INIT_IMAGE is missing locally (default: 1; set to
#                     0 to only get an error with instructions)
#   REBUILD_IMAGE     set to 1 to rebuild the init image even if it exists
#                     (use after editing build/scripts/*.sh — the scripts are
#                     COPY'd into the image, not bind-mounted)
#   REBUILD_PLUGIN    set to 1 to rebuild the plugin zip even if it exists
#                     (by default it is only built when missing; the
#                     authenticated-download test does not exercise plugin code)
#
#   IDE_SERVER_VOLUME     named volume for /idea-server (default:
#                         jetbrains-ide-auth-mirror-test-idea-server)
#   IDE_SERVER_BIND_MOUNT set to 1 to use $WORK_DIR/idea-server instead of a
#                         named volume. Needs a filesystem that supports GNU tar
#                         extracting symlinks; podman-machine bind mounts on
#                         macOS (virtiofs) currently do not.
#   CLEAN_VOLUME          set to 1 to remove the named volume on exit

script_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)

engine="${CONTAINER_ENGINE:-}"
if [ -z "$engine" ]; then
  if command -v podman >/dev/null 2>&1; then
    engine=podman
  elif command -v docker >/dev/null 2>&1; then
    engine=docker
  else
    echo "ERROR: neither podman nor docker found." >&2
    exit 1
  fi
fi

for tool in openssl curl; do
  if ! command -v "$tool" >/dev/null 2>&1; then
    echo "ERROR: '$tool' is required." >&2
    exit 1
  fi
done

# Unqualified on purpose: it resolves to the local image in both podman
# (localhost/che-idea-dev-server:next) and docker (docker.io/library/
# che-idea-dev-server:next) once built. See the preflight check below for
# why it is built locally rather than pulled from a registry.
init_image="${INIT_IMAGE:-che-idea-dev-server:next}"
mirror_image="${MIRROR_IMAGE:-docker.io/library/nginx:alpine}"
work_dir="${WORK_DIR:-${TMPDIR:-/tmp}/jetbrains-ide-auth-mirror-test}"
mirror_user="${MIRROR_USER:-mirror-user}"
mirror_password="${MIRROR_PASSWORD:-mirror-pass}"
mirror_port="${MIRROR_PORT:-8443}"
mirror_host="ide-mirror"
network="ide-auth-mirror-test-net"
mirror_container="ide-auth-mirror-test"
ide_server_volume="${IDE_SERVER_VOLUME:-jetbrains-ide-auth-mirror-test-idea-server}"
ide_server_bind_mount="${IDE_SERVER_BIND_MOUNT:-0}"

# --- preflight: the init container image -------------------------------------
# The default image name refers to a local build; docker resolves unqualified
# names to docker.io/library/<name>, where the image does not exist (which
# yields the confusing "requested access to the resource is denied"). Build it
# locally instead of pulling, or fail fast with instructions when AUTO_BUILD=0.
# An explicitly set INIT_IMAGE is trusted (it may point at a registry).
# Do NOT default to quay.io/che-incubator/che-idea-dev-server:next: until the
# authenticated-download feature (IDE_DOWNLOAD_NETRC_FILE /
# IDE_DOWNLOAD_CACERT_FILE) is merged to main, the published image does not
# contain the code this script exercises.
repo_root="$script_dir/../.."
plugin_zip="$repo_root/che-integration-plugin/build/distributions/che-integration-plugin-1.0-SNAPSHOT.zip"

build_plugin_zip() {
  echo "Building the Che integration plugin (./gradlew buildPlugin; needs a JDK)"
  # Incremental, no 'clean': the zip is only a build input for the image, and
  # this test does not exercise plugin code. Use REBUILD_PLUGIN=1 to force.
  (cd "$repo_root/che-integration-plugin" && ./gradlew buildPlugin)
}

build_init_image() {
  if [ ! -f "$plugin_zip" ] || [ "${REBUILD_PLUGIN:-0}" = "1" ]; then
    build_plugin_zip
  else
    echo "Using existing plugin zip: $plugin_zip"
  fi
  echo "Building init container image '$init_image'"
  "$engine" build -f "$repo_root/build/dockerfiles/Dockerfile" \
    -t "$init_image" "$repo_root"
}

if [ -z "${INIT_IMAGE:-}" ]; then
  if [ "${REBUILD_IMAGE:-0}" = "1" ]; then
    build_init_image
  elif ! "$engine" image inspect "$init_image" >/dev/null 2>&1; then
    if [ "${AUTO_BUILD:-1}" = "1" ]; then
      build_init_image
    else
      echo "ERROR: init container image '$init_image' not found locally." >&2
      echo "Build it first from the repository root:" >&2
      echo "  $engine build . -f build/dockerfiles/Dockerfile -t $init_image" >&2
      echo "Or point INIT_IMAGE at an existing image (fully qualified, e.g." >&2
      echo "quay.io/che-incubator/che-idea-dev-server:next — note that published" >&2
      echo "images only contain the authenticated-download code once the feature" >&2
      echo "is merged to main)." >&2
      exit 1
    fi
  fi
fi

# --- locate or fabricate an IDE tarball ---------------------------------------
# The test exercises the download path (private CA + Basic auth), not the IDE
# itself, so by default a tiny fake tarball is generated instead of assuming a
# real (uncommitted, 1.5 GB) one is present. The init container pipes the
# download into `tar xzf - --strip-components=1` and then requires
# /idea-server/product-info.json, so the smallest artifact that satisfies both
# is a gzip tarball with a single top-level directory holding product-info.json
# (a plain 1-byte file would abort the init container at extraction).
if [ -n "$1" ]; then
  tarball=$1
else
  tarball="$work_dir/idea-2026.1.tar.gz"
  if [ ! -f "$tarball" ]; then
    if [ -n "${IDE_TARBALL_URL:-}" ]; then
      echo "Downloading IDE tarball from $IDE_TARBALL_URL"
      mkdir -p "$work_dir"
      curl -fsSL "$IDE_TARBALL_URL" -o "$tarball"
    else
      echo "Generating a minimal fake IDE tarball: $tarball"
      mkdir -p "$work_dir/fake-ide/idea-2026.1"
      printf '{ "name": "IDE auth-mirror test payload" }\n' \
        > "$work_dir/fake-ide/idea-2026.1/product-info.json"
      tar -C "$work_dir/fake-ide" -czf "$tarball" idea-2026.1
      rm -rf "$work_dir/fake-ide"
    fi
  fi
fi

if [ ! -f "$tarball" ]; then
  echo "ERROR: IDE tarball not found: $tarball" >&2
  exit 1
fi
tarball=$(CDPATH= cd -- "$(dirname -- "$tarball")" && pwd)/$(basename -- "$tarball")
tarball_name=$(basename -- "$tarball")

# --- prepare the mirror ------------------------------------------------------
# Keep the install volume across runs so a second run can show the "source
# unchanged, skip download" path.
rm -rf "$work_dir/certs" "$work_dir/auth" "$work_dir/www"
mkdir -p "$work_dir/certs" "$work_dir/auth" "$work_dir/www" "$work_dir/idea-server"

if [ "$ide_server_bind_mount" = "1" ]; then
  ide_server_mount="$work_dir/idea-server"
  echo "Using host directory for /idea-server: $ide_server_mount"
else
  ide_server_mount="$ide_server_volume"
  "$engine" volume inspect "$ide_server_mount" >/dev/null 2>&1 || \
    "$engine" volume create "$ide_server_mount" >/dev/null
  echo "Using named volume for /idea-server: $ide_server_mount"
fi

echo "Generating a private CA and a server certificate for '$mirror_host'"
openssl req -x509 -newkey rsa:2048 -nodes -days 365 \
  -keyout "$work_dir/certs/ca.key" \
  -out "$work_dir/ca.crt" \
  -subj "/CN=IDE mirror test CA" >/dev/null 2>&1

openssl req -newkey rsa:2048 -nodes \
  -keyout "$work_dir/certs/server.key" \
  -out "$work_dir/certs/server.csr" \
  -subj "/CN=$mirror_host" >/dev/null 2>&1

cat > "$work_dir/certs/server.ext" <<EOF
subjectAltName = DNS:$mirror_host, DNS:localhost, IP:127.0.0.1
extendedKeyUsage = serverAuth
EOF

openssl x509 -req -in "$work_dir/certs/server.csr" \
  -CA "$work_dir/ca.crt" -CAkey "$work_dir/certs/ca.key" -CAcreateserial \
  -out "$work_dir/certs/server.crt" -days 365 \
  -extfile "$work_dir/certs/server.ext" >/dev/null 2>&1

printf '%s:%s\n' "$mirror_user" "$(openssl passwd -apr1 "$mirror_password")" \
  > "$work_dir/auth/htpasswd"

cat > "$work_dir/nginx.conf" <<EOF
events {}

http {
  server {
    listen 8443 ssl;
    server_name $mirror_host;

    ssl_certificate     /etc/nginx/certs/server.crt;
    ssl_certificate_key /etc/nginx/certs/server.key;

    auth_basic           "IDE mirror";
    auth_basic_user_file /etc/nginx/auth/htpasswd;

    root /srv/www;

    location / {
      try_files \$uri =404;
    }
  }
}
EOF

# netrc: one record per mirror host. curl matches "machine" against the hostname
# of the download URL. Keep it out of world-readable locations.
cat > "$work_dir/netrc" <<EOF
machine $mirror_host
  login $mirror_user
  password $mirror_password
EOF
chmod 600 "$work_dir/netrc"

echo "ok" > "$work_dir/www/health"

# --- start the mirror --------------------------------------------------------
"$engine" rm -f "$mirror_container" >/dev/null 2>&1 || true
"$engine" network inspect "$network" >/dev/null 2>&1 || "$engine" network create "$network" >/dev/null

echo "Starting authenticated HTTPS mirror '$mirror_container'"
"$engine" run -d --name "$mirror_container" --network "$network" \
  --network-alias "$mirror_host" \
  -p "127.0.0.1:$mirror_port:8443" \
  -v "$work_dir/nginx.conf:/etc/nginx/nginx.conf:ro,Z" \
  -v "$work_dir/certs:/etc/nginx/certs:ro,Z" \
  -v "$work_dir/auth:/etc/nginx/auth:ro,Z" \
  -v "$tarball:/srv/www/$tarball_name:ro,Z" \
  -v "$work_dir/www/health:/srv/www/health:ro,Z" \
  "$mirror_image" >/dev/null

cleanup() {
  if [ "${KEEP_MIRROR:-0}" = "1" ]; then
    echo "Keeping mirror container '$mirror_container' and network '$network'."
    return
  fi
  "$engine" rm -f "$mirror_container" >/dev/null 2>&1 || true
  "$engine" network rm "$network" >/dev/null 2>&1 || true
  if [ "$ide_server_bind_mount" != "1" ] && [ "${CLEAN_VOLUME:-0}" = "1" ]; then
    "$engine" volume rm "$ide_server_volume" >/dev/null 2>&1 || true
  fi
}
trap cleanup EXIT INT TERM

echo "Waiting for the mirror to answer"
ready=0
i=0
while [ "$i" -lt 30 ]; do
  if curl -fsS --cacert "$work_dir/ca.crt" -u "$mirror_user:$mirror_password" \
       --resolve "$mirror_host:$mirror_port:127.0.0.1" \
       "https://$mirror_host:$mirror_port/health" >/dev/null 2>&1; then
    ready=1
    break
  fi
  i=$((i + 1))
  sleep 1
done
if [ "$ready" != "1" ]; then
  echo "ERROR: mirror did not become ready; see '$engine logs $mirror_container'." >&2
  exit 1
fi

# --- run the init container --------------------------------------------------
user_ns_flag=""
if [ "$engine" = "podman" ]; then
  # Map the image's uid 10001 to the invoking host user so files written to
  # /idea-server are owned by the user (harmless for rootful podman/docker).
  user_ns_flag="--userns=keep-id:uid=10001,gid=0"
fi

echo "Running entrypoint-init-container.sh against the authenticated mirror"
volume_flag="$ide_server_mount:/idea-server"
if [ "$ide_server_bind_mount" = "1" ]; then
  # SELinux relabeling only applies to host paths.
  volume_flag="$volume_flag:Z"
fi
# shellcheck disable=SC2086  # word splitting of the optional flag is intended
"$engine" run --rm $user_ns_flag --network "$network" \
  -v "$volume_flag" \
  -v "$work_dir/netrc:/run/secrets/ide-download-netrc:ro,Z" \
  -v "$work_dir/ca.crt:/run/secrets/ide-download-ca.crt:ro,Z" \
  -e IDE_DOWNLOAD_NETRC_FILE=/run/secrets/ide-download-netrc \
  -e IDE_DOWNLOAD_CACERT_FILE=/run/secrets/ide-download-ca.crt \
  -e EDITOR_DOWNLOAD_URL_TEST="https://$mirror_host:8443/$tarball_name" \
  --entrypoint /entrypoint-init-container.sh \
  "$init_image" idea test

if ! {
  if [ "$ide_server_bind_mount" = "1" ]; then
    [ -f "$work_dir/idea-server/product-info.json" ]
  else
    # shellcheck disable=SC2086
    "$engine" run --rm $user_ns_flag -v "$ide_server_mount:/idea-server:ro" \
      --entrypoint sh "$init_image" -c 'test -f /idea-server/product-info.json'
  fi
}; then
  echo "ERROR: download did not produce /idea-server/product-info.json." >&2
  exit 1
fi

if [ "$ide_server_bind_mount" != "1" ]; then
  # Extract the manifest files from the volume by streaming them out.
  # shellcheck disable=SC2086  # word splitting of the optional flag is intended
  "$engine" run --rm $user_ns_flag -v "$ide_server_mount:/idea-server:ro" \
    --entrypoint sh "$init_image" -c 'cat /idea-server/product-info.json' \
    > "$work_dir/idea-server/product-info.json"
  # shellcheck disable=SC2086
  "$engine" run --rm $user_ns_flag -v "$ide_server_mount:/idea-server:ro" \
    --entrypoint sh "$init_image" -c 'cat /idea-server/.ide-download-complete' \
    > "$work_dir/idea-server/.ide-download-complete" 2>/dev/null || true
fi

echo
echo "Success: IDE downloaded through the authenticated mirror."
if [ "$ide_server_bind_mount" = "1" ]; then
  echo "  install:  $work_dir/idea-server"
else
  echo "  install:  docker/podman volume '$ide_server_mount' (mount it to inspect)"
fi
echo "  netrc:    $work_dir/netrc"
echo "  CA PEM:   $work_dir/ca.crt"
echo "  cache:    $(cat "$work_dir/idea-server/.ide-download-complete" 2>/dev/null || echo '<unknown>')"
