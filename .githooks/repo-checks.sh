#!/usr/bin/env bash
#
# Boxxy's commit checks, shared by the git hooks in this folder and by CI
# (.github/workflows/android.yml), so the rules are the same everywhere.
#
#   repo-checks.sh staged              the changes staged for the next commit
#   repo-checks.sh range <args...>     the commits <args> selects (git log
#                                      syntax: "A..B", "B --not X", ...)
#
# Checks (a range gets all of them; "staged" the content ones):
#   1. Dates: the committer date is UTC (+0000), and the author date too
#      when the author is the committer.  The repository is public; a local
#      time zone says where its author is.
#   2. Identity: the committer (and an own commit's author) uses a GitHub
#      no-reply address.  Upstream commits cherry-picked in keep theirs.
#   3. Privacy: no added line holds a home-folder path or a personal email.
#   4. Game and system data: no disc images, XBEs, Halo maps, hard-disk
#      images, saves or BIOS/MCPX dumps, and no file over the size limit.
#   5. Experiments: no added line marked "TEMPORARY" in a comment or
#      "DO NOT COMMIT" -- code meant to be reverted before committing.
#
# Exits 1 and says why if anything fails.
set -u

LIMIT_BYTES=$((10 * 1024 * 1024))
# Large files that are meant to be in the tree.
LARGE_ALLOWED='^subprojects/dsp56300/'
# Upstream's own firmware and test images (QEMU), where .bin / .iso / .qcow2
# are legitimate; Boxxy adds none there.
DATA_ALLOWED='^(pc-bios|tests|roms)/'
# BIOS and MCPX dumps are .bin; HDD images .qcow2/.img; saves .xbx.
DATA_EXT='\.(iso|xiso|xbe|xbx|map|qcow2|img|bin|rom)$'
# Third-party licence texts carry their authors' addresses.
MAIL_ALLOWED='^licenses/'
PRIVATE_PATH='(/Users/[A-Za-z]|/home/[a-z][a-z0-9_-]*/)'
PRIVATE_MAIL='[A-Za-z0-9._%+-]+@(gmail|googlemail|yahoo|hotmail|outlook|live|icloud|me|mac|aol|proton|protonmail|gmx)\.[a-z.]+'
MARKER='((/\*|//|#|\*)[[:space:]]*TEMPORARY\b|DO[ _-]?NOT[ _-]?COMMIT)'
# The rule's own description, here and in CLAUDE.md.
MARKER_ALLOWED='^(\.githooks/|CLAUDE\.md:)'

fail=0
problem() { echo "  $1" >&2; fail=1; }
section() { echo "$1" >&2; }

# Added lines of a unified diff on stdin, with their files: "path: line".
added_lines() {
    awk '/^\+\+\+ b\// { f = substr($0, 7); next }
         /^\+\+\+ /     { f = ""; next }
         /^\+/ && f != "" { print f ": " substr($0, 2) }'
}

check_lines() {          # stdin: "path: line"
    local hits
    hits=$(cat)
    local p
    p=$(grep -E "$PRIVATE_PATH" <<<"$hits" | head -5)
    [ -n "$p" ] && { section "A home-folder path (write paths relative to the repo):"; problem "$p"; }
    p=$(grep -E "$PRIVATE_MAIL" <<<"$hits" | grep -Ev "$MAIL_ALLOWED" | head -5)
    [ -n "$p" ] && { section "A personal email address:"; problem "$p"; }
    p=$(grep -E "$MARKER" <<<"$hits" | grep -Ev "$MARKER_ALLOWED" | head -5)
    [ -n "$p" ] && { section "Code marked to be reverted before committing (TEMPORARY / DO NOT COMMIT):"; problem "$p"; }
}

check_file() {           # path size
    local path=$1 size=$2 lower
    lower=$(tr '[:upper:]' '[:lower:]' <<<"$path")
    if ! grep -qE "$DATA_ALLOWED" <<<"$path"; then
        if grep -qE "$DATA_EXT" <<<"$lower"; then
            section "Game or system data (disc image, XBE, map, HDD image, save, BIOS/MCPX):"
            problem "$path"
        fi
    fi
    if [ "$size" -gt "$LIMIT_BYTES" ] && ! grep -qE "$LARGE_ALLOWED" <<<"$path"; then
        section "A file over $((LIMIT_BYTES / 1024 / 1024)) MB:"
        problem "$path ($((size / 1024 / 1024)) MB)"
    fi
}

mode=${1:-}
shift || true
case "$mode" in
staged)
    # (Not "| check_lines": a pipeline's last stage is a subshell, and its
    # failures would be lost.)
    check_lines < <(git diff --cached --no-color -U0 --diff-filter=AM | added_lines)
    while IFS= read -r path; do
        [ -z "$path" ] && continue
        size=$(git cat-file -s ":$path" 2>/dev/null || echo 0)
        check_file "$path" "$size"
    done < <(git diff --cached --name-only --diff-filter=AM)
    ;;
range)
    [ $# -gt 0 ] || { echo "usage: $0 range <git log args>" >&2; exit 2; }
    # 1 + 2: dates and identity, merges included.  The committer is whoever
    # made the commit in Boxxy: always UTC and a no-reply address.  The
    # author too when it is the same person; someone else's authored
    # commit (an upstream fix cherry-picked in) keeps its own date and name.
    bad=$(git log --format='%h|%ae|%ai|%ce|%ci|%s' "$@" | awk -F'|' '
        { own = ($2 == $4) }
        $5 !~ / [+]0000$/ || (own && $3 !~ / [+]0000$/) { print $1 " " $3 " | " $5 " | " $6 }')
    [ -n "$bad" ] && { section "Not dated in UTC (+0000): commit with TZ=UTC:"; problem "$bad"; }
    bad=$(git log --format='%h|%ae|%ce|%s' "$@" | awk -F'|' '
        { own = ($2 == $3) }
        $3 !~ /@users[.]noreply[.]github[.]com$/ || (own && $2 !~ /@users[.]noreply[.]github[.]com$/) { print $1 " | " $4 }')
    [ -n "$bad" ] && { section "Committer is not a GitHub no-reply address:"; problem "$bad"; }
    # 3 + 5: what the commits add (merges' own resolutions are not re-checked).
    check_lines < <(git log -p --no-merges --no-color -U0 --format= "$@" | added_lines)
    # 4: files added or changed, at their size in that commit.
    while read -r _ _ _ blob status path; do
        case "$status" in A*|M*) ;; *) continue ;; esac
        check_file "$path" "$(git cat-file -s "$blob" 2>/dev/null || echo 0)"
    done < <(git log --no-merges --no-renames --raw --no-abbrev --format= "$@" | tr '\t' ' ' | sed 's/^://')
    ;;
*)
    echo "usage: $0 staged | range <git log args>" >&2
    exit 2
    ;;
esac
exit $fail
