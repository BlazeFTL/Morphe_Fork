#!/usr/bin/env python3
"""
patch.py -- apply fork changes to a MorpheApp/morphe-manager checkout (dev branch):
  1. favorite universal patches (star + long-press, favorites float to top)
  2. expert-gated "Skip APK signing" (morphe-manager PR #1008), a row under the Expert mode
     switch in Settings > Patching, shown and honored only while expert mode is on
  3. fork identity (applicationId, app name)
  4. "select APK" button moved out of the apps toolbar to a labelled pill button beside the
     bottom navigation pill, always visible from first frame
  5. Settings > Updates: patch update check at launch limited to every 3/6/12/24 hours,
     picked in a radio dialog
  6. Sources page header: search toggle moved ahead of the actions, order Search, Sort, Add (+)
  7. Expert patch dialog: bundles with a patch of their own for the app (not only universal
     ones) are listed first
  8. Patcher log: the loader's "Universal patches must be declared with default false" notice
     (header, message and the indented bundle/patch list) is dropped
  9. Sources page: the floating button beside the bottom pill reads "Add source" (opens the add
     source panel) instead of "Select APK", and the header (+) is dropped in portrait
 10. Add source panel: full screen instead of a bottom sheet; title, form and Add stand together as one
     block centered on the screen, with only the community and close icons left at the top
 11. Add source title centered
 12. Sources page: sort and filter are two header buttons, each opening a dropdown (no docked bottom
     panel); the filter button is marked while a filter narrows the list
 13. Expert patch dialog: a row of buttons under the source tabs (enable all, recommended, saved
     selection, selection panel, disable all), as before the selection panel replaced it
 14. Sources page: a pin button left of the disable button on each source card (lit, with a
     crossed pin, while pinned) and a pin mark on the pinned card; pinned sources lead the list
     in every sort mode (held off only while reordering). A pin is remembered by the source's
     link, so removing and adding the source again keeps it pinned

Anchors are structural (function bodies, call arguments, parameter lists, single
lines), never pasted multi-line context. Files are found by declaration; the path
is only a hint. Feature code lives in new files. Idempotent and all-or-nothing:
nothing is written unless every required edit resolves and the result passes
bracket and reference checks.

Usage:
    python3 patches/patch.py [path-to-morphe-manager-checkout]
    python3 patches/patch.py [path] --check     dry run, exit 1 if anything is pending
"""
import argparse
import pathlib
import re
import sys

from core import FORK_APP_ID, FORK_APP_NAME, NOTES, Workspace
from signing import fix_duplicate_strip_toggle
from plan import build_plan, verify

if not open(__file__, encoding="utf-8").read().rstrip().endswith("main()"):
    sys.exit("error: patch.py is truncated (bad copy/paste); re-upload the file itself")


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("source", nargs="?", default=".", help="morphe-manager repo root (default: cwd)")
    ap.add_argument("--check", action="store_true", help="dry run, no changes written")
    args = ap.parse_args()

    root = pathlib.Path(args.source).resolve()
    if not (root / "app" / "src" / "main").is_dir():
        print("error: %s doesn't look like a morphe-manager checkout (no app/src/main)" % root, file=sys.stderr)
        sys.exit(1)

    ws = Workspace(root)
    built, problems = build_plan(ws)
    if problems:
        for pr in problems:
            print("[!] " + pr, file=sys.stderr)
        sys.exit(1)
    plan, new_files, adv, needles = built

    failed = []
    status = {}
    for label, path, edits in plan:
        cur = ws.get(path)
        bad = []
        for desc, fn in edits:
            r = fn(cur)
            if r is None:
                bad.append(desc)
            else:
                cur = r
        if bad:
            failed.append(label)
            print("[!] %s: no matching anchor for: %s" % (label, ", ".join(bad)), file=sys.stderr)
            status[path] = "failed"
            continue
        ws.set(path, cur)
        status[path] = "pending" if cur != ws.orig[path] else "applied"

    if not failed:
        fix_duplicate_strip_toggle(ws, adv)
        if ws.get(adv) != ws.orig[adv]:
            status[adv] = "pending"

    new_status = {}
    for path, text in new_files:
        old = path.read_text(encoding="utf-8").replace("\r\n", "\n") if path.is_file() else None
        ws.add_new(path, text)
        new_status[path] = "applied" if old == text else ("pending-new" if old is None else "pending")

    if failed:
        print("\n%d file(s) failed: %s\nnothing written." % (len(failed), ", ".join(failed)), file=sys.stderr)
        sys.exit(1)

    changed = [p for p, s in list(status.items()) + list(new_status.items()) if s.startswith("pending")]
    errors = verify(ws, changed, ws.main / "res" / "values" / "strings.xml", needles)
    if errors:
        for e in errors:
            print("[!] " + e, file=sys.stderr)
        print("\nnothing written.", file=sys.stderr)
        sys.exit(1)

    for p, s in list(status.items()) + list(new_status.items()):
        rel = p.relative_to(root)
        if s == "applied":
            print("[=] %s: already applied" % rel)
        elif args.check:
            print("[ ] %s: pending" % rel)
        else:
            ws.write(p)
            print("[+] %s: %s" % (rel, "created" if s == "pending-new" else "applied"))
    for n in NOTES:
        print("[~] " + n)

    if not args.check:
        gtxt = (root / "app" / "build.gradle.kts").read_text(encoding="utf-8")
        stxt = (root / "app" / "src" / "main" / "res" / "values" / "strings.xml").read_text(encoding="utf-8")
        gid = re.search(r'\bapplicationId\s*=\s*"([^"]+)"', gtxt)
        gname = re.search(r'<string\s+name="app_name"[^>]*>([^<]*)</string>', stxt)
        print("[i] applicationId = %s, app_name = %s" % (gid and gid.group(1), gname and gname.group(1)))
        if not gid or gid.group(1) != FORK_APP_ID or not gname or gname.group(1) != FORK_APP_NAME:
            print("[!] identity not applied on disk", file=sys.stderr)
            sys.exit(1)

    if args.check:
        sys.exit(1 if changed else 0)
    print("\ndone.")


if __name__ == "__main__":
    main()
