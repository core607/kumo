"""Count review lines in a full branch or in the proposed index, from the merge base."""
import argparse
import subprocess

LOCKS = set(b"""
    go.sum Cargo.lock composer.lock yarn.lock bun.lock package-lock.json
    pnpm-lock.yaml Pipfile.lock poetry.lock uv.lock Gemfile.lock
""".split())


def measure(base, head):
    if any(ref.startswith("-") for ref in (base, head or "")):
        raise ValueError("Expected a Git revision")
    target = [base, head] if head else ["--cached", base]

    def diff(*flags):
        args = ["git", "diff", "--no-ext-diff", "--no-textconv", "-M", "-z",
                *flags, "--merge-base", *target, "--"]
        return subprocess.check_output(args).split(b"\0")

    deleted = set(diff("--diff-filter=D", "--name-only"))
    records = iter(diff("--numstat"))
    lines = files = 0
    for record in records:
        if not record:
            break
        adds, drops, path = record.split(b"\t", 2)
        # With -z a rename carries two extra, unquoted path fields.
        old, new = (path, path) if path else (next(records), next(records))
        files += 1
        if adds == b"-" or all(p.rsplit(b"/", 1)[-1] in LOCKS for p in (old, new)):
            continue
        lines += 1 if new in deleted else int(adds) + int(drops)
    return lines, files


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("base", help="Fetched base revision of the pull request")
    group = parser.add_mutually_exclusive_group()
    group.add_argument("head", nargs="?", help="Proposed revision (default HEAD)")
    group.add_argument("--cached", action="store_true", help="Include staged edits")
    args = parser.parse_args()
    try:
        lines, files = measure(args.base, None if args.cached else args.head or "HEAD")
    except (ValueError, subprocess.CalledProcessError) as exc:
        parser.error(str(exc))
    summary = f"{lines} review lines across {files} files"
    if lines > 1000:
        print(f"::error::{summary}. Split the PR into independently testable changes.")
        return 1
    if lines > 500 or files > 25:
        print(f"::warning::{summary}. Split unrelated work or explain the scope.")
    else:
        print(summary)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
