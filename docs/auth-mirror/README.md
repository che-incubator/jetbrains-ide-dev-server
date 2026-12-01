# Authenticated IDE download: netrc + private CA example

A self-contained setup for exercising the authenticated download path in
[`entrypoint-init-container.sh`](../../entrypoint-init-container.sh) — the
`IDE_DOWNLOAD_NETRC_FILE` and `IDE_DOWNLOAD_CACERT_FILE` environment variables
(see the script around the `curl_auth_args` block).

Two variants are available:

- **Local (podman)**: [`test-auth-download.sh`](test-auth-download.sh) stands up an
  authenticated HTTPS mirror in containers and runs the init script against it —
  see below.
- **Cluster (OpenShift / Dev Spaces)**: [`cluster-test.md`](cluster-test.md) documents
  the full end-to-end setup against a real Dev Spaces workspace: in-cluster
  authenticated mirror, Secret auto-mounting, custom editor definition, and the
  troubleshooting for every failure encountered along the way.

The local variant sets up a mirror that is deliberately hard to reach:

- **TLS**: the mirror serves a certificate issued by a **private CA** that is not
  in the container's trust store, so the download fails the handshake unless
  `IDE_DOWNLOAD_CACERT_FILE` points at the CA's PEM.
- **Auth**: the mirror requires **HTTP Basic authentication**, so the download
  fails with `401` unless `IDE_DOWNLOAD_NETRC_FILE` points at a netrc file with a
  matching `machine` record.

Only when both are provided does the IDE download and the init container
succeed.

## Prerequisites

- `podman` or `docker`, plus `openssl` and `curl` on the host.
- The init container image, built from this repository. If the local image
  `che-idea-dev-server:next` does not exist, the script builds it (set
  `AUTO_BUILD=0` to get an error with instructions instead). This involves
  building the Che integration plugin first (`./gradlew buildPlugin` in
  `che-integration-plugin/`, needs a JDK — the Dockerfile copies the pre-built
  zip because the in-container build fails); the plugin zip is only rebuilt when
  missing unless `REBUILD_PLUGIN=1` is set.

  A local build is required because the script exercises the
  authenticated-download feature (`IDE_DOWNLOAD_NETRC_FILE` /
  `IDE_DOWNLOAD_CACERT_FILE`) in `build/scripts/entrypoint-init-container.sh`;
  until that feature is merged to `main`, the CI-published
  `quay.io/che-incubator/che-idea-dev-server:next` image does not contain it.
  Once merged, a published image can be used via
  `INIT_IMAGE=quay.io/che-incubator/che-idea-dev-server:next`.

  The build scripts are `COPY`'d into the image, not bind-mounted, so after
  editing them re-run with `REBUILD_IMAGE=1` to pick up the changes.

- An IDE server tarball is **not** required: by default the script generates a
  minimal fake one (a small gzip tarball containing `product-info.json`) under
  `$WORK_DIR`, which is all the init container's download-and-extract pipeline
  needs. To also exercise extracting a real IDE, pass a real tarball as the
  first argument or set `IDE_TARBALL_URL`.

## Run it

From this directory:

```sh
./test-auth-download.sh /path/to/idea-2026.1.tar.gz
```

or simply:

```sh
./test-auth-download.sh
```

The script generates everything under `$TMPDIR/jetbrains-ide-auth-mirror-test`
(override with `WORK_DIR`):

| Path | Contents |
| --- | --- |
| `ca.crt` | Private CA PEM — mount this as `IDE_DOWNLOAD_CACERT_FILE` |
| `certs/server.crt`, `certs/server.key` | Mirror's TLS certificate/key |
| `netrc` | `machine ide-mirror login ... password ...` |
| `auth/htpasswd` | nginx Basic auth file |
| `nginx.conf` | Mirror configuration |
| `idea-2026.1.tar.gz` | The fake IDE tarball served by the mirror (or your real one) |
| `idea-server/product-info.json`, `.ide-download-complete` | Manifest files copied out of the install volume for inspection |

The IDE itself is installed into a named volume
(`jetbrains-ide-auth-mirror-test-idea-server` by default), because GNU tar
cannot extract the tarball's symlinks onto a podman-machine bind mount on
macOS (virtiofs). On a Linux host you can install directly into
`$WORK_DIR/idea-server` instead:

```sh
IDE_SERVER_BIND_MOUNT=1 ./test-auth-download.sh /path/to/idea-2026.1.tar.gz
```

The mirror container and network are removed on exit; set `KEEP_MIRROR=1` to
leave them running for manual probing. The install volume is kept so a second
run can demonstrate the download-skip path; remove it with `CLEAN_VOLUME=1`
(or `podman volume rm jetbrains-ide-auth-mirror-test-idea-server`).

To inspect the installed IDE:

```sh
podman run --rm -v jetbrains-ide-auth-mirror-test-idea-server:/idea-server:ro \
  --entrypoint sh che-idea-dev-server:next -c 'ls -la /idea-server'
```

## Verify the failure modes manually

With `KEEP_MIRROR=1`, the mirror is published on `127.0.0.1:8443`. Use
`--resolve` so the certificate's `ide-mirror` SAN matches:

```sh
WORK=$TMPDIR/jetbrains-ide-auth-mirror-test

# No CA: TLS handshake fails (self-signed/private CA)
curl -v https://ide-mirror:8443/health \
  --resolve ide-mirror:8443:127.0.0.1

# CA only: TLS succeeds, request is rejected with 401
curl -v --cacert "$WORK/ca.crt" https://ide-mirror:8443/health \
  --resolve ide-mirror:8443:127.0.0.1

# CA + credentials: 200 OK
curl -fsS --cacert "$WORK/ca.crt" -u mirror-user:mirror-pass \
  https://ide-mirror:8443/health \
  --resolve ide-mirror:8443:127.0.0.1
```

The corresponding init container behavior is:

| `IDE_DOWNLOAD_NETRC_FILE` | `IDE_DOWNLOAD_CACERT_FILE` | Result |
| --- | --- | --- |
| unset | unset | TLS handshake fails |
| unset | set | TLS succeeds, download fails with `401` |
| set | set | download succeeds; a re-run with the same URL skips it |

A failed download never caches a broken install: `curl -f` plus `set -e` exit
the init container, and `product-info.json` is checked before
`.ide-download-complete` is written.

## Using this in a Dev Workspace / air-gapped mirror

Point the init container at the real mirror and mount the two files read-only.
The download URL environment variable name is derived from the IDE id passed as
the second argument, e.g. `idea test` → `EDITOR_DOWNLOAD_URL_TEST`:

```yaml
- name: editor-injector
  container:
    image: quay.io/che-incubator/che-idea-dev-server:next
    command: ['/entrypoint-init-container.sh', 'idea', 'test']
    env:
      - name: EDITOR_DOWNLOAD_URL_TEST
        value: https://ide-mirror.example.com/idea-2026.1.tar.gz
      - name: IDE_DOWNLOAD_NETRC_FILE
        value: /run/secrets/ide-download-netrc
      - name: IDE_DOWNLOAD_CACERT_FILE
        value: /run/secrets/ide-download-ca.crt
    volumeMounts:
      - name: ide-download-netrc
        path: /run/secrets/ide-download-netrc
      - name: ide-download-ca
        path: /run/secrets/ide-download-ca.crt
```

Provide those paths via Kubernetes Secrets (mounted into the pod) or a derived
image. The netrc file uses one record per mirror host:

```
machine ide-mirror.example.com
  login <user>
  password <password>
```

`IDE_DOWNLOAD_CACERT_FILE` must be a PEM bundle containing the CA that signed
the mirror's certificate; intermediate certificates can be concatenated into
the same file. If either variable is set but the file does not exist, the
script logs a warning and falls back to anonymous download / default CA trust.
