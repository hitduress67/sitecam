# Server setup: your own server, step by step

SiteCam works fully offline with no server at all. Configuring one
adds auto-upload, two-way sync, client-update pages and share links —
all pointing at a server **you** control. SiteCam has no cloud of its
own and never sends anything anywhere else (see
[PRIVACY.md](../PRIVACY.md)).

Pick whichever of these you already have, or can set up cheapest:

| You have… | Use type | Two-way sync? |
|---|---|---|
| Nextcloud / ownCloud | **WebDAV** | Yes |
| Any WebDAV server (Apache, nginx, a NAS) | **WebDAV** | Yes, if it supports PROPFIND/GET |
| MinIO, Backblaze B2, AWS S3, other S3-compatible storage | **S3-compatible (MinIO / Backblaze / AWS)** | Yes |
| A web endpoint you wrote yourself | **HTTPS PUT (bearer token)** | No — write-only |

You need an **admin** crew profile to change server settings (the
default profile is admin). Open **More → Server settings** (also
reachable from **More → Settings → ⚙ Server settings (upload &
sync)**). The dialog is titled **Your server**.

## The fields, exactly as the app shows them

| Field in the app | WebDAV | S3-compatible | HTTPS PUT |
|---|---|---|---|
| **Server type** | `WebDAV` | `S3-compatible (MinIO / Backblaze / AWS)` | `HTTPS PUT (bearer token)` |
| **Endpoint URL (https://…)** | Base folder URL | Server URL, **without** the bucket | Base URL uploads are PUT under |
| **Username** / **S3 access key** | Your login name (no colon allowed) | The access key ID | *(field hidden — not used)* |
| **Password / S3 secret key / bearer token** | Password or app password | The secret access key | The bearer token |
| **Bucket (S3 only)** | *(hidden)* | Bucket name, e.g. `sitecam` | *(hidden)* |
| **Region (S3 only)** | *(hidden)* | e.g. `us-east-1` (pre-filled) | *(hidden)* |
| **Auto-upload after capture** | Off by default | Off by default | Off by default |
| **Wi-Fi only (auto-upload)** | On by default | On by default | On by default |
| **Auto-sync a project when opened (two-way, WebDAV/S3)** | Off by default | Off by default | No effect (write-only) |

Notes that save a round of debugging:

- If you type an endpoint without a scheme, SiteCam assumes
  `https://`. Trailing slashes are trimmed. Do **not** put a username
  or password in the URL (`https://user:pass@…`) — SiteCam strips
  that part out, because credentials in URLs leak into logs and
  share links. Use the username/password fields.
- Prefer `https://`. `http://` is accepted for a server on your own
  LAN, but the app warns you and asks to confirm, because credentials
  and photos then travel unencrypted.
- Credentials are encrypted on the phone with AndroidKeyStore
  (AES-GCM), are sent only to this endpoint, are never logged, and
  are never included in backups or exports. You will re-enter them
  on a new phone.

## Always: Test connection, then Save

1. Fill in the fields.
2. Tap **Test connection**. This is a real write test, not a ping:
   SiteCam PUTs a tiny file named `sitecam-connection-test.txt` into
   your folder/bucket and then deletes it. That catches read-only
   shares and wrong bucket policies that a login check would miss.
   - `Connected — test file written to your folder and removed
     again.` means you are good.
   - If it says the test file could not be deleted, uploads work but
     delete permission is missing; remove
     `sitecam-connection-test.txt` from the server yourself when
     convenient.
3. Tick **Auto-upload after capture** if you want captures to go up
   on their own (leave **Wi-Fi only (auto-upload)** ticked unless
   you are happy spending mobile data on video). Tick **Auto-sync…**
   if other phones share the same server folder.
4. Tap **Save**.

## What lands on your server

```
<endpoint>/
  <Project name>/                 (spaces/punctuation become '-')
    project.json                  (the shared project document, sync)
    client-update.html            (only when you share a client update)
    conflicts/                    (preserved losing copies, if any)
    <YYYY-MM-DD>/                 (capture date, UTC)
      <capture files>             (original, stamped copy, markup
                                   copy, voice note, .json sidecar)
```

Reports and invoices you queue for upload land in a date folder the
same way; a report/invoice share link puts the file directly in
`<Project>/`. Nothing is uploaded until you configure a
server and either enable auto-upload or tap upload/share yourself.

Uploads go through a persistent queue: if you are offline, on mobile
data with Wi-Fi-only on, or the server errors, entries wait and retry
with backoff (30 seconds, doubling, capped at 30 minutes, honouring
the server's `Retry-After`). A manual **upload now** / retry ignores
the Wi-Fi-only gate. The queue drains in a background foreground
service, so leaving the app does not stop it.

---

## Option A: Nextcloud (WebDAV)

1. In Nextcloud, create a folder for SiteCam, e.g. `SiteCam`. The
   folder must exist before the first upload — SiteCam creates the
   `<Project>/<date>/` folders inside it, not the folder itself.
2. Recommended: create an **app password** so SiteCam never holds
   your main password and you can revoke it on its own: Nextcloud
   **Settings → Personal → Security → Devices & sessions → Create
   new app password**. Name it `SiteCam`.
3. In SiteCam, **More → Server settings**:
   - **Server type:** `WebDAV`
   - **Endpoint URL:** `https://your-nextcloud.example.com/remote.php/dav/files/<username>/SiteCam`
     — replace `<username>` with your Nextcloud username and
     `SiteCam` with the folder you created. (ownCloud uses the same
     shape. If Nextcloud is installed in a sub-path, keep it:
     `https://example.com/nextcloud/remote.php/dav/files/…`.)
   - **Username:** your Nextcloud username.
   - **Password…:** the app password from step 2.
4. **Test connection**, then **Save**.

Share links and client updates point into this folder. They only
open for a recipient if your Nextcloud sharing lets that person in
(a public link share on the folder, or their own Nextcloud login).
SiteCam cannot make a private folder public — if a client says the
link asks for a login, that is Nextcloud doing its job; share the
folder in Nextcloud or send the PDF instead.

Two-way sync uses PROPFIND/GET/PUT on the same folder, so a second
phone with the same settings can **More → Download shared projects**
and pick up projects the first phone synced.

## Option B: generic WebDAV (Apache, nginx, NAS, …)

- **Server type:** `WebDAV`
- **Endpoint URL:** the URL of the folder SiteCam may write to, e.g.
  `https://dav.example.com/sitecam`. Create that folder first and
  make sure the account can write to it.
- **Username / Password:** an account allowed to write there.
  Authentication is HTTP Basic, so use `https://` outside your LAN.
  The username must not contain a colon.
- The server must accept `PUT` and `MKCOL` for uploads, `DELETE`
  for the connection-test cleanup, and `PROPFIND` + `GET` for
  two-way sync and downloading shared projects. A write-only DAV
  drop-box still works for uploads; sync will report that it cannot
  read the folder back.

## Option C: S3-compatible — MinIO, Backblaze B2, AWS

SiteCam signs requests with AWS Signature Version 4 (signing is in
the Rust core) and uses **path-style** URLs:
`<endpoint>/<bucket>/<Project>/<date>/<file>`.

### MinIO

1. In the MinIO console, create a bucket, e.g. `sitecam`.
2. Create a dedicated access key for SiteCam with a policy that only
   touches that bucket. Minimum permissions SiteCam uses:
   `s3:PutObject`, `s3:GetObject` and `s3:DeleteObject` on
   `arn:aws:s3:::sitecam/*`, plus `s3:ListBucket` on
   `arn:aws:s3:::sitecam` (listing is how sync finds shared
   projects). `DeleteObject` is only needed for the connection-test
   cleanup.
3. In SiteCam:
   - **Server type:** `S3-compatible (MinIO / Backblaze / AWS)`
   - **Endpoint URL:** your MinIO API address, e.g.
     `https://minio.example.com:9000` — the API port, not the web
     console port, and **without** the bucket name on the end.
   - **S3 access key / Password… (secret key):** the dedicated pair.
   - **Bucket (S3 only):** `sitecam`
   - **Region (S3 only):** whatever your MinIO reports;
     `us-east-1` is MinIO's default and is pre-filled.
4. **Test connection**, then **Save**.

### Backblaze B2 / AWS S3

Same fields; only the values change:

- **Endpoint URL:** the S3-compatible endpoint for your bucket's
  region, e.g. `https://s3.us-west-004.backblazeb2.com` for B2 or
  `https://s3.eu-west-2.amazonaws.com` for AWS (examples — use the
  region your bucket actually lives in).
- **Region (S3 only):** that region, exactly (e.g. `us-west-004`,
  `eu-west-2`). A wrong region is the most common cause of
  signature errors.
- **Bucket:** the bucket name. **Access key / secret:** a key
  restricted to that bucket where the provider allows it.
- Large videos are hashed and streamed, not loaded into memory, but
  they are single-part PUTs: check your provider's single-PUT size
  limit if you record very long videos.

Share links are plain URLs into the bucket; whether a recipient can
open one depends on the bucket policy. A private bucket means the
link will not open for a client — that is expected, not a bug.

## Option D: generic HTTPS PUT endpoint (bearer token)

For a small endpoint of your own (a script, a reverse-proxied
folder, an internal tool):

- **Server type:** `HTTPS PUT (bearer token)`
- **Endpoint URL:** the base URL, e.g. `https://example.com/sitecam`.
- **Password… field:** your token. SiteCam sends
  `Authorization: Bearer <token>` on every request.
- Your endpoint must accept `PUT <endpoint>/<Project>/<YYYY-MM-DD>/<file>`
  with the file as the request body (a `Content-Type` is set from
  the extension), creating parent folders as needed, and answer
  with a 2xx status. It should also accept `DELETE` on
  `<endpoint>/sitecam-connection-test.txt` so the connection test
  can clean up after itself.
- Uploads and share links work. **Two-way sync does not**: a
  write-only endpoint cannot be listed or read back, so
  **Download shared projects** and auto-sync need WebDAV or S3.

---

## Troubleshooting

**"Fill in the endpoint and credentials first."**
The test needs a complete set: endpoint + secret, plus username
(WebDAV) or access key + bucket (S3). A bucket name may only use
letters, numbers, dots, dashes and underscores.

**HTTP 401 / 403 — "access was denied… check the credentials"**
- WebDAV/Nextcloud: wrong username/password, or you used your main
  password where the account requires an app password (two-factor
  accounts usually do). Check the account may *write* to that
  folder, not just read it.
- S3: wrong access/secret key, a policy that does not cover this
  bucket, or a **wrong region** (signature mismatch often surfaces
  as 403). Also check the phone's clock is set automatically —
  SigV4 signatures are time-based and a badly wrong clock fails.
- HTTPS PUT: the token does not match what your endpoint expects.

**HTTP 404 — "folder/bucket was not found… check the endpoint path"**
- Nextcloud: the `SiteCam` folder does not exist yet, the
  `<username>` in the URL is wrong, or a sub-path install prefix is
  missing. The endpoint must end at the folder, not at
  `…/dav/files/<username>` unless you want projects in your home
  folder root.
- S3: bucket name typo, or the bucket is in a different region than
  the endpoint/region fields say. Do not append the bucket to the
  endpoint URL — it has its own field.
- Generic WebDAV: create the endpoint folder on the server first.

**HTTP 409 — "parent folder missing on the server"**
The server refused to create a folder SiteCam asked for (MKCOL).
Usually the endpoint folder itself is missing or not writable.
Create it and check permissions, then retry — queued uploads retry
on their own.

**HTTP 413 / 507 — file too large / server storage full**
Server-side limits: raise the upload size limit (Nextcloud/PHP,
nginx `client_max_body_size`, proxy limits) or free space. The
capture stays safely on the phone and in the queue meanwhile.

**HTTP 423 — file locked** (common on Nextcloud when a file is open
or a lock is stale). Wait and let the retry happen; if it persists,
check for a stuck lock on the server.

**HTTP 429 / 503 — server busy.** SiteCam backs off and retries,
honouring `Retry-After`. Nothing to do.

**"TLS/certificate problem — check the endpoint is https with a
valid certificate"**
SiteCam uses Android's system certificate trust and has no
"ignore certificate errors" switch — deliberately. A self-signed
certificate will fail this way. Fix it properly: put the server
behind a publicly trusted certificate (e.g. Let's Encrypt via your
reverse proxy), or, for a LAN-only server, accept the plain
`http://` warning instead. There is no in-app way to trust a
self-signed cert.

**"Server tried to redirect from https to plain http — refusing"**
Your server/proxy redirects the https address to http. SiteCam will
not follow credentials onto an unencrypted connection. Fix the
endpoint to the final https address, or fix the proxy redirect.

**"server name could not be resolved" / "connection refused" /
"no route to the server"**
DNS, wrong port, server down, or you are not on the network that
can reach it (e.g. a LAN-only NAS while you are on mobile data).
Check the endpoint in a browser on the same network.

**Test passes but auto-upload never happens**
Auto-upload is off by default — tick **Auto-upload after capture**
and **Save**. With **Wi-Fi only** ticked, uploads wait for Wi-Fi
(or Ethernet); a manual upload from the project overrides that.
Check the per-capture upload state and **More → Server settings**
summary line, which shows whether auto-upload is on.

**Uploads work but sync/download says it cannot**
Sync needs read access: WebDAV PROPFIND/GET or S3
ListBucket/GetObject. A write-only account, or the HTTPS PUT type,
cannot sync. Also confirm both phones use the *same* endpoint
folder/bucket — sync shares through `<Project>/project.json` there.

**A share link / client update asks the recipient to log in**
Expected unless your server lets them in. See the Nextcloud and S3
notes above; SiteCam has no cloud to host the page for you. Sending
the PDF report is the no-server-needed alternative.

Still stuck? The exact error text SiteCam shows (it includes the
server's own error code/message where the server provides one) is
the thing to quote in a bug report — it never contains your
password, secret key or token.
