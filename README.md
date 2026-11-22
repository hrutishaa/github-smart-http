# github-smart-http

A small Java 21 server and client that speak Git's **smart HTTP** protocol: the conversation `git fetch` and `git push` have with a host such as GitHub when the URL is `https://…/*.git`.

Smart HTTP is not the GitHub REST API. It is the binary protocol documented in the public Git manuals ([gitprotocol-http](https://git-scm.com/docs/gitprotocol-http), [gitprotocol-pack](https://git-scm.com/docs/gitprotocol-pack), [gitprotocol-common](https://git-scm.com/docs/gitprotocol-common), [gitprotocol-v2](https://git-scm.com/docs/gitprotocol-v2)). This repository implements that public wire format. It does not call GitHub, and it does not embed tokens.

The learning server can push and fetch against itself, and current Git (tested with 2.43) can `clone` and `push` to it over both protocol v1 and protocol v2.

## What moves on the wire

Git has two HTTP dialects.

**Dumb HTTP** is a plain file server. The client downloads `$GIT_URL/info/refs` as text (`<oid><TAB><ref>`) and then GETs each loose object or pack it needs. Any static host can serve it. It cannot negotiate.

**Smart HTTP** is stateless RPC. The client still starts with `info/refs`, but the query string selects a service and the body is a stream of **pkt-lines**. A later POST uploads either a want/have negotiation (`git-upload-pack`, fetch) or ref updates plus a pack (`git-receive-pack`, push). The server stores no session. Every request carries the whole conversation, which is why a load balancer can send each POST to a different machine.

```mermaid
sequenceDiagram
  participant C as Client
  participant S as Smart HTTP server
  C->>S: GET /demo.git/info/refs?service=git-upload-pack
  S-->>C: pkt-line ref advertisement
  C->>S: POST /demo.git/git-upload-pack (want / have / done)
  S-->>C: NAK or ACK, then a side-band packfile
  C->>S: GET /demo.git/info/refs?service=git-receive-pack
  S-->>C: refs the client must not rewind
  C->>S: POST /demo.git/git-receive-pack (commands, flush, PACK)
  S-->>C: unpack status and one ok/ng line per ref
```

Conceptually this is the transport half of a Git object store. The store names blobs, trees, and commits by SHA-1 and points refs at them. Smart HTTP never sends a working tree. It advertises refs, subtracts the objects the other side already has, and ships the difference as a packfile. `Repository` is that boundary: loose objects under `objects/`, loose refs under `refs/`. A larger store (pack indexes, delta compression, alternates) can sit behind the same fetch and push calls.

## pkt-line

Almost every smart HTTP body is a sequence of pkt-lines (gitprotocol-common). The first four bytes are a hexadecimal length that **includes those four bytes**. `0000` is a flush, not an empty line. `0001` is a delimiter (protocol v2 sections). `0002` is response-end. A data packet is at most 65520 bytes.

| On the wire | Payload |
| --- | --- |
| `0006a\n` | `a\n` |
| `0005a` | `a` (the LF is recommended, not required) |
| `000bfoobar\n` | `foobar\n` |
| `0000` | flush |
| `001e# service=git-upload-pack\n` | the smart HTTP service header (26 payload bytes, length 30) |

Text lines are UTF-8 and usually end in LF. The NUL byte hides capabilities on the first ref or the first push command. Receivers in this project accept a missing LF, because Git 2.43 omits it on some v2 capability lines and on the push command.

## Discovering refs

Fetch and push both start with discovery.

```
GET /demo.git/info/refs?service=git-upload-pack HTTP/1.1
```

A smart server answers `200` with `Content-Type: application/x-git-upload-pack-advertisement` and `Cache-Control: no-cache`. The body for protocol v1 is:

```
001e# service=git-upload-pack
0000
<oid> HEAD\0<capabilities>
<oid> refs/heads/main
0000
```

The sample commit used throughout this README is reproducible:

| Object | Id |
| --- | --- |
| blob `hello smart http\n` | `c62573ae6fcfd40ce4d0441103f406069ef2dae9` |
| tree containing `README.md` | `8015943c37efa458d07eb7b8abfcc102b7bd8769` |
| commit "explain the wire" at 1700000000 +0000 | `fdee9c440381fdb910ccea3ec5d20cc951c98653` |

Author and committer are `Hrutishaa Nanduti <hrutishaa@users.noreply.github.com>`. Against that repository the v1 advertisement is:

```
001e# service=git-upload-pack
0000
0084fdee9c440381fdb910ccea3ec5d20cc951c98653 HEAD\0side-band-64k ofs-delta agent=github-smart-http/0.1.0 symref=HEAD:refs/heads/main
003dfdee9c440381fdb910ccea3ec5d20cc951c98653 refs/heads/main
0000
```

`HEAD` is first when it resolves. The bytes after NUL are capabilities, space-separated. This server advertises only what it implements:

- `side-band-64k` — the pack that follows is multiplexed (band 1 data, band 2 progress, band 3 errors)
- `ofs-delta` — the server can read `OFS_DELTA` objects in a pack it receives
- `agent=` — an informational version string
- `symref=HEAD:refs/heads/main` — which branch `HEAD` points at

An empty repository sends the zero id and the name `capabilities^{}` instead of a ref. `java -jar … explain` prints the advertisement this build actually encodes. `docs/wire/sample.txt` is that dump.

If the client sends `Git-Protocol: version=2`, discovery is a different body and does **not** start with `# service=` (this matches Git 2.43's `git http-backend`):

```
000eversion 2
0022agent=github-smart-http/0.1.0
0013ls-refs=unborn
000afetch
0012server-option
0017object-format=sha1
0000
```

The client then POSTs `command=ls-refs` to list refs. Arguments after the `0001` delimiter can ask for `symrefs`, `peel`, `unborn`, and `ref-prefix`.

A GET of `info/refs` **without** `?service=` is dumb HTTP: `text/plain`, tab-separated, no `HEAD` line. Smart clients that pass `service=` never use that body.

## Fetch (git-upload-pack)

```
POST /demo.git/git-upload-pack
Content-Type: application/x-git-upload-pack-request
```

Protocol v1, which this project's own client speaks, sends every want, a flush, any haves, and `done` in that one body. A clone of the sample commit looks like:

```
0068want fdee9c440381fdb910ccea3ec5d20cc951c98653 side-band-64k ofs-delta agent=github-smart-http/0.1.0
0000
0009done
```

`0032want <40 hex digits>\n` is the bare want (46 payload bytes). Capabilities ride on the first want only. The server checks that each want exists, walks commits to trees to blobs, and subtracts the same walk from every `have` it also has. The response is `Content-Type: application/x-git-upload-pack-result`:

```
0008NAK
001c sideband 2 (23 bytes)
00fc sideband 1 (247 bytes) PACK version 2, 3 objects, 247 bytes
0000
```

`0008NAK` is the whole line `NAK\n`. Because the client asked for `side-band-64k`, the pack is not raw. Each packet is `pkt-len`, one band byte, then up to 65515 data bytes (4 + 1 + 65515 = 65520). Band 1 is pack bytes. Band 2 is progress (`enumerating objects: 3`, 23 bytes including the newline). The stream ends with flush. The 247 bytes are the whole PACK, including its SHA-1 trailer. `explain` prints this dump from the encoder.

The pack itself is PACK version 2 (gitformat-pack):

```
'P' 'A' 'C' 'K'   version uint32 = 2   count uint32
repeated: type/size header, zlib(content)
SHA-1 of every preceding byte
```

Type codes are commit=1, tree=2, blob=3, tag=4, ofs-delta=6, ref-delta=7. This server **writes** thick non-delta packs so the bytes are easy to inspect. It **reads** OFS_DELTA and REF_DELTA, including thin packs whose base object is already in the repository, because `git push` emits those.

Protocol v2 fetch is a second POST, `command=fetch`, with `want` / `have` / `done` as arguments. When the client sends `done` (a clone does), the server skips the acknowledgments section and answers:

```
000dpackfile
<side-band-64k packets of the same PACK>
0000
```

`shallow`, `deepen`, `filter`, and `want-ref` are rejected with an `ERR` pkt-line. The server is a full-history SHA-1 speaker on purpose.

## Push (git-receive-pack)

```
GET /demo.git/info/refs?service=git-receive-pack
POST /demo.git/git-receive-pack
Content-Type: application/x-git-receive-pack-request
```

Git 2.43 still pushes with the v1 command stream even when `protocol.version=2` is set for fetch. The advertisement's capabilities are `report-status`, `delete-refs`, `ofs-delta`, `atomic`, and `agent=`.

The POST body is pkt-line commands, a flush, then a **raw** pack (not side-banded):

```
<old> <new> refs/heads/main\0report-status delete-refs agent=github-smart-http/0.1.0
0000
PACK ...
```

`old` is what discovery reported, or forty zeros to create. `new` is forty zeros to delete. The server unpacks the pack (applying deltas), then updates each ref only if `old` still matches. Branch updates must be fast-forwards: the old commit has to be an ancestor of the new one. Tag moves are rejected. There is no force override. `report-status` comes back as:

```
000eunpack ok
0019ok refs/heads/main
0000
```

A rejected update is `ng <ref> non-fast-forward` (or `failed to lock`, `missing object`, `invalid refname`). `unpack ok\n` is 10 payload bytes, so the pkt-len is `000e`, the same width as `version 2`. With `atomic` in the client's capability list, one failure rolls every ref in that push back and the others report `atomic push failure`.

Ref names have to match gitprotocol-common and start with `refs/`. That keeps `refs/heads/../../config` out of the repository directory.

## Layout

```
src/main/java/io/github/hrutishaa/smarthttp
  pktline/          length-prefixed packets
  model/            object ids, trees, commits, ref rules
  store/Repository  loose objects and loose refs
  pack/             PACK v2 read (with deltas) and thick write
  protocol/         v1 upload-pack, v1 receive-pack, v2 ls-refs and fetch
  http/             JDK HttpServer and java.net.http client
  wire/WireText     one-packet-per-line dump used by `explain`
```

No JGit and no runtime dependencies. The protocol handling is the point of the project; the object store is only as large as the transport needs.

## Build and test

Java 21 and Maven:

```bash
mvn -B verify
```

The suite covers pkt-line examples from gitprotocol-common, the SHA-1 vectors above, pack round-trips including REF_DELTA and OFS_DELTA, an in-process push/fetch (including "the second fetch does not resend the first commit"), and, when `git` is on `PATH`, real `git clone` at protocol v1 and v2 plus `git push` and a rejected `git push --force`.

## Demo

The server does not create repositories by itself. Initialize a bare repo under the root, then serve that parent directory. Nothing here listens outside loopback unless you set the host.

```bash
mvn -q -DskipTests package
java -jar target/github-smart-http-0.1.0.jar explain

mkdir -p repos work
java -jar target/github-smart-http-0.1.0.jar init repos/demo.git
java -jar target/github-smart-http-0.1.0.jar init work/local.git

printf 'hello smart http\n' > README.md
java -jar target/github-smart-http-0.1.0.jar commit work/local.git -m 'explain the wire' README.md

# other terminal
java -jar target/github-smart-http-0.1.0.jar serve --root repos --port 8080

java -jar target/github-smart-http-0.1.0.jar push work/local.git http://127.0.0.1:8080/demo.git
git clone http://127.0.0.1:8080/demo.git work/clone
git -C work/clone -c protocol.version=1 ls-remote http://127.0.0.1:8080/demo.git
```

`scripts/demo.sh` runs that sequence (explain, push, `git clone`) and then stops the server. `explain` prints the sample object ids, the v1 advertisement, the want/done request, the NAK-and-pack response, and the v2 capability list.

Optional local defaults live in `.env` (see `.env.example`). The keys are only `SMART_HTTP_HOST`, `SMART_HTTP_PORT`, and `SMART_HTTP_ROOT`. `.env` is gitignored. This program never reads an API token; smart HTTP authentication, when a real host wants it, is ordinary HTTP authentication outside this learning server.

## Limits

Deliberate, so the wire format stays visible:

- SHA-1 only. `object-format` other than `sha1` is an error.
- No shallow clones, partial filters, or `want-ref`.
- Packs this process writes have no deltas. Packs it reads may.
- Loose objects only. `packed-refs` is not read.
- No authentication, hooks, or commit signing. Do not expose the port.
- Request bodies are capped at 32 MiB and each object at 16 MiB.
- Non-fast-forward branch updates and tag moves are rejected.

## References

- [gitprotocol-http](https://git-scm.com/docs/gitprotocol-http) — dumb vs smart HTTP, content types, caching
- [gitprotocol-common](https://git-scm.com/docs/gitprotocol-common) — pkt-line and refname rules
- [gitprotocol-pack](https://git-scm.com/docs/gitprotocol-pack) — want/have, side-band, receive-pack report-status
- [gitprotocol-v2](https://git-scm.com/docs/gitprotocol-v2) — `ls-refs` and `fetch`
- [gitformat-pack](https://git-scm.com/docs/gitformat-pack) — PACK version 2 and delta instructions
