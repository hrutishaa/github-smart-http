#!/usr/bin/env bash
# Walk a push and a git clone against the learning server.
set -euo pipefail

root="$(cd "$(dirname "$0")/.." && pwd)"
cd "$root"

mvn -q -DskipTests package
jar="target/github-smart-http-0.1.0.jar"

echo "----- explain -----"
java -jar "$jar" explain

work="$(mktemp -d)"
trap 'if [[ -n "${server_pid:-}" ]]; then kill "$server_pid" 2>/dev/null || true; fi; rm -rf "$work"' EXIT

java -jar "$jar" init "$work/repos/demo.git"
java -jar "$jar" init "$work/local.git"
printf 'hello smart http\n' > "$work/README.md"
(
  cd "$work"
  java -jar "$root/$jar" commit "$work/local.git" -m "explain the wire" README.md
)

java -jar "$jar" serve --root "$work/repos" --port 8080 > "$work/server.log" 2>&1 &
server_pid=$!
for _ in 1 2 3 4 5 6 7 8 9 10; do
  if curl -sf "http://127.0.0.1:8080/" >/dev/null; then
    break
  fi
  sleep 0.2
done

java -jar "$jar" push "$work/local.git" http://127.0.0.1:8080/demo.git
git clone http://127.0.0.1:8080/demo.git "$work/clone"
grep -qx 'hello smart http' "$work/clone/README.md"
git -C "$work/clone" ls-remote http://127.0.0.1:8080/demo.git
echo "clone ok: $work/clone"
