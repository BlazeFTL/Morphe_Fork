import re

from core import FORK_APP_ID, FORK_APP_NAME, FORK_REPO


def app_name_edit(src):
    h = re.search(r'(<string\s+name="app_name"[^>]*>)([^<]*)(</string>)', src)
    if not h:
        return None
    if h.group(2) == FORK_APP_NAME:
        return src
    return src[:h.start(2)] + FORK_APP_NAME + src[h.end(2):]


def app_id_edit(src):
    hits = list(re.finditer(r'(\bapplicationId\s*=\s*")([^"]+)(")', src))
    if len(hits) != 1:
        return None
    h = hits[0]
    if h.group(2) == FORK_APP_ID:
        return src
    return src[:h.start(2)] + FORK_APP_ID + src[h.end(2):]


def gservices_edit(upstream):
    def fn(src):
        found = [False]

        def repl(h):
            value = h.group(2)
            if value == FORK_APP_ID or value.startswith(FORK_APP_ID + "."):
                found[0] = True
                return h.group(0)
            if value == upstream or value.startswith(upstream + "."):
                found[0] = True
                return h.group(1) + FORK_APP_ID + value[len(upstream):] + h.group(3)
            return h.group(0)

        out = re.sub(r'("package_name"\s*:\s*")([^"]+)(")', repl, src)
        return out if found[0] else None
    return fn


GMS_RX = re.compile(
    r"GoogleApiAvailability\s*\.getInstance\(\)\s*\.isGooglePlayServicesAvailable\([^)]*\)\s*==\s*ConnectionResult\.SUCCESS")


def update_source_edit(src):
    raw = "https://raw.githubusercontent.com/%s/refs/heads/updates/app-release.json" % FORK_REPO
    want = (
        ("MANAGER_REPO_URL", "https://github.com/" + FORK_REPO),
        ("MANAGER_RELEASE_JSON_URL", raw),
        ("MANAGER_PRERELEASE_JSON_URL", raw),
    )
    out = src
    for name, url in want:
        h = re.search(r'(\bconst\s+val\s+%s\s*=\s*")([^"]*)(")' % name, out)
        if not h:
            return None
        out = out[:h.start(2)] + url + out[h.end(2):]
    return out


def prerelease_filter_edit(src):
    rx = r"\(usePrereleases\s*\|\|\s*!it\.version\.contains\('-'\)\)\s*&&\s*"
    if re.search(rx, src):
        return re.sub(rx, "", src, count=1)
    return src if "versionWeight(it.version" in src else None


def no_gms_edit(src):
    if GMS_RX.search(src):
        return GMS_RX.sub("false", src)
    return src if "hasGms" in src else None
