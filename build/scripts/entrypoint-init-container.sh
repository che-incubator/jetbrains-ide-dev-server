#!/bin/sh
#
# Copyright (c) 2023-2026 Red Hat, Inc.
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

# Being called as a pre-start command, the script downloads the requested IDE and
# copies the binaries to the shared volume which should be mounted to a folder in a dev container.
#
# By default the IDE is downloaded from download.jetbrains.com (or from the URL given in
# EDITOR_DOWNLOAD_URL_<ID>, see below). To install from a local RPM instead (e.g. air-gapped /
# pre-staged environments), set IDE_RPM_PACKAGE_PATH to the path of an existing RPM file; when
# set and the file exists, it takes priority over downloading and no network access is required.
# See the "RPM payloads must..." comment below for the RPM's required internal structure.
#
# To download the IDE from a mirror that requires authentication, mount a netrc file
# ("machine <host> login <user> password <pass>", one record per mirror host) and set
# IDE_DOWNLOAD_NETRC_FILE to its path. Hosts with no netrc record are downloaded
# anonymously. If the mirror's TLS certificate is issued by a private CA, set
# IDE_DOWNLOAD_CACERT_FILE to the path of the CA's PEM file.

ide_flavour=""
ide_id=""
# mounted volume path
ide_server_path="/idea-server"
# resolved installation source: an RPM package path or a download URL
ide_source=""
# how ide_source was resolved: "rpm" or "url"
IDE_SOURCE_KIND=""

# ============================================================================
# Args
# ============================================================================

resolve_ide_args() {
  ide_flavour="${1:-}"
  ide_id="${2:-}"

  # IDEA, if none is specified
  if [ -z "$ide_flavour" ]; then
    ide_flavour="idea"
  fi
}

# ============================================================================
# Source Resolution
# ============================================================================

# Sets ide_download_url to the default download URL for the requested flavour.
# Returns 1 for a flavour that has no default download URL.
default_ide_download_url() {
  ide_download_url=""

  # After updating the versions here, update the editor definitions in https://github.com/eclipse-che/che-operator/tree/main/editors-definitions
  case "$ide_flavour" in
    idea)
      ide_download_url="https://download.jetbrains.com/idea/idea-2026.3.0.1.tar.gz"
      ;;
    webstorm)
      ide_download_url="https://download.jetbrains.com/webstorm/WebStorm-2026.3.0.1.tar.gz"
      ;;
    pycharm)
      ide_download_url="https://download.jetbrains.com/python/pycharm-2026.3.0.2.tar.gz"
      ;;
    goland)
      ide_download_url="https://download.jetbrains.com/go/goland-2026.3.0.1.tar.gz"
      ;;
    clion)
      ide_download_url="https://download.jetbrains.com/cpp/CLion-2026.3.0.3.tar.gz"
      ;;
    phpstorm)
      ide_download_url="https://download.jetbrains.com/webide/PhpStorm-2026.3.0.1.tar.gz"
      ;;
    rubymine)
      ide_download_url="https://download.jetbrains.com/ruby/RubyMine-2026.3.0.1.tar.gz"
      ;;
    rider)
      ide_download_url="https://download.jetbrains.com/rider/JetBrains.Rider-2026.3.0.2.tar.gz"
      ;;
    *)
      return 1
      ;;
  esac

  return 0
}

# Reads EDITOR_DOWNLOAD_URL_<ID> for the requested IDE id, where <ID> is the
# editor id with '/' and '-' each translated to '_' and uppercased.
# Sets editor_download_url_env_name and editor_download_url_configured.
editor_download_url_from_env() {
  editor_download_url_env_name="EDITOR_DOWNLOAD_URL_$(printf '%s' "$ide_id" | tr '/' '_' | tr '-' '_' | tr '[:lower:]' '[:upper:]')"
  editor_download_url_configured=""

  # printenv avoids evaluating the variable name as shell code. Fall back to the
  # eval form for minimal images that do not ship printenv.
  if command -v printenv >/dev/null 2>&1; then
    editor_download_url_configured=$(printenv "$editor_download_url_env_name" || true)
  else
    editor_download_url_configured=$(eval "echo \"\$${editor_download_url_env_name}\"")
  fi
}

# Uses IDE_RPM_PACKAGE_PATH when it points to an existing RPM file.
# Returns 1 (after warning about a missing file) to let the caller fall back to downloading.
resolve_rpm_source() {
  ide_rpm_package_path="${IDE_RPM_PACKAGE_PATH:-}"

  if [ -z "$ide_rpm_package_path" ]; then
    return 1
  fi

  if [ -f "$ide_rpm_package_path" ]; then
    ide_source="$ide_rpm_package_path"
    IDE_SOURCE_KIND="rpm"
    return 0
  fi

  echo "IDE_RPM_PACKAGE_PATH is set to '$ide_rpm_package_path' but the file does not exist; falling back to download."
  return 1
}

# Resolves the download URL: the flavour default, overridden by EDITOR_DOWNLOAD_URL_<ID>.
resolve_download_source() {
  if ! default_ide_download_url; then
    echo "Unknown IDE is specified: $ide_flavour" >&2
    echo "Check the editor definition." >&2
    exit 1
  fi

  editor_download_url_from_env
  if [ -n "$editor_download_url_configured" ]; then
    ide_download_url="$editor_download_url_configured"
    echo "Using editor download URL from environment variable: $ide_download_url"
  else
    echo "Using editor download: $ide_download_url"
  fi

  ide_source="$ide_download_url"
  IDE_SOURCE_KIND="url"
}

# priority over downloading.
resolve_ide_source() {
  if resolve_rpm_source; then
    return 0
  fi

  resolve_download_source
}

# ============================================================================
# Installation
# ============================================================================

# Pre-condition: reuse a previous install only if it produced the expected layout.
installed_ide_is_current() {
  prev_ide_download=""
  if [ -e .ide-download-complete ]; then
    prev_ide_download=$(cat .ide-download-complete || true)
  fi

  [ "$prev_ide_download" = "$ide_source" ] && [ -f "$ide_server_path/product-info.json" ]
}

# RPM payloads must place the IDE tree under a single top-level directory
# (bin/, lib/, plugins/, product-info.json, etc. all nested one level under it,
# the directory's name itself does not matter), mirroring what tar's
# --strip-components=1 flattens out of the official JetBrains tarballs. That
# directory is stripped off during extraction below, so
# entrypoint-init-container.sh ends up with the exact same flattened layout
# regardless of which installation source was used. rpm2archive prefixes paths
# with "./", so for RPMs the leading "./" is stripped as well.
#
# To inspect an RPM's structure without extracting it, run:
#   rpm -qlp <path-to.rpm> | tree --fromfile -L 2 .
# Expected shape:
#   .
#   └── idea-server
#       ├── bin
#       ├── jbr
#       ├── lib
#       ├── plugins
#       ├── product-info.json
#       └── ...
install_ide_from_rpm() {
  echo "Installing IDE binaries from RPM package: $ide_source"
  # rpm2archive emits "./<top-dir>/..."; strip "./" and <top-dir>.
  # Skip rpmbuild's /usr/lib/.build-id entries.
  rpm2archive --nocompression - < "$ide_source" \
    | tar xf - --strip-components=2 --exclude='./usr*'
}

# Credentials and CA trust for the download mirror, both optional and mounted
# by the admin. netrc keeps credentials out of the process table and supports
# per-host credentials when different IDEs are mirrored on different hosts.
# Sets curl_netrc_file and curl_cacert_file (empty when not usable) so the
# caller can pass them as quoted positional parameters to curl.
build_curl_auth_args() {
  curl_netrc_file=""
  curl_cacert_file=""

  if [ -n "${IDE_DOWNLOAD_NETRC_FILE:-}" ]; then
    if [ -f "$IDE_DOWNLOAD_NETRC_FILE" ]; then
      echo "Using download credentials from netrc file: $IDE_DOWNLOAD_NETRC_FILE"
      curl_netrc_file="$IDE_DOWNLOAD_NETRC_FILE"
    else
      echo "IDE_DOWNLOAD_NETRC_FILE is set to '$IDE_DOWNLOAD_NETRC_FILE' but the file does not exist; downloading anonymously."
    fi
  fi

  if [ -n "${IDE_DOWNLOAD_CACERT_FILE:-}" ]; then
    if [ -f "$IDE_DOWNLOAD_CACERT_FILE" ]; then
      echo "Using CA certificate from: $IDE_DOWNLOAD_CACERT_FILE"
      curl_cacert_file="$IDE_DOWNLOAD_CACERT_FILE"
    else
      echo "IDE_DOWNLOAD_CACERT_FILE is set to '$IDE_DOWNLOAD_CACERT_FILE' but the file does not exist; using default CA trust."
    fi
  fi
}

install_ide_from_url() {
  echo "Downloading IDE binaries..."

  build_curl_auth_args

  # Build the optional auth arguments as positional parameters so every path
  # stays quoted (no word-splitting of admin-provided mount paths).
  set --
  if [ -n "$curl_netrc_file" ]; then
    set -- "$@" --netrc-file "$curl_netrc_file"
  fi
  if [ -n "$curl_cacert_file" ]; then
    set -- "$@" --cacert "$curl_cacert_file"
  fi

  curl -fsSL "$@" "$ide_source" | tar xzf - --strip-components=1
}

# Post-condition: fail fast instead of caching a broken extraction.
verify_ide_installation() {
  if [ ! -f "$ide_server_path/product-info.json" ]; then
    echo "ERROR: IDE installation is missing $ide_server_path/product-info.json." >&2
    exit 1
  fi
}

record_installed_source() {
  printf '%s' "$ide_source" > .ide-download-complete
}

# ============================================================================
# Volume Provisioning
# ============================================================================

provision_volume_payloads() {
  cp -r /status-app/ "$ide_server_path"
  cp /entrypoint-volume.sh "$ide_server_path"

  # Copy Node.js binaries to the editor volume.
  # It will be copied to the user container if it's absent.
  cp /usr/bin/node "$ide_server_path"/node-ubi9
  cp /node-ubi8 "$ide_server_path"/node-ubi8
  cp -r /node-ubi8-ld_libs/. "$ide_server_path"/node-ubi8-ld_libs
  cp -r /node-ubi9-ld_libs/. "$ide_server_path"/node-ubi9-ld_libs

  # Copy the folder with machine-exec binaries compatible with UBI8/9
  cp -r /machine-exec-bin/. "$ide_server_path"/machine-exec-bin

  # Copy the plugin that communicates with the machine-exec server
  mkdir -p "$ide_server_path/ide-plugin"
  cp -a /ide-plugin/. "$ide_server_path/ide-plugin/"

  echo "Volume content:"
  ls -la "$ide_server_path"
}

# ============================================================================
# Main
# ============================================================================

main() {
  resolve_ide_args "$@"

  # Download the IDE binaries and install them to the shared volume.
  cd "$ide_server_path" || exit

  resolve_ide_source

  if installed_ide_is_current; then
    echo "IDE binaries already installed and source unchanged. Skipping."
  else
    case "$IDE_SOURCE_KIND" in
      rpm)
        install_ide_from_rpm
        ;;
      url)
        install_ide_from_url
        ;;
    esac

    verify_ide_installation
    record_installed_source
  fi

  provision_volume_payloads
}

main "$@"
