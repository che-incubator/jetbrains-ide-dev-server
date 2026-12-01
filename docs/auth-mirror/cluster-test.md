# Testing authenticated IDE downloads in an OpenShift / Dev Spaces cluster (CRW-12907)

End-to-end instructions for exercising the `IDE_DOWNLOAD_NETRC_FILE` and
`IDE_DOWNLOAD_CACERT_FILE` support in `entrypoint-init-container.sh` against a
real OpenShift / Dev Spaces cluster, using a self-hosted authenticated HTTPS
mirror.

The setup deliberately reproduces an air-gapped mirror that is hard to reach:

- **TLS**: the mirror serves a certificate issued by a **private CA** that is
  not in the container's trust store — the download fails the handshake unless
  `IDE_DOWNLOAD_CACERT_FILE` points at the CA's PEM.
- **Auth**: the mirror requires **HTTP Basic authentication** — the download
  fails with `401` unless `IDE_DOWNLOAD_NETRC_FILE` points at a netrc file with
  a matching `machine` record.

Everything runs inside the cluster; no Route is needed because the workspace
init container reaches the mirror via the Service's cluster DNS name.

For a local (podman-based) variant of the same test, see
[`test-auth-download.sh`](test-auth-download.sh) and its
[README](README.md).

## What is tested

| Variable | Value used here |
| --- | --- |
| `EDITOR_DOWNLOAD_URL_<ID>` | `https://ide-mirror.ide-mirror-test.svc:8443/idea-2026.1.tar.gz` |
| `IDE_DOWNLOAD_NETRC_FILE` | `/run/secrets/ide-download/netrc` (Secret auto-mounted into the workspace) |
| `IDE_DOWNLOAD_CACERT_FILE` | `/run/secrets/ide-download/ca.crt` (same Secret) |

Success criterion — the `editor-injector` init container log shows:

```
Using editor download URL from environment variable: https://ide-mirror.ide-mirror-test.svc:8443/...
Downloading IDE binaries...
Using download credentials from netrc file: /run/secrets/ide-download/netrc
Using CA certificate from: /run/secrets/ide-download/ca.crt
...
Volume content:
```

## Prerequisites

- `oc` logged in to the cluster, with permission to create projects (for the
  mirror namespace).
- The Dev Spaces dashboard reachable, and knowledge of your **workspace
  namespace** (e.g. `adietish-che`). Find it with `oc get dw -A` (if permitted)
  or by starting a workspace and checking the project.
- The init container image containing the CRW-12907 change, built and pushed
  (e.g. `quay.io/<you>/che-ide-dev-server:CRW-12907`).
- An editor definition (Devfile) that uses that image — see step 7.

Set the two namespaces once and reuse them throughout:

```sh
MIRROR_NS=ide-mirror-test
WS_NS=<your-workspace-namespace>      # e.g. adietish-che
```

## Step 1 — mirror namespace, CA, and certificates

> **Gotcha (hit during testing):** generate certificates with a realistic
> validity (`-days 365`). We initially used `-days 2` for a "quick" test and the
> certificate expired before the cluster test was run, producing
> `curl: (60) SSL certificate problem: certificate has expired` two days later.

```sh
oc new-project "$MIRROR_NS" 2>/dev/null || oc project "$MIRROR_NS"

WORK="$TMPDIR/ide-mirror-certs"; rm -rf "$WORK"; mkdir -p "$WORK"; cd "$WORK"

# Private CA
openssl req -x509 -newkey rsa:2048 -nodes -days 365 \
  -keyout ca.key -out ca.crt -subj '/CN=IDE mirror test CA'

# Server certificate. The SAN must match the Service DNS name the init
# container will use — <service>.<namespace>.svc
openssl req -newkey rsa:2048 -nodes -keyout server.key -out server.csr \
  -subj "/CN=ide-mirror.$MIRROR_NS.svc"

printf 'subjectAltName=DNS:ide-mirror.%s.svc,DNS:ide-mirror.%s.svc.cluster.local,DNS:localhost,IP:127.0.0.1\n' \
  "$MIRROR_NS" "$MIRROR_NS" > server.ext

openssl x509 -req -in server.csr -CA ca.crt -CAkey ca.key -CAcreateserial \
  -out server.crt -days 365 -extfile server.ext

# Basic auth credentials
printf 'mirror-user:%s\n' "$(openssl passwd -apr1 'mirror-pass')" > htpasswd
```

## Step 2 — the IDE tarball

**For testing authentication only**, a tiny fake tarball is enough. The init
script's post-condition only checks that `product-info.json` exists after
extraction, so a few hundred bytes is sufficient and avoids moving 1.5 GB into
the cluster:

```sh
mkdir -p fake-ide
echo '{"name":"Fake IDE"}' > fake-ide/product-info.json
tar czf idea-2026.1.tar.gz fake-ide
```

> The IDE itself will not start from the fake tarball — that is expected. See
> "Swapping in the real tarball" below for a fully working workspace.

Store it in a **Secret** (ConfigMaps are awkward with binary data):

```sh
oc create secret generic mirror-fake-ide -n "$MIRROR_NS" \
  --from-file=idea-2026.1.tar.gz=idea-2026.1.tar.gz \
  --dry-run=client -o yaml | oc apply -f -
```

## Step 3 — the nginx mirror

> **Gotcha (hit during testing):** `registry.access.redhat.com/ubi9/nginx-124`
> is an **S2I builder image** — its default command prints usage text and
> exits (CrashLoopBackOff). Use `nginxinc/nginx-unprivileged` (or override the
> UBI image's command with `["/usr/sbin/nginx"] args: ["-g", "daemon off;"]`).
>
> **Gotcha (hit during testing):** nginx runs as a non-root, arbitrary UID
> under OpenShift SCCs. The config must keep `pid` and all temp paths under
> `/tmp`, otherwise nginx dies with
> `open() "/run/nginx.pid" failed (13: Permission denied)`.

```sh
oc create secret tls mirror-tls -n "$MIRROR_NS" \
  --cert="$WORK/server.crt" --key="$WORK/server.key" \
  --dry-run=client -o yaml | oc apply -f -

oc create secret generic mirror-auth -n "$MIRROR_NS" \
  --from-file=htpasswd="$WORK/htpasswd" \
  --dry-run=client -o yaml | oc apply -f -

oc apply -n "$MIRROR_NS" -f - <<EOF
apiVersion: v1
kind: ConfigMap
metadata:
  name: mirror-nginx-conf
data:
  nginx.conf: |
    pid /tmp/nginx.pid;
    error_log /dev/stderr;

    events {}

    http {
      access_log /dev/stdout;

      client_body_temp_path /tmp/client_temp;
      proxy_temp_path       /tmp/proxy_temp;
      fastcgi_temp_path     /tmp/fastcgi_temp;
      uwsgi_temp_path       /tmp/uwsgi_temp;
      scgi_temp_path        /tmp/scgi_temp;

      server {
        listen 8443 ssl;
        server_name ide-mirror.$MIRROR_NS.svc;

        ssl_certificate     /etc/nginx/certs/tls.crt;
        ssl_certificate_key /etc/nginx/certs/tls.key;

        auth_basic           "IDE mirror";
        auth_basic_user_file /etc/nginx/auth/htpasswd;

        root /srv/www;
        location / { try_files \$uri =404; }
      }
    }
---
apiVersion: apps/v1
kind: Deployment
metadata:
  name: ide-mirror
spec:
  replicas: 1
  selector:
    matchLabels: {app: ide-mirror}
  template:
    metadata:
      labels: {app: ide-mirror}
    spec:
      containers:
        - name: nginx
          image: nginxinc/nginx-unprivileged:1.27-alpine
          ports:
            - containerPort: 8443
          readinessProbe:
            tcpSocket: {port: 8443}
            initialDelaySeconds: 2
            periodSeconds: 2
          volumeMounts:
            - {name: conf, mountPath: /etc/nginx/nginx.conf, subPath: nginx.conf, readOnly: true}
            - {name: auth, mountPath: /etc/nginx/auth,   readOnly: true}
            - {name: tls,  mountPath: /etc/nginx/certs,  readOnly: true}
            - {name: www,  mountPath: /srv/www,          readOnly: true}
      volumes:
        - {name: conf, configMap: {name: mirror-nginx-conf}}
        - {name: auth, secret: {secretName: mirror-auth}}
        - {name: tls,  secret: {secretName: mirror-tls}}
        - {name: www,  secret: {secretName: mirror-fake-ide}}   # or a PVC/image with the real tarball
---
apiVersion: v1
kind: Service
metadata:
  name: ide-mirror
spec:
  selector: {app: ide-mirror}
  ports:
    - name: https
      port: 8443
      targetPort: 8443
EOF

oc rollout status deployment/ide-mirror -n "$MIRROR_NS"
```

## Step 4 — allow the workspace namespace to reach the mirror

> **Gotcha (hit during testing):** `oc new-project` installs the default
> OpenShift NetworkPolicies, including **`allow-same-namespace`**. Pods in the
> workspace namespace could resolve the mirror's Service DNS but TCP timed out
> (`curl: (28) Connection timed out`). This step is mandatory unless the mirror
> lives in the same namespace as the workspaces.

```sh
oc apply -n "$MIRROR_NS" -f - <<EOF
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata:
  name: allow-from-workspaces
spec:
  podSelector:
    matchLabels:
      app: ide-mirror
  ingress:
    - from:
        - namespaceSelector:
            matchLabels:
              kubernetes.io/metadata.name: "$WS_NS"
      ports:
        - protocol: TCP
          port: 8443
EOF
```

For a real air-gapped deployment, allow the namespaces where Dev Spaces
creates workspaces (or all namespaces labelled appropriately).

## Step 5 — credentials Secret and preflight check

The netrc `machine` must match the **hostname** of the download URL (no port,
no scheme). Create the Secret in the mirror namespace first and prove the
mirror works:

```sh
cat > netrc <<EOF
machine ide-mirror.$MIRROR_NS.svc
  login mirror-user
  password mirror-pass
EOF

oc create secret generic ide-download-creds -n "$MIRROR_NS" \
  --from-file=netrc=netrc --from-file=ca.crt="$WORK/ca.crt" \
  --dry-run=client -o yaml | oc apply -f -

oc delete job mirror-auth-check -n "$MIRROR_NS" --ignore-not-found
oc apply -n "$MIRROR_NS" -f - <<'EOF'
apiVersion: batch/v1
kind: Job
metadata:
  name: mirror-auth-check
spec:
  backoffLimit: 0
  template:
    spec:
      restartPolicy: Never
      containers:
        - name: curl
          image: curlimages/curl
          command: ["sh", "-c"]
          args:
            - >-
              curl -fsSI --netrc-file /secrets/netrc --cacert /secrets/ca.crt
              https://ide-mirror.ide-mirror-test.svc:8443/idea-2026.1.tar.gz
          volumeMounts:
            - {name: creds, mountPath: /secrets, readOnly: true}
      volumes:
        - name: creds
          secret: {secretName: ide-download-creds, defaultMode: 0444}
EOF

oc wait --for=condition=complete job/mirror-auth-check -n "$MIRROR_NS" --timeout=60s
oc logs job/mirror-auth-check -n "$MIRROR_NS"
```

Expected: `HTTP/1.1 200 OK` (`Content-Length: 606` for the fake tarball).
`401` means the netrc host/password is wrong; a TLS error means the CA or SAN
is wrong. Note `defaultMode: 0444` — the non-root curl user cannot read
root-owned `0400` Secret files.

## Step 6 — mount the Secret into workspaces

Create the same Secret in the **workspace namespace** (the Dev Spaces
auto-mount mechanism only looks there) and mark it for mounting:

```sh
oc create secret generic ide-download-creds -n "$WS_NS" \
  --from-file=netrc=netrc --from-file=ca.crt="$WORK/ca.crt" \
  --dry-run=client -o yaml | oc apply -f -

oc label secret ide-download-creds -n "$WS_NS" \
  controller.devfile.io/mount-to-devworkspace=true \
  controller.devfile.io/watch-secret=true

oc annotate secret ide-download-creds -n "$WS_NS" \
  controller.devfile.io/mount-path=/run/secrets/ide-download
```

This mounts the Secret's keys as `/run/secrets/ide-download/netrc` and
`/run/secrets/ide-download/ca.crt` into the workspace containers. Secrets are
mounted read-only by default.

Notes:

- The Secret must exist **before** the workspace is created (or the workspace
  must be restarted afterwards).
- The auto-mount mechanism mounts into **all** containers of the workspace, so
  the developer can read the netrc. Acceptable for testing; for production,
  scope the mount to `editor-injector` only (e.g. a Devfile volume with
  `pod-overrides` backed by the Secret), and have an admin create the Secret.
- If the CA or credentials change later, patch the Secret's `data` directly so
  the labels/annotations are preserved:
  ```sh
  CA_B64=$(base64 < "$WORK/ca.crt" | tr -d '\n')
  oc patch secret ide-download-creds -n "$WS_NS" --type=merge -p "{\"data\":{\"ca.crt\":\"$CA_B64\"}}"
  ```

## Step 7 — the editor definition

Use a custom editor definition (Devfile) with the image that contains the
CRW-12907 change:

```yaml
- name: editor-injector
  container:
    image: quay.io/<you>/che-ide-dev-server:CRW-12907
    command: ['/entrypoint-init-container.sh', 'idea', 'che-incubator/che-idea-server/next']
    volumeMounts:
      - name: idea-server
        path: /idea-server
    env:
      - name: EDITOR_DOWNLOAD_URL_CHE_INCUBATOR_CHE_IDEA_SERVER_NEXT
        value: https://ide-mirror.ide-mirror-test.svc:8443/idea-2026.1.tar.gz
      - name: IDE_DOWNLOAD_NETRC_FILE
        value: /run/secrets/ide-download/netrc
      - name: IDE_DOWNLOAD_CACERT_FILE
        value: /run/secrets/ide-download/ca.crt
```

> **Gotcha (hit during testing):** the env var name is derived from the
> **second argument** of the command (the editor id) — it must match exactly:
>
> ```
> che-incubator/che-idea-server/next
>   -> tr '/' '_' and '-' '_' , uppercase, prefix EDITOR_DOWNLOAD_URL_
>   -> EDITOR_DOWNLOAD_URL_CHE_INCUBATOR_CHE_IDEA_SERVER_NEXT
> ```
>
> A mismatch is silent: the script falls back to the official JetBrains URL
> and downloads the real IDE. If you change the id (e.g. `local/mirror-test`),
> the variable becomes `EDITOR_DOWNLOAD_URL_LOCAL_MIRROR_TEST`.
>
> Also make sure `IDE_RPM_PACKAGE_PATH` is **not** set — the local RPM takes
> priority over downloading.

## Step 8 — create the workspace and verify

Start a workspace from any normal devfile (e.g. the nodejs sample) with the
custom editor — the editor definition goes in the `che-editor` parameter, not
in the workspace devfile:

```
https://<devspaces-host>/f?url=https://github.com/che-samples/web-nodejs-sample&che-editor=<raw-editor-definition-url>
```

Then:

```sh
# the workspace id is stable across restarts; use your workspace's name
DW_NAME=<your-workspace-name>   # e.g. crw-12907-nodejs-1
DWID=$(oc get dw "$DW_NAME" -n "$WS_NS" -o jsonpath='{.status.devWorkspaceId}')

oc get pods -n "$WS_NS" -l controller.devfile.io/devworkspace_id="$DWID"

POD=$(oc get pods -n "$WS_NS" -l controller.devfile.io/devworkspace_id="$DWID" \
  -o jsonpath='{.items[0].metadata.name}')

oc get pod "$POD" -n "$WS_NS" \
  -o jsonpath='{range .status.initContainerStatuses[*]}{.name}{"  "}{.state}{"\n"}{end}'

oc logs "$POD" -n "$WS_NS" -c editor-injector
```

Use the workspace id label (`controller.devfile.io/devworkspace_id`); the pods
are not labelled with the workspace *name*. If the init container fails, the
controller scales the Deployment to 0 and pod logs become unavailable — see
"Getting the init container log" below.

Expected: all init containers `Completed` with exit code 0, the log excerpt
from the top of this document, and the workspace `Running`.

## Negative tests

Restart the workspace (delete it and create a new one, so the volume cache
does not interfere) with each variable removed:

| Removed | Expected `editor-injector` behaviour |
| --- | --- |
| `IDE_DOWNLOAD_CACERT_FILE` (and mount) | TLS handshake failure (`curl: (60) SSL certificate problem`) |
| `IDE_DOWNLOAD_NETRC_FILE` (and mount) | TLS succeeds, download gets `401`, init container fails |
| neither | download succeeds; a re-run with the same URL is skipped (`IDE binaries already installed and source unchanged. Skipping.`) |

Restart an existing workspace with:

```sh
oc patch dw <workspace-name> -n "$WS_NS" --type=merge -p '{"spec":{"started":false}}'
oc patch dw <workspace-name> -n "$WS_NS" --type=merge -p '{"spec":{"started":true}}'
```

## Swapping in the real tarball

The fake tarball validates the auth path but cannot start an IDE. For a fully
working workspace:

1. Serve the real `idea-2026.1.tar.gz` from the mirror (PVC or image instead
   of the Secret).
2. Use a **different filename/URL** (e.g. `idea-real-2026.1.tar.gz`) — the
   volume's `.ide-download-complete` marker caches the previous URL and would
   cause the init container to skip the download.
3. Update `EDITOR_DOWNLOAD_URL_<ID>` and restart (or create a new workspace).

## Getting the init container log

When the init container crashloops, the DevWorkspace controller eventually
scales the Deployment to 0 and the pod (and its logs) disappear. Two options:

Catch the pod while it exists:

```sh
while :; do
  POD=$(oc get pods -n "$WS_NS" -l controller.devfile.io/devworkspace_id="$DWID" \
    -o jsonpath='{.items[0].metadata.name}' 2>/dev/null)
  if [ -n "$POD" ]; then
    oc logs "$POD" -n "$WS_NS" -c editor-injector --previous 2>/dev/null \
      || oc logs "$POD" -n "$WS_NS" -c editor-injector 2>/dev/null
    break
  fi
  sleep 0.2
done
```

Or reproduce the init container as a standalone pod in the mirror namespace
(same image, command, env and Secret; jobs/pods are usually forbidden in the
Dev Spaces-managed workspace namespace but allowed in your own):

```sh
oc apply -n "$MIRROR_NS" -f - <<'EOF'
apiVersion: v1
kind: Pod
metadata:
  name: editor-injector-debug
spec:
  restartPolicy: Never
  containers:
    - name: editor-injector
      image: quay.io/<you>/che-ide-dev-server:CRW-12907
      command: ['/entrypoint-init-container.sh', 'idea', 'che-incubator/che-idea-server/next']
      env:
        - name: EDITOR_DOWNLOAD_URL_CHE_INCUBATOR_CHE_IDEA_SERVER_NEXT
          value: https://ide-mirror.ide-mirror-test.svc:8443/idea-2026.1.tar.gz
        - name: IDE_DOWNLOAD_NETRC_FILE
          value: /run/secrets/ide-download/netrc
        - name: IDE_DOWNLOAD_CACERT_FILE
          value: /run/secrets/ide-download/ca.crt
      volumeMounts:
        - {name: idea-server, mountPath: /idea-server}
        - {name: ide-download, mountPath: /run/secrets/ide-download, readOnly: true}
  volumes:
    - name: idea-server
      emptyDir: {}
    - name: ide-download
      secret: {secretName: ide-download-creds, defaultMode: 0444}
EOF

oc logs pod/editor-injector-debug -n ide-mirror-test
```

## Troubleshooting

| Symptom | Cause | Fix |
| --- | --- | --- |
| IDE downloaded from `download.jetbrains.com` | env var name does not match the id-derived name | see step 7 naming rule |
| `curl` hangs ~90 s, then `Connection timed out` | workspace namespace cannot reach the mirror (default `allow-same-namespace` NetworkPolicy) | step 4 NetworkPolicy |
| `curl: (60) SSL certificate problem: certificate has expired` | test certificate expired | reissue CA/server cert, update `mirror-tls` and `ca.crt` in `ide-download-creds` (both namespaces), restart the mirror deployment |
| `curl: (60) SSL certificate problem: self-signed certificate` | `ca.crt` in the Secret does not match the CA that signed the server cert, or SAN does not include the Service DNS name | reissue / update the Secret |
| `401 Unauthorized` | netrc `machine` does not match the URL host (no port, no scheme), or wrong password | fix the netrc |
| Mirror pod CrashLoopBackOff, prints S2I usage text | `ubi9/nginx-124` is an S2I builder image | use `nginxinc/nginx-unprivileged` or override the command |
| `open() "/run/nginx.pid" failed (13: Permission denied)` | nginx runs as arbitrary non-root UID | `pid /tmp/nginx.pid;` and `/tmp` temp paths in the config |
| `Error creating: ... 'controller.devfile.io/creator' label is missing` | the editor definition was used as the workspace devfile instead of as the editor | pass it via `che-editor=...` with a normal workspace devfile |
| Secret not visible in the pod | Secret created after the workspace, or in the wrong namespace | create in the workspace namespace and restart the workspace |
| Cannot create Jobs in the workspace namespace | Dev Spaces RBAC | run the debug pod in the mirror namespace instead |
| Init container succeeds but IDE does not start | fake tarball | swap in the real tarball (different URL) |

## Cleanup

```sh
oc delete dw crw-12907-nodejs-1 -n "$WS_NS" 2>/dev/null
oc delete secret ide-download-creds -n "$WS_NS"
oc delete project "$MIRROR_NS"
```

## Notes for the CRW-12907 documentation

- The netrc `machine` entry must equal the hostname of the download URL; one
  record per mirror host; credentials stay out of the process table.
- `IDE_DOWNLOAD_CACERT_FILE` **replaces** curl's default CA bundle — if the
  mirror redirects to another host, that host's CA must be in the same PEM.
- The mirror must be reachable from the workspace namespaces (NetworkPolicy) —
  a fresh `oc new-project` is isolated by `allow-same-namespace` by default.
- The Secret holding the netrc/CA must live in the workspace's namespace and
  be labelled for `controller.devfile.io/mount-to-devworkspace`; in multi-user
  clusters an admin must place it in every user namespace (or scope the mount
  to the `editor-injector` container for least privilege).
