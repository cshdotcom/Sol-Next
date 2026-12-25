# codex go Community

A single-process community for publishing apps, skills, tools, designs, workflows and other work. Members can browse files, read a README, star projects, fork published snapshots, open issues and review incoming pull requests. A global chat room supports live messages, history, withdrawal, reporting and moderation. The community uses its own accounts. Drafts and bookmarks are private. The client includes Chinese and English, light and dark modes and Android browser navigation. It uses no external assets, production account credentials, analytics or seeded posts.

## Local preview

Run in this directory with Node.js 24.14 or a compatible newer runtime with node:sqlite. No package installation is required. Node may display an experimental SQLite warning.

```sh
node --test test/*.test.mjs
node server.mjs
```

Open http://127.0.0.1:41738/?lang=zh or http://127.0.0.1:41738/?lang=en in a browser. On an authorized Android test device, use `adb reverse tcp:41738 tcp:41738` and open the same URL, then `adb reverse --remove tcp:41738` when finished. The service binds only to IPv4 loopback. For real deployments use a dedicated HTTPS origin. Open it in the system browser to support file selection, downloads and clipboard permissions. Never pass an app token in the URL.

| Variable | Default | Purpose |
| --- | --- | --- |
| COMMUNITY_PORT | 41738 | Loopback TCP port |
| COMMUNITY_DATA_DIR | ~/.codex-go-community | Local SQLite and WAL directory |
| COMMUNITY_FILES_DIR | unset | Existing external mount. A private codex-go-community-files subdirectory is used. Otherwise files live under DATA_DIR/files. |
| COMMUNITY_ORIGIN | unset | Exact HTTPS origin without a trailing slash. Enables host enforcement and secure cookies. |
| COMMUNITY_BASE_PATH | / | Public path ending in a slash. Limits cookie scope. The proxy strips this prefix before forwarding. |
| COMMUNITY_MAX_FILE_BYTES | 104857600 | Maximum size per file. Match proxy settings. |
| COMMUNITY_RESERVE_BYTES | 0 | Keep this many bytes free on the file volume. Reject a new upload with 507 when active reservations plus the upload would breach it. |
| COMMUNITY_USER_BYTES | 1073741824 | Stored bytes per user including historical files and pending uploads. |

Accounts use independently salted scrypt verifiers and 30-day HttpOnly, SameSite=Strict session cookies. Each file uploads immediately upon explicit selection. Up to 100 files can belong to one release. The server stores relative file names in SQLite and random IDs on disk. Downloads use attachment disposition and include a SHA-256 digest in the project metadata. Unassociated files lose download access immediately. An hourly job deletes database-tracked unassociated files older than 24 hours. Newly abandoned uploads may count against quota for up to 25 hours. Inspect interrupted .part files manually while stopped. Never expose the volume via a static file server.

For a prefix such as `/community/`, set `COMMUNITY_BASE_PATH=/community/` and set `COMMUNITY_ORIGIN` to the HTTPS origin alone. Redirect the bare prefix to the trailing slash URL. Use a trailing slash in `proxy_pass http://127.0.0.1:41738/` to strip the prefix. Apply the login and registration rate limits under the same public prefix. Preserve the original Host header. Disable buffering and set the read timeout above 25 seconds for long polling. Cookie paths scope transmission but do not isolate scripts on the same origin.

## Installation for community.solnext.app

This is an operator-run Linux template. No public service is started by the local preview. Use one Node process, a local disk for the database and a separate persistent block volume or mounted file share for attachments. Do not place SQLite WAL files on network storage. The volume must support private permissions, exclusive file creation and atomic rename. Mount it persistently at /srv/community-volume. The service checks the mount point before starting. Reserve disk space, set capacity alerts, and confirm write access under the service account.

Prepare DNS and a valid TLS certificate for the selected hostname through your existing ingress process. The example assumes Nginx loads /etc/nginx/conf.d/*.conf inside its http context and the certificate is provisioned by your operator. Confirm no other virtual host owns the name. The rate limits assume direct client connections to Nginx. If using a CDN, configure trusted real IP handling at your edge first. Check that /usr/bin/node is Node 24.14 or newer.

After review and authorization, from this directory on the target host run the following as the administrator.

```sh
set -eu
/usr/bin/node --version
/usr/bin/node --test test/*.test.mjs
mountpoint -q /srv/community-volume
id cgcommunity >/dev/null 2>&1 || useradd --system --user-group --home-dir /var/lib/cg-community --shell /usr/sbin/nologin cgcommunity
install -d -m 0755 /opt/cg-community /opt/cg-community/public
install -m 0644 server.mjs store.mjs collaboration.mjs moderate.mjs package.json /opt/cg-community/
install -m 0644 public/* /opt/cg-community/public/
install -d -o cgcommunity -g cgcommunity -m 0700 /var/lib/cg-community /srv/community-volume/codex-go-community-files
install -m 0644 deploy/community.service /etc/systemd/system/cg-community.service
systemctl daemon-reload
systemctl enable --now cg-community
systemctl is-active cg-community
curl --fail --silent --show-error -H 'Host: community.solnext.app' http://127.0.0.1:41738/api/me
install -m 0644 deploy/community.nginx.conf /etc/nginx/conf.d/cg-community.conf
nginx -t
systemctl reload nginx
curl --fail --silent --show-error https://community.solnext.app/api/me
```

Before admitting public uploads, establish acceptable-use terms, privacy and retention rules, an abuse contact, content review and storage monitoring. Files are not automatically scanned or executed. The first version has no email recovery, verified identity, app SSO or multi-node synchronization. Restrict registration at ingress if open signups exceed your moderation capacity. Do not expose port 41738. Keep secrets, backups, private mounts and machine addresses outside this repository.

## Operator tools

Moderation runs locally only. Substitute the IDs printed by the first command. Hiding a project also blocks attachment downloads. Resolving a report only records the decision time. Removing a comment is permanent.

```sh
community_admin() {
  sudo -u cgcommunity env COMMUNITY_DATA_DIR=/var/lib/cg-community COMMUNITY_FILES_DIR=/srv/community-volume /usr/bin/node /opt/cg-community/moderate.mjs "$@"
}
community_admin list
community_admin hide PROJECT_ID
community_admin restore PROJECT_ID
community_admin remove-comment COMMENT_ID
community_admin remove-message MESSAGE_NUMBER
community_admin mute USERNAME
community_admin unmute USERNAME
community_admin resolve REPORT_ID
```

For a consistent backup, stop this service, confirm the volume is mounted, and snapshot both storage paths at the same time. Keep encrypted, access-controlled backups. Restore both in a maintenance window and verify attachments on an isolated copy before resuming. Keep the previous /opt/cg-community release for rollback. Example backup to an operator-provided encrypted disk mounted at /mnt/backup follows.

```sh
set -eu
mountpoint -q /mnt/backup
mountpoint -q /srv/community-volume
umask 077
systemctl stop cg-community
trap 'systemctl start cg-community' EXIT
tar -cpf "/mnt/backup/cg-community-$(date -u +%Y%m%dT%H%M%SZ).tar" -C / var/lib/cg-community srv/community-volume/codex-go-community-files
systemctl start cg-community
trap - EXIT
```

## HTTP contract

GET /api/me returns the signed-in user or null and the current limits. POST /api/register and /api/login take name and password. Use the same-origin session cookie, Origin and X-Community-User (the current user ID) for authenticated POST requests. JSON is used except for raw file transfers. POST /api/logout ends the current session.

GET /api/projects accepts tab (discover, latest, mine, saved, starred, drafts), q, author, kind and offset. A page contains at most 20 items. GET /api/projects/ID accepts release=VERSION_ID or draft=1. POST /api/files?name=ENCODED_NAME accepts application/octet-stream with Content-Length. File names may include slash-separated folders. A release cannot contain duplicate paths or a file used as a directory. GET and HEAD /api/files/ID serve authorized downloads with a digest ETag and single byte ranges. GET /api/files/ID/preview returns up to 128 KiB of UTF-8 text as JSON and indicates truncation. Invalid UTF-8 and zero bytes produce a null preview.

POST /api/projects takes title, summary, kind, tags, body, license, version, notes, files (IDs) and publish. Send id, current and draft from the loaded record to edit it. Stale edits return 409. Published releases are immutable. Project actions use POST /api/projects/ID/ followed by like or save (active), comments (body), remove-comment (comment), report (reason and optionally comment), or delete (draft and expected release ID). GET /api/projects/ID/comments?offset=0 reads 50 comments at a time.

### Repository collaboration

Open a file and click a line number to highlight it. The share button copies a link to that line in the published snapshot. History shows the same file path across releases, six at a time, and marks missing paths. Use Releases to compare two snapshots and swap the direction of the diff. File changes use the stored digests. Text comparisons use bounded previews and link to the original downloads.

Star uses the existing like action and preserves earlier stars. POST /api/projects/ID/fork with an empty object creates one published copy per member from another author's current release. A reserved license blocks forking. Forks share immutable attachment objects and retain those files independently when the source is removed. Each file counts against the original uploader's quota while references exist.

Use /api/projects/ID/issues and /api/projects/ID/pulls for discussions. GET accepts state (open, closed or merged) and offset, returning up to 20 items. POST takes title (1–160 characters), optional body (up to 10,000 characters) and, for a pull request, source (the author's fork ID). Both kinds share a number sequence. GET the numbered item for details and up to 100 replies starting at offset. POST to its /comments with body (1–3000 characters) or /state with state (open or closed). Only the author and project owner can change state.

Pull requests compare published snapshots. POST to /api/projects/ID/pulls/NUMBER/merge with the reviewed base, head and a new version string. The owner can merge only when both reviewed releases are still current, the project has no draft and the licenses match. The transaction preserves target metadata and unrelated changes. Conflicting edits to the same file or README require manual resolution in a new published snapshot. Close a stale request and open a new one for fresh review. The service does not expose Git transport or run uploaded code.

### Global chat

GET /api/chat returns the latest 50 public messages in ascending order, the current session's user and a numeric cursor. For older history supply before=EARLIEST_MESSAGE_ID. To follow the room, use after=CURSOR and wait=20 (0–25 seconds). Advance using the returned cursor, apply the removed IDs, and fetch remaining pages while more is true. Use the live cursor for catching up after a disconnect. Loading older history must not move that cursor. The service caps concurrent waiting requests at 1,500 per process.

POST /api/chat takes body (1–2000 characters) and nonce (a unique random ID). Retry a send with the same nonce and body to obtain its original message. A different body or a withdrawn message returns 409. Each signed-in member may send up to 30 messages per minute. POST /api/chat/remove takes the author's numeric message id. POST /api/chat/report takes id and reason. The operator can list reports, revoke a message, mute or unmute a sender and resolve reports locally. Messages remain on disk until withdrawn or removed. Withdrawal clears the message text and records a removal event.

New-message alerts are a separate client preference and default to off. Live updates use the community page's connection. When the operating system suspends or closes that page, alerts can be delayed or unavailable. The server does not send background web push.
